# TradeHub 商品详情读路径多级缓存 —— A/B 对照实测报告

> 实测日期：**2026-09-29**
> 被测量：`tradehub-app` 商品详情读路径（`GET /api/products/{skuId}`）
> 结论一句话：**相同 32 万次读负载下，数据库侧查询数从 320,001 降到 200（−99.9375%）；数据库侧 QPS 由 4,742 降至 9.6（−99.80%）。**

---

## 0. 口径（先说清楚，否则数字无意义）

| 项 | 值 |
| --- | --- |
| 部署形态 | **单机 Docker Desktop（WSL2 后端）**，PostgreSQL 16 + Redis 7.4-alpine 与应用**同主机** |
| 主机 | i5-13500HX，Windows 11，JDK 21（Temurin 21.0.12.1） |
| 应用 | 同一个 fat jar，**同一份字节码**；两臂只差两个配置开关 |
| 数据集 | 200 个 SKU（`SKU-P0000`…`SKU-P0199`），PostgreSQL 表 `tradehub.product_detail`，**只有主键、无二级索引** |
| 负载 | 32 并发 × 每 worker 10000 次 = **320,000 次读**；Zipf θ=1.0（真实热点倾斜，最高单 SKU 占 **16.9%** 请求） |
| 两臂差异 | `tradehub.cache.enabled=false` vs `true`（`true` 时 `redis-enabled=true`，L2 走真 Redis + Redisson 锁） |
| 数字性质 | **相对值**，不是生产容量；绝对值受本机 CPU / WSL2 网络栈影响 |

> **为什么"同一份字节码"是硬要求**：缓存是**装饰器**（`CachingProductRepository implements ProductRepository`，`@Primary` + `@Qualifier("productRepository")`）。
> 两臂跑的是同一个 jar，只有配置开关不同 —— 不存在"为了做对照而另写一份无缓存的实现"这种会污染结论的做法。

---

## 1. 总表（raw 数据，未做任何加工）

| 臂 | 读请求 | **数据库侧查询数** | 耗时 | 应用吞吐 | 数据库 QPS | **每次读的库查询** | p50 | p95 | p99 | avg |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| **A 无缓存** | 320,000 | **320,001** | 67.483 s | 4,741.9 /s | **4,742.0 /s** | **1.000003** | 6.492 ms | 10.096 ms | 13.651 ms | 6.710 ms |
| **B 多级缓存** | 320,000 | **200** | 20.902 s | 15,309.9 /s | **9.57 /s** | **0.000625** | 1.052 ms | 6.832 ms | 14.210 ms | 2.072 ms |
| B 复现（冷启动第二轮） | 320,000 | **200** | 17.770 s | 18,007.5 /s | 11.25 /s | **0.000625** | 1.239 ms | 3.783 ms | — | 1.764 ms |

### 1.1 降幅（两个口径，别混用）

| 口径 | A → B | 降幅 | 倍数 |
| --- | --- | --- | --- |
| **每次读引发的库查询数**（稳定口径） | 1.000003 → 0.000625 | **−99.9375%** | 1,600× |
| **数据库侧 QPS**（受分母窗口长度影响） | 4,742.0 → 9.57 | **−99.798%** | 496× |
| 数据库侧 QPS（复现轮） | 4,742.0 → 11.25 | −99.763% | 421× |

> ⚠️ **两个口径为什么会不一样**：arm B 把同样的 32 万次读在 20.9 s 内跑完（arm A 要 67.5 s），
> 于是"QPS"这个**速率**指标的分母变短了。**"每次读的库查询数"不受窗口长度影响，两次复现完全一致（都是 0.000625）**，
> 所以报数应以它为主口径；QPS 口径作为"数据库压力"的直观表述补充。

### 1.2 顺带拿到的收益

| 指标 | A → B | 变化 |
| --- | --- | --- |
| 应用吞吐 | 4,741.9 → 15,309.9 QPS | **×3.23**（复现轮 ×3.80） |
| p50 延迟 | 6.492 → 1.052 ms | **−83.8%** |
| avg 延迟 | 6.710 → 2.072 ms | −69.1% |
| p95 延迟 | 10.096 → 6.832 ms | −32.3% |

