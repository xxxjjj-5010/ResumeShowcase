# TradeHub 下单接口端到端压测报告（#46–#48 收尾证据）

> 本文是简历两个 `【待测】` 数字（**下单峰值 QPS** / **数据库 QPS 降幅**）的实测档，
> 也是本轮压测抓出的**三个真实缺陷**的发现—修复—复现全记录。
>
> ⚠️ **本文所述「数据库 QPS 降幅不可测」已于 2026-09-29（第十五轮）失效 —— 请改看 `product-cache-bench-report.md`。**
> 当时判"不可测"的理由是「缓存机制在代码里不存在，没有开/关两种状态可对照」（见本文 §6 与 §9.2），
> 那是**当时的真实核查结论、不是本文的错**。第十五轮走了当时给出的第 ② 条路线「**补实现再测**」：
> 商品详情读路径的三级缓存（Caffeine L1 + Redis L2 + Redisson 单飞锁）已真写出来并以**装饰器**接入，
> 两臂跑**同一份字节码**、只差一个配置开关，实测**数据库查询量 320,001 → 200（−99.9375%）**、
> 库侧 QPS **4,742 → 9.57**。本文 §6 / §9.2 保留原判以存史，**但不要再引用它们去回答"这个数能不能填"**。
>
> 与 `rocketmq-e2e-report.md`（#37，证"四特性链路通"）不同，本文证的是
> **"在高并发下，链路不仅通，而且账是平的、不超卖、不泄漏"** ——
> 所有数字都来自真 RocketMQ 4.9.7 + 真 PostgreSQL 16，不是进程内替身。

---

## 0. 结论速览

| 简历数字 | 实测结论 | 能不能填 |
| --- | --- | --- |
| **下单峰值 QPS** | 单热点 SKU **104 QPS**（并发 4 达峰）；8-SKU 摊开 **449 QPS**（并发 32 达峰）。**超卖订单 0 笔**（4 个 SKU × 64/128 并发，库侧 `reserved` 精确等于库存）。 | ✅ **可填**，但必须两个数一起报 + 说明口径（见 §2、§3） |
| **数据库 QPS 降幅** | 简历那句"缓存未命中时 DB QPS 由 X 降至 Y"描述的**缓存机制在代码里不存在** —— 全代码库 0 处 `import caffeine/redisson/redis`，父 pom 只声明了版本号、无任何模块真正依赖。**没有"开/关缓存"两种状态可对照，这个数无机制可测。** | ❌ **不可填**，必须诚实说明（见 §6） |

**三个真实缺陷（全部由本轮压测实测抓出，已全部修复并 A/B 复现）：**

| # | 缺陷 | 症状 | 根因 | 修复 | A/B 铁证 |
| --- | --- | --- | --- | --- | --- |
| 1 | **超卖** | 并发抢 M 件却成功 > M | 下单 `receiptOf` 曾把 ROLLBACK 当成功 | 之前轮已修 | 本轮 `ledgerfinal` 4 SKU 全 PASS，`dbReserved` 精确等于库存 |
| 2 | **关单归还丢失更新 / 库存泄漏** | 订单全关、流水全对，唯独 `reserved` 停在几百件不归零 | `releaseStock` 用非加锁 `find`，并发关单各基于旧快照写回 | 改 `findForUpdate` + 事务写 | before `reserved=198` → after `reserved=0`（两轮 256/512 单全绿） |
| 3 | **订单号撞号** | HTTP 200 但 body 自相矛盾：`code=2 系统繁忙` + `订单已创建，库存已预扣…` | `LocalSequenceSupplier` 锁外读时钟 + `lastMilli != epochMilli` 在乱序/回拨毫秒时清零重发 → 重复订单号 → 主键冲突 ROLLBACK → 裁决拒绝覆盖 → 误读他人 COMMIT 文案 | `Seat(epochMilli, sequence)` 合并落座 + `epochMilli > lastMilli` 只前进清零；`OrderPlacementService` 只采纳 ROLLBACK 日志 | before2 `bizFail=3`（3 条矛盾报文）→ after `bizFail=0`，768 单全 COMMIT、txlog 零 `ORDER_INSERT_FAILED` |

**六本账恒等式**：最终 build 在 `tradehub_ledger`（**44,426 单**规模）上 18 条恒等式**全部 0 违规**；
同一套判据打"修复前带伤"的 `tradehub_bench`，A1/B1 各 **18 个 SKU 违规**、库存泄漏 **52,649 件** ——
证明这些判据**不是空转**（见 §4）。

---

## 1. 测的是什么 · 环境 · 口径

### 1.1 被测链路

```
HTTP POST /api/orders
  → OrderPlacementService.place()
    → OrderNoGenerator.next()            生成 22 位订单号（时间戳17 + 基因2 + 序列3）
    → publisher.sendInTransaction()      RocketMQ 事务消息：半消息 → 本地事务 → 回查
      → OrderTransactionExecutor         一个 SQL 事务里：写订单 + 扣库存(SELECT FOR UPDATE) + 写流水 + 写券占用 + 落关单消息(INIT)
    → kickTimeoutClose()                 本地消息表中继把关单延迟消息踢出去
  → 延迟到期 → OrderTimeoutCloseConsumer → OrderTimeoutCloseService  关单 + 归还库存 + 释放券
```

