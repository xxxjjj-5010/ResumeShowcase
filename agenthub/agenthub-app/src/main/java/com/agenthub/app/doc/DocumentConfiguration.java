package com.agenthub.app.doc;

import io.minio.MinioClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;

/**
 * 文档下发链路的装配。
 *
 * <h2>默认走"进程内替身"，与全工程的"零中间件可跑"一致</h2>
 * <pre>
 *   agenthub.document.storage-enabled=false（默认）  进程内 Map，presignGet 返回 memory://
 *   agenthub.document.storage-enabled=true           MinIO，返回真正的预签名 URL
 * </pre>
 * 两侧条件恰好反向，是本工程的固定写法（宁可写两遍相反的显式条件，
 * 也不用 {@code @ConditionalOnMissingBean} 那种依赖 Bean 定义顺序的写法）。
 *
 * <h2>打开 MinIO 不会让"MinIO 没起"变成"应用起不来"</h2>
 * {@code MinioClient} 的构造不发网络包，桶的存在性在第一次写入时才检查。
 * 这与 Redisson 的处理刻意不同：锁没有"稍后再说"的退化路径，所以它必须启动即连；
 * 存储有，所以它可以懒连接。
 *
 * <h2>预签名 TTL 的边界</h2>
 * 默认 15 分钟。S3 SigV4 的硬上限是 7 天，超过它签名会失败 ——
 * 这里在构造期就拦住并让应用启动失败，而不是等到第一次签发时才报错。
 */
@Configuration
public class DocumentConfiguration {

    private static final Logger log = LoggerFactory.getLogger(DocumentConfiguration.class);

    private static final Duration MAX_TTL = Duration.ofDays(7);

    @Bean
    @ConditionalOnProperty(name = "agenthub.document.storage-enabled", havingValue = "true")
    public MinioClient documentMinioClient(
            @Value("${agenthub.document.endpoint:http://127.0.0.1:9000}") String endpoint,
            @Value("${agenthub.document.access-key:}") String accessKey,
            @Value("${agenthub.document.secret-key:}") String secretKey) {
        if (accessKey == null || accessKey.isBlank() || secretKey == null || secretKey.isBlank()) {
            // 真空凭据 + 真存储 = 每次上传都 403，而日志里只有一行来自 SDK 的 XML。
            // 在启动期拦住，报错信息由我们自己写，直接指向该改的配置项。
            throw new IllegalStateException("agenthub.document.storage-enabled=true 但 access-key/secret-key 为空");
        }
        log.info("文档存储：MinIO endpoint={}（预签名直连下载）", endpoint);
        return MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build();
    }

    @Bean
    @ConditionalOnProperty(name = "agenthub.document.storage-enabled", havingValue = "true")
    public DocumentStorage minioDocumentStorage(
            MinioClient documentMinioClient,
            @Value("${agenthub.document.bucket:agenthub-documents}") String bucket,
            @Value("${agenthub.document.auto-create-bucket:true}") boolean autoCreateBucket) {
        return new MinioDocumentStorage(documentMinioClient, bucket, autoCreateBucket);
    }

    @Bean
    @ConditionalOnProperty(name = "agenthub.document.storage-enabled", havingValue = "false", matchIfMissing = true)
    public DocumentStorage inMemoryDocumentStorage() {
        // WARN 必须留：一个静默降级的替身，会让"预签名 URL 怎么打不开"变成一个
        // 要读代码才能回答的问题（memory:// 地址本来就不是给人点的）。
        log.warn("文档存储：进程内替身（未开启 agenthub.document.storage-enabled）—— "
                + "重启即丢，且 presignGet 返回的是不可下载的 memory:// 地址");
        return new InMemoryDocumentStorage();
    }

    @Bean
    public DocumentService documentService(DocumentStorage documentStorage,
                                           @Value("${agenthub.document.presign-ttl:PT15M}") Duration presignTtl) {
        if (presignTtl.compareTo(MAX_TTL) > 0) {
            throw new IllegalStateException("agenthub.document.presign-ttl 不能超过 " + MAX_TTL
                    + "（S3 SigV4 硬上限），实际 " + presignTtl);
        }
        return new DocumentService(documentStorage, presignTtl, Clock.systemUTC());
    }
}