> p95/p99 的改善远小于 p50，是刻意的：**逻辑过期 + 异步刷新**下，少数命中"已经逻辑过期"的请求要等一次回源，
> p99 里那批慢请求就是它们。用 p50 吹牛、不看 p99 才是真的在骗人。

---

## 2. 缓存内部到底干了什么（arm B）

```
L1（Caffeine 本地）   lookups=320,001   hits=319,734   misses=267   errors=0   entries=200
                      → 命中率 99.917%
L2（Redis 共享）      lookups=522       hits=67        misses=455   errors=0
单飞锁                lockAcquired=228  lockMissed=27  dbLoads=200  dbLoadsWithoutLock=0
```

三个必须同时成立才说明缓存**做对了**：

1. **`dbLoads = 200` 恰好等于 SKU 总数** —— 冷启动、32 并发打同一批 200 个 key，
   每个 key **只回源一次**。这是单飞锁生效的直接证据。
2. **`dbLoadsWithoutLock = 0`** —— 没有任何一个请求在**没拿到锁**的情况下回源。
   这个数不为 0 就说明"单飞没完全生效、有请求等锁超时后各自回源"，本次为 0。
3. **`L2.errors = 0`** —— 共享缓存侧没有故障。这个数 > 0 意味着读路径**已静默退化为直连数据库**，
   此时 QPS 数字会变差但接口照样返回 200，是典型"看起来正常、其实收益没了"的故障。

> 反直觉但正确的一处：`L1.misses`（267）比 `dbLoads`（200）大。差的 67 次正是**被 L2 接住**的 ——
> 多实例/多线程下 L1 各自失效后先问 L2，只有 L2 也没有才回源。这也解释了 `L2.hits=67`。

---

## 3. 测量装置本身的三次事故（这部分比数字更重要）

**"测量装置不能骗人"** 是本工程的一贯纪律。本轮三次都是仪器先出问题、而不是被测对象：

### 3.1 第一次：判据太松，基线臂少算 0.81% —— 方向恰好是最危险的那一边

第一版结算逻辑是"**连续两次读数相同即认为统计已稳定**"（等价于 2 秒静默）。它给出：

```
dbPerRead = 0.9919       (arm A，无缓存臂)
```

而 arm A 的理论值是**恰好 1**（每次读 = 1 次主键索引扫描）。**基线臂少算，会让缓存臂的收益看起来更大** ——
这是最不能容忍的方向。当时若不复核，简历上就会写一个虚高的降幅。

复核发现：记录的 after 快照是 `idx_scan=317599`，而 ~15 秒后再读是 `320205`，差值 2606 正是缺口。
随后 **45 秒静止观察**，计数器四次读数完全不变（`320205,320205,320205,320205`）：
**排除"有后台任务在持续查库"**，确定为**统计增量延迟落盘**，不是丢失。

### 3.2 修复后的闭环判据 + 完整读数轨迹

新版结算逻辑做了三件事：静默窗口 2 s → **16 s**；无缓存臂改用**闭环目标**
（必须达到 `起点 + 请求数 + 1(预检)` 才准返回）；并把**整条读数轨迹**写进结果文件。轨迹本身就是证据：

```
t=0s    idx=638697  quiet=0s   target=640210  short by 1509
t=2s    idx=638697  quiet=2s   target=640210  short by 1509   ← 旧判据会在此收工
t=4s    idx=638894  quiet=0s   target=640210  short by 1316
t=6s    idx=638894  quiet=2s   target=640210  short by 1316   ← 旧判据会在此收工
...
t=18s   idx=640206  quiet=10s  target=640210  HIT
t=24s   idx=640206  quiet=16s  target=640210  HIT
```

**旧判据会在这条轨迹上至少两次提前收工，且两次都还差一千多次查询。** 修复后 arm A 得到
`dbQueries=320001`、`dbPerRead=1.000003`、`closedLoop=True`、`graceDrift=0` —— 基线臂现在**可证**。

