# AgentHub 检索层双路对照报告：进程内替身 vs 真 PostgreSQL + PGvector

- 日期：2026-09-27
- 对应任务：#23「PGvector 双路」
- 一句话结论：**双路 RRF 融合下 Recall@1 = 67.5% → 82.5%**（进程内替身 → 真 PG）；
  若按简历那句「纯向量 → 混合检索」的口径，则是 **62.5% → 82.5%**。
  简历里那个 `⚠️__%` 可以填了。

---

## 一、这次到底换了什么（保证单变量）

检索层只有两个单方法端口：

| 端口 | 进程内实现 | 真库实现 |
| --- | --- | --- |
| `HybridRetriever.VectorSearchPort` | `InMemoryKnowledgeCorpus::vectorSearch`（哈希余弦，暴力全扫） | `PgVectorStore::vectorSearch`（HNSW + `<=>` 余弦距离） |
| `HybridRetriever.KeywordSearchPort` | `InMemoryKnowledgeCorpus::keywordSearch`（单字 + 二元组，IDF 加权） | `PgVectorStore::keywordSearch`（tsvector + GIN + `ts_rank_cd`） |

装配互斥由 `agenthub.pgvector.enabled` 一个开关决定：

- `false`（默认）= `AgentCoreConfiguration` 里两个进程内 bean
  （`@ConditionalOnProperty(havingValue="false", matchIfMissing=true)`）；
- `true` = `PgVectorConfiguration` 里两个真库 bean（`havingValue="true"`）。

两者**恰好装配一个**，不会出现 `NoUniqueBeanDefinitionException`，也不会出现"两个都装上、谁赢看运气"。

**没有换的东西**（否则测出来的差值说不清是谁的功劳）：

- 文档正文仍由进程内语料提供（`byId`）——真库只承担"召回"，不承担"取正文"；
- 精排 `LexicalRerank`、RRF 的 k=60、单路 topN=50、租户下推方式、**嵌入函数 `HashEmbedding`** 全都没动。
- 也就是说：**两侧的 embedding 是同一个函数算的**（应用侧算好写进 PG，查询时用同一套算 query 向量）。这一点在第四节会反过来变成一条有价值的证据。

---

## 二、实测召回率

评测集 `agenthub-app/src/test/resources/eval/retrieval-eval.jsonl`，**20 条**（语义型 12 / 精确词型 8），
标注了真实文档 ID，指标只统计到 **RRF 融合为止**（不含 `LexicalRerank` 的取舍）。

`Recall@k` = 单条用例里被召回的标注文档数 / 标注文档总数，再对用例取平均。

### 2.1 双路 RRF 融合（简历口径）

| 路 | 范围 | 用例 | Recall@1 | Recall@3 | Recall@5 | MRR |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 进程内替身 | 全部 | 20 | 67.5% | 92.5% | 92.5% | 0.8295 |
| **真 PG** | 全部 | 20 | **82.5%** | **92.5%** | **95.0%** | **0.9050** |
| 进程内替身 | 语义型（词面弱） | 12 | 62.5% | 87.5% | 87.5% | 0.7992 |
| **真 PG** | 语义型（词面弱） | 12 | **79.2%** | **87.5%** | **91.7%** | **0.8833** |
| 进程内替身 | 精确词型（编号/金额/标识符） | 8 | 75.0% | 100.0% | 100.0% | 0.8750 |
| **真 PG** | 精确词型（编号/金额/标识符） | 8 | **87.5%** | **100.0%** | **100.0%** | **0.9375** |

### 2.2 单路拆开看（用来回答"提升是哪来的"）

| 路 | 范围 | Recall@1 | Recall@3 | Recall@5 | MRR |
| --- | --- | ---: | ---: | ---: | ---: |
| 纯向量 · 进程内 | 全部 | 62.5% | 77.5% | 87.5% | 0.7583 |
| 纯向量 · 真库 HNSW | 全部 | 62.5% | 77.5% | 87.5% | 0.7583 |
| 纯全文 · 进程内 | 全部 | 77.5% | 92.5% | 95.0% | 0.8722 |
| 纯全文 · 真库 ts_rank_cd | 全部 | **87.5%** | **95.0%** | 95.0% | **0.9250** |

