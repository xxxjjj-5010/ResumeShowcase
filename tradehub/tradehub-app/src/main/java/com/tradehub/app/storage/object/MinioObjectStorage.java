package com.tradehub.app.storage.object;

import com.tradehub.domain.storage.ObjectKeys;
import com.tradehub.domain.storage.ObjectStorage;
import com.tradehub.domain.storage.StorageStats;
import com.tradehub.domain.storage.StoredObject;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.ObjectWriteResponse;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 对象存储的<b>真实现</b>（MinIO / S3 协议）。
 *
 * <h2>构造期不连接，第一次用到才连接</h2>
 * {@code MinioClient} 的构造只是把地址与密钥记下来 —— 一个网络包都不发。
 * 所以"打开开关但 MinIO 没起"的后果是<b>用到它的那次调用失败</b>，
 * 而不是"整个应用起不来"。这与 Lettuce 的处理一致，与本工程
 * "没有中间件也要能起进程"这条硬约束是同一件事的两个侧面
 * （对比 Redisson：它在构造时就真连 —— 因为锁没有一个"稍后再说"的退化路径）。
 *
 * <h2>桶的存在性是惰性确保的，且只确保一次</h2>
 * 第一次写入（{@link #put}）前会检查桶是否存在、不存在就建一个。
 * 之所以不放在构造期：那会让构造变成一次网络调用，上面那条"构造期不连接"就没了。
 * 之所以放在<b>写入</b>前而不是每次操作前：读与删在桶不存在时的正确结果就是
 * "没有 / 没删掉"，不需要先建一个空桶。
 *
 * <h2>"对象不存在"必须与"请求失败"分开</h2>
 * S3 语义下这两种都表现为一次 HTTP 非 2xx，混在一起会把
 * "这个发票还没开"与"MinIO 挂了"变成同一个返回值 —— 而前者是正常的业务状态
 * （应当回 404 给用户），后者是故障（应当回 5xx 并告警）。
 * 所以这里只把 {@code NoSuchKey} / {@code NoSuchBucket} 映射成"空"，
 * 其余异常一律抛出。
 */
public class MinioObjectStorage implements ObjectStorage {

    private static final Logger log = LoggerFactory.getLogger(MinioObjectStorage.class);

    /** 对象不存在时 MinIO 返回的错误码（S3 协议）。 */
    private static final String CODE_NO_SUCH_KEY = "NoSuchKey";
    private static final String CODE_NO_SUCH_BUCKET = "NoSuchBucket";
    /** HEAD（stat）一个不存在的对象时，某些实现返回 404 而不带错误码。 */
    private static final int HTTP_NOT_FOUND = 404;

    private final MinioClient client;
    private final String bucket;
    private final Clock clock;

    /**
     * 桶是否已确保存在。{@code volatile} + 同步块做双重检查：这是唯一一处"懒初始化"，
     * 而它被写入（{@link #ensureBucket}）读（每次 put）的线程数都不确定。
     */
    private volatile boolean bucketEnsured;

    private final AtomicLong puts = new AtomicLong();
    private final AtomicLong gets = new AtomicLong();
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong deletes = new AtomicLong();
    private final AtomicLong presigned = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();

    public MinioObjectStorage(MinioClient client, String bucket, Clock clock) {
        if (client == null) {
            throw new IllegalArgumentException("client must not be null");
        }
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalArgumentException("bucket must not be blank");
        }
        this.client = client;
        this.bucket = bucket;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    @Override
    public StoredObject put(String key, byte[] content, String contentType) {
        String validKey = ObjectKeys.validate(key);
        if (content == null) {
            throw new IllegalArgumentException("content must not be null");
        }
        if (contentType == null || contentType.isBlank()) {
            throw new IllegalArgumentException("contentType must not be blank");
        }
        try {
            ensureBucket();
            ObjectWriteResponse response = client.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(validKey)
                    // objectSize 已知（是 byte[]），partSize 传 -1 让 SDK 用默认分片策略 ——
                    // 显式传一个 partSize 只会在内容变大的那天变成一个失败的上传。
                    .stream(new ByteArrayInputStream(content), content.length, -1)
                    .contentType(contentType)
                    .build());
            puts.incrementAndGet();
            return new StoredObject(validKey, content.length, contentType,
                    nullToEmpty(response.etag()), Instant.now(clock));
        } catch (Exception e) {
            errors.incrementAndGet();
            throw new IllegalStateException("MinIO put 失败 key=" + validKey + ": " + e.getMessage(), e);
        }
    }

    @Override
    public Optional<byte[]> get(String key) {
        String validKey = ObjectKeys.validate(key);
        gets.incrementAndGet();
        try (GetObjectResponse response = client.getObject(GetObjectArgs.builder()
                .bucket(bucket)
                .object(validKey)
                .build())) {
            byte[] content = response.readAllBytes();
            hits.incrementAndGet();
            return Optional.of(content);
        } catch (Exception e) {
            if (isNotFound(e)) {
                misses.incrementAndGet();
                return Optional.empty();
            }
            errors.incrementAndGet();
            throw new IllegalStateException("MinIO get 失败 key=" + validKey + ": " + e.getMessage(), e);
        }
    }

    @Override
    public Optional<StoredObject> stat(String key) {
        String validKey = ObjectKeys.validate(key);
        try {
            StatObjectResponse response = client.statObject(io.minio.StatObjectArgs.builder()
                    .bucket(bucket)
                    .object(validKey)
                    .build());
            hits.incrementAndGet();
            return Optional.of(new StoredObject(validKey, response.size(),
                    response.contentType() == null ? "application/octet-stream" : response.contentType(),
                    nullToEmpty(response.etag()), response.lastModified().toInstant()));
        } catch (Exception e) {
            if (isNotFound(e)) {
                misses.incrementAndGet();
                return Optional.empty();
            }
            errors.incrementAndGet();
            throw new IllegalStateException("MinIO stat 失败 key=" + validKey + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void delete(String key) {
        String validKey = ObjectKeys.validate(key);
        deletes.incrementAndGet();
        try {
            // S3 的 DELETE 对一个不存在的键返回 204（成功）。这正是端口契约里
            // "删除不存在的键不算失败"的来源 —— 不是我们放宽了，是协议本来如此。
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(validKey).build());
        } catch (Exception e) {
            errors.incrementAndGet();
            throw new IllegalStateException("MinIO delete 失败 key=" + validKey + ": " + e.getMessage(), e);
        }
    }

    @Override
    public String presignedGetUrl(String key, Duration ttl) {
        String validKey = ObjectKeys.validate(key);
        InMemoryObjectStorage.requireTtl(ttl);   // 与替身共用同一条 TTL 校验，避免两边规则漂移
        try {
            String url = client.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.GET)
                    .bucket(bucket)
                    .object(validKey)
                    .expiry((int) ttl.toSeconds())
                    .build());
            presigned.incrementAndGet();
            return url;
        } catch (Exception e) {
            errors.incrementAndGet();
            throw new IllegalStateException("MinIO 预签名失败 key=" + validKey + ": " + e.getMessage(), e);
        }
    }

    /** 供自检端点：本实现不提供对象数（列桶在大桶上不划算），恒为 -1。 */
    @Override
    public StorageStats stats() {
        return new StorageStats(puts.get(), gets.get(), hits.get(), misses.get(),
                deletes.get(), presigned.get(), errors.get(), StorageStats.OBJECT_COUNT_UNKNOWN);
    }

    /** 桶名（自检端点回显用）。 */
    public String bucket() {
        return bucket;
    }

    /**
     * 确保桶存在（只做一次）。
     *
     * <p>同步块里的二次检查是必要的：多个线程可能同时走到这里，
     * 而"两个线程同时 makeBucket"的结果是其中一个拿到 409 BucketAlreadyOwnedByYou
     * —— 那会被下面的 catch 包成故障，尽管桶其实好好的。
     */
    private void ensureBucket() throws Exception {
        if (bucketEnsured) {
            return;
        }
        synchronized (this) {
            if (bucketEnsured) {
                return;
            }
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                log.info("对象存储：桶 {} 不存在，已创建", bucket);
            }
            bucketEnsured = true;
        }
    }

    private boolean isNotFound(Exception e) {
        if (e instanceof ErrorResponseException ere) {
            String code = ere.errorResponse() == null ? null : ere.errorResponse().code();
            return CODE_NO_SUCH_KEY.equals(code) || CODE_NO_SUCH_BUCKET.equals(code);
        }
        // HEAD 请求（statObject）的 404 在部分实现里不带 XML 错误体，
        // 于是 ErrorResponseException 的 errorResponse 为空、甚至直接抛 IOException。
        // 这里退一步按 HTTP 状态判断，避免把"对象不存在"报成"服务故障"。
        String message = e.getMessage();
        return message != null && (message.contains("404") || message.contains(CODE_NO_SUCH_KEY)
                || message.contains(CODE_NO_SUCH_BUCKET) || containsHttpCode(e, HTTP_NOT_FOUND));
    }

    private boolean containsHttpCode(Exception e, int code) {
        if (e instanceof io.minio.errors.ServerException se) {
            return se.statusCode() == code;
        }
        return false;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
