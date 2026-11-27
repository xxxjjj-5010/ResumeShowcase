package com.agenthub.app.kb.repo;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;

/**
 * {@code hub_knowledge_doc} 的 MyBatis-Plus 映射接口。
 *
 * <h2>为什么这个接口是空的</h2>
 * 语料表的全部操作都是单表 CRUD：全量读、按 ID 读、按 ID 幂等写、按 ID 删、计数。
 * 这些恰好就是 {@link BaseMapper} 提供的能力（{@code selectList} / {@code selectById} /
 * {@code insert} / {@code updateById} / {@code deleteById} / {@code selectCount}），
 * 所以这里一个方法都不用声明。
 *
 * <p>刻意<b>不</b>写 XML 映射文件、也不写 {@code @Select} 注解：
 * 手写 SQL 意味着 SQL 与实体注解两处都要跟着表结构改，
 * 而它们之间没有任何机制保证一致 —— 漏改一处就是运行期才暴露的
 * {@code column "xxx" does not exist}。用 {@code BaseMapper} 的话，
 * SQL 由实体注解生成，只有一处需要维护。
 *
 * <p>哪天出现真正的复杂查询（比如按租户 + 关键词分页、或者需要 SQL 提示），
 * 再在这个接口上加方法并配 XML —— 那时才值得为它付出"两处维护"的代价。
 */
public interface KnowledgeDocMapper extends BaseMapper<KnowledgeDocEntity> {
}
