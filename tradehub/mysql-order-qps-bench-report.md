# TradeHub 下单链路 **MySQL 侧**压测报告（把 §1.22.7 那条「MySQL 侧未压测」推掉，并附主从复制实测）

> 本文是 `order-qps-bench-report.md`（PG 侧，第十四轮）的**姊妹档**。
> PG 那份回答的是"单机 docker 下、真 RocketMQ + 真 PG 时下单峰值是多少"；
> 本文回答的是同一句话换成 MySQL —— 因为主报告 §1.13 的 QPS **全部是 PG 口径**，
> 而简历技术栈那行写的是 `MySQL`，两个数不能混着报。
>
> 全部数字来自**真容器**：真 MySQL 8.4.11 + 真 RocketMQ 4.9.7 + 真 Redis 7.4 + 真 MinIO，
> 不是进程内替身。三臂共用**同一份镜像**（`tradehub-app:1.0.0`）、**同一个 `pool-size=8`**。

---

## 0. 结论速览

| 问题 | 实测结论 |
| --- | --- |
| **MySQL 侧的下单峰值是多少** | **单热点 SKU ~42 QPS**（并发 4 达峰）；**8-SKU 摊开 ~77 QPS**（并发 64）。失败请求 **0 笔**；库存账**自洽**（见 §4.3，但**本轮未做超卖专项断言**） |
| **§1.13 那个 104 QPS 能不能当 MySQL 的数字** | **不能**。同一个容器形态、同一份镜像、同一个连接池，只把 `storage.url` 从 PG 换成 MySQL，单热点就从 **141 → 42.2**（**≈ 1/3.3**）。两个数必须分列报 |
| **瓶颈是什么** | 两边**都是那把热点行锁**（形状一致：并发 4 达峰、之后不升反降、延迟线性上涨）。差异不在"锁"，在**每个事务提交的持久化代价** |
| **为什么 MySQL 慢 3.3 倍** | **实测落盘次数**（不是推算）：每笔下单 MySQL 要把 redo 日志 fsync **4.48 次**，PG 只 fsync WAL **2.14~2.39 次** —— **正好约 2 倍**；MySQL 还多约 **4.6 次**数据文件 fsync（doublewrite），而 PG 在同一窗口是 **0 次**。两边数据目录在**同一块盘**（`/dev/sdd` ext4），排除了 IO 介质差异。机制见 §4.2 —— 初稿那套"每单 8 笔事务 ×2 = 16 vs 8 次"是**推算且推错的**，已作废 |
| **主从复制的延迟是多少**（§4.5） | **约 2 ms，且从 0 到 64 并发不变**（p50 1.84→2.09 ms）。但**两个标准指标都测不出来**：`Seconds_Behind_Source` 全程 0/1；由 `Exec_Source_Log_Pos` 派生的字节距离在零负载时显示约 **0.37 秒**落后 —— 端到端探针证明那是**位点上报的固定 ~305 ms 延迟**，不是数据落后（比值 ~100×） |

---

## 1. 实验设计：三个臂，一次只动一个变量

要回答"MySQL 比 PG 快还是慢"，最难的是**别把别的变量混进来**。
PG 那份报告的数字是**本机 java 进程**测的，而 MySQL 现在跑在**容器**里 ——
如果直接比 104 和 42，比出来的是"引擎 + 运行形态"两件事的合力，说不清。

所以加了第三条臂：

| 臂 | 引擎 | 运行形态 | 连接池 | 端口 | 来源 |
| --- | --- | --- | --- | --- | --- |
| **A** | PostgreSQL 16 | **本机 java 进程** | 8 | 8084 | §1.13（第十四轮，2026-09-28） |
| **B** | MySQL 8.4 | **容器**（`hub-tradehub`） | 8 | 8081 | 本轮（2026-10-08） |
| **C** | PostgreSQL 16 | **容器**（`hub-tradehub-pgarm`） | 8 | 8082 | 本轮（2026-10-08） |

于是两两之间都只差一件事：

- **B vs C** = 纯引擎差异（同容器、同镜像、同池、同网络、同中间件）
- **A vs C** = 纯运行形态差异（同引擎、同池）

### 1.1 为什么 B 和 C 用的是同一个镜像、同一套配置

不是"尽量配得像"，是**逐项核过**：

- 镜像：都是 `tradehub-app:1.0.0`（同一份 fat jar，2026-09-30 构建）；
- 启动命令只有 `java -XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError -jar app.jar` ——
  **没有覆盖任何线程池/连接池**；
- `application.yml` 默认 `tradehub.storage.pool-size: 8` ——
  **这正是 §1.13 里 `boot-bench.ps1 -PoolSize 8` 设的同一个参数**（它不是 Tomcat 线程池）；
- 两个容器的差别只有一条环境变量：`TRADEHUB_STORAGE_URL`
  （`jdbc:mysql://mysql:3306/tradehub` vs `jdbc:postgresql://postgres:5432/agenthub`）；
