# AgentHub 检索级召回率报告

- 指标定义：Recall@k = 单条用例里被召回的标注文档数 / 标注文档总数，再对用例取平均
- 统计口径：**召回层**（不含精排取舍）。线上精排会进一步丢掉证据不足的候选，
  那属于精度决策，混进来会让"召回率"这个名字失去意义
- 融合方式：RRF（只用名次，对两路分数量纲差异免疫）

## 汇总

| 路 | 范围 | 用例数 | Recall@1 | Recall@3 | Recall@5 | MRR |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| real-vector | 全部 | 20 | 97.5% | 100.0% | 100.0% | 1.0000 |
| offline-vector | 全部 | 20 | 62.5% | 77.5% | 87.5% | 0.7583 |
| keyword | 全部 | 20 | 77.5% | 92.5% | 95.0% | 0.8722 |
| real-hybrid | 全部 | 20 | 87.5% | 100.0% | 100.0% | 0.9500 |
| offline-hybrid | 全部 | 20 | 67.5% | 92.5% | 92.5% | 0.8295 |
| real-vector | 语义型（词面弱） | 12 | 95.8% | 100.0% | 100.0% | 1.0000 |
| offline-vector | 语义型（词面弱） | 12 | 54.2% | 79.2% | 79.2% | 0.7306 |
| keyword | 语义型（词面弱） | 12 | 62.5% | 87.5% | 91.7% | 0.7870 |
| real-hybrid | 语义型（词面弱） | 12 | 79.2% | 100.0% | 100.0% | 0.9167 |
| offline-hybrid | 语义型（词面弱） | 12 | 62.5% | 87.5% | 87.5% | 0.7992 |
| real-vector | 精确词型（编号/金额/标识符） | 8 | 100.0% | 100.0% | 100.0% | 1.0000 |
| offline-vector | 精确词型（编号/金额/标识符） | 8 | 75.0% | 75.0% | 100.0% | 0.8000 |
| keyword | 精确词型（编号/金额/标识符） | 8 | 100.0% | 100.0% | 100.0% | 1.0000 |
| real-hybrid | 精确词型（编号/金额/标识符） | 8 | 100.0% | 100.0% | 100.0% | 1.0000 |
| offline-hybrid | 精确词型（编号/金额/标识符） | 8 | 75.0% | 100.0% | 100.0% | 0.8750 |

## 逐条明细：真模型 · 纯向量

| 用例 | 类别 | 标注 | Top-5 返回（★=正确） | 首个命中名次 |
| --- | --- | --- | --- | ---: |
| rs-sem-01 | semantic | A-EXPENSE-01 | A-EXPENSE-01★, A-EXPENSE-02, A-REFUND-01, A-CONTRACT-01, A-LEAVE-01 | 1 |
| rs-sem-02 | semantic | A-LEAVE-01 | A-LEAVE-01★, A-EXPENSE-01, A-EXPENSE-02, A-API-01, A-API-02 | 1 |
| rs-sem-03 | semantic | A-SEC-01, A-API-02 | A-SEC-01★, A-API-02★, A-CACHE-01, A-CONTRACT-01, A-API-01 | 1 |
| rs-sem-04 | semantic | A-CACHE-01 | A-CACHE-01★, A-EVAL-01, A-MEM-01, A-API-01, A-SEC-01 | 1 |
| rs-sem-05 | semantic | A-MEM-01 | A-MEM-01★, A-CACHE-01, A-EVAL-01, A-SEC-01, A-API-02 | 1 |
| rs-sem-06 | semantic | A-EVAL-01 | A-EVAL-01★, A-CACHE-01, A-MEM-01, A-API-02, A-SEC-01 | 1 |
| rs-sem-07 | semantic | A-API-01 | A-API-01★, A-CACHE-01, A-API-02, A-EVAL-01, A-SEC-01 | 1 |
| rs-sem-08 | semantic | A-EXPENSE-02 | A-EXPENSE-02★, A-REFUND-01, A-EXPENSE-01, A-CONTRACT-01, A-API-01 | 1 |
| rs-sem-09 | semantic | A-REFUND-01 | A-REFUND-01★, A-EXPENSE-01, A-EXPENSE-02, A-CONTRACT-01, A-LEAVE-01 | 1 |
| rs-sem-10 | semantic | A-CONTRACT-01 | A-CONTRACT-01★, A-EXPENSE-02, A-REFUND-01, A-SEC-01, A-EXPENSE-01 | 1 |
| rs-sem-11 | semantic | B-EXPENSE-01 | B-EXPENSE-01★, B-LEAVE-01 | 1 |
| rs-sem-12 | semantic | B-LEAVE-01 | B-LEAVE-01★, B-EXPENSE-01 | 1 |
| rs-exa-01 | exact | A-CONTRACT-01 | A-CONTRACT-01★, A-API-02, A-SEC-01, A-CACHE-01, A-MEM-01 | 1 |
| rs-exa-02 | exact | A-API-01 | A-API-01★, A-CACHE-01, A-MEM-01, A-SEC-01, A-API-02 | 1 |
| rs-exa-03 | exact | A-REFUND-01 | A-REFUND-01★, A-EXPENSE-01, A-CONTRACT-01, A-EXPENSE-02, A-CACHE-01 | 1 |
| rs-exa-04 | exact | A-API-02 | A-API-02★, A-API-01, A-MEM-01, A-CACHE-01, A-SEC-01 | 1 |
| rs-exa-05 | exact | A-CACHE-01 | A-CACHE-01★, A-EVAL-01, A-MEM-01, A-API-01, A-SEC-01 | 1 |
| rs-exa-06 | exact | A-API-01 | A-API-01★, A-API-02, A-CACHE-01, A-CONTRACT-01, A-EVAL-01 | 1 |
| rs-exa-07 | exact | A-EXPENSE-01 | A-EXPENSE-01★, A-EXPENSE-02, A-API-01, A-CACHE-01, A-CONTRACT-01 | 1 |
| rs-exa-08 | exact | B-EXPENSE-01 | B-EXPENSE-01★, B-LEAVE-01 | 1 |

