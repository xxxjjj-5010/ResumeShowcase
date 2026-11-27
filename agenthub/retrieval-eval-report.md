# AgentHub 检索级召回率报告

- 指标定义：Recall@k = 单条用例里被召回的标注文档数 / 标注文档总数，再对用例取平均
- 统计口径：**召回层**（不含精排取舍）。线上精排会进一步丢掉证据不足的候选，
  那属于精度决策，混进来会让"召回率"这个名字失去意义
- 融合方式：RRF（只用名次，对两路分数量纲差异免疫）

## 汇总

| 路 | 范围 | 用例数 | Recall@1 | Recall@3 | Recall@5 | MRR |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| mem-vector | 全部 | 20 | 62.5% | 77.5% | 87.5% | 0.7583 |
| mem-vector | 语义型（词面弱） | 12 | 54.2% | 79.2% | 79.2% | 0.7306 |
| mem-vector | 精确词型（编号/金额/标识符） | 8 | 75.0% | 75.0% | 100.0% | 0.8000 |
| mem-keyword | 全部 | 20 | 77.5% | 92.5% | 95.0% | 0.8722 |
| mem-keyword | 语义型（词面弱） | 12 | 62.5% | 87.5% | 91.7% | 0.7870 |
| mem-keyword | 精确词型（编号/金额/标识符） | 8 | 100.0% | 100.0% | 100.0% | 1.0000 |
| pg-vector | 全部 | 20 | 62.5% | 77.5% | 87.5% | 0.7583 |
| pg-vector | 语义型（词面弱） | 12 | 54.2% | 79.2% | 79.2% | 0.7306 |
| pg-vector | 精确词型（编号/金额/标识符） | 8 | 75.0% | 75.0% | 100.0% | 0.8000 |
| pg-keyword | 全部 | 20 | 87.5% | 95.0% | 95.0% | 0.9250 |
| pg-keyword | 语义型（词面弱） | 12 | 79.2% | 91.7% | 91.7% | 0.8750 |
| pg-keyword | 精确词型（编号/金额/标识符） | 8 | 100.0% | 100.0% | 100.0% | 1.0000 |
| mem-hybrid | 全部 | 20 | 67.5% | 92.5% | 92.5% | 0.8295 |
| pg-hybrid | 全部 | 20 | 82.5% | 92.5% | 95.0% | 0.9050 |
| mem-hybrid | 语义型（词面弱） | 12 | 62.5% | 87.5% | 87.5% | 0.7992 |
| pg-hybrid | 语义型（词面弱） | 12 | 79.2% | 87.5% | 91.7% | 0.8833 |
| mem-hybrid | 精确词型（编号/金额/标识符） | 8 | 75.0% | 100.0% | 100.0% | 0.8750 |
| pg-hybrid | 精确词型（编号/金额/标识符） | 8 | 87.5% | 100.0% | 100.0% | 0.9375 |

## 逐条明细：真库 · 纯向量（HNSW）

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
| rs-exa-05 | exact | A-CACHE-01 | A-CACHE-01★, A-API-02, A-EVAL-01, A-SEC-01, A-REFUND-01 | 1 |
| rs-exa-06 | exact | A-API-01 | A-SEC-01, A-LEAVE-01, A-CONTRACT-01, A-CACHE-01, A-API-01★ | 5 |
| rs-exa-07 | exact | A-EXPENSE-01 | A-EXPENSE-01★, A-MEM-01, A-EXPENSE-02, A-API-02, A-EVAL-01 | 1 |
| rs-exa-08 | exact | B-EXPENSE-01 | B-EXPENSE-01★, B-LEAVE-01 | 1 |

## 逐条明细：真库 · 纯全文（ts_rank_cd）

| 用例 | 类别 | 标注 | Top-5 返回（★=正确） | 首个命中名次 |
| --- | --- | --- | --- | ---: |
| rs-sem-01 | semantic | A-EXPENSE-01 | A-EXPENSE-01★ | 1 |
| rs-sem-02 | semantic | A-LEAVE-01 | A-LEAVE-01★ | 1 |
| rs-sem-03 | semantic | A-SEC-01, A-API-02 | A-SEC-01★, A-API-02★, A-CACHE-01, A-EVAL-01 | 1 |
| rs-sem-04 | semantic | A-CACHE-01 | A-CACHE-01★ | 1 |
| rs-sem-05 | semantic | A-MEM-01 | （空） | 未命中 |
| rs-sem-06 | semantic | A-EVAL-01 | A-EVAL-01★, A-LEAVE-01 | 1 |
| rs-sem-07 | semantic | A-API-01 | A-API-01★, A-API-02, A-CACHE-01 | 1 |
| rs-sem-08 | semantic | A-EXPENSE-02 | A-EXPENSE-02★, A-REFUND-01 | 1 |
| rs-sem-09 | semantic | A-REFUND-01 | A-REFUND-01★ | 1 |
| rs-sem-10 | semantic | A-CONTRACT-01 | A-API-01, A-CONTRACT-01★ | 2 |
| rs-sem-11 | semantic | B-EXPENSE-01 | B-EXPENSE-01★ | 1 |
| rs-sem-12 | semantic | B-LEAVE-01 | B-LEAVE-01★ | 1 |
| rs-exa-01 | exact | A-CONTRACT-01 | A-CONTRACT-01★, A-API-02, A-EXPENSE-02, A-LEAVE-01, A-REFUND-01 | 1 |
| rs-exa-02 | exact | A-API-01 | A-API-01★, A-CACHE-01, A-REFUND-01 | 1 |
| rs-exa-03 | exact | A-REFUND-01 | A-REFUND-01★, A-EXPENSE-02, A-LEAVE-01 | 1 |
| rs-exa-04 | exact | A-API-02 | A-API-02★, A-MEM-01 | 1 |
| rs-exa-05 | exact | A-CACHE-01 | A-CACHE-01★ | 1 |
| rs-exa-06 | exact | A-API-01 | A-API-01★ | 1 |
| rs-exa-07 | exact | A-EXPENSE-01 | A-EXPENSE-01★ | 1 |
| rs-exa-08 | exact | B-EXPENSE-01 | B-EXPENSE-01★ | 1 |

