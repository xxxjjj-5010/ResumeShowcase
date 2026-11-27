package com.tradehub.app.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradehub.domain.cache.CacheStats;
import com.tradehub.domain.product.ProductCacheEntry;
import com.tradehub.domain.product.ProductDetail;
import com.tradehub.domain.product.ProductRemoteCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * L2 —— Redis 实现。多实例共享一份缓存，回源因此只穿透一次而不是 N 次。
 *
 * <h2>失败一律降级为"未命中"，绝不把异常抛给读路径</h2>
 * 缓存的唯一职责是<b>优化</b>。Redis 连不上时，正确的行为是"这次多查一次数据库"，
 * 而不是"商品接口 500"。这一点与限流/配额完全不同（那里 Redis 挂了必须快速失败，
 * 因为放过限流是有安全含义的），所以同样是接 Redis，两处的失败策略正好相反 ——
 * 混用一条"中间件挂了就快速失败"的通用规则，会在这两处各错一次。
 *
 * <h2>序列化载体与领域对象分开</h2>
 * 存进 Redis 的是 {@code Payload}（一个"我写进去时的样子"），不是 {@link ProductDetail}。
 * 两者的差别在缓存里是要紧的：领域记录的紧凑构造器会<b>拒绝非法数据</b>，
 * 而缓存里可能出现任何东西（旧版本写的、手工改的、被截断的）。
 * 让缓存的反序列化直接产出领域对象，等于把"数据可能不合法"这件事
 * 从"缓存未命中（可恢复）"变成"启动构造器抛异常（成了故障）"。
 *
 * <h2>自带一个 {@link ObjectMapper}，不用 Spring 的那个</h2>
 * 与 {@code RedisSemanticCache} 同一条理由：这是自有内部格式，不该被全局序列化配置
 * （命名策略、是否忽略未知字段）影响。默认配置下遇到未知字段会解析失败 ——
 * 而"格式升级后旧数据解析失败就删掉重来"正是我们要的行为，
 * 因为缓存的正确性要求天然低于业务数据。
 */
public class RedisProductCache implements ProductRemoteCache {

    private static final Logger log = LoggerFactory.getLogger(RedisProductCache.class);

    /**
     * 存储载荷。
     *
     * @param present 是否存在。{@code false} 表示一条<b>空值缓存</b>（防穿透），此时其余字段无意义
     */
    private record Payload(boolean present,
                           String skuId,
                           String title,
                           long priceCents,
                           String categoryId,
                           String description,
                           String updatedAt,
                           long writtenAt) {
    }

    private final StringRedisTemplate redis;
    private final String keyPrefix;
    private final CacheCounters counters = new CacheCounters();

    /** 只告警一次：Redis 挂了之后每个请求都打一条 WARN 会把日志刷爆，反而看不见别的问题。 */
    private final AtomicBoolean warned = new AtomicBoolean();

    private final ObjectMapper mapper = new ObjectMapper();

    public RedisProductCache(StringRedisTemplate redis, String keyPrefix) {
        if (redis == null) {
            throw new IllegalArgumentException("redis must not be null");
        }
        this.redis = redis;
        this.keyPrefix = keyPrefix == null ? "" : keyPrefix;
    }

    @Override
    public Optional<ProductCacheEntry> get(String skuId) {
        counters.lookup();
        String json;
        try {
            json = redis.opsForValue().get(key(skuId));
        } catch (RuntimeException e) {
            counters.error();
            warnOnce("读取商品缓存", e);
            return Optional.empty();
        }
        if (json == null || json.isBlank()) {
            counters.miss();
            return Optional.empty();
        }
        try {
            Payload payload = mapper.readValue(json, Payload.class);
            counters.hit();
            if (!payload.present()) {
                // 空值命中：这是穿透防护生效的样子，不是"未命中"。
                return Optional.of(ProductCacheEntry.absentUnexpiring(payload.writtenAt()));
            }
            return Optional.of(ProductCacheEntry.unexpiring(toDetail(payload), payload.writtenAt()));
        } catch (Exception e) {
            counters.error();
            warnOnce("解析商品缓存内容（将删除该 key 的旧数据）", e);
            try {
                redis.delete(key(skuId));
            } catch (RuntimeException ignored) {
                // 删不掉只影响性能：下次还是解析失败一次，功能不受影响。
            }
            return Optional.empty();
        }
    }

    @Override
    public void put(String skuId, ProductCacheEntry entry, Duration ttl) {
        try {
            Payload payload = entry.absent()
                    ? new Payload(false, null, null, 0L, null, null, null, entry.writtenAtMillis())
                    : new Payload(true, entry.value().skuId(), entry.value().title(),
                            entry.value().priceCents(), entry.value().categoryId(),
                            entry.value().description(), entry.value().updatedAt().toString(),
                            entry.writtenAtMillis());
            redis.opsForValue().set(key(skuId), mapper.writeValueAsString(payload), ttl);
        } catch (RuntimeException | JsonProcessingException e) {
            counters.error();
            warnOnce("写入商品缓存", e);
        }
    }

    @Override
    public void invalidate(String skuId) {
        try {
            redis.delete(key(skuId));
        } catch (RuntimeException e) {
            counters.error();
            warnOnce("失效商品缓存", e);
        }
    }

    @Override
    public CacheStats stats() {
        // entries 给"不适用"而不是 0：Redis 里安全枚举 key 的手段（SCAN）在大库上代价可观，
        // 而"缓存里有多少条"是排障问题、不是业务问题。报 0 会被读成"缓存是空的"（见 CacheStats）。
        return counters.snapshot(CacheStats.ENTRIES_NOT_AVAILABLE);
    }

    private static ProductDetail toDetail(Payload payload) {
        return new ProductDetail(payload.skuId(), payload.title(), payload.priceCents(),
                payload.categoryId(),
                payload.description() == null ? "" : payload.description(),
                Instant.parse(payload.updatedAt()));
    }

    private String key(String skuId) {
        return keyPrefix + skuId;
    }

    private void warnOnce(String action, Exception e) {
        if (warned.compareAndSet(false, true)) {
            log.warn("{} 失败，读路径将退化为直连数据库（后续同类失败不再重复告警）：{}", action, e.toString());
        }
    }
}