## 逐条明细：离线替身 · 纯向量（哈希余弦）

| 用例 | 类别 | 标注 | Top-5 返回（★=正确） | 首个命中名次 |
| --- | --- | --- | --- | ---: |
| rs-sem-01 | semantic | A-EXPENSE-01 | A-LEAVE-01, A-EVAL-01, A-CACHE-01, A-SEC-01, A-API-02 | 6 |
| rs-sem-02 | semantic | A-LEAVE-01 | A-LEAVE-01★, A-API-02, A-EVAL-01, A-CONTRACT-01, A-API-01 | 1 |
| rs-sem-03 | semantic | A-SEC-01, A-API-02 | A-SEC-01★, A-CACHE-01, A-MEM-01, A-EXPENSE-02, A-CONTRACT-01 | 1 |
| rs-sem-04 | semantic | A-CACHE-01 | A-CONTRACT-01, A-CACHE-01★, A-EXPENSE-01, A-API-01, A-MEM-01 | 2 |
| rs-sem-05 | semantic | A-MEM-01 | A-LEAVE-01, A-SEC-01, A-REFUND-01, A-CACHE-01, A-EXPENSE-02 | 10 |
| rs-sem-06 | semantic | A-EVAL-01 | A-EVAL-01★, A-CACHE-01, A-REFUND-01, A-SEC-01, A-EXPENSE-02 | 1 |
| rs-sem-07 | semantic | A-API-01 | A-EVAL-01, A-API-01★, A-API-02, A-EXPENSE-01, A-MEM-01 | 2 |
| rs-sem-08 | semantic | A-EXPENSE-02 | A-CACHE-01, A-EXPENSE-02★, A-SEC-01, A-LEAVE-01, A-REFUND-01 | 2 |
| rs-sem-09 | semantic | A-REFUND-01 | A-REFUND-01★, A-EXPENSE-01, A-EVAL-01, A-LEAVE-01, A-SEC-01 | 1 |
| rs-sem-10 | semantic | A-CONTRACT-01 | A-CONTRACT-01★, A-API-01, A-LEAVE-01, A-REFUND-01, A-EXPENSE-01 | 1 |
| rs-sem-11 | semantic | B-EXPENSE-01 | B-EXPENSE-01★, B-LEAVE-01 | 1 |
| rs-sem-12 | semantic | B-LEAVE-01 | B-LEAVE-01★, B-EXPENSE-01 | 1 |
| rs-exa-01 | exact | A-CONTRACT-01 | A-CONTRACT-01★, A-SEC-01, A-REFUND-01, A-EXPENSE-02, A-CACHE-01 | 1 |
| rs-exa-02 | exact | A-API-01 | A-CACHE-01, A-SEC-01, A-API-02, A-REFUND-01, A-API-01★ | 5 |
| rs-exa-03 | exact | A-REFUND-01 | A-REFUND-01★, A-EXPENSE-02, A-EXPENSE-01, A-LEAVE-01, A-SEC-01 | 1 |
| rs-exa-04 | exact | A-API-02 | A-API-02★, A-MEM-01, A-SEC-01, A-EXPENSE-01, A-API-01 | 1 |
| rs-exa-05 | exact | A-CACHE-01 | A-CACHE-01★, A-API-02, A-EVAL-01, A-SEC-01 | 1 |
| rs-exa-06 | exact | A-API-01 | A-SEC-01, A-LEAVE-01, A-CONTRACT-01, A-CACHE-01, A-API-01★ | 5 |
| rs-exa-07 | exact | A-EXPENSE-01 | A-EXPENSE-01★, A-MEM-01, A-EXPENSE-02, A-API-02, A-EVAL-01 | 1 |
| rs-exa-08 | exact | B-EXPENSE-01 | B-EXPENSE-01★, B-LEAVE-01 | 1 |

