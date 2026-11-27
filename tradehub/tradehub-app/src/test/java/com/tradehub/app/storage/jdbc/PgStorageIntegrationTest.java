package com.tradehub.app.storage.jdbc;

import org.junit.jupiter.api.DisplayName;

/**
 * <b>PostgreSQL 侧的存储契约执行</b>（#25-5c 起，2026-09-30 #25-9 改为契约子类）。
 *
 * <h2>这个类里为什么一行断言都没有</h2>
 * 全部十条用例都在 {@link JdbcStorageContractTest} 里，本类只回答四个问题：
 * <b>哪种方言、连哪个 URL、用什么账号</b>。这一点是刻意的 ——
 * 只要允许子类"顺手补一条只有 PG 才有的断言"，"两种库语义一致"就会退化成
 * "两份各自通过的测试"，而后者证明不了前者。
 *
 * <p>需要给 PG 单独加断言时，正确的做法是先想清楚：这个行为是<b>端口契约</b>
 * 的一部分（那就写进基类，让 MySQL 一起验），还是<b>PG 的实现细节</b>
 * （那就不该出现在契约测试里，该由真机探针去验）。
 *
 * <h2>URL 默认值为什么不指向 {@code tradehub} 库</h2>
 * 因为本类的用例会 {@code DROP SCHEMA} —— 它是真删。默认指向
 * {@code jdbc:postgresql://localhost:5432/agenthub}（AgentHub 的库），
 * 但在里面只用自己那个 {@code tradehub_it} schema，不碰 AgentHub 的表。
 * 这正是 PG 的 {@code schema} 与 MySQL 的 {@code database} 在隔离粒度上的差别：
 * PG 里"一库多 schema"，MySQL 里"一 schema 一库"。见 {@link SqlDialect} 差异表第 1 条。
 *
 * <h2>连不上时整类 Skipped</h2>
 * 本机 PG 默认<b>不常驻</b>（TradeHub 已改走 MySQL，PG 现在只服务 AgentHub 的向量检索）。
 * 所以这一侧在多数时候是 Skipped —— 而"跳过"的处置方式与原因记录机制
 * 全部在基类里，且原因会出现在 surefire 报告里（见基类注释"为什么探测结果要带到 @BeforeEach"）。
 */
@DisplayName("PG 存储契约（#25-5c）")
class PgStorageIntegrationTest extends JdbcStorageContractTest {

    @Override
    SqlDialect dialect() {
        return SqlDialect.POSTGRES;
    }

    @Override
    String jdbcUrl() {
        return System.getProperty("tradehub.pg.url", "jdbc:postgresql://localhost:5432/agenthub");
    }

    @Override
    String username() {
        return System.getProperty("tradehub.pg.user", "hub");
    }

    @Override
    String password() {
        return System.getProperty("tradehub.pg.password", "hub123456");
    }
}
