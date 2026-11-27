package com.tradehub.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 存储选型与连接配置（#25-5c）。
 *
 * <h2>为什么"存储"要有一个独立的开关，而不是跟着 MQ 开关走</h2>
 * 它们是两件变更理由完全不同的事：MQ 开关回答"这台机器上有没有 broker"，
 * 存储开关回答"这份数据要不要落库"。耦在一起之后，"想单独把存储换成 PG"
 * 就必须先起一个 broker，反之亦然 —— 而本工程从第二轮起就刻意让这两件事正交
 * （见 {@code TradeOrderConfiguration} 的类注释）。
 *
 * <h2>为什么 {@code enabled} 用包装类型 {@link Boolean} 而不是 {@code boolean}</h2>
 * 与 {@link OrderTimeoutProperties} 同一条理由：{@code record} 没有默认值，
 * 缺配置时 {@code boolean} 会静默拿到 {@code false}。这里的后果是
 * <b>「没配」与「显式关掉」不可分辨</b> —— 而这两件事的排障方向相反
 * （前者是漏写了配置，后者是有人故意用了内存装配）。
 * 用包装类型，启动日志里就能把 {@code null} 如实印成"未配置（按内存装配处理）"。
 *
 * <h2>为什么 {@code schema} 必须被白名单校验，而 {@code url} 不用</h2>
 * {@code url} 会作为 JDBC 连接串交给驱动，驱动自己会解析并报错。
 * 而 {@code schema} 会被<b>拼进 SQL 文本</b>（表名不能当绑定参数），
 * 所以它是一个注入口：一个值形如 {@code tradehub; DROP TABLE ...} 的配置项
 * 如果被直接插值，就会在启动建表时执行任意 SQL。
 * 这里用正则把它限制成"纯小写标识符"，把"配置写错"与"配置被篡改"都变成启动失败。
 * 这类参数<b>不能靠"我们不会这么配"来免检</b>：它是一段会被执行的文本。
 *
 * @param enabled   是否启用 PG 存储装配。{@code true} 时内存装配整体退出（反之亦然）
 * @param url       JDBC URL
 * @param username  连接用户名
 * @param password  连接密码
 * @param schema    表所在的 schema；仅允许纯小写标识符，见上文
 * @param poolSize  HikariCP 连接池上限
 * @param initSchema 启动时是否执行幂等建表 DDL（默认 {@code true}）
 */
@ConfigurationProperties(prefix = "tradehub.storage")
public record TradeStorageProperties(Boolean enabled,
                                     String url,
                                     String username,
                                     String password,
                                     String schema,
                                     Integer poolSize,
                                     Boolean initSchema) {

    /** 默认 schema。 */
    public static final String DEFAULT_SCHEMA = "tradehub";

    /** schema 白名单：纯小写标识符。见类注释（它会被拼进 SQL，不能当普通字符串用）。 */
    private static final String SCHEMA_PATTERN = "[a-z_][a-z0-9_]{0,62}";

    /** 默认连接池上限。 */
    public static final int DEFAULT_POOL_SIZE = 8;

    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled);
    }

    /** 必填：URL。缺失时启动失败，而不是回落到某个"看起来能用"的默认地址。 */
    public String requireUrl() {
        if (url == null || url.isBlank()) {
            throw new IllegalStateException(
                    "tradehub.storage.url 必填：开启 PG 存储（tradehub.storage.enabled=true）时必须给出连接串");
        }
        return url.trim();
    }

    public String requireUsername() {
        if (username == null || username.isBlank()) {
            throw new IllegalStateException("tradehub.storage.username 必填");
        }
        return username;
    }

    /**
     * 密码。<b>刻意不 trim</b>：密码里的首尾空格是合法字符，
     * trim 掉会让"能连上的密码"变成一个连不上的密码，而报错只会说"认证失败"。
     */
    public String requirePassword() {
        if (password == null) {
            throw new IllegalStateException("tradehub.storage.password 必填（可以为空串，但不能缺省）");
        }
        return password;
    }

    /** 校验后的 schema；未配置时用默认值。 */
    public String requireSchema() {
        if (schema == null || schema.isBlank()) {
            return DEFAULT_SCHEMA;
        }
        String candidate = schema.trim();
        if (!candidate.matches(SCHEMA_PATTERN)) {
            throw new IllegalStateException("tradehub.storage.schema 非法：" + schema
                    + " —— 只允许纯小写标识符（" + SCHEMA_PATTERN + "）。"
                    + "它会被拼进建表 SQL（表名不能当绑定参数），所以必须白名单校验");
        }
        return candidate;
    }

    public int poolSizeOrDefault() {
        if (poolSize == null) {
            return DEFAULT_POOL_SIZE;
        }
        if (poolSize < 1) {
            throw new IllegalStateException("tradehub.storage.pool-size 必须 >= 1，实际 " + poolSize);
        }
        return poolSize;
    }

    /** 默认建表：一个默认不建表的存储装配，等于一个需要人手工 prep 的存储装配。 */
    public boolean initSchemaOrDefault() {
        return initSchema == null || initSchema;
    }
}