每一单在库里留下 **6 本账**：`trade_order` / `sku_stock`(余额) / `stock_journal`(流水) /
`local_tx_log`(裁决) / `local_message`(关单消息) / `coupon_hold`(券占用)。

### 1.2 环境（必须一起报，否则数字会被误读成生产容量）

| 项 | 值 |
| --- | --- |
| CPU | 13th Gen Intel i5-13500HX，14 核 / 20 逻辑核 |
| 内存 | 15.7 GB |
| OS | Windows 11 家庭版 build 26200 |
| JDK | Eclipse Temurin **21.0.12.1** LTS |
| PostgreSQL | **16.15**（`pgvector/pgvector:pg16` 容器），`max_connections=100` |
| RocketMQ | **4.9.7** 单机 broker（`ASYNC_MASTER`，`autoCreateTopicEnable=true`） |
| 部署形态 | **单机 docker**：应用、PG、RocketMQ、Redis 全在同一台物理机 |

> ⚠️ **口径红线**：这是**单机、所有中间件同宿主**的相对刻画，**不是生产容量数字**。
> 应用与 broker、DB 抢同一份 CPU/磁盘 IO，绝对 QPS 被严重压低；
> 它回答的是"**瓶颈在哪、账平不平、超不超卖**"，不是"线上能扛多少"。
> 报数时必须带这句，否则面试官一问"为什么才 100 QPS"就露怯 ——
> 答案正是 §2 要讲的：**单热点行锁**，与机器快慢无关。

### 1.3 测量装置自检（LoadGen）

自建 HTTP 压测器（本机无 JMeter/k6/gatling），自带三条自检，任一不过则该档数据作废：
- `sumCheckOk`：`total == ok + bizFail + httpError + exceptions`（没有请求凭空消失）
- `samplesMatchTotal`：延迟样本数 == 请求总数（百分位不是抽样估的）
- `perWorkerMismatch == 0`（iterations 模式）：每个 worker 恰好完成 N 次

本轮所有阶梯档 `self=True`、`deadlocks=0`。

---

## 2. 下单峰值 QPS（最终 build，pool=32）

### 2.1 单热点 SKU（秒杀形态：所有请求打同一行 `sku_stock`）

| 并发 | QPS | p50 | p95 | p99 | 每单DB事务 | 死锁 | 自检 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | 32.3 | 30.2ms | 37.6ms | 42.6ms | 8.09 | 0 | ✅ |
| 2 | 66.3 | 29.9ms | 35.8ms | 40.1ms | 7.87 | 0 | ✅ |
| **4** | **104.2** ← 峰值 | 37.9ms | 47.1ms | 55.1ms | 7.87 | 0 | ✅ |
| 8 | 101.5 | 58.1ms | 177.0ms | 272.8ms | 8.09 | 0 | ✅ |
| 16 | 99.6 | 56.1ms | 707.6ms | 2110.9ms | 7.92 | 0 | ✅ |
| 32 | 96.6 | 215.0ms | 1008.9ms | 1599.6ms | 8.12 | 0 | ✅ |
| 64 | 86.0 | 633.1ms | 1539.7ms | 2291.4ms | 8.11 | 0 | ✅ |

**形状**：并发 4 达峰 **104 QPS**，之后**不升反降**，p95/p99 暴涨（L64 p99 达 2.3 秒）。

### 2.2 8-SKU 摊开（请求按 worker 序号分散到 8 个独立 `sku_stock` 行）

| 并发 | QPS | p50 | p95 | p99 | 每单DB事务 | 死锁 | 自检 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 8 | 239.2 | 32.9ms | 38.5ms | 59.1ms | 7.84 | 0 | ✅ |
| 16 | 397.1 | 39.4ms | 48.6ms | 58.1ms | 7.88 | 0 | ✅ |
| **32** | **448.8** ← 峰值 | 68.2ms | 99.5ms | 121.0ms | 7.91 | 0 | ✅ |
| 64 | 433.8 | 139.3ms | 233.7ms | 294.8ms | 7.99 | 0 | ✅ |
| 128 | 446.7 | 261.9ms | 514.5ms | 649.0ms | 7.67 | 0 | ✅ |

### 2.3 这两个数必须一起报 —— 它把"峰值 QPS"从测量变成**有归因的测量**

- 单热点 **104** vs 摊开 **449** = **4.3 倍**。
- 下单事务里有一句 `SELECT … FOR UPDATE` 锁**一行** `sku_stock`。所有请求打同一 SKU 时，
  吞吐上限 = `1 / 持锁时长`，**与并发数、连接池大小都无关** —— 这正是 §2.1 里
  "并发 4 之后再加并发，QPS 不升、延迟暴涨"的原因（请求在行锁上排队）。
