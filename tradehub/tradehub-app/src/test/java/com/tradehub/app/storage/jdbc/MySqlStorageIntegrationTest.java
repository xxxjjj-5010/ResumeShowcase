package com.tradehub.app.storage.jdbc;

import org.junit.jupiter.api.DisplayName;

/**
 * <b>MySQL 侧的存储契约执行</b>（2026-09-30 #25-9 新增）。
 *
 * <p>与 {@link PgStorageIntegrationTest} 跑的是<b>同一份字节码</b>（十条用例全在
 * {@link JdbcStorageContractTest}），本类只提供方言与连接串四件事。
 *
 * <h2>这个类存在的理由就是简历与技术栈的一致性检查</h2>
 * TradeHub 的存储层最初落在 PostgreSQL 上（因为 AgentHub 已经有一台 PG，借住最省事），
 * 而技术栈里写的是 MySQL。这件事有两个收尾方式：改简历，或者把存储层做成
 * 真的能跑 MySQL。选后者 —— 因为"资源受限时借住别人的库"在真实项目里是常态，
 * 而把这种常态固化成"只能跑 PG"是一次不必要的技术债。
 *
 * <p>两个子类同时常驻，也让<b>方言分叉回归</b>有了网：任何一次只对 PG 成立的改动
 * （比如顺手写了个 {@code ON CONFLICT}）会让本类红，而不会等到某次切换数据库时才发现。
 *
 * <h2>为什么默认库是 {@code tradehub}，而用例删的是 {@code tradehub_it}</h2>
 * 因为 {@code DROP DATABASE} 是真删，而 {@code tradehub} 里装着部署验证用的数据。
 * 测试只在自己那个 {@code tradehub_it} 里动手 —— 这也正是 MySQL 侧与 PG 侧
 * 隔离粒度的差别：PG 里的 {@code tradehub_it} 是 <b>schema</b>（同一库内并存），
 * MySQL 里它就是<b>一个独立的库</b>（见 {@link SqlDialect} 差异表第 1 条）。
 *
 * <p>连接参数刻意<b>不加</b>任何 {@code ?useSSL=...&serverTimezone=...} 之类：
 * 探针（{@code E:\Projects\_tmp\deploy\mysql-probe\MySqlDialectProbe.java}）
 * 已验证"裸 URL 下 {@code Instant} 经 {@code datetime(6)} 精确往返"，
 * 而这里的 URL 形态与探针、与生产（{@code jdbc:mysql://mysql:3306/tradehub}）三者一致。
 * 加一个没人复现过的连接参数，等于把"三种环境同形"这个前提悄悄打破。
 *
 * <p>本机起库：{@code docker compose -f E:\Projects\infra\docker-compose.yml up -d mysql}，
 * 详见 {@code E:\Projects\infra\README.md} §九。
 */
@DisplayName("MySQL 存储契约（#25-9）")
class MySqlStorageIntegrationTest extends JdbcStorageContractTest {

    @Override
    SqlDialect dialect() {
        return SqlDialect.MYSQL;
    }

    @Override
    String jdbcUrl() {
        return System.getProperty("tradehub.mysql.url", "jdbc:mysql://localhost:3306/tradehub");
    }

    @Override
    String username() {
        return System.getProperty("tradehub.mysql.user", "hub");
    }

    @Override
    String password() {
        return System.getProperty("tradehub.mysql.password", "hub123456");
    }
}
