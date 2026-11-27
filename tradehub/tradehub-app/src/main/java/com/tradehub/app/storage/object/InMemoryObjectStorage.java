package com.tradehub.app.storage.object;

import com.tradehub.domain.storage.ObjectKeys;
import com.tradehub.domain.storage.ObjectStorage;
import com.tradehub.domain.storage.StorageStats;
import com.tradehub.domain.storage.StoredObject;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 对象存储的<b>进程内替身</b>：一张内容表。
 *
 * <h2>它为什么必须存在</h2>
 * 与 {@code InMemoryProductCache} 同一条理由：有了它，"写入 → 查询 → 模拟下发"
 * 这条链路的<b>语义</b>（覆盖是幂等的、删除不存在不算错、键必须合法、TTL 上限）
 * 都能在没有 MinIO 的环境下被单测钉死。真实现（{@link MinioObjectStorage}）
 * 要额外负责的只是"把这份内容放到网络上"，以及"用真密钥签一个真签名"。
 *
 * <h2>⚠️ 它签出来的 URL 不是 URL</h2>
 * {@link #presignedGetUrl} 返回的是一个 {@code memory://} 形状的<b>占位串</b>：
 * 它保留了真实 URL 的形状（路径 + 到期时刻 + 签名位），但那个"签名"是常量字符串，
 * 指向的东西也不存在 —— 没有任何客户端能拿它取到内容。
 *
 * <p>这是<b>刻意</b>的而不是偷懒：一个"看起来能用但取不到东西"的假链接，
 * 比"明确写着 not-a-real-signature"的占位串更容易让人误判（把一次配置漏开
 * 当成"MinIO 有问题"）。装配时的那条 WARN 与本字段是同一个意思的两种表达。
 *
 * <h2>过期是"读时发现"</h2>
 * 与替身缓存不同，这里的对象<b>不过期</b>（对象存储里的对象没有 TTL 语义，
 * 那个有期限的是预签名 URL）。所以这里只记录内容，不做惰性淘汰 ——
 * 唯一的"清理"是显式的 {@link #delete}。
 */
public class InMemoryObjectStorage implements ObjectStorage {

    private static final String PLACEHOLDER_SIGNATURE = "in-memory-placeholder-not-a-real-signature";

    private final ConcurrentHashMap<String, Stored> table = new ConcurrentHashMap<>();
    private final Clock clock;

    private final AtomicLong puts = new AtomicLong();
    private final AtomicLong gets = new AtomicLong();
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong deletes = new AtomicLong();
    private final AtomicLong presigned = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();

    private record Stored(byte[] content, String contentType, String etag, Instant lastModified) {
    }

    public InMemoryObjectStorage(Clock clock) {
        if (clock == null) {
            throw new IllegalArgumentException("clock must not be null");
        }
        this.clock = clock;
    }

    @Override
    public StoredObject put(String key, byte[] content, String contentType) {
        String validKey = ObjectKeys.validate(key);
        requireContent(content);
        requireContentType(contentType);
        puts.incrementAndGet();
        // etag 用内容长度 + 内容的哈希拼出来：本替身没有 MD5 那样的存储侧校验和，
        // 但"同一内容得到同一 etag"这条性质必须保住，否则基于 etag 的比对断言
        // 在替身上永远失败，反而会把测试赶到只测真实现那一边去。
        String etag = "mem-" + content.length + "-" + Integer.toHexString(java.util.Arrays.hashCode(content));
        Instant now = Instant.now(clock);
        // put 覆盖：同一个键写两次以最后一次为准（幂等），端口注释里的承诺在这里兑现。
        // 注意 lastModified 也随覆盖更新 —— "内容没变时 etag 也不变"由上面那条保证。
        table.put(validKey, new Stored(content.clone(), contentType, etag, now));
        return new StoredObject(validKey, content.length, contentType, etag, now);
    }

    @Override
    public Optional<byte[]> get(String key) {
        String validKey = ObjectKeys.validate(key);
        gets.incrementAndGet();
        Stored stored = table.get(validKey);
        if (stored == null) {
            misses.incrementAndGet();
            return Optional.empty();
        }
        hits.incrementAndGet();
        // 返回副本：调用方拿到的字节数组若与表里是同一个引用，它改一下就等于
        // 悄悄改掉了"存储里的内容"，而 etag 还是旧的 —— 这类 bug 在真实现上不会出现
        // （每次都是网络往返），只在替身上有，正是最容易被漏掉的那一类。
        return Optional.of(stored.content().clone());
    }

    @Override
    public Optional<StoredObject> stat(String key) {
        String validKey = ObjectKeys.validate(key);
        Stored stored = table.get(validKey);
        if (stored == null) {
            misses.incrementAndGet();
            return Optional.empty();
        }
        hits.incrementAndGet();
        return Optional.of(new StoredObject(validKey, stored.content().length,
                stored.contentType(), stored.etag(), stored.lastModified()));
    }

    @Override
    public void delete(String key) {
        String validKey = ObjectKeys.validate(key);
        deletes.incrementAndGet();
        // remove 的返回值刻意忽略：删除不存在的键不算失败（端口契约里的幂等承诺）。
        table.remove(validKey);
    }

    @Override
    public String presignedGetUrl(String key, Duration ttl) {
        String validKey = ObjectKeys.validate(key);
        requireTtl(ttl);
        presigned.incrementAndGet();
        long expiresAtEpochSeconds = Instant.now(clock).plus(ttl).getEpochSecond();
        // 形状对齐真实预签名 URL：路径 + expires + 签名位。键按路径段编码，
        // 与真实现保持一致（否则"键里有点号"这类断言只会在真实现上过）。
        String encoded = URLEncoder.encode(validKey, StandardCharsets.UTF_8).replace("+", "%20");
        return "memory://object-storage/" + encoded
                + "?X-Amz-Expires=" + ttl.toSeconds()
                + "&X-Amz-Date=" + Instant.now(clock).getEpochSecond()
                + "&X-Amz-Signature=" + PLACEHOLDER_SIGNATURE;
    }

    /** 供自检端点：把表内容倒出来（真实现问不到对象数，这里问得到）。 */
    public java.util.Map<String, Long> snapshot() {
        java.util.Map<String, Long> view = new java.util.TreeMap<>();
        table.forEach((key, stored) -> view.put(key, (long) stored.content().length));
        return view;
    }

    @Override
    public StorageStats stats() {
        return new StorageStats(puts.get(), gets.get(), hits.get(), misses.get(),
                deletes.get(), presigned.get(), errors.get(), table.size());
    }

    private static void requireContent(byte[] content) {
        if (content == null) {
            throw new IllegalArgumentException("content must not be null");
        }
    }

    private static void requireContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            throw new IllegalArgumentException("contentType must not be blank");
        }
    }

    static void requireTtl(Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("presign ttl must be positive");
        }
        if (ttl.toSeconds() > MAX_PRESIGN_TTL_SECONDS) {
            throw new IllegalArgumentException("presign ttl must not exceed " + MAX_PRESIGN_TTL_SECONDS
                    + "s (S3 SigV4 limit), actual " + ttl.toSeconds() + "s");
        }
    }
}