- 摊到 8 行后 QPS 抬升 4.3 倍 → **反证瓶颈就是那把热点行锁**，不是连接池、不是 CPU、不是 MQ。
- 没到 8 倍是因为摊开后**新瓶颈**浮现（连接池 32、单 broker、单机 CPU 开始成为约束）。

> **报数话术**：「单机 docker、真 RocketMQ + 真 PG 下，下单峰值
> **单热点 ~104 QPS / 8-SKU 摊开 ~449 QPS**；两者 4.3 倍的差**证明瓶颈是库存热点行锁**
> （`SELECT FOR UPDATE`），而非应用或连接池。这是相对刻画，不是生产容量。」

### 2.4 每单 DB 成本（两个形态一致）

每单约 **7.9 笔 DB 事务**、**4.9 次 insert**、**2.0 次 update**、**5–6 次 fetch**、**75–95 次 block hit**。
"一单引发 ~8 笔事务"是因为：下单本地事务 + 两个消费组的幂等写入 + 中继确认 + 扫描器，
**这是把"客户端 QPS"与"库侧真实承压"区分开的关键** —— 库侧事务速率（`dbTxRate`）
在摊开 L32 时达 **3,000/s**，是客户端 QPS 的 ~6.7 倍。

---

## 3. 超卖 0 笔（最终 build，`tradehub_ledger`）

**测试形状**：对一个**恰好有 M 件**库存的 SKU，一次性发 C 个并发请求（C ≫ M），
每个抢 1 件。**唯一正确结果**：恰好 M 笔成功、C−M 笔被"库存不足"拒绝。
任何"读库存→判断→写回"窗口里不持行锁的实现都会卖出 > M 件（经典丢失更新），**且失败是静默的**。

| SKU | 库存 M | 并发 C | 客户端 ok | 客户端 bizFail | 库 reserved | 库 RESERVE 流水 | 库订单数 | 判定 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| SKU-OSELL-1 | 1 | 64 | **1** | 63 | **1** | 1 | 1 | ✅ PASS |
| SKU-OSELL-7 | 7 | 64 | **7** | 57 | **7** | 7 | 7 | ✅ PASS |
| SKU-OSELL-50 | 50 | 64 | **50** | 14 | **50** | 50 | 50 | ✅ PASS |
| SKU-OSELL-100 | 100 | 128 | **100** | 28 | **100** | 100 | 100 | ✅ PASS |

每轮 **11 条断言**全过（客户端侧 3 条 + 服务端侧 5 条 + 测量自检 3 条）：
`clientOk == 库存`、`dbReserved == 库存`、`dbReserveJrn == 库存`、`dbOrders == 库存`、
`dbReleaseJrn == 0`（售罄是"留在 reserved"，不该有归还）、`reserved <= total`（可用量非负）。

> **超卖订单 0 笔**：4 个 SKU、累计 320 个并发请求，库侧 `reserved` 精确等于各自库存，
> **多 1 即超卖、少 1 即丢单，两者都没有发生**。
> 这条在**两个不同连接池**（pool 8 与 pool 32）下都验过 —— 证明"超卖为 0"不依赖池子大小
> （一行锁的语义与连接池无关，但这句话得测过才能说）。

---

## 4. 六本账恒等式（机器判定，非人眼比对）

`verify-ledgers.ps1` 用一组**纯 SQL 恒等式**独立复算整个 schema，
并用"全拒绝轮 + 全成功轮"把**客户端看到的数**与**库里的行**钉在一起。
它与应用自带的对账任务（`ReconciliationService`）是**两条独立路径**：
对账是"应用自己说自己没病"，恒等式是"绕开应用、直接读库复算"。

### 4.1 最终 build · `tradehub_ledger`（44,426 单规模）· 全绿

```
LEDGER PASS  rejectSku=SKU-OSELL3-1 ok=0 bizFail=64 | successSku=SKU-BENCH ok=128 bizFail=0
db dOrder=128 dCommit=128 dRollback=64 dReserveJrn=128 dReserved=128
app committed=128 rolledBack=64 compensated=0     ← 应用自报 vs 库计数，两条独立路径一致
identitiesPass=True
```

18 条恒等式 **全部 violations=0**：

| 组 | 恒等式 | 含义 |
| --- | --- | --- |
| A | A1 余额≡流水净额 / A2 余额≤总量 / A3 流水无孤儿SKU | 库存余额与 append-only 流水互相印证 |
| B | B1 余额≡占用订单 | `reserved` == 所有未关订单的 `quantity` 之和 |
| C | C1 订单必有COMMIT裁决 / C2 COMMIT必有订单 / C3 ROLLBACK必无活订单 / C4 裁决态合法 | 订单 ↔ 本地事务裁决一一对应 |
| D | D1 无FAILED消息 / D2 无长期INIT / D3 订单必有关单消息 / D4 关单消息必有订单 | 订单 ↔ 关单消息一一对应 |
| E | E1 订单必有券占用 / E2 券占用必有订单 | 订单 ↔ 券占用一一对应 |
| F | F1 订单必有RESERVE流水 / F2 无重复RESERVE / F3 流水孤儿净额为0 | 订单 ↔ RESERVE 流水一一对应 |
| G | G1 无负可用量 | `total - reserved >= 0` |