- 分片（`SHARDING_ENABLED=true`）、缓存（L1 Caffeine + L2 Redis + Redisson 单飞）、
  真 RocketMQ、真 MinIO **全部开着**，两边一致。

> C 臂的 PG 命名空间是独立建的 `tradehub_pgarm`（不与任何历史数据混），
> 表由应用启动时的幂等 DDL 自动建出（10 张表，与 MySQL 侧同名同结构）。

### 1.2 被测链路与库存准备

链路与 §1.13 完全相同（HTTP 下单 → 事务消息 → 一个本地事务里写订单/扣库存/写流水/落关单消息）：

```
POST /api/orders  {"userId":…,"skuId":…,"quantity":1,"amountCents":12345}
  → OrderPlacementService.place()
    → publisher.sendInTransaction()   RocketMQ 事务消息
      → OrderTransactionExecutor      写订单 + 扣库存(SELECT FOR UPDATE) + 流水 + 关单消息
  → 券占用：由 CouponNotificationConsumer 收到 ORDER_CREATED 之后**异步**补写（**不在**本地事务里）
  → 延迟到期 → 关单 + 归还库存
```

压测 SKU 是**直接种进库**的（`SKU-BENCH` 与 `SKU-SPREAD-1..8`，每个 500 万件，`reserved=0`）。
为什么不能沿用应用自带种子：默认种子的总库存只有 153 件，压测每秒上百单，**1 秒内就被耗光**，
之后测的是"库存不足拒绝路径"的 QPS，不是下单 QPS。

### 1.3 测量装置自检（全部通过）

自建 HTTP 压测器（`E:\Projects\_tmp\bench\LoadGen.java`）自带三条自检，任一不过该档数据作废：

- `sumCheckOk`：`total == ok + bizFail + httpError + exceptions`
- `samplesMatchTotal`：延迟样本数 == 请求总数（百分位不是抽样估的）
- `perWorkerMismatch == 0`

**本轮新增的 B / C 两臂共 22 档全部 `selfCheck=True`、`bizFail=0`、`httpErr=0`、`ex=0`**
（A 臂的 12 档见 §1.13）。

库侧：PG 两臂 `deadlocks=0`；MySQL 侧 `xact_rollback=0`，而 `Innodb_row_lock_waits` 非零 ——
那是**热点行正常排队**，不是死锁（MySQL 8.4 已经删掉了全局死锁计数器，见 §5 第 4 条）。

---

## 2. 单热点 SKU（所有请求打同一行 `sku_stock`）

| 并发 | **A: PG 本机** QPS | **B: MySQL 容器** QPS | **C: PG 容器** QPS | B 的 p50 / p95 / p99 |
| --- | --- | --- | --- | --- |
| 1 | 32.3 | 16.7 | 37.3 | 59.6 / 72.8 / 89.9 ms |
| 2 | 66.3 | 30.2 | 83.9 | 65.0 / 82.1 / 99.8 ms |
| **4** | **104.2** ← A 峰值 | **42.2** ← B 峰值 | **141.0** ← C 峰值 | 94.0 / 120.2 / 139.8 ms |
| 8 | 101.5 | 41.6 | 142.2 | 190.7 / 229.1 / 262.6 ms |
| 16 | 99.6 | 40.6 | 146.9 | 388.2 / 477.7 / 607.4 ms |
| 32 | 96.6 | 42.6 | 151.1 | 740.0 / 896.6 / 975.3 ms |
| 64 | 86.0 | 41.0 | 149.2 | 1549.8 / 1869.0 / 2271.7 ms |

**形状（三臂一致，这是"瓶颈是同一把锁"的证据）**：
并发 4 达峰 → 之后**不升反降或平台化** → p50 随并发**线性上涨**
（B 的 p50：94 → 190 → 388 → 740 → 1550 ms，每翻一倍并发就翻一倍延迟）。

这正是 `SELECT … FOR UPDATE` 锁**一行** `sku_stock` 的指纹：
吞吐上限 = `1 / 持锁时长`，**与并发数、连接池大小都无关**，多出来的并发只能在行锁上排队。

**同容器形态（B vs C）的引擎差异**：

| 并发 | PG (C) | MySQL (B) | PG / MySQL |
| --- | --- | --- | --- |
| 4 | 141.0 | 42.2 | **3.34×** |
| 32 | 151.1 | 42.6 | 3.55× |
| 64 | 149.2 | 41.0 | 3.64× |

---

## 3. 8-SKU 摊开（请求按 worker 序号分散到 8 个独立 `sku_stock` 行）

| 并发 | **A: PG 本机** QPS | **B: MySQL 容器** QPS | **C: PG 容器** QPS |
| --- | --- | --- | --- |
| 8 | 239.2 | 74.3 | 289.2 |
| 16 | 397.1 | 74.5 | 295.1 |
| 32 | **448.8** ← A 峰值 | 73.0 | **296.4** ← C 峰值 |
| 64 | 433.8 | **77.3** ← B 峰值 | 289.3 |
| 128 | 446.7 | —— | —— |