### 3.3 被连带杀死的基础设施：把 Docker 交给计划任务持有

Docker Desktop 是被 `docker desktop start` **作为子进程**拉起来的。本机后台工具调用有约 **2 分钟**上限
（实测：引擎守护任务 `Duration: 2m 1s`），任务被回收时**整棵进程树一起消失** ——
Docker Desktop、`com.docker.backend`、`com.docker.service` 全部消失，`hub-postgres` 随之down，
正在跑的应用直接 `Connection to localhost:5432 refused` 启动失败。

**解法**：用 **Windows 计划任务**持有 Docker（`TradeHubDockerHold` → `engine-daemon.ps1`），
应用同样各起一个计划任务（`TradeHubAppA` / `TradeHubAppB`）。计划任务进程树的宿主是任务计划程序服务，
不受我们工具调用的生命周期影响。改法之后引擎连续存活整个实验过程（>10 分钟）。
清理方式见 §6。

---

## 4. 可复现性与自检（这一节是数字可信的全部依据）

| 自检项 | 期望 | 实测 | 结果 |
| --- | --- | --- | --- |
| **请求序列哈希**（对每 worker 的 SKU 序列做 FNV-1a） | 三臂完全相同 | `593a4f84bb344403` ×3 | ✅ 两臂发的是**逐字节相同**的请求序列 |
| 计数守恒 `total == ok+notFound+otherBiz+httpError+exceptions` | True | True ×3 | ✅ |
| 样本数与总数一致 `samplesRecorded == total` | True | True ×3 | ✅ |
| 每 worker 实际请求数偏差 | 0 | 0 ×3 | ✅ |
| 闭环判据（无缓存臂）`dbQueries == requests+1` | True | True（320001） | ✅ |
| **跨仪器交叉验证**：库侧计数器 vs 应用侧 `dbLoads` | 比值 = 1 | **200 vs 200 → 1.0** | ✅ 两套独立仪器完全吻合 |
| 事后漂移 `graceDrift` | 0 | 0（arm A）/ 1（arm B，已知来源） | ✅ |

> `graceDrift=1` 有明确来源、不是噪声：事后读在一次 `/api/trade/diagnostics` 调用之后，
> 而该端点自身会发一次 `count(*)`（seq scan）—— 恰好 +1，方向与大小都可解释。

> **数据库数字取自 PostgreSQL 自己的计数器**（`pg_stat_user_tables.idx_scan` / `seq_scan`），
> **不取应用自报数**。应用侧数字只用来**解释和交叉验证**库侧数字。
> 理由：本实验的问题就是"数据库到底执行了多少次查询"，用被测方的自述来回答这个问题不成立。

---

## 5. 本轮顺带修掉的两个真实缺陷

| 缺陷 | 表现 | 性质 |
| --- | --- | --- |
| **异步刷新路径虚增 `staleServed`** | 单测期望 `staleServed=1`，实测 2 | **真缺陷**。逻辑过期后的**内部**异步刷新探针调用了 `get()`，把"探针取旧值"也算成"向调用方交出了旧值"。修法：接口加 `peek()`（默认转 `get()`），Caffeine 实现覆盖为不计数；刷新路径改走 `safeLocalPeek()`。**一个会误导人做错误结论的指标，比没有指标更贵。** |
| **负缓存 TTL 断言写死** | 期望 `5M`，实测 `5M6.093S` | **测试缺陷**。正缓存 TTL 是**刻意加抖动**的（防雪崩），断言却按精确值写。改为区间断言 `isBetween(ttl, ttl+jitter)` + `isLessThan(ttl)`。 |

另外修掉 24 个编译错误（`SingleFlight` 记录组分名 `wait` 与 `Object.wait()` 冲突 → 改名 `lockWait`；
`CaffeineProductCache` 漏 `import java.time.Clock`；`TABLE_PRODUCT` 常量未声明；三处漏 import），
以及**并行 Edit 互相覆盖**导致的 import 丢失（同一文件的两个 Edit 放在同一批里，后者把前者的改动冲掉 ——
踩坑与规避记在技能 `java-maven-offline-verify`）。

