package com.tradehub.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 订单表分片开关（#25-7），以及"真分库"的第二个物理数据源（#25-10）。
 *
 * <h2>为什么分片规格（几个库、每库几张表）不在这里</h2>
 * 它由 {@code OrderNoGenerator.ShardSpec} 唯一决定 —— 因为订单号里那 2 位"分片基因"
 * 是按那个规格算出来的。
 *
 * <p>两者一旦各有各的配置，就会出现这一类灾难：基因说"我该去 3 号分片"，
 * 而路由规则说"我只认得 0/1/2 号"，于是订单被写进一个<b>错误的</b>分片；
 * 更糟的是这个错误不会报错 —— 写入成功、后续按订单号也能查回来（路由是按同一份
 * 错误规则算的），只有"某些订单在按用户查时消失"这种业务侧现象才会暴露它。
 * 所以规格只有一份真值源，路由从它推导，不重复配置。
 *
 * <h2>为什么默认关</h2>
 * 与本工程"没有中间件也要能起进程"一致：关掉时订单表是一张普通表（{@code tradehub.trade_order}），
 * 开关打开才拆成 {@code trade_order_<库>_<表>} 多张物理表。
 * 于是"分片带来了什么、付出了什么"永远是一个可复现的开关，
 * 而不是一段需要读代码才能确认的现状。
 *
 * <h2>它为什么不影响"用不用 PG"</h2>
 * 与 {@code tradehub.storage.enabled} 正交：后者回答"数据落不落库"，
 * 前者回答"落下去以后分不分开"。所以"内存装配 + 分片"这种组合没有意义
 * （内存里没有表可拆），分片 bean 因此在 {@code storage.enabled=false} 时整体不装配。
 *
 * <h2>#25-10：{@code second-url} 把"分表"变成"分库"</h2>
 * 不给它（默认）时，{@code ShardSpec} 描述的全部 4 个分片都落在
 * {@code tradehub.storage.url} 那**一个**物理数据源上，库下标只体现在表名里
 * （{@code trade_order_1_0} 与 {@code trade_order_0_0} 是同一个库里的两张表）。
 * 给了它，库下标 1 的那两张分表会被路由到一个**独立的物理数据源**上，
 * 于是"库下标"第一次真的是一个库。
 *
 * <p><b>这是一次有明确代价的变更，不是一次调优</b>，所以它必须是一个显式 opt-in：
 * {@code JdbcUnitOfWork} 的事务边界是<b>一条连接</b>，而跨库之后
 * "订单落库 1、库存扣在库 0"就是两次独立的服务端提交 —— 本地消息表赖以成立的
 * 原子性随之退化。代价的实测记录见 {@code order-sharding-report.md} 与
 * {@code infra/README.md} 第十一节。
 *
 * <p>刻意<b>不</b>把它做成"自动探测"（比如"给了 URL 就启用"）：
 * 一个会因为环境里多出一个配置项而静默改变事务语义的开关，是本工程最不想要的东西。
 *
 * <h2>#25-16：{@code xa-enabled} 把上面那条代价<b>消掉</b>（也是一次 opt-in）</h2>
 * 真分库之后"跨库写不原子"不是靠改路由能解决的 —— 它需要<b>分布式事务</b>。
 * 打开 {@code xa-enabled} 之后，装配会多给 ShardingSphere 一条事务规则
 * （{@code XA} + provider {@code Atomikos}），于是"库存 + 关单消息写库 0、订单写库 1"
 * 变成一次真正的两阶段提交。
 *
 * <p>为什么它同样必须是 opt-in，而且<b>默认关</b>：
 * <ul>
 *   <li>它的代价是<b>真实的</b>（多一次 prepare 往返、Atomikos 要写事务日志、连接被持有更久），
 *       而 #25-10 那条代价是"罕见故障下留残骸"—— 两者不是同一量级的东西，
 *       换不换是<b>部署者的取舍</b>，不是代码该替他决定的事；</li>
 *   <li>它要求<b>两个数据源都支持 XA</b>。MySQL 支持，但本工程的存储层是方言参数化的
 *       （{@code SqlDialect}），PG 侧的 XA 支持取决于版本与配置 —— 一个"在某台机器上能开、
 *       在另一台上开不了"的默认值，正是本工程最不想要的形态。</li>
 * </ul>
 *
 * <p>只对<b>真分库</b>有意义：只有一个物理数据源时，一次逻辑提交本来就只有一次物理提交，
 * 引入 XA 只会多一层协调者。所以"开了 XA 但没配第二个库"会被<b>当场拒绝</b>
 * （与"配了第二个库但规格只有 1 个库"是同一条纪律：让配置矛盾在启动期炸掉，
 * 而不是退化成一个看起来在跑、实际什么也没做的东西）。
 *
 * @param enabled        总开关：要不要把订单表拆成多张物理表
 * @param secondUrl      第二个物理数据源的 JDBC URL。{@code null}/空 = 分表不分库（历史形态）
 * @param secondUsername 第二个数据源的用户名（给了 URL 就必填）
 * @param secondPassword 第二个数据源的密码（给了 URL 就必填；可以为空串）
 * @param secondPoolSize 第二个数据源的连接池上限
 * @param xaEnabled      要不要把跨库写升级成 XA 分布式事务（默认 false；只对真分库有意义）
 */