**摊开 / 单热点 的抬升倍数**：

| 臂 | 单热点峰值 | 摊开峰值 | 倍数 |
| --- | --- | --- | --- |
| A：PG 本机 | 104.2 | 448.8 | **4.31×** |
| B：MySQL 容器 | 42.2 | 77.3 | **1.83×** |
| C：PG 容器 | 141.0 | 296.4 | **2.10×** |

**同容器形态（B vs C）**：摊开档 PG 296.4 vs MySQL 77.3 = **3.83×** ——
与单热点档的 3.34× 同量级。**两个形状不同的负载给出一致的引擎差异**，这让"MySQL 侧慢约 3.3~3.8 倍"这个结论比只测一个负载更站得住。

---

## 4. 归因：为什么 MySQL 慢这么多（机制可查，不是猜测）

### 4.1 先证明"工作量相同" —— 否则比的是两件不同的事

每笔**触库请求**在库里留下的行数（分母用 `ok + warmup`，即 LoadGen 的 `totalDbTouchingRequests`）：

| | 触库请求 | 行插入 | **行插入 / 笔** | 行更新 / 笔 |
| --- | --- | --- | --- | --- |
| MySQL 容器（B） | 788 | 3,940 | **5.0000** | 2.0000 |
| PG 容器（C） | 2,293 / 2,639 | 11,464 / 13,185 | **4.9996 / 4.9962** | 2.0000 |

（两臂的这两组数是在**"只有自己一个实例在跑"**的条件下测的，为什么必须这样见 §4.4(2)。）

**两边每笔下单的 DB 写入量完全相同** → 差异**不在"多做了多少活"，而在"同样的活做了多久"**。

那 5 行是什么（靠 `count(*)` 逐表核出来的，不是靠计数器差分，见 §4.3）：

| 行 | 谁写的 | 实测行数 / 请求 |
| --- | --- | --- |
| `trade_order_*`（分片订单表） | 本地事务（同步） | 1.0000 |
| `stock_journal`（库存流水） | 本地事务（同步） | 1.0000 |
| `local_message`（关单延迟消息） | 本地事务（同步） | 1.0000 |
| `local_tx_log`（事务消息裁决日志） | 本地事务（同步） | 1.0000 |
| `coupon_hold`（券占用） | **RocketMQ 消费者（异步）** | 1.0000（有条件，见下） |

> 🔧 **口径更正（本轮自查撞出两处，都在这一节）**
> 1. **分母选错了。** 初稿把"行插入 ÷ **`ok`**"当作"每单行数"，得到 5.45 / 5.60。
>    但库侧计数器**包含 warmup 请求**（warmup 真的下单、真的写库），而 `ok` 不含 warmup ——
>    分子比分母多算了一截，数值被抬高。换成 `totalDbTouchingRequests` 后，两边都精确落在 **5.0000**。
> 2. **第 5 行是异步写的。** `coupon_hold` 不是本地事务的一部分，是
>    `CouponNotificationConsumer` 收到 `ORDER_CREATED` 之后补写的。
>    所以它算不算"这一笔的 DB 成本"，取决于采样窗口里消费者跟没跟上 —— 实测会因此掉到 4.5（§4.4(2)）。

### 4.2 每笔下单落盘几次 —— 这次是**实测**，不是推算

**先说初稿错在哪，因为它错得很典型。**

初稿写的是："每单约 8 笔事务 → MySQL 8×2 = 16 次 fsync，PG 8×1 = 8 次"。
那个 "8" 来自 PG 的 `pg_stat_database.xact_commit`。等 MySQL 臂终于采到数，`Com_commit` 是 **1.0/请求**。
同一份应用代码给出 1 和 8 —— 差 8 倍。这说明**这两个计数器根本不是同一件事**：

| | MySQL B 臂 | PG C 臂 |
| --- | --- | --- |
| 计数器名字 | `Com_commit` | `xact_commit` |
| 它到底数什么 | 只数**客户端显式发出的 `COMMIT` 语句** | 数**所有已提交事务**，含隐式自动提交 |
| 实测 / 笔 | **1.000** | **8.27 / 8.31** |

两个数**不可比，更不能拿去乘 fsync 系数**。所以初稿那个 16 vs 8 是**推算出来的、而且推错了**。

**改成直接读 fsync 计数器**（两个引擎都暴露了）：

- MySQL：`Innodb_os_log_fsyncs`（redo log 的 fsync 次数）、`Innodb_data_fsyncs`
- PG：`pg_stat_wal.wal_sync`（WAL 的 fsync 次数）

> 为什么 PG 不用 `pg_stat_io`：PG **16** 的 `pg_stat_io` 根本不统计 WAL 对象
> （实测 `object='wal'` 的 fsync **恒为 0**，里面只有 checkpointer 的数据文件行）。
> WAL 的次数只能从 `pg_stat_wal` 取。