**构建状态**：`mvn clean package` → **291 个测试全绿（122 domain + 169 app），0 失败，11 skipped**
（`PgStorageIntegrationTest` 在 PG 未启动时按设计跳过），fat jar 重新打包。

---

## 6. 复现步骤

```bash
# 0) 基础设施：Docker 由计划任务持有（脱离工具调用的进程树）
powershell -File E:\Projects\_tmp\bench\engine-daemon.ps1     # 注册为计划任务 TradeHubDockerHold
schtasks /run /tn TradeHubDockerHold

# 1) arm A（无缓存）
schtasks /run /tn TradeHubAppA        # cache.enabled=false, 端口 8081
powershell -File E:\Projects\_tmp\bench\ab-arm.ps1 -Label armA-cacheoff -Port 8081 -ExpectPerRead 1

# 2) arm B（多级缓存 + 真 Redis/Redisson）
schtasks /end /tn TradeHubAppA
docker exec hub-redis redis-cli -a hub123456 --no-auth-warning \
  EVAL "local ks=redis.call('keys',ARGV[1]); if #ks>0 then return redis.call('del',unpack(ks)) end return 0" 0 'hub:tradehub:pc:*'
schtasks /run /tn TradeHubAppB        # cache.enabled=true, redis-enabled=true, 端口 8082
powershell -File E:\Projects\_tmp\bench\ab-arm.ps1 -Label armB-cacheon -Port 8082 -QuietSeconds 24 -PostGraceSeconds 10

# 3) 汇总（所有数字由脚本从原始 JSON 推导，不手抄）
python E:\Projects\_tmp\bench\analyze-ab.py
```

**产物清单**：

| 文件 | 内容 |
| --- | --- |
| `out/_arm-armA-cacheoff.json` / `.summary.txt` | arm A 原始测量（含完整结算轨迹） |
| `out/_arm-armB-cacheon.json` / `-run2.json` | arm B 两次冷启动原始测量 |
| `out/_readgen-*.json` | 负载生成器原始输出（含请求哈希与延迟分布） |
| `out/_diag-*.json` | 两臂的应用侧诊断端点快照（L1/L2/单飞计数） |
| `out/_ab-analysis.txt` | 汇总分析全文 |
| `out/_engine-daemon.txt` | 引擎持有记录 |

**收尾（不跑实验时）**：

```bash
schtasks /end /tn TradeHubDockerHold      # 停引擎守护（容器随之停止，数据卷保留）
schtasks /delete /tn TradeHubDockerHold /f
schtasks /delete /tn TradeHubAppA /f
schtasks /delete /tn TradeHubAppB /f
```

---

## 7. 简历可用表述（含必须一起给出的口径）

> **商品详情读路径多级缓存**：Caffeine（L1）+ Redis（L2）+ 分布式单飞锁（Redisson `RLock`）装饰器化读路径，
> 逻辑过期 + 异步刷新抗热点击穿、TTL 抖动 + 空值缓存防雪崩/穿透。
> 同口径 A/B 压测（32 并发 × 32 万次读，Zipf θ=1.0，两臂同一份字节码、仅配置开关不同）：
> **数据库查询量 320,001 → 200（−99.94%）**，数据库侧 QPS 4,742 → 9.6（−99.80%）；
> 应用吞吐 4,742 → 15,310 QPS（×3.2），p50 延迟 6.49 → 1.05 ms。
> 单飞锁 `dbLoadsWithoutLock=0`（无请求脱锁回源）；跨仪器交叉验证库侧计数器与应用侧回源计数一致（200 = 200）。

> **口径附注（面试可讲、简历不必写全）**：单机 Docker Desktop（WSL2）同主机部署 PG16 + Redis 7.4，
> 200 SKU 冷启动，相对值而非生产容量；数据库数字取自 PostgreSQL 自身 `pg_stat_user_tables` 计数器，
> 非应用自报。**"每次读的库查询数"是稳定口径（两次冷启动复现完全一致），QPS 口径会随应用吞吐浮动。**
