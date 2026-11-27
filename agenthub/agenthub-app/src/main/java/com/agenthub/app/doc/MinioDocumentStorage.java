package com.agenthub.app.doc;

import io.minio.BucketExistsArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.http.Method;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 文档存储的 <b>MinIO 实现</b>（S3 协议，可直接换成阿里云 OSS / AWS S3）。
 *
 * <h2>构造期不连接</h2>
 * {@code MinioClient} 的构造只记录地址与密钥，一个网络包都不发。所以
 * "打开开关但 MinIO 没起"的后果是<b>用到它的那次调用失败</b>，而不是应用起不来 ——
 * 这与本工程"没有中间件也要能起进程"的硬约束一致。
 *
 * <h2>桶的存在性惰性确保，且只确保一次</h2>
 * 第一次写入前检查一次，不在构造期（那会把构造变成网络调用），
 * 也不在每次操作前（读/签在桶不存在时的正确结果就是"没有"，不需要先建空桶）。
 * {@code volatile} + 双重检查：这是唯一一处懒初始化，且被多个请求线程同时读写。
 *
 * <h2>预签名 URL 的域名问题（真部署最容易踩的一脚）</h2>
 * 签名是把 Host 也算进签名的。若 MinIO 部署在内网而浏览器从外网访问，
 * {@code endpoint} 配成 {@code http://minio:9000} 签出来的 URL 在外网解析不了，
 * 而报错是 {@code SignatureDoesNotMatch} —— 看起来像密钥错了，实际是地址错了。
 * 所以 {@code endpoint} 必须是<b>浏览器能访问到的那个地址</b>，
 * 或者在 MinIO 前面放一个反向代理并让 endpoint 指向它。
 */
public class MinioDocumentStorage implements DocumentStorage {

    private static final Logger log = LoggerFactory.getLogger(MinioDocumentStorage.class);

    /** S3 SigV4 预签名的硬上限：7 天。超过它签名会直接失败。 */
    private static final Duration MAX_TTL = Duration.ofDays(7);

    private final MinioClient client;
    private final String bucket;
    private final boolean autoCreateBucket;

    private volatile boolean bucketEnsured;

    public MinioDocumentStorage(MinioClient client, String bucket, boolean autoCreateBucket) {
        if (client == null) {
            throw new IllegalArgumentException("client must not be null");
        }
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalArgumentException("bucket must not be blank");
        }
        this.client = client;
        this.bucket = bucket;
        this.autoCreateBucket = autoCreateBucket;
    }

    @Override
    public void put(String objectKey, byte[] content, String contentType) {
        ensureBucket();
        try (ByteArrayInputStream in = new ByteArrayInputStream(content)) {
            client.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    // partSize 传 -1、length 传实际长度 = 单次 PUT（不分片）。
                    // 文档量级（几百 KB 到几 MB）不需要分片，而分片会让"上传到一半失败"
                    // 留下一个可见的未完成对象 —— 那个状态没有对应的清理逻辑。
                    .stream(in, content.length, -1)
                    .contentType(contentType)
                    .build());
        } catch (Exception e) {
            throw new IllegalStateException("写入对象存储失败 key=" + objectKey + "：" + e.getMessage(), e);
        }
    }

    @Override
    public String presignGet(String objectKey, Duration ttl) {
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("ttl 必须为正");
        }
        if (ttl.compareTo(MAX_TTL) > 0) {
            // 构造期校验过一次还不够：ttl 也可能是调用点按业务算出来的。
            // 静默截断会让"配置的 30 天"与实际生效的 7 天悄悄不一致。
            //
            // 消息里写"7 天"而不是 MAX_TTL.toString()：后者是 ISO-8601 的 PT168H，
            // 看到的人得自己换算，而这条消息的读者正是要判断"我配错了什么"的运维。
            throw new IllegalArgumentException(
                    "预签名有效期不能超过 7 天（S3 SigV4 硬上限），实际 " + ttl.toHours() + " 小时");
        }
        try {
            return client.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.GET)
                    .bucket(bucket)
                    .object(objectKey)
                    .expiry((int) ttl.toSeconds(), TimeUnit.SECONDS)
                    .build());
        } catch (Exception e) {
            throw new IllegalStateException("签发预签名地址失败 key=" + objectKey + "：" + e.getMessage(), e);
        }
    }

    @Override
    public boolean external() {
        return true;
    }

    @Override
    public String describe() {
        return "MinIO（bucket=" + bucket + "，预签名直连下载）";
    }

    private void ensureBucket() {
        if (bucketEnsured) {
            return;
        }
        synchronized (this) {
            if (bucketEnsured) {
                return;
            }
            try {
                boolean exists = client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
                if (!exists) {
                    if (!autoCreateBucket) {
                        throw new IllegalStateException("桶不存在且未开启自动创建：bucket=" + bucket);
                    }
                    client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                    log.info("文档桶已创建 bucket={}", bucket);
                }
                bucketEnsured = true;
            } catch (Exception e) {
                throw new IllegalStateException("检查/创建文档桶失败 bucket=" + bucket + "：" + e.getMessage(), e);
            }
        }
    }
}