**测量条件**：两臂都在**"只有自己一个应用实例在跑"**的条件下测、都在 L4 档
（MySQL 1 轮、PG 2 轮）。这条不是洁癖 —— 两个实例同时跑时消费组会互相抢消息、DB 写入量会变，理由见 §4.4(2)。

| 每笔触库请求 | MySQL 8.4（B） | PostgreSQL 16（C） | 比值 |
| --- | --- | --- | --- |
| 行插入 | 5.0000 | 4.9962 ~ 4.9996 | 1.00 |
| **写前日志 fsync** | **4.477**（redo，`Innodb_os_log_fsyncs`） | **2.144 ~ 2.387**（WAL，`wal_sync`） | **≈ 2.0×** |
| 数据文件 fsync | 4.628（`Innodb_data_fsyncs`，含 doublewrite） | **0**（`rel_fsyncs`；数据页刷盘由 checkpointer 后台摊销） | —— |
| 静默基线（无负载 20 s） | **0** | **0** | —— |

**结论**：**同样的 5 行写入，MySQL 要把日志落盘约 4.5 次，PG 约 2.2 次 —— 正好约 2 倍**；
再加上 MySQL 每笔多约 4.6 次数据文件 fsync（doublewrite），而 PG 在同一个窗口里是 0 次。
方向对得上 3.3 倍的吞吐差，量级也对得上（2 倍落盘 + 额外写 + 热点行锁把延迟放大）。

配置侧的机制（`SHOW GLOBAL STATUS` / `pg_settings` 直读，**全部是默认值，本轮没动过任何一项**）：

| | MySQL 8.4（B） | PostgreSQL 16（C） |
| --- | --- | --- |
| 提交时刷 redo/WAL | `innodb_flush_log_at_trx_commit=1` → 每次提交 fsync | `synchronous_commit=on` → 每次提交 fsync |
| 额外的日志层 | `log_bin=ON` + `sync_binlog=1` → 再 fsync 一份 binlog | 无（WAL 就是持久化层） |
| 页保护 | `innodb_doublewrite=ON` → 额外写一份 | `full_page_writes=on`（写进 WAL，不额外 fsync） |
| 刷盘方式 | `innodb_flush_method=O_DIRECT` | OS 默认（`wal_sync_method=fdatasync`） |
| 数据目录文件系统 | `/dev/sdd` ext4 | `/dev/sdd` ext4（**同一块盘**） |

> ⚠️ **这个 2 倍测的是"同一份应用代码 + 两边默认配置"，不是"MySQL 引擎天生慢 2 倍"。**
> 它是**这个应用在默认形态下的实测持久化成本**。
> 本项目**没有**为了跑分去动这三处：`innodb_flush_log_at_trx_commit`（1→2）、
> `sync_binlog`（1→0）、以及 JDBC 侧的事务粒度。任何一处改动都会让这个数移动，
> 而那样得到的结果就不能和 PG 的默认形态并列了。
> 另外，**MySQL 的 4.477 还是下界** —— binlog 的 fsync 次数没有任何 MySQL 计数器统计它。

### 4.3 账目自洽性校验 —— 逐笔精确对上（不是"大致相等"）

压测跑完后直接 `count(*)` 两边的表，与 LoadGen 报的请求数对账。

**MySQL（B 臂）**

| 项 | 值 |
| --- | --- |
| LoadGen 触库请求（阶梯 11 档） | 单热点 4,442（ok 3,894 + warmup 548）+ 摊开 5,189（ok 4,577 + warmup 612）= **9,631** |
| 2026-10-08 订单行 | `SKU-BENCH` 4,443 + `SKU-SPREAD-1..8` 5,189 = **9,632** |
| 其中多出的 1 笔 | 阶梯之前的**冒烟请求**（`quantity=2`，未计入 `ok`） |
| `stock_journal` RESERVE 行（今日） | **9,632** |
| `coupon_hold` HELD 行（今日） | **9,632** |
| `sku_stock.reserved` | `SKU-BENCH` **4,444** = 4,442×1 + 1×2 ✓；`SKU-SPREAD-*` 合计 **5,189** ✓ |
| 订单分片行数 | `trade_order_0_0/0_1/1_0/1_1` = 2,190 / 2,505 / 2,491 / 2,447 = **9,633** |

（9,633 − 9,632 = 1，是 **2026-09-30** 遗留的一笔 `SKU-IPHONE-15`：
`RESERVE 2` → `CANCELLED` → `RELEASE 2`，净占用 0，`reserved = 0` ✓。它在这台库上比本轮压测出现得更早。）

**PG（C 臂）**