逐表写入增量（每成功单）：`trade_order ins=1`、`stock_journal ins=1`、`coupon_hold ins=1`、
`local_message ins=1 upd=1`、`sku_stock upd=1`、`local_tx_log ins=1.5`（成功 1 条 COMMIT + 拒绝轮摊薄）。

### 4.2 对照 · 同一套判据打"修复前带伤"的 `tradehub_bench` · 抓到泄漏

```
LEDGER FAIL(…, ID:A1_balance_ne_journal_net, ID:B1_balance_ne_occupied_orders)
  identity A1_balance_ne_journal_net    violations=18  VIOLATED
  identity B1_balance_ne_occupied_orders violations=18  VIOLATED
  （其余 16 条仍 OK）
```

库侧实测（`tradehub_bench`，缺陷 #2 修复前留下）：

| SKU | 订单数 | 未关(created) | reserved | 应为 | **泄漏** |
| --- | --- | --- | --- | --- | --- |
| SKU-BENCH | 32,840 | 185 | 28,800 | 185 | **28,615** |
| SKU-SPREAD-1 | 6,261 | 0 | 2,973 | 0 | 2,973 |
| SKU-SPREAD-2 | 6,265 | 0 | 2,924 | 0 | 2,924 |
| …（8 个 SPREAD 各 ~2,9xx） | | | | | |
| **合计** | | | **52,834** | **185** | **52,649** |

> **这张对照表是 §4.1 那个"全 0"可信的前提**：同一套 SQL、同一台库，
> 打带伤 schema 就报 18 个 SKU 违规、打修复后 schema 就全 0 ——
> 证明恒等式**真的在除、真的能抓到差异**，不是"没东西可比所以恒为 0"。
> 52,649 件泄漏全部来自缺陷 #2（关单归还丢失更新），见 §5.2。

---

## 5. 三个真实缺陷：发现 → 根因 → 修复 → A/B 复现

> 三个缺陷有一个共同点：**单测全绿、链路全通、对账（应用自报）也看不出**，
> 只有"真 PG + 真 RocketMQ + 高并发"才炸得出来。这正是本轮压测的价值。

### 5.1 缺陷 #1 · 超卖（之前轮已修，本轮复测定论）

- **症状**：并发抢 M 件，成功数 > M。
- **根因**：下单回执翻译 `receiptOf` 曾把本地事务 ROLLBACK 误判为成功。
- **修复**：之前轮已修（回执严格按裁决态翻译）。
- **本轮定论**：§3 的 `ledgerfinal` 4 SKU 全 PASS，`dbReserved` 精确等于库存，**超卖 0 笔**。
  换 pool 8 → pool 32 复测，结论不变。

### 5.2 缺陷 #2 · 关单归还丢失更新 / 库存泄漏

- **症状**：超时关单后，订单全 `CANCELLED`、RESERVE/RELEASE 流水**全对**、券归还**全对**，
  **唯独 `sku_stock.reserved` 停在几百件不归零** —— 可售量凭空少了那么多。
  它**没有任何异常**、`stockReleaseFailures` 计数器为 0，
  因为 `StockDomainService.release` 的"不得超过已预扣"守卫**抓不到它**：
  每次"7→6"单独看都合法，错的是"另一次归还被覆盖掉了"。
- **根因**：`OrderTimeoutCloseService.releaseStock` 用**非加锁** `find` 读余额，
  在事务外算、再写回。两个并发关单各读到同一份旧快照（都读到 7）、都算出 6、都写回 6
  → 归还了 2 件，余额只减了 1 件。
- **修复**：改走 `StockRepository.findForUpdate`（**加锁读**，且端口默认实现要求"必须在事务内"，
  事务外直接抛异常而非静默降级），把"读→算→写"整体收进一个事务：
  A 拿行锁读到 7、写 6、提交；B 拿到锁读到 6、写 5 → 余额正确减 2。
- **A/B 复现**（`verify-timeout-release.ps1`，延迟压到 1 秒，让"一 SKU 几百单同瞬间到期"
  这个最易丢更新的形态压缩进 30 秒）：

  | 轮 | jar | SKU | 并发×迭代 | 订单 | cancelled | **reserved** | 判定 |
  | --- | --- | --- | --- | --- | --- | --- | --- |
  | before2 | 旧 | SKU-SPREAD-1 | 128×2 | 253 | 253 | **198**（泄漏） | ❌ `reservedBackToZero=FAIL` |
  | **after** | **新** | SKU-SPREAD-1 | 128×2 | 256 | 256 | **0** | ✅ **10 项断言全绿** |
  | **after2** | **新** | SKU-SPREAD-1 | 256×2 | 512 | 512 | **0** | ✅ **10 项断言全绿** |

  唯一能暴露此缺陷的断言是 `reservedBackToZero`（`after.reserved == 0`）——
  前 9 条在缺陷版本上**全部成立**（流水与订单状态一点没错），只有第 10 条会失败。