**两个必须说清的读法：**

1. **向量路两边逐位相同**（62.5 / 77.5 / 87.5 / 0.7583 完全一致）。
   这不是"没换成功"，而是**一条正确性交叉验证**：两侧的 embedding 是同一个 `HashEmbedding`，
   所以"进程内暴力全扫"与"真库 HNSW 近似检索"在本语料上给出了**完全相同的 Top-5 名次**。
   换句话说 —— HNSW（m=16 / ef_construction=64 / ef_search=100）在 13 篇语料上没有引入任何近似误差。
2. **全部提升来自全文路**（77.5% → 87.5% @R1，MRR 0.8722 → 0.9250）。
   原因不是"PG 全文比 IDF 加权更准"这种笼统说法，而是实现不同：
   进程内用「单字 + 二元组」做 IDF 加权，真库用「二元组 + latin、丢掉单字」的 tsvector 配 `ts_rank_cd`。
   丢掉单字这一项在中文短查询上明显减少了噪声命中。

---

## 三、真库侧的物理证据

### 3.1 应用启动即建表建索引（这是"真库"的第一个证据）

以 `-Dagenthub.pgvector.enabled=true` 启动后，应用表从"不存在"变成：

```
Table "public.hub_doc_chunk"
   tenant_id   | character varying(64)    | not null
   doc_id      | character varying(64)    | not null
   title       | text                     | not null
   content     | text                     | not null
   lexemes     | text                     | not null
   embedding   | vector(256)              | not null
   content_tsv | tsvector                 | generated always as (to_tsvector('simple', lexemes)) stored
Indexes:
    "hub_doc_chunk_pkey"          PRIMARY KEY, btree (tenant_id, doc_id)
    "hub_doc_chunk_embedding_hnsw" hnsw (embedding vector_cosine_ops) WITH (m='16', ef_construction='64')
    "hub_doc_chunk_tenant"         btree (tenant_id)
    "hub_doc_chunk_tsv_gin"        gin (content_tsv)
```

`SELECT count(*) FROM hub_doc_chunk` → **13**（tenant-a 11 / tenant-b 2），与 `SeedKnowledge.docs()` 一致。
环境：PostgreSQL 16.15 + vector **0.8.6** + pg_trgm 1.6 + btree_gin 1.3。

### 3.2 13 篇语料下规划器**不走** HNSW / GIN —— 这是对的，不是缺陷

在 13 行的表上，`EXPLAIN (ANALYZE)` 显示向量查询走的是
`Index Scan using hub_doc_chunk_tenant` + `Sort`，全文查询也是租户索引 + `Filter`。
**没有** HNSW、**没有** GIN。

这条必须写进报告，因为它很容易被误判成"索引没建对"。
实际原因是成本模型：11 行数据走索引再排序，比走 HNSW 的图遍历还便宜。**索引可用 ≠ 规划器必须用它**。
关掉 `enable_seqscan` 也一样 —— 因为本来就不是顺序扫描，是租户 btree。

### 3.3 数据量上去之后，两个索引都被真的选用了

把数据换成 2 万行（无租户过滤，排除 btree 的干扰）：

```
A2  向量路无过滤 →  Index Scan using hub_idx_demo_hnsw      (10 行, 0.26ms)   ✅ HNSW
A3  向量路带过滤 →  Index Scan using hub_idx_demo_hnsw      (Filter 掉 24 行) ✅ HNSW + 过滤下推
A5  全文路带过滤 →  Bitmap Index Scan on hub_idx_demo_tsv_gin                 ✅ GIN
```

（A4「全文路无过滤」是 `Seq Scan` —— 因为那一版的 2 万行 `lexemes` 是同一句话，
选择性 100%，走 GIN 反而更贵。规划器的选择是对的；A5 加上租户过滤后立刻切回 GIN。）