| 项 | 值 |
| --- | --- |
| LoadGen 触库请求（阶梯 11 档） | 单热点 **14,363** + 摊开 **19,728** = **34,091** |
| 订单行 | 7,857 + 8,371 + 8,875 + 8,989（四个分片）= **34,092**（含 1 笔冒烟） |
| 四张伴随表 | `stock_journal` / `coupon_hold` / `local_message` / `local_tx_log` 各 **34,092** |
| 换算 | 34,092 × 5 = **170,460** 行 |
| `sku_stock.reserved` | `SKU-BENCH` **14,364** = 14,363 + 1 ✓；`SKU-SPREAD-1..8` 合计 **19,728** ✓ |

**结论**：两臂**每一笔触库请求都恰好留下 1 行订单 + 1 行流水 + 1 行券 + 1 行消息 + 1 行事务日志**，
`reserved` 与请求数**逐笔吻合** —— 没有丢单、没有重复扣减、没有多扣。

> ⚠️ **warmup 是一个真实的账目项，做对账时一定会咬人。**
> `LoadGen` 的 warmup 请求**不计入 `ok`**，但**真的下了单、真的扣了库存**。
> 所以"拿 `ok` 去对库里的行数"必然差出 warmup 那一段：
> MySQL 差 548 + 612 = **1,160 笔**，PG 差 1,521 + 2,096 = **3,617 笔**。
> 这不是数据不一致，是**分母选错了**（初稿正踩了这个坑，§4.1）。
> **正确的分母是 `totalDbTouchingRequests` = `ok` + `warmup`。**

### 4.4 两个坑：仪器是异步的，实例之间是互相抢的

这两条都是本轮**实测撞出来的**，不写下来下一个人一定会重踩。

**(1) `pg_stat_database` 是异步采样，不能当"每笔工作量"的分子。**

按它逐档算 PG 的"行插入 / 笔"，得到 4.63 / 4.97 / 4.87 / 4.99 / 4.97 / 4.99 / 5.00 —— 上下飘 ±4%；
但直接 `count(*)` 出来的真值是 **5.0000**（§4.3）。
MySQL 的 `SHOW GLOBAL STATUS` 是**同步**的，逐档都精确落在 5.0000 / 2.0000。

→ **跨引擎比"每笔 DB 工作量"要用表计数，不要用 `pg_stat_database` 的差分。**
它的采样滞后会让 PG 看起来"活干得更少"。

**(2) 两个应用实例会互相抢 RocketMQ 消息 —— 于是"每笔 5 行"会变成"每笔 4.5 行"。**

`coupon_hold` 那一行是 `CouponNotificationConsumer` **异步**写的（不在本地事务里）。
这是同一个 MySQL 臂、同一档 L4 的三步翻转：

| 条件 | `coupon_hold` / 请求 | `Innodb_rows_inserted` / 请求 |
| --- | --- | --- |
| 只有 MySQL 臂在跑（阶梯那 9 分钟） | 1.0000 | **5.0000** |
| 把 PG 对照臂也起起来 | **0.4973** | **4.4973** |
| 再把 PG 对照臂停掉 | 1.0000 | **5.0000** |

而且**它不是"消费滞后"**：把 PG 臂停掉之后空转 60 秒，缺口**一动不动**（恒定 1,577 行）
—— 那些消息已经被另一个实例消费并 ack 了，不会回来。
最可能的机制是两个实例**共用一个消费组**，队列所有权被劈成两半，于是每个实例只拿到自己约一半的消息。
本轮**只测到了这个现象与 50% 这个量级，没有去核对消费组名与队列分配** ——
登记为"**高度可疑、未最终定位**"。

> **这个解释有一处没闭合，必须写出来**：PG 臂自己那 9 分钟阶梯跑完之后，数出来的券行是
> **34,092 = 1.0000/请求**（§4.3），也就是说那段时间 PG 臂**拿到了 100%**。
> 如果两实例是稳定地 50/50 劈队列，PG 那边应该也只有一半。
> 所以"共用消费组"是**当前证据下最像的解释，不是已证实的机制** ——
> 也可能是"新实例加入时短暂独占队列 + 旧实例随后才被劈半"这类时序效应。
> 要坐实它得去查 RocketMQ 的消费组与队列分配，本轮没做。

→ 后果两条，都要记住：

- **报"每笔 DB 成本"时必须声明当时有几个应用实例在跑**，否则同一个数会在 4.5 和 5.0 之间跳。
- §4.2 的两轮 fsync 测量，因此都是在**"只有自己一个实例"**的条件下做的。

> 旁证一条（只登记，不展开）：自检端点里 `consumers.stock.visibilityViolations = 20,571`，
> 而 `handled = 11,206` —— 事务消息"消费端先看到消息、本地事务尚未提交"这个固有竞态，
> 在本项目的真实发生率**高于消息数本身**（消费端为此退避重试）。

### 4.5 主从复制：延迟实测，以及为什么两个标准延迟指标都在骗人

> 2026-10-08 追加。装置见 `infra/README.md` §十（`hub-mysql-replica`，宿主 3307，
> 基于位点的异步复制）。它不属于 §1~§3 的三个臂，是我在同一台机器上补做的"复制链路"刻画。