## 逐条明细：真模型 · 双路 RRF 融合

| 用例 | 类别 | 标注 | Top-5 返回（★=正确） | 首个命中名次 |
| --- | --- | --- | --- | ---: |
| rs-sem-01 | semantic | A-EXPENSE-01 | A-EXPENSE-01★, A-REFUND-01, A-EVAL-01, A-CACHE-01, A-API-01 | 1 |
| rs-sem-02 | semantic | A-LEAVE-01 | A-LEAVE-01★, A-API-02, A-API-01, A-REFUND-01, A-EVAL-01 | 1 |
| rs-sem-03 | semantic | A-SEC-01, A-API-02 | A-SEC-01★, A-API-02★, A-CACHE-01, A-EVAL-01, A-CONTRACT-01 | 1 |
| rs-sem-04 | semantic | A-CACHE-01 | A-CACHE-01★, A-SEC-01, A-MEM-01, A-EVAL-01, A-API-02 | 1 |
| rs-sem-05 | semantic | A-MEM-01 | A-SEC-01, A-MEM-01★, A-EVAL-01, A-LEAVE-01, A-EXPENSE-02 | 2 |
| rs-sem-06 | semantic | A-EVAL-01 | A-EVAL-01★, A-MEM-01, A-API-02, A-CACHE-01, A-EXPENSE-01 | 1 |
| rs-sem-07 | semantic | A-API-01 | A-CACHE-01, A-API-01★, A-API-02, A-EVAL-01, A-MEM-01 | 2 |
| rs-sem-08 | semantic | A-EXPENSE-02 | A-EXPENSE-02★, A-REFUND-01, A-SEC-01, A-API-01, A-CONTRACT-01 | 1 |
| rs-sem-09 | semantic | A-REFUND-01 | A-REFUND-01★, A-EXPENSE-01, A-EXPENSE-02, A-LEAVE-01, A-EVAL-01 | 1 |
| rs-sem-10 | semantic | A-CONTRACT-01 | A-CONTRACT-01★, A-REFUND-01, A-API-01, A-EXPENSE-01, A-SEC-01 | 1 |
| rs-sem-11 | semantic | B-EXPENSE-01 | B-EXPENSE-01★, B-LEAVE-01 | 1 |
| rs-sem-12 | semantic | B-LEAVE-01 | B-LEAVE-01★, B-EXPENSE-01 | 1 |
| rs-exa-01 | exact | A-CONTRACT-01 | A-CONTRACT-01★, A-API-02, A-CACHE-01, A-SEC-01, A-EXPENSE-02 | 1 |
| rs-exa-02 | exact | A-API-01 | A-API-01★, A-CACHE-01, A-REFUND-01, A-MEM-01, A-SEC-01 | 1 |
| rs-exa-03 | exact | A-REFUND-01 | A-REFUND-01★, A-CONTRACT-01, A-EXPENSE-01, A-EXPENSE-02, A-LEAVE-01 | 1 |
| rs-exa-04 | exact | A-API-02 | A-API-02★, A-MEM-01, A-EVAL-01, A-CACHE-01, A-EXPENSE-01 | 1 |
| rs-exa-05 | exact | A-CACHE-01 | A-CACHE-01★, A-EVAL-01, A-MEM-01, A-API-01, A-SEC-01 | 1 |
| rs-exa-06 | exact | A-API-01 | A-API-01★, A-API-02, A-CONTRACT-01, A-CACHE-01, A-SEC-01 | 1 |
| rs-exa-07 | exact | A-EXPENSE-01 | A-EXPENSE-01★, A-EXPENSE-02, A-CACHE-01, A-CONTRACT-01, A-REFUND-01 | 1 |
| rs-exa-08 | exact | B-EXPENSE-01 | B-EXPENSE-01★, B-LEAVE-01 | 1 |

## 逐条明细：离线替身 · 双路 RRF 融合