### 5.3 缺陷 #3 · 订单号撞号（本轮新定位）

- **症状**：HTTP **200** 但响应体**自相矛盾**：
  ```json
  {"code":2,"message":"系统繁忙，请稍后重试: 订单已创建，库存已预扣 1 件（sku=SKU-SPREAD-1；关单消息与订单在同一本地事务内落表）"}
  ```
  用户被告知"稍后重试"，却同时看到"订单已创建"。before2 轮出现 **3 条**，恰好 == `bizFail=3`。
- **根因链**（完整）：
  ```
  OrderNoGenerator.next() 旧实现：
    Instant now = clock.instant();                       // ① 锁外读时钟，时间戳在此定下
    int seq = sequenceSupplier.next(now.toEpochMilli()); // ② 序列号在锁里定下 —— 两步不在同一临界区
  LocalSequenceSupplier.next() 旧实现：
    if (lastMilli != epochMilli) { lastMilli=epochMilli; seq=0; }  // ③ "毫秒变了就清零重发"
    return ++seq;
  ```
  并发下**到达 ② 的顺序可以与读 ① 的顺序不同**：线程 A 读到 `ms=100` 被挂起；
  线程 C 读到 `ms=101` 先取号（把 `lastMilli` 推到 101、序列清零）；
  A 随后带着 `ms=100` 回来，③ 发现"毫秒变了"就把序列**清零重发** → `(100,0)` 被发了第二次
  → **重复订单号**。
  ```
  重复订单号 → 赢家 INSERT 成功、COMMIT；输家 INSERT 撞主键
    → trade_order_pkey 冲突 → 本地事务 ROLLBACK（cause=ORDER_INSERT_FAILED）
    → JdbcLocalTransactionLog 拒绝覆盖（"同一订单号已记录=COMMIT，本次=ROLLBACK"）
    → 输家的 ROLLBACK 裁决写不进日志
    → OrderPlacementService 未受理分支去日志里找原因，找到的是【赢家的 COMMIT 文案】
    → 拼出 "code=2 系统繁忙" + "订单已创建，库存已预扣…" 的矛盾报文
  ```
- **库层 + 日志层铁证**（before2，旧 jar，16:03:37–39 窗口）：
  - `local_tx_log`：`ROLLBACK/ORDER_INSERT_FAILED n=1` + `COMMIT/NONE n=500`
  - `app-timeout.log`：3 条 `duplicate key value violates unique constraint "trade_order_pkey"`
    + 3 条 `同一订单号出现两次不同的本地事务裁决，拒绝覆盖：已记录=COMMIT，本次=ROLLBACK`
  - 撞号订单号：`2026092816033700200000`、`2026092816033700302000`、`2026092816033700202002`
    （3 个 == `clientBizFail=3`，逐条对齐）
- **修复**（两处）：
  1. `OrderNoGenerator`：把"读时钟 + 取序列"收成一个不可分割动作 ——
     `SequenceSupplier.next()` 返回 `Seat(epochMilli, sequence)`，时间戳也取自 `seat.epochMilli()`；
     `LocalSequenceSupplier` 改为 **`if (epochMilli > lastMilli)` 才清零**（只前进），
     乱序到达 / 时钟回拨时**沿用已生效的更大毫秒继续自增**，"毫秒+序列"整体严格单调 → 重复号不可能出现。
  2. `OrderPlacementService`：未受理分支只采纳 **ROLLBACK** 记录
     （`transactionLog.find(orderId).filter(e -> e.state() == ROLLBACK)`），
     无 ROLLBACK 记录时回落回执文案 —— 杜绝"误读他人 COMMIT 文案"。
  3. 配套 3 个并发回归单测：乱序毫秒不重发、时钟回拨不重发、8 线程×400 零重复。
- **A/B 复现**：

  | 轮 | jar | 订单 | bizFail | txlog 裁决 | 矛盾报文 | 判定 |
  | --- | --- | --- | --- | --- | --- | --- |
  | before2 | 旧 | 253 | **3** | 1×ROLLBACK/ORDER_INSERT_FAILED | **3 条** | ❌ |
  | **after** | **新** | 256 | **0** | 全 COMMIT | **0** | ✅ |
  | **after2** | **新** | 512 | **0** | 全 COMMIT | **0** | ✅ |

  最终 build 在 `tradehub_ledger` 全程 **44,966 条裁决**里：
  `COMMIT/NONE n=44,426` + `ROLLBACK/STOCK_NOT_ENOUGH n=540`，
  **零 `ORDER_INSERT_FAILED`**；应用日志（含 6 个 `.gz` 归档，zcat 交叉验证）
  **ERROR=0、撞号标记=0**。

---