@ConfigurationProperties(prefix = "tradehub.sharding")
public record TradeShardingProperties(Boolean enabled,
                                      String secondUrl,
                                      String secondUsername,
                                      String secondPassword,
                                      Integer secondPoolSize,
                                      Boolean xaEnabled) {

    /** 第二个数据源的默认连接池上限（与主数据源同规格）。 */
    public static final int DEFAULT_SECOND_POOL_SIZE = 8;

    /**
     * 是否使用 XA 分布式事务（#25-16）。
     *
     * <p>三条约束连写成一句，因为它们必须同时成立才不是个错误配置 ——
     * 而错误配置的处置是<b>抛</b>，不是"静默降级成 LOCAL"：
     * <pre>
     *   xa-enabled=true  ⟹  sharding.enabled=true 且 second-url 给了
     * </pre>
     * 只开 XA 而没开分片（或没配第二个库）时，装配阶段会直接拒绝启动 ——
     * 一个"配了但没生效"的事务开关比没有它更危险：它会让人以为原子性已经解决了。
     */
    public boolean isXaEnabled() {
        return Boolean.TRUE.equals(xaEnabled);
    }

    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled);
    }

    /**
     * 是否要做真分库（有第二个物理数据源）。
     *
     * <p>唯一的判据就是"给没给 URL"。其余三项（用户名/密码/池大小）只在给了 URL 之后
     * 才有意义 —— 所以它们的缺失检查放在各自的 {@code require*} 里，
     * 而不是在这里提前炸掉一个"没打算分库"的部署。
     */
    public boolean hasSecondDataSource() {
        return secondUrl != null && !secondUrl.isBlank();
    }

    public String requireSecondUrl() {
        if (!hasSecondDataSource()) {
            throw new IllegalStateException(
                    "tradehub.sharding.second-url 未配置 —— 调用方应当先用 hasSecondDataSource() 判断");
        }
        return secondUrl.trim();
    }

    public String requireSecondUsername() {
        if (secondUsername == null || secondUsername.isBlank()) {
            throw new IllegalStateException("tradehub.sharding.second-url 已配置，"
                    + "因此 tradehub.sharding.second-username 必填");
        }
        return secondUsername;
    }

    /** 与主数据源同一条纪律：<b>不 trim</b>，密码里的首尾空格是合法字符。 */
    public String requireSecondPassword() {
        if (secondPassword == null) {
            throw new IllegalStateException("tradehub.sharding.second-url 已配置，"
                    + "因此 tradehub.sharding.second-password 必填（可以为空串，但不能缺省）");
        }
        return secondPassword;
    }

    public int secondPoolSizeOrDefault() {
        if (secondPoolSize == null) {
            return DEFAULT_SECOND_POOL_SIZE;
        }
        if (secondPoolSize < 1) {
            throw new IllegalStateException(
                    "tradehub.sharding.second-pool-size 必须 >= 1，实际 " + secondPoolSize);
        }
        return secondPoolSize;
    }
}