**量具**：`bench_probe.pulse` —— 单行、递增计数器的脉动表。写主库后紧轮询副本，
"可见"是精确谓词 `replica.n >= k`。不用"插标记行再找"是因为它需要删除，
而**每一次删除本身就是被复制的写入**，会污染被测对象。

**① 端到端延迟（数据新鲜度）**

| 负载档（并发下单） | 下单 ok QPS | 主库提交 p50 | **副本可见 p50** | 副本可见 p95 | `Seconds_Behind_Source` |
| --- | --- | --- | --- | --- | --- |
| 0（无负载，只有探针） | 0 | 23 ms | **1.84 ms** | 12.3 ms | 0 / 1 |
| 1 | 4.9 | 23 ms | **1.94 ms** | 13.8 ms | 0 / 1 |
| 4 | 38.9 | 25 ms | **1.96 ms** | 10.9 ms | 0 / 1 |
| 8 | 34.7 | 29 ms | **2.13 ms** | 14.3 ms | 0 / 1 |
| 32 | 38.4 | 27 ms | **1.95 ms** | 12.9 ms | 0 / 1 |
| 64 | 40.7 | 25 ms | **2.09 ms** | 15.9 ms | 0 / 1 |

**复制链路本身约 2 ms，从 0 到 64 并发基本不动**；同期"下单总延迟"从 27 ms 涨到 32 ms，
涨的那 5 ms 全在主库**自己的提交成本**上。这与 §4.2 的落盘次数结论一致：
瓶颈在主库的 fsync，不在复制。

**② 但这个结论只有端到端探针拿得到 —— 两个标准指标在这台机器上都测不出来。**

零负载档下，主库位点与副本 `Exec_Source_Log_Pos` 的**字节距离**在 1.0~29.7 KB 之间
以 ~600 ms 周期振荡，换算约 **0.37 秒**落后。而探针说 1.6~3 ms。**两者不可能同时为真。**

排查顺序：

1. **先排除"有没有第二个写者"**：把 binlog 切到新文件后复现同一条件，
   窗口 506,065 字节 / 1406 个事件，`Table_map` **只有探针表一张**，每笔约 360 字节
   → 29.7 KB ≈ 26 笔。**没有第二个写者。**
2. **两个量放进同一个探针里同测**（同一次事务）：数据可见 p50 = **3.0 ms**，
   位点上报 p50 = **305.6 ms**，比值 **~100×**。
3. **前置断言（决定性）**：探针间隔约 13 ms，若副本真落后 300 ms，
   写入**之前**读到的值该是 `k-23` 而不是 `k-1`。实测 **120/120 次全部是 `k-1`**。
4. **改节奏看它跟不跟**：探针周期 13 / 43 / 113 ms（变 8.7 倍），位点上报滞后
   **305.6 / 305.5 / 305.4 ms** —— 纹丝不动。是**固定时间窗上报**，不是按事务数攒批。
   这也解释了"振荡"：它是 5 Hz 采样与 305 ms 上报周期的**混叠**
   （周期 13 ms 时覆盖约 23 笔 ≈ 9 KB；周期 113 ms 时约 2.7 笔 ≈ 1 KB，正好等于观察到的最小值）。
5. **一个被证伪的假设**：我原以为是并行回放的位点批处理，把 `replica_parallel_workers`
   从 4 改成 1 重测 —— 距离几乎不变（9.4 KB vs 8.3 KB）。**假设不成立**，随即恢复默认。

**③ 一条方法论上的边界（和 §4.4 同族）**

跑阶梯的那段时间，主库上另有一个**与本实验无关的延迟写者**：实测 09:56:30–09:57:55
主库以约 18 KB/s 持续写入（6 秒增量 +110,266 字节 binlog、+259 行更新、+88 行插入），
**零负载档也一样**。形态与延迟关单相符（`order.timeout-delay-level: 16` = 30 分钟），
但我在它**停止之后**才去采逐表增量，**活跃窗口里没采到样本** —— 所以那是量的匹配，
不是逐语句证据。

它的价值在于提醒一件事：**"主库空闲"在本机不自动成立**。
任何把"位点差"当作延迟指标的做法，必须先证明窗口内没有别的写者 —— 这也正是
`replica-verify.ps1` 必须用**静默窗口**（比较窗口两端位点相同）才肯下结论的原因。

---

## 5. 诚实边界

1. **本轮未做超卖专项断言。** 本轮的装置是**阶梯加压**（固定并发跑 15 秒），
   它产出的是"QPS 与延迟"，**不产出超卖结论**。超卖要的是另一套装置 ——
   `E:\Projects\_tmp\bench\oversell.ps1`（并发 N 抢 M 件，成功数必须**恰等于** M）。
   本文能说的是"失败请求 0 笔 + 库存账逐笔自洽（§4.3）"，**不能说"验证了不超卖"**。
