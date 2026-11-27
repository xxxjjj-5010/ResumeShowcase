package com.tradehub.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 对象存储（MinIO）的连接与行为配置（#25-8）。
 *
 * <h2>为什么与 {@code tradehub.storage.*} 是两个独立开关</h2>
 * {@code storage} 回答"业务数据（订单 / 库存 / 消息表）要不要落 PG"，
 * {@code object-storage} 回答"文件类内容（对账文件 / 发票 / 凭证）放哪里"。
 * 它们的变更理由完全不同：可以在内存装配下把发票真的存进 MinIO（联调时就这么跑），
 * 也可以在真 PG 下让对象存储走进程内替身（只想验数据链路时）。
 * 耦在一起会让"只想换其中一件"必须同时换另一件。
 *
 * <h2>为什么用 {@code record} + {@code Boolean} 包装类型</h2>
 * 与 {@link TradeStorageProperties} 同一条理由：{@code record} 没有默认值，
 * 缺配置时 {@code boolean} 会静默拿到 {@code false}，于是"没配"与"显式关掉"
 * 不可分辨 —— 而这两件事的排障方向相反（漏写配置 / 有人故意用了替身）。
 *
 * <h2>为什么 {@code bucket} 必须白名单校验，而 {@code endpoint} 不用</h2>
 * {@code endpoint} 交给 SDK 解析，格式不对它自己会报。而 {@code bucket} 会被<b>拼进
 * 请求路径</b>（{@code /<bucket>/<key>}），与 {@code ObjectKeys} 里的键是同一类注入口；
 * S3 的桶名规则本身就很窄，这里是把它显式化，让"配置写错"变成启动失败
 * 而不是一次 400。
 *
 * @param enabled    是否使用真 MinIO；{@code false}（默认）时装配进程内替身
 * @param endpoint   服务地址，形如 {@code http://127.0.0.1:9000}
 * @param accessKey  Access Key（本地演示用 {@code minioadmin}；真实部署走环境变量注入）
 * @param secretKey  Secret Key（同上）
 * @param bucket     桶名；仅允许 S3 桶名白名单，见 {@link #requireBucket()}
 * @param presignTtl 预签名下载链接的默认有效期（受 S3 的 7 天硬上限约束）
 */
@ConfigurationProperties(prefix = "tradehub.object-storage")
public record ObjectStorageProperties(Boolean enabled,
                                      String endpoint,
                                      String accessKey,
                                      String secretKey,
                                      String bucket,
                                      Duration presignTtl) {

    /** 默认端口对应的本机地址（与 {@code E:\Projects\infra\docker-compose.yml} 的 hub-minio 一致）。 */
    public static final String DEFAULT_ENDPOINT = "http://127.0.0.1:9000";

    /** 默认桶名。 */
    public static final String DEFAULT_BUCKET = "hub-tradehub";

    /** 默认预签名有效期：15 分钟。 */
    public static final Duration DEFAULT_PRESIGN_TTL = Duration.ofMinutes(15);

    /** S3 桶名规则：3–63 位，小写字母/数字/点/连字符，且首尾必须是字母或数字。 */
    private static final String BUCKET_PATTERN = "[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]";

    /** S3 SigV4 对预签名 URL 有效期的硬上限（7 天）。 */
    private static final long MAX_PRESIGN_TTL_SECONDS = Duration.ofDays(7).toSeconds();

    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled);
    }

    /** 未配置时回落到本机地址；配置了但为空串则视为配置错误。 */
    public String endpointOrDefault() {
        if (endpoint == null) {
            return DEFAULT_ENDPOINT;
        }
        String candidate = endpoint.trim();
        if (candidate.isEmpty()) {
            throw new IllegalStateException("tradehub.object-storage.endpoint 不能是空白字符串"
                    + "（要么不写、用默认值，要么给一个真地址）");
        }
        if (!candidate.startsWith("http://") && !candidate.startsWith("https://")) {
            // 这条检查不是格式洁癖：SDK 对缺 scheme 的地址会自己补一个，
            // 而"http 与 https 补错"的结果是启动一切正常、第一次上传才失败。
            throw new IllegalStateException("tradehub.object-storage.endpoint 必须以 http:// 或 https:// 开头，实际 "
                    + candidate);
        }
        return candidate;
    }

    /** 必填：开启真实现时必须给密钥。缺失时启动失败，而不是回落到某个演示用默认口令。 */
    public String requireAccessKey() {
        if (accessKey == null || accessKey.isBlank()) {
            throw new IllegalStateException(
                    "tradehub.object-storage.access-key 必填：开启 MinIO（tradehub.object-storage.enabled=true）时必须给出");
        }
        return accessKey;
    }

    /**
     * 必填：密钥。<b>刻意不 trim</b> —— 密钥里的首尾空格是合法字符，
     * trim 掉会让"正确的密钥"变成一个认证失败的密钥，而报错只会说 SignatureDoesNotMatch。
     */
    public String requireSecretKey() {
        if (secretKey == null) {
            throw new IllegalStateException("tradehub.object-storage.secret-key 必填（可以为空串，但不能缺省）");
        }
        return secretKey;
    }

    /** 校验后的桶名；未配置时用默认值。 */
    public String requireBucket() {
        if (bucket == null || bucket.isBlank()) {
            return DEFAULT_BUCKET;
        }
        String candidate = bucket.trim();
        if (!candidate.matches(BUCKET_PATTERN)) {
            throw new IllegalStateException("tradehub.object-storage.bucket 非法：" + bucket
                    + " —— 只允许 S3 桶名规则（" + BUCKET_PATTERN + "）。"
                    + "它会被拼进请求路径，必须白名单校验");
        }
        return candidate;
    }

    /**
     * 预签名有效期；未配置时用默认值。
     *
     * <p>超过 7 天<b>直接失败</b>而不是截断到 7 天：静默截断会让"我明明配了 30 天"
     * 变成一个只有用户投诉（"链接过几天就打不开了"）才会暴露的现象。
     */
    public Duration presignTtlOrDefault() {
        if (presignTtl == null) {
            return DEFAULT_PRESIGN_TTL;
        }
        if (presignTtl.isZero() || presignTtl.isNegative()) {
            throw new IllegalStateException("tradehub.object-storage.presign-ttl 必须为正，实际 " + presignTtl);
        }
        if (presignTtl.toSeconds() > MAX_PRESIGN_TTL_SECONDS) {
            throw new IllegalStateException("tradehub.object-storage.presign-ttl 不得超过 "
                    + MAX_PRESIGN_TTL_SECONDS + "s（S3 SigV4 硬上限），实际 " + presignTtl.toSeconds() + "s");
        }
        return presignTtl;
    }
}
