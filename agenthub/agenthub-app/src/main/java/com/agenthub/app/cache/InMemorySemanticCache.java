package com.agenthub.app.cache;

import com.agenthub.app.kb.HashEmbedding;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 进程内的语义缓存。
 *
 * <h2>扫描式检索，而不是向量索引</h2>
 * 每个 scope 的候选集有硬上限（默认 128），所以查一次是"最多 128 次点积"——
 * 256 维点积约 256 次乘加，合计约 3 万次浮点运算，在现在任何一台机器上都是微秒级。
 * 建 HNSW 索引的收益要等到万级以上才出现，而在那之前它只会引入
 * "近似最近邻偶尔漏掉真正命中的那条"这种难以复现的行为。
 *
 * <p>128 这个上限是<b>可调参数</b>而不是常量，理由同上：它是"扫描成本"与
 * "命中率"之间的旋钮，不同租户的提问分布差异很大，写死就没人能调。
 *
 * <h2>淘汰策略：访问序 LRU</h2>
 * 用 {@code LinkedHashMap(accessOrder=true)}。选访问序而不是插入序是有代价的 ——
 * 访问序下每次 {@code get} 都会改写链表，所以整个桶必须持锁，
 * 上下文切换比无锁方案贵。换来的是"反复被问到的那几十条永远留在缓存里"，
 * 而它们正是命中率的主要来源；换成插入序（FIFO），一个偶发的新问题
 * 就能把最热的条目挤出去。
 *
 * <h2>时钟注入</h2>
 * TTL 判定依赖当前时间。把 {@link LongSupplier} 做成构造参数，
 * 测试里推进一天就是一行代码，不需要 {@code Thread.sleep} 或直接改系统时钟。
 */
public class InMemorySemanticCache implements SemanticCache {

    /** 候选集。继承 {@code LinkedHashMap} 是为了用 {@code removeEldestEntry} 做容量淘汰。 */
    private final class Bucket extends LinkedHashMap<String, Entry> {

        Bucket() {
            super(16, 0.75f, true);
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
            boolean overflow = size() > properties.maxEntriesPerScope();
            if (overflow) {
                counters.evicted.increment();
            }
            return overflow;
        }
    }

    /**
     * 一条缓存记录。
     *
     * <p>{@code vector} 在<b>写入时算一次</b>并常驻内存：本实现不需要序列化，
     * 没有"存起来多大"的约束，所以没必要每次比较都重新算一遍。
     * Redis 实现做不到这一点（见那边的说明），但两者的命中判定完全一致 ——
     * 因为向量是文本的纯函数，什么时候算不影响结果。
     */
    private record Entry(QuestionSignature signature, float[] vector, String answer, long storedAtMillis) {
    }

    private final CacheProperties properties;
    private final SemanticCache.Embedder embedder;
    private final LongSupplier clock;
    private final CacheCounters counters = new CacheCounters();
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public InMemorySemanticCache(CacheProperties properties) {
        this(properties, HashEmbedding::embed, System::currentTimeMillis);
    }

    public InMemorySemanticCache(CacheProperties properties, SemanticCache.Embedder embedder, LongSupplier clock) {
        if (properties == null) {
            throw new IllegalArgumentException("properties must not be null");
        }
        if (embedder == null || clock == null) {
            throw new IllegalArgumentException("embedder/clock 均不可为 null");
        }
        this.properties = properties;
        this.embedder = embedder;
        this.clock = clock;
    }

    /**
     * 分桶键 = <b>向量模型命名空间</b> + 调用方给的 scope。
     *
     * <p>为什么不能直接用 {@code scope} 当桶键：不同模型产出的向量不可比，
     * 混在同一个桶里比较会让相似度变成随机数 —— 而症状是"命中率仍然很高，
     * 只是偶尔返回一个毫不相关的答案"，比彻底不命中危险得多。
     * 加上模型命名空间后，换模型等于换一套桶：旧桶里的条目<b>永远读不到</b>，
     * 随后被淘汰或过期，"换模型要让存量失效"这件事不再依赖任何人记得清空。
     *
     * <p>{@code '\u0000'} 作分隔符：它不可能出现在租户 ID 里，
     * 所以 {@code ("ab", "c")} 与 {@code ("a", "bc")} 不会被拼成同一个键
     * ——用可见字符拼接是这类命名空间最经典的碰撞来源。
     */
    private String namespace(String scope) {
        return embedder.modelId() + '\u0000' + scope;
    }