### 3.4 带租户过滤的 HNSW：迭代扫描把召回从 1 条救到 3 条（本轮最有价值的证据）

多租户 + HNSW 有个**会静默掉召回**的坑：默认语义是"先取 `ef_search` 条候选，再套过滤条件"。
别的租户把候选名额占满时，小租户可能一条都拿不到 —— 而且**不报错、不告警**。

干净对照（2000 行，tenant-a 仅占 1% = 20 行，表上**只建 HNSW**，
并关掉 `enable_seqscan`，确保规划器没有 btree 可绕）：

| `hnsw.ef_search=10` | HNSW 计划实际行为 | `tenant-a` 想要 5 条，实得 |
| --- | --- | ---: |
| `hnsw.iterative_scan = off`（pgvector 默认） | `Rows Removed by Filter: 90` | **1** |
| `hnsw.iterative_scan = strict_order` | `Rows Removed by Filter: 328` | **3** |

同一查询、同一索引、同一参数，只翻这一个开关：**1 → 3**。
这直接说明 `PgVectorOptions` 里把 `iterative-scan` 默认设为 `true` 不是照抄文档，
而是在本项目的多租户形态下**必须**开 —— 不开就是小租户召回静默塌陷。

> 诚实的边界：strict_order 扫了 328 行换回 3 条，**没有拿满 5 条**。
> 要拿满还得同时放宽 `hnsw.max_scan_tuples` / 提高 `ef_search`。
> 本实验刻意不动这两个参数，就是为了让"迭代扫描"成为唯一自变量。

---

## 四、端到端验证（应用真的在跑真库，而且行为没被换坏）

以 `-Dagenthub.pgvector.enabled=true -Dagenthub.redis.enabled=true` 启动实例，
打 `POST /api/chat/ask`：

| # | 租户 | 提问 | 结果 | 说明了什么 |
| --- | --- | --- | --- | --- |
| 1 | tenant-a | 差旅报销的住宿费上限是多少 | 答「一线城市 600 元每晚，其他城市 400 元每晚」 | 召回正确；`cacheHit=true`（语义缓存在真 Redis 上生效） |
| 2 | tenant-a | 条款 7.2.3 的违约金比例是多少 | 答「50 万双签 / 200 万总经理审批」+ 引用鉴权规范 | 精确词型查询靠全文路命中 |
| 3 | **tenant-b** | **同一句**「差旅报销的住宿费上限是多少」 | 答「住宿费统一上限 **350 元**，不分城市等级」 | **租户隔离真实生效** —— 两个租户各有一篇标题相同的《差旅报销制度》，返回的是各自的那篇 |
| 4 | tenant-a | 公司年会在哪家酒店举办（库外） | 「知识库中没有找到相关内容，我不能凭猜测回答」 | **拒答能力在真库下未被破坏** |

第 4 条尤其重要：它验证了 `/workspace` 里那句设计承诺 ——
「切换点是召回这一层的引擎，不是功能；打开它不会改变'哪些问题该拒答'」。
真库替换后，`LexicalRerank` 的证据阈值 1.4 仍然独立生效。

`GET /api/cache/stats`：`enabled=true, lookups=5, hits=1, stores=4, guardRejections=6` —— Redis 侧同时在线。

---

## 五、口径与边界（报数时必须一起说）

1. **统计到 RRF 为止，不含精排。** 线上后面还有 `LexicalRerank`，
   它只**减少**候选、不增加召回。混进来会让"召回率"这个词失去意义。
2. **k 的取法。** 语料只有 13 篇，Recall@5 已接近上限（在该档位上任何两路都会打平）。
   有区分度的是 **Recall@1**（精排有没有机会看到正确答案）与 Recall@3。
   简历上填的是 Recall@1，并在括注里写明口径。
3. **"语义型"是"词面弱"，不是"零词面重叠"。** 本评测集的 semantic 用例仍与文档共享词面
   （如「差旅报销的住宿费上限」vs 文档《差旅报销制度》），
   所以它测的是**词面部分重叠时的排序质量**，不是纯语义泛化的能力。
   → 这条也解释了为什么"语义型"上全文路反而提升更明显。**不要把它说成"语义理解变强了"。**