## 6. 数据库 QPS 降幅 —— 为什么这个数**不可测**（诚实说明）

简历 TradeHub 第 5 条写：

> 「**多级缓存与热点隔离** —— 商品详情采用 Caffeine 本地缓存 + Redis 二级缓存，
> Redis 未命中时以 Redisson 分布式锁保证单飞回源……缓存未命中场景下数据库 QPS 由 ⚠️__ 降至 ⚠️__。」

**实测核查结论：这条描述的缓存机制在当前代码里不存在。**

| 简历声称 | 代码实际 |
| --- | --- |
| Caffeine 本地缓存 | 全代码库 **0 处** `import com.github.benmanes.caffeine` |
| Redis 二级缓存 | **0 处** `import org.springframework.data.redis` / `redis.clients.jedis` |
| Redisson 分布式锁单飞回源 | **0 处** `import org.redisson` |
| ShardingSphere 分库分表 | **0 处** `import org.apache.shardingsphere`（订单号"分片基因"**数据结构**已就绪，但 ShardingSphere 本身未接入） |
| MinIO 预签名 URL | **0 处** `import io.minio` |

父 pom 的 `<dependencyManagement>` 里**确实声明了** redisson/caffeine/shardingsphere/minio 的**版本号**，
但 `tradehub-app` 模块实际引入的依赖只有：
`spring-boot-starter-web/validation/actuator`、`rocketmq-client`、`postgresql`、`HikariCP`、`spring-boot-starter-test`。
**声明版本号 ≠ 引入依赖** —— 没有任何模块真正 `compile` 进这些库。

> **所以"DB QPS 降幅"这个数无机制可测**：
> 它需要"开缓存 vs 关缓存"两种状态做对照，而代码里**只有"无缓存"这一种状态**。
> 当前每单 ~7.9 笔 DB 事务（§2.4）是**真实的**，但它没有"加缓存前 / 加缓存后"的对照面。
>
> **处置**：这个 `【待测】`**不能填**，也**不能编**。两条诚实的路（待 master 决定）：
> 1. **改简历措辞**：把"多级缓存"那条降级为"已预留缓存接入点"，或干脆删掉该条，
>    避免面试被追问"Caffeine 的过期策略怎么配的"时无代码可依；
> 2. **补实现再测**：真把 Caffeine + Redis 二级缓存接进商品详情读路径，
>    再用同一套阶梯压测做"开/关缓存"对照 —— 这是另一个完整的工作量，本轮不做。
>
> 这与 `实现进度与验收报告.md` §四 早已标注的「ShardingSphere ❌ 未写 / Caffeine ❌ 未写」一致，
> 本轮压测**再次坐实**了这个判断。

---

## 7. 测量装置自身的坑（本轮新踩 + 已固化进脚本）

> 本项目的一条纪律：**测量装置自己会骗人，且比写错断言更贵**（断言错了至少有一行 FAIL 可看）。
> 本轮在取证脚本里又抓到 4 个，全部已修 + 落注释。

1. **`verify-ledgers.ps1` 多行 SQL 经管道灌 `docker exec -i` → 宿主进程静默死**
   （exit 1、无 stderr、无半行输出）。第一次跑就死在 40 行的 identity SQL 上，
   trace 里只留孤零零一行 `identity sql`。**单行短 SQL 反而正常**，所以这坑只在"SQL 长到一定程度"时出现。
   → 一律改成"写文件 → `docker cp` → `psql -f`"，不碰 stdin。

2. **`Diag()` 没拆统一响应壳** → 诊断端点回的是 `{"code":0,"data":{...}}`，
   业务字段在 `data` 下。直接读 `$d.transactionExecutor` 得 null，null 被 `[double]` 强转成 0
   → `appCommittedEqDbCommit` 等恒等式以"库怎么走都对不上"的形式失败，**看起来像被测对象有问题**。
   → 加 `if ($obj.PSObject.Properties.Name -contains 'data') { return $obj.data }`。

3. **`Round()` 没吞 LoadGen 的 stdout 摘要行** → `$fA = Round …` 拿到的是 `@(摘要, 路径)` 数组，
   被 `[string]` 拼成"摘要 路径"，`Test-Path` 直接 false → `ReadLevel` 静默返回 null
   → 客户端那一半断言全变 -1。**库里 128 单全对，却报了 10 条 FAIL。**
   → 吞掉摘要的同时写进 trace（静默吞输出和静默返回 null 是同一种病）。

4. **`-Schema` 与实例实际写入的 schema 不一致** → 拿 `-Schema tradehub_bench` 打一个实际写
   `tradehub_ledger` 的实例：客户端报 64 单成功、应用自报 committed +71，而**库侧增量全是 0**
   → 8 条"客户端 vs 库"断言集体失败，报告里看起来就是"被测对象把 64 单弄丢了"。
   → 加闸门：`dOrderTotal==0 且 clientOk>0` 时判决词单列 **INCONCLUSIVE(schema-mismatch)**，
   round 级断言作废（它们量的是空气），但 18 条 identities 照常有效（纯 SQL 扫 schema，不依赖客户端）。

