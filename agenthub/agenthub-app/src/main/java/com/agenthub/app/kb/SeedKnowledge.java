package com.agenthub.app.kb;

import java.util.ArrayList;
import java.util.List;

/**
 * 演示语料。
 *
 * <p>刻意放了<b>两个租户</b>，且两个租户各有一条标题非常接近的文档（"报销制度"）。
 * 这不是为了凑数：多租户隔离这类能力，只有一个租户时是测不出来的 ——
 * 缺了对比样本，把隔离逻辑整段删掉测试照样全绿。
 */
public final class SeedKnowledge {

    private SeedKnowledge() {
    }

    public static List<KnowledgeDoc> docs() {
        List<KnowledgeDoc> docs = new ArrayList<>();

        // ---------- 租户 A：某公司内部制度与接口规范 ----------
        docs.add(new KnowledgeDoc("A-EXPENSE-01", "tenant-a", "差旅报销制度",
                "员工出差前需在系统提交出差申请并获批。交通费按实际发生额报销，"
                        + "市内交通单日上限 100 元。住宿费按城市分级：一线城市 600 元每晚，"
                        + "其他城市 400 元每晚。报销需在出差结束后 15 个工作日内提交，"
                        + "超期需部门负责人额外审批。发票须为增值税普通发票或专用发票。"));
        docs.add(new KnowledgeDoc("A-EXPENSE-02", "tenant-a", "日常费用报销制度",
                "日常费用包括办公用品、团建、客户招待三类。办公用品单次 500 元以内"
                        + "由直属主管审批；团建费用需提前 3 个工作日申请；"
                        + "客户招待需在费用说明中填写客户名称与事由。"));
        docs.add(new KnowledgeDoc("A-LEAVE-01", "tenant-a", "年假与请假制度",
                "入职满一年享受 5 天带薪年假，之后每满一年增加 1 天，上限 15 天。"
                        + "年假需提前 3 个工作日在系统申请。病假需提供二级以上医院证明。"
                        + "事假为无薪假，单月累计不超过 3 天。"));
        docs.add(new KnowledgeDoc("A-CONTRACT-01", "tenant-a", "合同审批条款 7.2.3",
                "条款 7.2.3 约定：单笔合同金额超过 50 万元的，须经法务与财务双签；"
                        + "超过 200 万元的，另需总经理审批。合同中涉及付款周期的，"
                        + "首付款比例不得高于 30%。"));
        docs.add(new KnowledgeDoc("A-REFUND-01", "tenant-a", "订单退款流程",
                "用户发起退款申请后，系统在 24 小时内完成审核。"
                        + "已发货订单需先完成退货签收，退款原路返回，到账时间 1 至 3 个工作日。"
                        + "金额超过 5000 元的退款需人工复核，复核时限为 1 个工作日。"));
        docs.add(new KnowledgeDoc("A-API-01", "tenant-a", "开放接口限流规范",
                "对外 OpenAPI 默认按租户维度限流，默认配额为 1000 QPS，"
                        + "突发流量允许 1.5 倍峰值，持续不超过 10 秒。"
                        + "超限返回 HTTP 429，响应头携带 Retry-After。"
                        + "需要更高配额需提交容量评估申请。"));
        docs.add(new KnowledgeDoc("A-API-02", "tenant-a", "开放接口鉴权规范",
                "所有开放接口使用 JWT 鉴权，Token 有效期 2 小时，"
                        + "刷新 Token 有效期 7 天。请求需在 Authorization 头携带 Bearer Token。"
                        + "Token 内必须包含 tenant_id 与 user_id 两个声明，"
                        + "服务端据此做数据隔离。"));
        docs.add(new KnowledgeDoc("A-SEC-01", "tenant-a", "数据安全与越权防护",
                "向量库、文档元数据与会话记忆三类数据的查询条件必须强制注入 tenant_id，"
                        + "隔离逻辑收敛在数据访问层。文件下载统一走对象存储预签名 URL，"
                        + "并对对象归属做二次校验，防止路径穿越。"));
        docs.add(new KnowledgeDoc("A-CACHE-01", "tenant-a", "语义缓存使用说明",
                "高频重复问题会命中语义缓存，直接返回历史答案而不再调用模型。"
                        + "缓存条目按租户与语料版本两级隔离，相似度阈值默认为 0.85，"
                        + "并且提问中的数字与英文标识符必须完全一致才参与比较，"
                        + "避免「50 万」与「500 万」这类问题互相命中。"
                        + "命中时响应体的 cacheHit 字段为 true。"));
        docs.add(new KnowledgeDoc("A-MEM-01", "tenant-a", "会话记忆淘汰策略",
                "会话记忆分三级：近 2000 token 的原文窗口、超窗口部分滚动压缩为摘要、"
                        + "归档的历史按需召回。摘要失败时保留待折叠轮次，"
                        + "不丢弃原始历史。"));
        docs.add(new KnowledgeDoc("A-EVAL-01", "tenant-a", "效果评测与回归门禁",
                "问答评测集覆盖多跳推理、指代消解、知识库外拒答三类场景。"
                        + "每次改动 Prompt 模板、文档切分策略或检索参数，"
                        + "都需在 CI 中自动跑分并输出对比报告，防止局部调优导致能力回退。"));

        // ---------- 租户 B：另一家公司，有一条标题与 A 高度相似的文档 ----------
        docs.add(new KnowledgeDoc("B-EXPENSE-01", "tenant-b", "差旅报销制度",
                "本公司差旅报销标准：交通费凭票据实报实销。住宿费统一上限 350 元每晚，"
                        + "不分城市等级。出差补贴按天计发，每天 80 元。"
                        + "报销周期为每月 25 日前提交上月单据。"));
        docs.add(new KnowledgeDoc("B-LEAVE-01", "tenant-b", "考勤与休假制度",
                "标准工时为每日 8 小时，弹性上下班。年假按工龄计算，"
                        + "入职满一年 5 天，上限 12 天。调休需在加班发生后 2 个月内使用。"));
        return docs;
    }
}