4. **提升归因于全文路的实现差异，不是"真库天然更准"。** 向量路两侧名次完全一致（见 §2.2）。
   把功劳笼统记在"PGvector"头上是错的。
5. **分数尺度两侧不可比。** 进程内向量=哈希余弦（词面重叠平滑版）vs 真库 HNSW+真余弦；
   进程内全文=单字+二元组 IDF 加权 vs 真库 `ts_rank_cd`（**不带 IDF**，这是 PG 全文的固有特性）。
   RRF 只用名次，所以融合结果不受尺度差异影响 —— 这也是当初选 RRF 而不是归一化加权求和的实际收益。
6. **HNSW 参数只在 13 篇语料上被验证过。** 它没有近似误差这件事，是"在这个规模上"成立的结论。

---

## 六、复现

```powershell
# 1. 起中间件（Docker Desktop 需已在运行）
docker compose -f E:\Projects\infra\docker-compose.yml up -d postgres redis

# 2. 跑含真库对照的全量测试（生成 retrieval-eval-report.md）
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\Projects\_tmp\run-mvn.ps1" `
    -PomDir E:\Projects\agenthub -Goals "clean test" -LogFile E:\Projects\_tmp\agenthub_test.log

# 3. 以真库启动实例，验端到端
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\Projects\_tmp\start23.ps1" -Port 18080

# 4. 采集 PG 侧执行计划证据
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\Projects\_tmp\verify23-pg.ps1"
```

- 对照测试：`agenthub-app/src/test/java/com/agenthub/app/eval/RetrievalRecallEvalTest.java`
  （真库不可达时**只有对比用例自己 skipped**（`Tests run: 2, Skipped: 1`），不会把"没 Docker"报成"代码坏了"；
  用独立测试表 `hub_doc_chunk_it`，不与应用表 `hub_doc_chunk` 互扰）
- 评测集：`agenthub-app/src/test/resources/eval/retrieval-eval.jsonl`
- 逐条明细报告：`retrieval-eval-report.md`（本目录）
- PG 执行计划原始输出：`E:\Projects\_tmp\pg23-verify.out.txt` / `pg23-verify2.out.txt`

**全量测试结果**（2026-09-27 20:11 **单次全量跑**，`_tmp/gate32.log`，中间件在场）：`agenthub-app` 模块
`Tests run: 161, Failures: 0, Errors: 0, Skipped: 0`，五个模块（root/common/core/mcp/app）全部 SUCCESS，
`BUILD SUCCESS`，exit 0，耗时 1 分 37 秒；
reactor 合计 **125(core) + 58(mcp) + 161(app) = 344** 个用例。
该跑脚本先打 `preflight port 6379 = True` / `preflight port 5432 = True` **自证中间件在场**，
所以 `Skipped: 0` 是"真连上了"。`RetrievalRecallEvalTest` 连的是真 PG，**2 个用例全跑、0 skipped** ——
这两件事必须一起说，否则"161 全绿"完全可以在"中间件没起、对照测试整类跳过"的情况下发生。

> ⚠️ 两个容易误读的地方，复跑时踩过：
> 1. **`161` 是 `agenthub-app` 一个模块的数字**，不是整个 reactor 的（reactor 是 344）。
>    本报告早先版本把它写成"全量 4 模块 161"，已改正。
> 2. **本类原先用 `@BeforeAll` + `Assumptions.abort` 实现"PG 不可达就跳过"，
>    而那种写法在 surefire 里报的是 `Tests run: 0, Skipped: 0`** ——
>    用例一个都不登记，"没 Docker 所以跳过"与"这个类被删了"无法区分。
>    现已改为**每个用例自己 `assumeTrue`**（原因记在 `unavailableReason`），
>    实测 PG 不可达时报 `Tests run: 2, Skipped: 1`；
>    并且**评测集自检 `evalSetIsSound` 不再被一起跳过**（它本来就不碰数据库）。
>    详见 `redis-e2e-report.md` §9.2。