2. **这是单机、所有服务同宿主的相对刻画，不是生产容量。**
   应用、DB、broker、Redis 抢同一份 CPU 与同一块盘。它回答"瓶颈在哪、账平不平、两个引擎差多少"，
   不回答"线上能扛多少"。
3. **B、C 是容器形态，A 是本机进程形态 —— A 与 C 的 35% 差异（104 vs 141）不能归因于形态。**
   两次测量相隔 10 天（09-28 / 10-08），机器状态、后台进程都不同。
   本文里**唯一用于归因的对照是 B vs C**（同一天、同一形态、同一份镜像）。
4. **MySQL 侧的计数器口径与 PG 不同，不能合成一列**
   - PG 是**库级**（`pg_stat_database WHERE datname='agenthub'`）；
     MySQL 只能是**服务器级**（`SHOW GLOBAL STATUS`，MySQL 没有等价的分库语句计数器）。
     本机 MySQL 上只有 `tradehub` 一个忙库，所以 delta 仍可归因，但**量纲不同**。
   - **MySQL 8.4 移除了 `Innodb_deadlocks`**（`SHOW GLOBAL STATUS` 里 `*deadlock*` 一个都没有）。
     本报告改用 `Innodb_row_lock_waits`，**它不是 PG `deadlocks` 的等价物** ——
     行锁等待包含"等过但没死锁"的情况。两边的数**必须分列报**。
   - **`Com_commit`（MySQL）与 `xact_commit`（PG）更不是一回事**：前者只数显式 `COMMIT`，
     后者数所有已提交事务。实测 **1.000 vs 8.27 / 8.31**。
     初稿拿它当"每单事务数"去乘 fsync 系数，是本报告最大的一次口径事故（§4.2 已改为实测）。
   - 与上一条相关：**MySQL 的 binlog fsync 没有任何计数器统计**，
     所以 §4.2 里 MySQL 的落盘次数只能算**下界**。
5. **MySQL 的 42 QPS 是"未调优的默认形态"的数字。**
   `innodb_flush_log_at_trx_commit`、`sync_binlog`、JDBC 事务粒度任一改动都能显著提高，
   但那已经不是同一个对照条件，也不能和 PG 的默认形态并列。
6. **`reserved` 在压测窗口内只增不减，这是刻意的**：全库只有 1 行 `RELEASE`
   （还是 2026-09-30 那笔），说明关单延迟远长于压测时长。
   所以 `reserved` 就等于"成功下单数 × 数量"，这正是 §4.3 拿它做对账的前提。
7. **摊开的收益在容器形态下明显低于本机**（2.10× / 1.83× vs 4.31×）——
   说明容器形态下有另一个上限（很可能是每容器的 CPU 配额或 vdisk 的 fsync 吞吐）在起作用。
   **本轮没有定位到那一条**，只登记现象。
8. **§4.5 的主从是"单副本、同宿主、基于位点、未开 GTID"的形态。**
   它回答"复制链路本身的延迟是多少"，**不回答**高可用（主库挂了副本不会顶上）、
   也不反映跨机网络下的延迟。**真分库仍未做**——4 张分片表仍在同一个物理数据源上，
   代价明写在 `ShardingDataSourceConfiguration` 的类注释里（跨库写会破坏单连接事务边界，
   本地消息表退化）。

---

## 6. 复现命令

```powershell
# ① 起 MySQL 臂（compose 自带的那个容器，端口 8081）
docker compose -f E:\Projects\infra\docker-compose.yml -f E:\Projects\infra\docker-compose.app.yml up -d tradehub

# ② 种压测库存（500 万/个，避免测成"库存不足"的 QPS）
docker exec hub-mysql mysql -uroot -phub123456 -e "USE tradehub;
  DELETE FROM sku_stock WHERE sku_id IN ('SKU-BENCH','SKU-SPREAD-1',…);
  INSERT INTO sku_stock (sku_id,total,reserved) VALUES ('SKU-BENCH',5000000,0),(…);"

# ③ 阶梯（单热点 / 摊开各一次）；库侧统计由 mystat.ps1 采集
powershell -NoProfile -ExecutionPolicy Bypass -File E:\Projects\_tmp\bench\bench-ladder-mysql.ps1 `
  -Port 8081 -Pool 8 -Tag mysql-pool8 -Sec 15 -Warmup 2

# ④ PG 对照臂：同一镜像，只换 storage.url 与独立 schema
docker run -d --name hub-tradehub-pgarm --network hub-infra_default -p 8082:8081 `
  -e TRADEHUB_STORAGE_URL='jdbc:postgresql://postgres:5432/agenthub' `
  -e TRADEHUB_STORAGE_SCHEMA=tradehub_pgarm … tradehub-app:1.0.0
