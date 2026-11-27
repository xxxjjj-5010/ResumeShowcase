-- ============================================================================
-- AgentHub 知识库语料表
-- ----------------------------------------------------------------------------
-- 用途：把知识库语料（文档正文与元数据）从"进程内常量"变成可维护的数据。
--       打开开关后由应用管理：agenthub.corpus.mybatis.enabled=true
--
-- 与运行期建表的关系：
--   应用启动时会执行等价的一份 DDL（见 MybatisKnowledgeCorpusRepository#initSchema），
--   所以本文件**不是必需的**——它的用途是给 DBA 一份可评审、可进变更流程的版本，
--   以及在"应用不允许建表"的环境里由 DBA 预先建好。
--   ⚠️ 两处必须保持一致。表名只有一个来源（KnowledgeDocEntity.TABLE），
--      改表名时请同步改这里，并同步改仓储里的 DDL 模板。
--
-- 幂等：全部语句可重复执行（IF NOT EXISTS）。
-- ============================================================================

CREATE TABLE IF NOT EXISTS hub_knowledge_doc (
    doc_id     VARCHAR(128) NOT NULL,   -- 业务可读 ID（如 A-EXPENSE-01）。不用自增：
                                        -- 评测集靠这些 ID 标注期望答案，ID 随环境变化会让语料不可比。
    tenant_id  VARCHAR(64)  NOT NULL,   -- 租户。检索时作为下推条件（不是"取回来再过滤"）。
    title      VARCHAR(512) NOT NULL,   -- 标题。会被拼进给模型的上下文。
    body       TEXT         NOT NULL,   -- 正文。不设宽度上限：真实长文档不该被人为规则拒收。
    updated_at TIMESTAMP    NOT NULL,   -- 写入时间，由写入方赋值（不使用数据库默认值，
                                        -- 避免"同一批语料在两个环境里时间不同"导致对比失真）。
    PRIMARY KEY (doc_id)
);

-- 租户维度索引：诊断（按租户统计语料条数）与将来的"按租户分页列出语料"都会走它。
CREATE INDEX IF NOT EXISTS idx_hub_knowledge_doc_tenant ON hub_knowledge_doc (tenant_id);

COMMENT ON TABLE  hub_knowledge_doc            IS '知识库语料：一篇文档一行，doc_id 为业务 ID，按 ID 幂等写入';
COMMENT ON COLUMN hub_knowledge_doc.tenant_id  IS '租户 ID。隔离判定必须在数据访问层完成，不接受调用方传入的租户';
COMMENT ON COLUMN hub_knowledge_doc.body       IS '正文原文。检索用的向量与倒排由应用在启动期/重建时从本列派生，不入库';

-- ----------------------------------------------------------------------------
-- 常用运维语句（执行前请确认 schema）
-- ----------------------------------------------------------------------------
-- 看各租户语料条数：
--   SELECT tenant_id, count(*) FROM hub_knowledge_doc GROUP BY tenant_id ORDER BY tenant_id;
--
-- 看某租户语料（不拉正文）：
--   SELECT doc_id, title, updated_at FROM hub_knowledge_doc
--    WHERE tenant_id = 'tenant-a' ORDER BY doc_id;
--
-- 批量导入后让改动生效（不需要重启应用）：
--   curl -X POST http://127.0.0.1:8080/api/kb/corpus/reload
--
-- 看当前语料来源与索引版本：
--   curl http://127.0.0.1:8080/api/kb/corpus/status
--   → repository 字段是"语料到底在内存里还是在库里"的唯一直接证据
-- ============================================================================