5. **PG 统计收集器异步滞后** → 刚写完就读 `pg_stat_user_tables`，`n_tup_ins` 偏小：
   128 单只报到 107（"0.836 单/单"，小于 1 物理上不可能）。
   → 读统计前 `Start-Sleep 4`。判据（`count(*)`）不受影响，受影响的只有"每单几笔"归因表。

6. **`bench-ladder.ps1 -Levels` 数组传参** → 用 `-File … -Levels 1,2,4` 时逗号串被当成**单个字符串**，
   `foreach` 只迭代一次（level="1,2,4,8,16,32,64"），LoadGen 解析 `--levels` 失败、不产 JSON、
   整条阶梯 6 秒"跑完"且全 -1。→ 改用 `-Command "& '…' -Levels @(1,2,4,…)"` 传真数组。

7. **`oversell.ps1` schema 硬编码** → 原写死 `tradehub_bench`，换 schema 复测时 `dbReserved` 全 0。
   → 参数化为 `-Schema`，并把 `Scalar()` 也改成 `docker cp + psql -f`（同坑 1）。

---

## 8. 复现步骤

```powershell
# 0) 起中间件（broker 已修 cgroup 参数，见 rocketmq-e2e-report.md §5.4）
cd E:\Projects\infra; docker compose up -d

# 1) 编译 + 全量测试（269 个测试全绿：domain 122 + app 147）
powershell -File E:\Projects\_tmp\bench\run-build-after.ps1
#   日志 E:\Projects\_tmp\bench\out\_build-after.log，Grep "Tests run:|BUILD SUCCESS"

# 2) 起被测实例（真 RocketMQ + 真 PG，干净 schema）
#    单热点/摊开阶梯用 delay-level=16；超时关单 A/B 用 delay-level=1 + schema=tradehub_timeout
& "E:\Java\jdk-21\bin\java.exe" '-Dfile.encoding=UTF-8' '-Drocketmq.client.logLevel=WARN' `
  -jar E:\Projects\tradehub\tradehub-app\target\tradehub-app-1.0.0-SNAPSHOT.jar `
  --server.port=8084 "--spring.config.additional-location=file:E:/Projects/_tmp/bench/bench.yml" `
  --tradehub.storage.enabled=true --tradehub.storage.schema=tradehub_ledger `
  --tradehub.storage.pool-size=32 --tradehub.mq.enabled=true `
  --tradehub.order.timeout-delay-level=16 --tradehub.reconciliation.enabled=false

# 3) QPS 阶梯（注意 -Levels 必须用 -Command + @() 传真数组，见 §7.6）
powershell -NoProfile -ExecutionPolicy Bypass -Command "& 'E:\Projects\_tmp\bench\bench-ladder.ps1' -Levels @(1,2,4,8,16,32,64) -Sec 15 -Warmup 2 -Sku SKU-BENCH -Tag pool32after -Pool 32 -Port 8084"
powershell -NoProfile -ExecutionPolicy Bypass -Command "& 'E:\Projects\_tmp\bench\bench-ladder.ps1' -Levels @(8,16,32,64,128) -Sku SKU-SPREAD-1 -Skus 'SKU-SPREAD-1,…,SKU-SPREAD-8' -Tag spread32after -Pool 32 -Port 8084"
powershell -File E:\Projects\_tmp\bench\analyze-levels.ps1 -Jsonl E:\Projects\_tmp\bench\out\levels-pool32after.jsonl

# 4) 超卖定论（4 SKU，-Schema 必须与实例一致）
powershell -NoProfile -ExecutionPolicy Bypass -Command "& 'E:\Projects\_tmp\bench\oversell.ps1' -Tag ledgerfinal -Pool 32 -Port 8084 -SkuPrefix SKU-OSELL -Schema tradehub_ledger"

# 5) 六本账恒等式（全拒绝轮 + 全成功轮 + 18 条 identity）
powershell -File E:\Projects\_tmp\bench\verify-ledgers.ps1 -Tag ledger4 -Port 8084 -Schema tradehub_ledger -SoldOutSku SKU-OSELL3-1 -SuccessSku SKU-BENCH

