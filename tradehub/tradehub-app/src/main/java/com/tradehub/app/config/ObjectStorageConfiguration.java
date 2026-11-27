package com.tradehub.app.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradehub.app.document.TradeDocumentService;
import com.tradehub.app.storage.object.InMemoryObjectStorage;
import com.tradehub.app.storage.object.MinioObjectStorage;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.storage.ObjectStorage;
import io.minio.MinioClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * 对象存储的装配（#25-8）。
 *
 * <h2>一个开关，两侧条件恰好反向</h2>
 * <pre>
 *   object-storage.enabled=false（默认）  进程内替身（无中间件依赖，离线可跑）
 *   object-storage.enabled=true          真 MinIO
 * </pre>
 * 与本工程所有中间件的切法一致（见 {@code ProductCacheConfiguration} 的类注释）：
 * 开关切的是<b>存储</b>，不是<b>功能</b> —— 业务代码拿到的永远是同一个
 * {@link ObjectStorage} 端口，"发票能不能开"这件事在两种装配下都成立。
 *
 * <h2>两边都写显式条件，而不是用 {@code @ConditionalOnMissingBean}</h2>
 * 这是本工程的固定写法（理由见 {@code ProductCacheConfiguration}）：
 * {@code @ConditionalOnMissingBean} 依赖 Bean 定义的顺序，
 * 它的失效方式是"两个都装上"或"一个都没装上"，而症状要到注入点才暴露。
 * 两个恰好反向的显式条件，"同时成立"在语法上就不可能。
 *
 * <h2>⚠️ 为什么真实现也<b>不是</b>在构造期就连接</h2>
 * {@code MinioClient} 的构造只是记下地址与密钥，不发包。这与 {@code Redisson}
 * 的处理不同（那个在构造期就真连），原因是两者的失败后果不对称：
 * <ul>
 *   <li>锁在一个"没有锁也得往下走"的路径上，所以必须是校验式连接
 *       （打开开关 = 我确认它可用，连不上当场失败）；</li>
 *   <li>对象存储在一个"现在没用到、等真有人要开发票才用"的路径上，
 *       让它把启动过程拖住，等于把一次"某个功能暂时不可用"升级成"整个服务起不来"。</li>
 * </ul>
 * 所以这里的失败点被推迟到第一次真正调用，而"它到底连没连上"由自检端点回答。
 */
@Configuration
@EnableConfigurationProperties(ObjectStorageProperties.class)
public class ObjectStorageConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ObjectStorageConfiguration.class);

    /**
     * 真实现：MinIO。
     *
     * <p>{@code requireXxx()} 系列在<b>装配期</b>就把缺配置报成启动失败，
     * 而不是等到第一次上传 —— 那时错误会淹没在一次业务调用里，
     * 看起来像"开发票功能有 bug"，实际是漏配了一个环境变量。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.object-storage.enabled", havingValue = "true")
    public ObjectStorage minioObjectStorage(ObjectStorageProperties properties, Clock tradeClock) {
        String endpoint = properties.endpointOrDefault();
        String bucket = properties.requireBucket();
        MinioClient client = MinioClient.builder()
                .endpoint(endpoint)
                .credentials(properties.requireAccessKey(), properties.requireSecretKey())
                .build();
        log.info("对象存储：MinIO 真实现（endpoint={}，bucket={}，预签名有效期 {}）"
                        + "—— 注意客户端是惰性的，此刻尚未建立任何连接，首次使用时才连",
                endpoint, bucket, properties.presignTtlOrDefault());
        return new MinioObjectStorage(client, bucket, tradeClock);
    }

    /**
     * 进程内替身。
     *
     * <p>WARN 是必须留的（与 {@code InMemoryProductCache} / {@code RedisSemanticCache}
     * 的替身同一条纪律）：一个静默降级的替身，会让人把"发票链接过期后取不到东西"
     * 当成 MinIO 的问题 —— 而真因是"压根没接上对象存储"。
     * 这条 WARN 与替身签出来的 {@code memory://} 占位 URL 是同一个意思的两种表达。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.object-storage.enabled", havingValue = "false", matchIfMissing = true)
    public ObjectStorage inMemoryObjectStorage(Clock tradeClock) {
        log.warn("对象存储：进程内替身（未开启 tradehub.object-storage.enabled）—— "
                + "对象只存在本进程内存里、重启即丢；签出的下载链接是 memory:// 占位串、取不到内容");
        return new InMemoryObjectStorage(tradeClock);
    }

    /**
     * 文件类内容的编排服务（发票 / 售后凭证 / 对账文件）。
     *
     * <p>它<b>无条件装配</b>：底下的 {@link ObjectStorage} 由上面的开关决定是真实现还是替身，
     * 而"发票怎么开"这件事在两种装配下完全一样。这正是"开关切存储、不切功能"的落点 ——
     * 接口在没接 MinIO 时也能跑通，只是对象存在内存里、链接是占位串。
     *
     * <p>{@link ObjectMapper} 用的是 Spring Boot 自动配置那一个（由
     * {@code JacksonAutoConfiguration} 提供，已注册 JavaTimeModule），
     * 所以 {@code Instant} 会被序列化成 ISO-8601 字符串而不是一个数字数组。
     */
    @Bean
    public TradeDocumentService tradeDocumentService(OrderRepository orderRepository,
                                                     ObjectStorage objectStorage,
                                                     ObjectMapper objectMapper,
                                                     ObjectStorageProperties properties,
                                                     Clock tradeClock) {
        return new TradeDocumentService(orderRepository, objectStorage, objectMapper, properties, tradeClock);
    }
}