```

产物：
- `E:\Projects\_tmp\bench\out-mysql\console-mysql-pool8.log`（单热点，MySQL）
- `E:\Projects\_tmp\bench\out-mysql\console-mysql-pool8spread.log`（摊开，MySQL）
- `E:\Projects\_tmp\bench\out-pgarm\console-pgarm-pool8.log`（单热点，PG 容器）
- `E:\Projects\_tmp\bench\out-pgarm\console-pgarm-pool8spread.log`（摊开，PG 容器）
- 每档的原始 JSON 在同目录 `*.json` / `levels-*.jsonl`

### 6.1 §4.2 / §4.3 / §4.4 的复现命令（本报告新增的那几节）

```powershell
# ① fsync 探针：采"跑前 / 跑后"两个点，直接读两边的 fsync 计数器
powershell -File E:\Projects\_tmp\bench\fsync-probe.ps1 -Engine mysql -Port 8081 -Level 4 -Sec 15 -Warmup 2 -Tag mysql-L4
powershell -File E:\Projects\_tmp\bench\fsync-probe.ps1 -Engine pg    -Port 8082 -Level 4 -Sec 15 -Warmup 2 -Tag pg-L4
# 静默基线（把 -QuietSec 20 打开、不跑负载），用来证明增量可归因
powershell -File E:\Projects\_tmp\bench\fsync-probe.ps1 -Engine mysql -QuietSec 20 -Tag quiet-mysql
powershell -File E:\Projects\_tmp\bench\fsync-probe.ps1 -Engine pg    -QuietSec 20 -Tag quiet-pg

# ② 单实例对照（§4.4(2) 那三步翻转）：先只留一个臂，测完再换
docker stop  hub-tradehub-pgarm    # 只留 MySQL 臂
powershell -File E:\Projects\_tmp\bench\_q-solo.ps1        # 表计数 + L4 + fsync，验"5.0000 行/请求"
docker start hub-tradehub-pgarm
docker stop  hub-tradehub          # 只留 PG 臂
powershell -File E:\Projects\_tmp\bench\_q-solo-pg2.ps1    # 验 PG 侧"5.0000 行/请求 + ~2.2 次 WAL fsync"
docker start hub-tradehub
```

新增产物（同上目录）：
- `out-fsync\console-fsync.log` —— 每轮一行：请求数、各 fsync 计数器增量、每笔换算值
- `out-fsync\fsync-*.json` —— 每轮完整的 before/after 增量
- `_q-cnt.txt` / `_q-solo.txt` / `_q-solo-pg2.txt` —— §4.3 与 §4.4 的表计数对账原始记录

> 两个臂的 L4 档都是「15 秒 + 2 秒 warmup」。**注意**：跑 §4.2 的 fsync 对比时必须让
> 目标臂独占消费组（把另一个臂停掉），否则券行会掉到 0.5/请求，DB 写入量就不是同一个条件了（§4.4(2)）。

### 6.2 §4.5（主从复制）的复现命令

```powershell
# ① 起副本 + 灌快照 + 建链路（脚本自己会证明：两个线程 Yes + 主库写一行、副本看得见）
docker compose -f E:\Projects\infra\docker-compose.replica.yml up -d
powershell -NoProfile -ExecutionPolicy Bypass -File E:\Projects\infra\replica-init.ps1

# ② 一致性核验：排序规则审计 + 静默窗口行数对拍 + 位点 + 延迟采样
powershell -NoProfile -ExecutionPolicy Bypass -File E:\Projects\infra\replica-verify.ps1 -LagSamples 5

# ③ 延迟阶梯：0/1/4/8/32/64 并发，每档 12 秒，同时采探针延迟与位点距离
$py = "C:\Users\z'z'z'x'x'x\.workbuddy\binaries\python\envs\default\Scripts\python.exe"
& $py E:\Projects\_tmp\bench\repl-lag-bench.py --levels 0,1,4,8,32,64 --duration 12 `
      --out E:\Projects\_tmp\bench\out-repllag\lag-mysql-L0-64.json

# ④ 关键对照：同一次事务上同时测"数据可见"与"位点上报"（§4.5 ② 的决定性证据）
& $py E:\Projects\_tmp\bench\_lag-dual.py 40 0      # 探针周期 ~13 ms
& $py E:\Projects\_tmp\bench\_lag-dual.py 40 30     # 探针周期 ~43 ms
& $py E:\Projects\_tmp\bench\_lag-dual.py 40 100    # 探针周期 ~113 ms
```

产物（`E:\Projects\_tmp\bench\out-repllag\`）：
- `lag-mysql-L0-64.json` —— 六档完整结果（探针原始值、位点采样序列、每档 drain 时间）
- `window-L0.json` / `mts1-L0.json` / `mts4-L0.json` —— 干净窗口、单线程回放、并行回放三个对照

> ⚠️ 跑之前先确认主库上没有别的写者：`SHOW BINARY LOG STATUS` 隔 6 秒读两次，
> 位点不变才说明是干净窗口。本机实测会有**延迟关单**成批写入（见 §4.5 ③）。