    @Override
    public Optional<Hit> lookup(String scope, QuestionSignature signature) {
        counters.lookups.increment();
        if (scope == null || scope.isBlank() || signature == null) {
            counters.similarityRejections.increment();
            return Optional.empty();
        }
        Bucket bucket = buckets.get(namespace(scope));
        if (bucket == null) {
            // 该 scope 一条都没缓存过。计入 similarityRejections 而不是单列一类，
            // 因为对运维来说它和"候选都不够像"是同一件事：这个 scope 还没热起来。
            counters.similarityRejections.increment();
            return Optional.empty();
        }

        float[] queryVector = embedder.apply(signature.normalized());
        Entry best = null;
        double bestSimilarity = Double.NEGATIVE_INFINITY;
        synchronized (bucket) {
            purgeExpired(bucket);
            Iterator<Map.Entry<String, Entry>> it = bucket.entrySet().iterator();
            while (it.hasNext()) {
                Entry entry = it.next().getValue();
                // 硬否决放在相似度计算之前：算了也是白算，而且先否决能让
                // guardRejections 这个指标真实反映"有多少候选是被规则拦下的"。
                if (!signature.compatibleWith(entry.signature())) {
                    counters.guardRejections.increment();
                    continue;
                }
                double similarity = SemanticCache.cosine(queryVector, entry.vector());
                if (similarity < properties.similarityThreshold()) {
                    counters.similarityRejections.increment();
                    continue;
                }
                if (similarity > bestSimilarity) {
                    bestSimilarity = similarity;
                    best = entry;
                }
            }
        }
        if (best == null) {
            return Optional.empty();
        }
        counters.hits.increment();
        return Optional.of(new Hit(best.answer(), bestSimilarity, best.signature().normalized()));
    }

    @Override
    public void store(String scope, QuestionSignature signature, String answer) {
        if (scope == null || scope.isBlank()) {
            throw new IllegalArgumentException("scope 不能为空 —— 空 scope 等于把不同租户的答案混在一起");
        }
        if (signature == null || answer == null) {
            throw new IllegalArgumentException("signature/answer 均不可为 null");
        }
        Entry entry = new Entry(signature, embedder.apply(signature.normalized()), answer, clock.getAsLong());
        Bucket bucket = buckets.computeIfAbsent(namespace(scope), s -> new Bucket());
        synchronized (bucket) {
            // 同一个 storageKey 重复写入就是覆盖：同一句话问了两次，
            // 缓存里留两条只会让候选集膨胀，对命中率毫无帮助。
            bucket.put(signature.storageKey(), entry);
        }
        counters.stores.increment();
    }

    @Override
    public Stats stats() {
        return counters.snapshot();
    }

    @Override
    public void clear() {
        buckets.clear();
        counters.reset();
    }

    /** 某 scope 当前条目数。管理与测试用，不在端口里 —— 调用方不该依赖它。 */
    public int sizeOf(String scope) {
        Bucket bucket = buckets.get(namespace(scope));
        if (bucket == null) {
            return 0;
        }
        synchronized (bucket) {
            return bucket.size();
        }
    }

    private void purgeExpired(Bucket bucket) {
        long now = clock.getAsLong();
        long ttlMillis = properties.ttl().toMillis();
        Iterator<Map.Entry<String, Entry>> it = bucket.entrySet().iterator();
        while (it.hasNext()) {
            Entry entry = it.next().getValue();
            if (now - entry.storedAtMillis() > ttlMillis) {
                it.remove();
                counters.expired.increment();
            }
        }
    }
}
