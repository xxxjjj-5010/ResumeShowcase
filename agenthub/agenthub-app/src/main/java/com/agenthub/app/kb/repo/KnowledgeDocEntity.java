package com.agenthub.app.kb.repo;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

/**
 * {@code hub_knowledge_doc} 表的映射对象。
 *
 * <h2>为什么要有这么一个"多余"的类，而不直接把 {@code KnowledgeDoc} 标成实体</h2>
 * {@link com.agenthub.app.kb.KnowledgeDoc} 是一个 record，构造期就校验并归一化字段
 * （比如把 {@code null} 的 title/body 收敛成空串）。把 ORM 注解放到它身上会带来两个问题：
 * <ol>
 *   <li>MyBatis 需要<b>无参构造 + setter</b> 才能把结果集装进去，record 两者都没有
 *       （MyBatis 3.5 支持构造器映射，但要给每个字段配 {@code @ConstructorArgs}，
 *       等于把表结构钉死在领域对象上）；</li>
 *   <li>更重要的：领域对象会因此被迫知道"有哪些列、列名叫什么、主键怎么生成"。
 *       换存储、加索引、改列名都会往领域对象里渗 —— 而它本该只表达
 *       "一篇知识库文档由这几个字段构成"。</li>
 * </ol>
 * 所以这里是显式的两层：实体负责<b>怎么存</b>，领域对象负责<b>是什么</b>，
 * 转换集中在一处（{@code MybatisKnowledgeCorpusRepository} 的两个私有方法）。
 *
 * <h2>几个字段级决策</h2>
 * <ul>
 *   <li>{@code IdType.INPUT}：主键由业务给定（语料里的 {@code A-EXPENSE-01} 这种可读 ID），
 *       不是自增。用自增会让"同一篇文档在两个环境里 ID 不同"，
 *       语料就不可比了 —— 而评测集正是靠这些 ID 标注期望答案的。
 *       MyBatis-Plus 默认的雪花 ID 同理不可用。</li>
 *   <li>{@code updated_at} 由写入方显式赋值（在仓储里 {@code LocalDateTime.now()}），
 *       不用 {@code @TableField(fill = ...)} 自动填充：自动填充要额外注册
 *       {@code MetaObjectHandler}，而本工程不引 Spring 的 MyBatis 集成
 *       （见 {@code MybatisKnowledgeCorpusRepository} 的类注释），
 *       手工赋值是这里更直白的做法。</li>
 * </ul>
 *
 * <h2>表名只有一个来源（这条是被一个真实缺陷逼出来的）</h2>
 * 最初表名是配置项：建表用配置的那个名、Mapper 用注解里写死的那个名。
 * 结果是<b>建出来一张表、查的是另一张表</b>，报错是
 * {@code relation "hub_knowledge_doc" does not exist} —— 而库里明明能 {@code \dt} 看到
 * 刚建好的那张表。这类"两个地方各写一遍"的重复，错误信息完全指不到根因。
 *
 * <p>所以现在表名在这里定义<b>一次</b>：DDL 从 {@link #TABLE} 读、{@code @TableName}
 * 也用它。改表名只需要改这一个常量，不可能出现两处不一致。
 * 需要给测试做隔离时，改的是<b>库/schema</b>（H2 内存库、PG 的独立 schema），
 * 而不是表名 —— 那本来就是更正确的隔离方式。
 */
@TableName(KnowledgeDocEntity.TABLE)
public class KnowledgeDocEntity {

    /** 语料表名。DDL 与 Mapper 映射共用的唯一来源，见类注释。 */
    public static final String TABLE = "hub_knowledge_doc";

    @TableId(value = "doc_id", type = IdType.INPUT)
    private String docId;

    @TableField("tenant_id")
    private String tenantId;

    @TableField("title")
    private String title;

    @TableField("body")
    private String body;

    @TableField("updated_at")
    private LocalDateTime updatedAt;

    /** MyBatis 反射构造用。业务代码请用 {@code toEntity(doc)}。 */
    public KnowledgeDocEntity() {
    }

    public String getDocId() {
        return docId;
    }

    public void setDocId(String docId) {
        this.docId = docId;
    }

    public String getTenantId() {
        return tenantId;
    }

    public void setTenantId(String tenantId) {
        this.tenantId = tenantId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getBody() {
        return body;
    }

    public void setBody(String body) {
        this.body = body;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