## 逐条明细：真库 · 双路 RRF 融合

| 用例 | 类别 | 标注 | Top-5 返回（★=正确） | 首个命中名次 |
| --- | --- | --- | --- | ---: |
| rs-sem-01 | semantic | A-EXPENSE-01 | A-EXPENSE-01★, A-LEAVE-01, A-EVAL-01, A-CACHE-01, A-SEC-01 | 1 |
| rs-sem-02 | semantic | A-LEAVE-01 | A-LEAVE-01★, A-API-02, A-EVAL-01, A-CONTRACT-01, A-API-01 | 1 |
| rs-sem-03 | semantic | A-SEC-01, A-API-02 | A-SEC-01★, A-CACHE-01, A-EVAL-01, A-API-02★, A-MEM-01 | 1 |
| rs-sem-04 | semantic | A-CACHE-01 | A-CACHE-01★, A-CONTRACT-01, A-EXPENSE-01, A-API-01, A-MEM-01 | 1 |
| rs-sem-05 | semantic | A-MEM-01 | A-LEAVE-01, A-SEC-01, A-REFUND-01, A-CACHE-01, A-EXPENSE-02 | 10 |
| rs-sem-06 | semantic | A-EVAL-01 | A-EVAL-01★, A-LEAVE-01, A-CACHE-01, A-REFUND-01, A-SEC-01 | 1 |
| rs-sem-07 | semantic | A-API-01 | A-API-01★, A-API-02, A-CACHE-01, A-EVAL-01, A-EXPENSE-01 | 1 |
| rs-sem-08 | semantic | A-EXPENSE-02 | A-EXPENSE-02★, A-REFUND-01, A-CACHE-01, A-SEC-01, A-LEAVE-01 | 1 |
| rs-sem-09 | semantic | A-REFUND-01 | A-REFUND-01★, A-EXPENSE-01, A-EVAL-01, A-LEAVE-01, A-SEC-01 | 1 |
| rs-sem-10 | semantic | A-CONTRACT-01 | A-API-01, A-CONTRACT-01★, A-LEAVE-01, A-REFUND-01, A-EXPENSE-01 | 2 |
| rs-sem-11 | semantic | B-EXPENSE-01 | B-EXPENSE-01★, B-LEAVE-01 | 1 |
| rs-sem-12 | semantic | B-LEAVE-01 | B-LEAVE-01★, B-EXPENSE-01 | 1 |
| rs-exa-01 | exact | A-CONTRACT-01 | A-CONTRACT-01★, A-EXPENSE-02, A-API-02, A-REFUND-01, A-LEAVE-01 | 1 |
| rs-exa-02 | exact | A-API-01 | A-CACHE-01, A-API-01★, A-REFUND-01, A-SEC-01, A-API-02 | 2 |
| rs-exa-03 | exact | A-REFUND-01 | A-REFUND-01★, A-EXPENSE-02, A-LEAVE-01, A-EXPENSE-01, A-SEC-01 | 1 |
| rs-exa-04 | exact | A-API-02 | A-API-02★, A-MEM-01, A-SEC-01, A-EXPENSE-01, A-API-01 | 1 |
| rs-exa-05 | exact | A-CACHE-01 | A-CACHE-01★, A-API-02, A-EVAL-01, A-SEC-01, A-REFUND-01 | 1 |
| rs-exa-06 | exact | A-API-01 | A-API-01★, A-SEC-01, A-LEAVE-01, A-CONTRACT-01, A-CACHE-01 | 1 |
| rs-exa-07 | exact | A-EXPENSE-01 | A-EXPENSE-01★, A-MEM-01, A-EXPENSE-02, A-API-02, A-EVAL-01 | 1 |
| rs-exa-08 | exact | B-EXPENSE-01 | B-EXPENSE-01★, B-LEAVE-01 | 1 |

## 逐条明细：进程内替身 · 纯向量（哈希余弦）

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

## 逐条明细：进程内替身 · 双路 RRF 融合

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

- **召回层 vs 精排层**：本表统计到 RRF 融合为止。线上后面还有 `LexicalRerank` 的取舍（证据不足的候选会被丢掉），那一步只减少结果、不增加召回，所以它不会让召回率变好，不在本指标内。
- **k 的取法**：语料仅 13 篇（tenant-a 11 / tenant-b 2），Recall@5 已接近上限，在该档位上任何两路都会打平；有区分度的是 Recall@1（精排有没有机会看到正确答案）与 Recall@3（候选窗口里有没有正确答案）。
- **两路的口径差异**（不是缺陷，是替身的固有代价）：进程内向量路是哈希余弦（词面重叠的平滑版），真库是 HNSW + 真余弦；进程内全文路用「单字 + 二元组」的 IDF 加权精确命中，真库用「二元组 + latin、丢单字」的 tsvector + `ts_rank_cd`（后者不带 IDF，这是 PostgreSQL 全文检索的固有特性）。分数尺度两边不可比，但 RRF 只用名次，所以融合结果不受影响。

## 表名与连接

- 测试表：`hub_doc_chunk_it`（与应用实例的 `hub_doc_chunk` 分离）
- 单路 topN=50，RRF k=60
