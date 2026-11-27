package com.agenthub.app.cache;

import com.agenthub.app.kb.HashEmbedding;
import com.agenthub.app.kb.InMemoryKnowledgeCorpus;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Redis 版语义缓存：多实例共享一份缓存。
 *
 * <h2>存储设计：整个 scope 的候选集存成一个 JSON 字符串</h2>
 * key 是 {@code <prefix>sc:<scope>}，value 是候选数组。查一次 = 一次 {@code GET}，
 * 写一次 = 一次 {@code GET} + 一次 {@code SET}。之所以不做成"每条候选一个 key"，
 * 是因为扫描式检索必须拿到<b>全部</b>候选才能算最相似的那条 ——
 * 每条一个 key 意味着一次查询要发 N 次往返（N×RTT 而不是 1×RTT）。
 *
 * <p>代价是写入不再是原子的：两个实例同时写同一个 scope，可能丢一条。
 * 这个代价是<b>刻意接受</b>的：丢一条缓存的后果是"下次再算一遍"，
 * 而为了不丢一条去引入 Lua 脚本或分布式锁，会让一次 3 毫秒的写入变成一次锁竞争。
 * 缓存的正确性要求天然低于业务数据。
 *
 * <h2>为什么不存向量，只存原文</h2>
 * 命中判定用的向量是<b>文本的纯函数</b>（本工程的向量化是确定性哈希；
 * 换成真 embedding 模型后同样是纯函数 —— 同一段文本永远得到同一个向量）。
 * 所以存原文 + 读取时重算，与存向量完全等价，而体积小一个数量级：
 * 一条 20 字的提问约 60 字节，它对应的 256 维 float 向量是 1KB 以上。
 * 128 条候选的差值是 8KB 与 130KB —— 后者会让每次 {@code GET} 变成一次可观的网络传输。
 *
 * <p>⚠️ <b>接真 embedding 模型后这一条不再成立</b>：真模型的向量化是一次网络调用，
 * 不能在每次查询里对 128 条候选各调一次。那时必须改成存量化后的向量
 * （int8 量化后 256 字节），或者直接换用带向量索引的 Redis Stack（RediSearch）。
 * 这是一个会被"换成真模型"这个动作打破的设计，写在最显眼的地方。
 *
 * <h2>清空范围要自己记账</h2>
 * Redis 里没有办法"按前缀安全地枚举 key"（{@code KEYS} 是阻塞全库的命令，
 * 生产禁用；{@code SCAN} 在大库上仍然昂贵）。所以这里额外维护一个
 * {@code scopes} 集合记录用过的 scope，清空时按它逐键删。
 * 计数器不影响正确性，但"想清缓存却清不掉"在排障时极其致命。
 */
public class RedisSemanticCache implements SemanticCache {

    private static final Logger log = LoggerFactory.getLogger(RedisSemanticCache.class);

    private static final String CACHE_PREFIX = "sc:";
    private static final String SCOPE_SET_KEY = CACHE_PREFIX + "scopes";

    /**
     * 序列化载体。
     *
     * <h2>为什么把 {@code nums} / {@code lat} 也存下来，而不是读取时从原文重算</h2>
     * 数字是从<b>归一化前的原文</b>里提取的（保留小数点：{@code 1.5}），
     * 而归一化会删掉小数点。若从归一化文本重算，{@code 1.5} 会变成 {@code 15}，
     * 于是「1.5 倍」与「15 倍」在读取后会变成同一个指纹 —— 硬否决失效，
     * 而这正是最难发现的那类缺陷：写进去是对的，读出来是错的。
     *
     * @param n    归一化文本
     * @param nums 数字字面量
     * @param lat  拉丁词
     * @param a    答案
     * @param t    写入时间（毫秒）
     */
    public record StoredEntry(String n, List<String> nums, List<String> lat, String a, long t) {

        QuestionSignature toSignature() {
            return new QuestionSignature(n, nums, lat, Set.copyOf(InMemoryKnowledgeCorpus.contentTokens(n)));
        }

        boolean expiredAt(long now, long ttlMillis) {
            return now - t > ttlMillis;
        }
    }

    private final StringRedisTemplate redis;
    private final String keyPrefix;
    private final CacheProperties properties;
    private final SemanticCache.Embedder embedder;
    private final CacheCounters counters = new CacheCounters();

    /**
     * 自带一个 {@link ObjectMapper}，不注入 Spring 的那个。
     *
     * <p>这里的 JSON 是自有内部格式，不希望被全局序列化配置（命名策略、日期格式、
     * 是否忽略未知字段）影响。更要紧的是：默认配置下遇到未知字段会解析失败，
     * 而"格式升级后旧数据解析失败 → 删掉重来"正是我们要的行为 ——
     * 缓存丢数据的代价远小于按错误格式继续解读。
     */
    private final ObjectMapper mapper = new ObjectMapper();

    /** 只告警一次。Redis 挂了之后每次请求都打一条 WARN 会把日志刷爆，反而看不见别的问题。 */
    private final AtomicBoolean warned = new AtomicBoolean();

    public RedisSemanticCache(StringRedisTemplate redis,
                              String keyPrefix,
                              CacheProperties properties) {
        this(redis, keyPrefix, properties, HashEmbedding::embed);
    }

    public RedisSemanticCache(StringRedisTemplate redis,
                              String keyPrefix,
                              CacheProperties properties,
                              SemanticCache.Embedder embedder) {
        if (redis == null || properties == null || embedder == null) {
            throw new IllegalArgumentException("redis/properties/embedder 均不可为 null");
        }
        this.redis = redis;
        this.keyPrefix = keyPrefix == null ? "" : keyPrefix;
        this.properties = properties;
        this.embedder = embedder;
    }

