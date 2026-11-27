package com.agenthub.app.kb.repo;

/**
 * 落库仓储的连接与引导配置。
 *
 * <h2>为什么这里没有"表名"这一项</h2>
 * 表名由 {@link KnowledgeDocEntity#TABLE} 唯一定义，DDL 与 Mapper 映射都从它读。
 * 这里曾经有一个 {@code table} 配置项，它只影响建表语句、影响不了 Mapper ——
 * 于是"配了 A 表、查的是 B 表"，报错是 {@code relation "..." does not exist}，
 * 而根因完全看不出来。这类"同一个事实存在两个来源"的配置项，去掉比留着安全。
 *
 * <p>需要隔离测试数据时改的是<b>库 / schema</b>（见两个测试类的做法），
 * 那是更正确的隔离层次：表名属于代码，库属于部署。
 *
 * @param jdbcUrl      JDBC 连接串
 * @param username     数据库用户（可为空串，表示不带用户）
 * @param password     口令（可为空串）
 * @param poolSize     连接池上限。语料读写是低频管理动作 + 启动期一次全量读，
 *                     不需要 {@code PgVectorStore} 那么大的池子
 * @param seedIfEmpty  空库时是否灌入内置演示语料
 */
public record KnowledgeCorpusOptions(String jdbcUrl,
                                     String username,
                                     String password,
                                     int poolSize,
                                     boolean seedIfEmpty) {

    public KnowledgeCorpusOptions {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("jdbcUrl must not be blank");
        }
        username = username == null ? "" : username;
        password = password == null ? "" : password;
        if (poolSize <= 0) {
            throw new IllegalArgumentException("poolSize 必须为正数: " + poolSize);
        }
    }
}