| 用例 | 类别 | 标注 | Top-5 返回（★=正确） | 首个命中名次 |
| --- | --- | --- | --- | ---: |
| rs-sem-01 | semantic | A-EXPENSE-01 | A-EVAL-01, A-EXPENSE-01★, A-CACHE-01, A-API-01, A-MEM-01 | 2 |
| rs-sem-02 | semantic | A-LEAVE-01 | A-API-02, A-LEAVE-01★, A-API-01, A-EVAL-01, A-CONTRACT-01 | 2 |
| rs-sem-03 | semantic | A-SEC-01, A-API-02 | A-SEC-01★, A-CACHE-01, A-EVAL-01, A-EXPENSE-02, A-MEM-01 | 1 |
| rs-sem-04 | semantic | A-CACHE-01 | A-CACHE-01★, A-CONTRACT-01, A-MEM-01, A-LEAVE-01, A-SEC-01 | 1 |
| rs-sem-05 | semantic | A-MEM-01 | A-LEAVE-01, A-SEC-01, A-EXPENSE-02, A-REFUND-01, A-API-01 | 11 |
| rs-sem-06 | semantic | A-EVAL-01 | A-EVAL-01★, A-REFUND-01, A-CACHE-01, A-LEAVE-01, A-API-02 | 1 |
| rs-sem-07 | semantic | A-API-01 | A-EVAL-01, A-API-01★, A-API-02, A-CACHE-01, A-MEM-01 | 2 |
| rs-sem-08 | semantic | A-EXPENSE-02 | A-EXPENSE-02★, A-CACHE-01, A-REFUND-01, A-SEC-01, A-API-01 | 1 |
| rs-sem-09 | semantic | A-REFUND-01 | A-REFUND-01★, A-EVAL-01, A-EXPENSE-01, A-LEAVE-01, A-EXPENSE-02 | 1 |
| rs-sem-10 | semantic | A-CONTRACT-01 | A-CONTRACT-01★, A-API-01, A-REFUND-01, A-EXPENSE-01, A-MEM-01 | 1 |
| rs-sem-11 | semantic | B-EXPENSE-01 | B-EXPENSE-01★, B-LEAVE-01 | 1 |
| rs-sem-12 | semantic | B-LEAVE-01 | B-LEAVE-01★, B-EXPENSE-01 | 1 |
| rs-exa-01 | exact | A-CONTRACT-01 | A-CONTRACT-01★, A-API-02, A-SEC-01, A-CACHE-01, A-REFUND-01 | 1 |
| rs-exa-02 | exact | A-API-01 | A-CACHE-01, A-API-01★, A-REFUND-01, A-SEC-01, A-API-02 | 2 |
| rs-exa-03 | exact | A-REFUND-01 | A-REFUND-01★, A-EXPENSE-02, A-LEAVE-01, A-EXPENSE-01, A-CONTRACT-01 | 1 |
| rs-exa-04 | exact | A-API-02 | A-API-02★, A-MEM-01, A-EXPENSE-01, A-EVAL-01, A-SEC-01 | 1 |
| rs-exa-05 | exact | A-CACHE-01 | A-CACHE-01★, A-API-02, A-EVAL-01, A-SEC-01 | 1 |
| rs-exa-06 | exact | A-API-01 | A-CONTRACT-01, A-API-01★, A-SEC-01, A-CACHE-01, A-REFUND-01 | 2 |
| rs-exa-07 | exact | A-EXPENSE-01 | A-EXPENSE-01★, A-EXPENSE-02, A-MEM-01, A-REFUND-01, A-API-02 | 1 |
| rs-exa-08 | exact | B-EXPENSE-01 | B-EXPENSE-01★, B-LEAVE-01 | 1 |

## 口径与已知边界

- **这一节把两种向量空间的召回率并排放在一起**，因为「62.5% → 82.5%」那组数字属于**哈希空间**（离线替身的词面重叠平滑版），它衡量的是「双路融合比单路强多少」，**不能**读作「语义理解能力」。
- **两臂唯一的差别是注入的 `EmbeddingModel`**：同一个 `InMemoryKnowledgeCorpus`、同一条词面路、同一套 topN 与 RRF k。模型身份见报告头。
- **k 的取法**：语料 13 篇，Recall@5 已近上限，有区分度的是 @1 与 @3。

## 运行信息

- 端点：`https://dashscope.aliyuncs.com/compatible-mode/v1`
- 对话模型：`qwen3.8-flash`
- 向量模型：`http:qwen3.7-text-embedding:1024`（维度 1024，向量调用 58 次出网，其余命中记忆化）
- 单路 topN=50，RRF k=60