    @Override
    public Optional<Hit> lookup(String scope, QuestionSignature signature) {
        counters.lookups.increment();
        if (scope == null || scope.isBlank() || signature == null) {
            counters.similarityRejections.increment();
            return Optional.empty();
        }
        List<StoredEntry> entries = read(scope);
        if (entries == null || entries.isEmpty()) {
            counters.similarityRejections.increment();
            return Optional.empty();
        }

        long now = System.currentTimeMillis();
        long ttlMillis = properties.ttl().toMillis();
        float[] queryVector = embedder.apply(signature.normalized());

        StoredEntry best = null;
        double bestSimilarity = Double.NEGATIVE_INFINITY;
        for (StoredEntry entry : entries) {
            if (entry.expiredAt(now, ttlMillis)) {
                // 过期的条目留在 Redis 里不写回：写回会让每次查询都多一次 SET。
                // 它们会在下一次 store 覆盖或 key 的 TTL 到期时消失。
                counters.expired.increment();
                continue;
            }
            QuestionSignature candidate = entry.toSignature();
            if (!signature.compatibleWith(candidate)) {
                counters.guardRejections.increment();
                continue;
            }
            double similarity = SemanticCache.cosine(queryVector, embedder.apply(entry.n()));
            if (similarity < properties.similarityThreshold()) {
                counters.similarityRejections.increment();
                continue;
            }
            if (similarity > bestSimilarity) {
                bestSimilarity = similarity;
                best = entry;
            }
        }
        if (best == null) {
            return Optional.empty();
        }
        counters.hits.increment();
        return Optional.of(new Hit(best.a(), bestSimilarity, best.n()));
    }

    @Override
    public void store(String scope, QuestionSignature signature, String answer) {
        if (scope == null || scope.isBlank()) {
            throw new IllegalArgumentException("scope 不能为空 —— 空 scope 等于把不同租户的答案混在一起");
        }
        if (signature == null || answer == null) {
            throw new IllegalArgumentException("signature/answer 均不可为 null");
        }
        List<StoredEntry> existing = read(scope);
        List<StoredEntry> updated = new ArrayList<>(existing == null ? List.of() : existing);
        // 同一句话重复写入就是覆盖
        updated.removeIf(e -> e.n().equals(signature.normalized()));
        updated.add(new StoredEntry(signature.normalized(), signature.numbers(), signature.latin(),
                answer, System.currentTimeMillis()));
        // 超出上限时从最旧的一端丢。这里用写入时间顺序而不是访问顺序：
        // 访问序要做成 LRU 必须在每次读取时也回写（又多一次 SET），
        // 而 Redis 版的价值本来就在"多实例共享"，不值得为 LRU 牺牲这一条。
        while (updated.size() > properties.maxEntriesPerScope()) {
            updated.remove(0);
            counters.evicted.increment();
        }
        write(scope, updated);
        counters.stores.increment();
    }

    @Override
    public Stats stats() {
        return counters.snapshot();
    }

    @Override
    public void clear() {
        try {
            Set<String> scopes = redis.opsForSet().members(scopePrefix());
            if (scopes != null) {
                for (String scope : scopes) {
                    redis.delete(cacheKey(scope));
                }
            }
            redis.delete(scopePrefix());
        } catch (RuntimeException e) {
            warnOnce("清空语义缓存", e);
        }
        counters.reset();
    }

    // ------------------------------------------------------------------

    private List<StoredEntry> read(String scope) {
        String json;
        try {
            json = redis.opsForValue().get(cacheKey(scope));
        } catch (RuntimeException e) {
            warnOnce("读取语义缓存", e);
            return null;
        }
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return mapper.readValue(json, new TypeReference<List<StoredEntry>>() {
            });
        } catch (Exception e) {
            warnOnce("解析语义缓存内容（将删除该 scope 的旧数据）", e);
            try {
                redis.delete(cacheKey(scope));
            } catch (RuntimeException ignored) {
                // 删不掉也只影响性能：下次还会解析失败一次，但功能不受影响。
            }
            return null;
        }
    }

    private void write(String scope, List<StoredEntry> entries) {
        try {
            String json = mapper.writeValueAsString(entries);
            redis.opsForValue().set(cacheKey(scope), json, properties.ttl());
            redis.opsForSet().add(scopePrefix(), scope);
        } catch (RuntimeException e) {
            warnOnce("写入语义缓存", e);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // 答案里有不可序列化的东西（理论上不会有，答案就是 String）。
            // 不抛：缓存的职责是优化，它不该把一次成功的对话变成失败。
            warnOnce("序列化语义缓存内容", e);
        }
    }

    /**
     * Redis 键 = 全局前缀 + 组件前缀 + <b>向量模型命名空间</b> + scope。
     *
     * <p>与 {@code InMemorySemanticCache#namespace} 同理：不同模型的向量不可比，
     * 混在同一个键下会让相似度退化成随机数。加上命名空间后，
     * 换模型时旧条目天然读不到，无需人工清空。
     *
     * <p>注意这会顺带让"换模型后旧键成为垃圾"：它们不会被读取，
     * 但也不会立刻消失。这是有意的取舍 —— 主动清理需要先枚举全部旧键，
     * 在共享 Redis 上是比"让它们自然过期"危险得多的操作（模式匹配删键可能误伤同前缀的其它业务）。
     */
    private String cacheKey(String scope) {
        return keyPrefix + CACHE_PREFIX + embedder.modelId() + ":" + scope;
    }

    private String scopePrefix() {
        return keyPrefix + SCOPE_SET_KEY;
    }

    private void warnOnce(String action, Exception e) {
        if (warned.compareAndSet(false, true)) {
            log.warn("{} 失败，本次对话将退化为不走缓存（后续同类失败不再重复告警）: {}", action, e.toString());
        }
    }
}