# 6) 超时关单归还 A/B（缺陷 #2/#3 复现；需 delay-level=1 的实例 + schema=tradehub_timeout）
powershell -File E:\Projects\_tmp\bench\verify-timeout-release.ps1 -Tag after -Port 8085 -Schema tradehub_timeout -Sku SKU-SPREAD-1 -Conc 128 -Iterations 2 -SettleSec 40
```

### 证据文件索引

| 证据 | 文件 |
| --- | --- |
| 编译 + 269 测试全绿 | `_tmp\bench\out\_build-after.log`（`BUILD SUCCESS`，domain 122 + app 147） |
| 单热点阶梯（修复后） | `_tmp\bench\out\levels-pool32after.jsonl` / `.derived.txt` |
| 8-SKU 摊开阶梯（修复后） | `_tmp\bench\out\levels-spread32after.jsonl` / `.derived.txt` |
| 超卖定论 4 SKU | `_tmp\bench\out\console-ledgerfinal.log` / `oversell-ledgerfinal.jsonl` |
| 六本账全绿（44,426 单） | `_tmp\bench\out\console-ledger4-verify.log` / `ledger-ledger4-verify.json` |
| 六本账抓伤（对照） | `_tmp\bench\out\console-benchdamage2-verify.log`（A1/B1 各 18 违规） |
| 库存泄漏量化 | `_tmp\bench\out\_bench-leak2.txt`（合计泄漏 52,649 件） |
| 缺陷 #2 A/B | `_tmp\bench\out\timeoutrelease-{before2,after,after2}.json` |
| 缺陷 #3 库层铁证 | `_tmp\bench\out\_diag-before2.txt`、`_collisions2.txt` |
| 缺陷 #3 日志层铁证 | `_tmp\bench\app-timeout.log`（3 条主键冲突 + 3 条拒绝覆盖）、`_collision-evidence.txt` |
| 修复后日志清洁度 | `_tmp\bench\out\_final-log-clean.txt`、`_gz-collision.txt`（ERROR=0、撞号=0） |
| 最终 build 18 恒等式 | `_tmp\bench\out\_final-identity-ledger.txt`（全 0 + SCALE_orders=44,426） |

---

## 9. 简历替换值（HTML / docx）

> ✅ **落档状态（2026-09-28）**：本节替换值**已全部落到**以下文件 ——
> ① `E:\Projects\实现进度与验收报告.md`：新增 **§1.13**（1.13.1~1.13.6）+ **§3.17**（缺陷 55~57）+ §3.16 压测脚本行 + §四 坐实标注 + §五 第 2/3 条更新；
> ② `E:\Projects\java-enterprise-design\简历-项目经历.md`：第 41 行（下单峰值 QPS 条，**整条改写** —— 原文"Redis Lua 双层预扣"同样无代码支撑）+ 第 47 行（多级缓存条 → 改写为「六本账交叉对账与一致性可观测」+ 改写记录）+ 末尾数字表 TradeHub 两行定论；
> ③ `E:\Projects\Resume\张旭-简历-后端AI.html` / `张旭-简历-后端AI-1页.html` 同步改写，并重跑 convert → pin → verify：
> **一页版 0.931 页**、**两页版 1.833 页**；XML 核验 `104`/`449`/`SELECT FOR UPDATE` 各 1 次、`Caffeine`/`多级缓存` 0 次、
> `【待测】` **一页版 0 / 两页版 1**（仅剩 AgentHub"并发提升倍数"，与本报告无关）。docx 备份 `*.docx.bak2`。

### 9.1 下单峰值 QPS（两页版 + 一页版，1 处 `【待测】`）

**原句**（`简历-项目经历.md` 第 41 行）：
> 压测 ⚠️__ QPS 下单峰值下，超卖订单 0 笔。

**替换为**：
> 压测**单热点 ~104 QPS / 8-SKU 摊开 ~449 QPS** 下单峰值下，超卖订单 **0** 笔
> （4 SKU × 64/128 并发，库侧 `reserved` 精确等于库存）。

> ⚠️ 报数必须带口径：**单机 docker、真 RocketMQ 4.9.7 + 真 PG 16、所有中间件同宿主**，
> 是相对刻画不是生产容量；两个数一起报才能说明"瓶颈是库存热点行锁"。

### 9.2 数据库 QPS 降幅（两页版 2 处 `【待测】`）

> 🚫 **本节结论已于 2026-09-29 失效，保留以存史。** 现行答案见 `product-cache-bench-report.md`：
> 机制已补齐并实测，**数据库查询量 320,001 → 200（−99.9375%）**、库侧 QPS **4,742 → 9.57**。
> 下面这段是当时的真实结论，不要再用它回答"这个数能不能填"。

**（当时的结论）不可填**。见 §6 —— 缓存机制在代码里不存在，无"开/关缓存"对照面。
建议把"多级缓存与热点隔离"那条**改写或删除**，不要保留一个无代码支撑的数字。

### 9.3 可顺带写进简历的"工程含金量"点（都有代码 + 实测支撑）

- **三个真实缺陷由压测实测抓出并修复**（超卖 / 关单库存泄漏 / 订单号撞号），
  其中订单号撞号会产出"HTTP 200 但 body 自相矛盾"的报文 —— 这类缺陷**单测全绿、对账看不出**，
  只有真中间件 + 高并发才暴露。
- **六本账交叉对账**：18 条纯 SQL 恒等式独立复算，44,426 单规模全 0 违规；
  同一套判据打带伤库能抓到 18 个 SKU 违规、52,649 件泄漏（**双向断言**，证明判据不是空转）。
- **测量装置自证清白**：LoadGen 三条自检 + 取证脚本 7 个坑的修复（§7），
  体现"测量装置自己会骗人"的工程警觉。
