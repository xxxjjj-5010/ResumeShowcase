# AgentHub · 真 Redis 联调证据（任务 #26）

> 生成时间：2026-09-27 17:18:30   ｜   脚本：`E:\Projects\_tmp\verify26-all.sh`
> 开关：`AGENTHUB_REDIS_ENABLED=true`（18080/18081）vs `false`（18082/18083，对照组）

四件事分别对应简历里的四条 Redis 能力：**语义缓存 / 跨租户隔离 / Token 配额 / 限流**。
每条结论后面都跟着原始输出，不是复述。

---

## 0. 前置检查

```
Redis PING = PONG
Redis DBSIZE = 20
port 18080 /actuator/health = 200
port 18081 /actuator/health = 200
port 18082 /actuator/health = 200
port 18083 /actuator/health = 200
```

## 1 · 2. 语义缓存命中 与 跨租户隔离

为了让"第一次未命中 / 第二次命中"这个对照成立，先清空缓存（`DELETE /api/cache`）：

```
DELETE /api/cache -> {"code":"0","message":"success","data":"语义缓存已清空","traceId":"36f44bf6-4ebd-43e9-8d73-c71280d8c10f","timestamp":1790500698949,"success":true}
```

同一个问题问两次（tenant-a / u1）：

```
--- 第 1 次（应未命中，走完整 ReAct：rounds/steps > 0）---
{"code":"0","message":"success","data":{"sessionId":"cache-e2e-1790500698","answer":"根据企业知识库检索结果：\n1. 【差旅报销制度】员工出差前需在系统提交出差申请并获批。交通费按实际发生额报销，市内交通单日上限 100 元。住宿费按城市分级：一线城市 600 元每晚，其他城市 400 元每晚。报销需在出差结束后 15 个工作日内提交，超期需部门负责人额外审批。发票须为增值税普通发票或专用发票。\n\n以上内容来自知识库原文，如需具体条款请告知文档名称。","reason":"FINAL_ANSWER","rounds":2,"steps":1,"observationTruncated":false,"elapsedMillis":4,"cacheHit":false,"cacheSimilarity":0.0,"traceId":null},"traceId":"9ee15356-83d5-4596-ac26-cfdcb9f75c14","timestamp":1790500699027,"success":true}
[elapsed=0.025011s http=200]
--- 第 2 次（应命中缓存，rounds/steps 归零）---
{"code":"0","message":"success","data":{"sessionId":"cache-e2e-1790500698","answer":"根据企业知识库检索结果：\n1. 【差旅报销制度】员工出差前需在系统提交出差申请并获批。交通费按实际发生额报销，市内交通单日上限 100 元。住宿费按城市分级：一线城市 600 元每晚，其他城市 400 元每晚。报销需在出差结束后 15 个工作日内提交，超期需部门负责人额外审批。发票须为增值税普通发票或专用发票。\n\n以上内容来自知识库原文，如需具体条款请告知文档名称。","reason":"FINAL_ANSWER","rounds":0,"steps":0,"observationTruncated":false,"elapsedMillis":1,"cacheHit":true,"cacheSimilarity":1.0,"traceId":null},"traceId":"07fa87d8-4fe2-4581-a7d1-366bf1a4ed2c","timestamp":1790500699102,"success":true}
[elapsed=0.012947s http=200]
```

换一个租户（tenant-b），问题**逐字相同**：

```
{"code":"0","message":"success","data":{"sessionId":"cache-e2e-1790500698-b","answer":"根据企业知识库检索结果：\n1. 【差旅报销制度】本公司差旅报销标准：交通费凭票据实报实销。住宿费统一上限 350 元每晚，不分城市等级。出差补贴按天计发，每天 80 元。报销周期为每月 25 日前提交上月单据。\n\n以上内容来自知识库原文，如需具体条款请告知文档名称。","reason":"FINAL_ANSWER","rounds":2,"steps":1,"observationTruncated":false,"elapsedMillis":2,"cacheHit":false,"cacheSimilarity":0.0,"traceId":null},"traceId":"ddd96e10-b7b1-4409-9895-e750dc5b4fae","timestamp":1790500699223,"success":true}
[elapsed=0.021780s http=200]
```

缓存计数器：

```
{"code":"0","message":"success","data":{"enabled":true,"similarityThreshold":0.85,"maxEntriesPerScope":128,"ttlSeconds":86400,"corpusVersion":"v2","lookups":3,"hits":1,"misses":2,"hitRate":"0.3333","guardRejections":0,"similarityRejections":2,"stores":2,"expired":0,"evicted":0},"traceId":"0369678e-3368-4cf4-a585-5d6c2199f73e","timestamp":1790500699336,"success":true}```

**为什么跨租户这条是重点**：两个租户问的是同一句话，
哈希替身算出来的相似度**恒为 1.0** —— 阈值那一路拦不住它（0.85 也会放过）。
能拦住它的只有 scope 隔离。所以这条测试不是在测检索质量，是在测数据边界。

## 3. Token 配额：键里带窗口起点，且与 30 天窗口纪元对齐

```
key        = hub:quota:tenant-a:u1:1788480000000
窗口起点(ms) = 1788480000000
窗口起点(s)  = 1788480000
TTL(s)      = 571300
起点 % 30天(s) = 0   (0 = 纪元对齐)
当前值       = 1790

```

## 4. 限流跨实例对照：同一 40 并发，Redis 模式 vs 进程内模式

桶容量 20、补充速率 5/s（都来自 `application.yml` 的 `agenthub.quota.rate-limit`）。

| 模式 | 端口 | 放行 200 | 被限 429 | 合计 |
| --- | --- | --- | --- | --- |
| **Redis（共享一份桶）** | 18080 + 18081 | **23** | 17 | 0 |
| 进程内（各持一份桶） | 18082 + 18083 | 40 | 0 | 0 |

两行的「合计」都必须是 **40**（端口数 2 × 每端口并发 20）——
脚本对这一点做了自检，不等就在 stderr 上报警、并把本组数字标为不可信。
这条自检是被一次真实的翻车逼出来的：结果文件名是确定性的，
复用固定目录时上一轮还在飞行的请求会追加进这一轮的同名文件，
"40 个并发"被统计成 80 个，而**表面数字看着依然合理**（放行 46 / 被限 34）。

压测刚结束瞬间桶的物理状态：

```
HGETALL hub:rl:tenant-rl:same-user = tokens	0.19000000000000083 ts	1790500703121 
TTL = 2 秒（桶的 TTL 就是补满所需时间 20/5=4s，补满即等价于不存在）
```

**结论**：Redis 模式下两个实例抢同一份桶，放行量 ≈ 容量；
进程内模式下两实例各扣各的，放行量翻倍 —— 限流在多副本部署下等于失效，
而且不报任何错，只会「看起来没生效」。这正是 `agenthub.redis.enabled` 这个开关存在的理由。

## 5. Redis 里的真实键（物理证据）

```
--- hub:sc* 语义缓存 ---
hub:sc:tenant-b@v2
hub:sc:tenant-a@v2
hub:sc:tenant-rl@v2
hub:sc:scopes
--- hub:quota* 配额 ---
hub:quota:tenant-redis2:same-user:1788480000000
hub:quota:tenant-a:u1:1788480000000
hub:quota:tenant-a:u9:1788480000000
hub:quota:tenant-c:burst-user:1788480000000
hub:quota:tenant-b:u1:1788480000000
hub:quota:tenant-redis:same-user:1788480000000
hub:quota:tenant-rl:same-user:1788480000000
--- hub:rl* 限流桶 ---

--- hub:mem* 会话记忆 ---
hub:mem:tenant-b/sess-b
hub:mem:tenant-a/mem-e2e
hub:mem:tenant-redis2/dual-redis2
hub:mem:tenant-b/cache-e2e-1790500698-b
hub:mem:tenant-b/cache-e2e-1790500555-b
hub:mem:tenant-a/sess-a
hub:mem:tenant-a/cache-e2e-1790500698
hub:mem:tenant-c/burst
hub:mem:tenant-redis/dual-redis
hub:mem:tenant-rl/dual-rl
hub:mem:tenant-a/cache-e2e-1790500555
--- DBSIZE = 22
```

两点说明，免得把正常现象读成故障：

1. `hub:rl*` 这里**是空的，而且本来就该是空的**。桶的 TTL 被刻意钉在
   "补满这个桶需要多久"（20 / 5 = 4 秒），补满之后桶等价于不存在，
   于是 Redis 自己把它回收了。好处是空闲用户不会在 Redis 里留下无限多的桶键；
   代价是**读空是正常现象**，要观察桶的中间态必须像 §4 那样紧接着压测之后 dump。
2. `hub:sc*` 里除了本次的 `tenant-a` / `tenant-b`，还留着前几轮验证的 scope 键 ——
   `sc:scopes` 是"哪些 scope 被用过"的登记表，DELETE 清空时按它逐键删。

---

## 6. 结论

| 简历条目 | 结论 | 关键证据 |
| --- | --- | --- |
| Redis —— 语义缓存 | ✅ 真 Redis 联调通过 | 第 2 次提问 `cacheHit=true`、`rounds=0`；键 `hub:sc:tenant-a@v2` |
| Redis —— 跨租户隔离 | ✅ | tenant-b 逐字同问拿到自己的答案，键按 scope 分开 |
| Redis —— Token 配额 | ✅ | 键尾带窗口起点，起点 % 30 天 = 0（纪元对齐）；TTL 是「距窗口结束」而非固定续期 |
| Redis —— 限流 | ✅ | 40 并发打容量 20 的桶：Redis 模式放行 ≈ 容量，进程内模式放行翻倍 |
| Redis —— 会话记忆 | ✅ | 见 §7（跨进程重启仍在） |

自动化回归：`RedisBackedComponentsTest` 17 个用例（4 个 Nested 类）
在真 Redis 上 17/17 通过；Redis 不可达时报 **`Tests run: 17, Skipped: 17`** 而不是失败，
所以「没有中间件也能跑测试」这条铁律没有被破坏。
（这条"跳过要看得见"的保证在第一次实现时其实是假的 —— 见 §9.2，已修。）

---

## 7. 会话记忆：跨实例 + 跨进程重启仍在

这一节比 §1 更硬：不是"重启后看一眼还在"，而是
**由 A 实例写入的历史，被一个全新的 JVM（B 实例）读出来并继续追加**。

会话 `rst-1790500927`、租户 `tenant-b`，Redis 键 `hub:mem:tenant-b/rst-1790500927`：

| 步骤 | 写入者 | 问题 | cacheHit | 事后 window 长度 |
| --- | --- | --- | --- | --- |
| 1 | 18081（老实例） | 年假上限是多少天？ | false | 2 |
| 2 | 18081（老实例） | 报销要在多久内提交？ | false | 4 |
| — | — | **此间 18080 被 `taskkill` 杀掉，随后用 app-gen.sh 起了一个全新 JVM** | — | — |
| 3 | 18080（**全新 JVM**） | 病假需要提供什么证明？ | false | 6 |
| 4 | 18080（**全新 JVM**） | 事假单月最多几天？ | false | 8 |

全新实例启动时自报的四个存储实现（日志 `app26d.log.log`）：

```
CacheConfiguration  : 语义缓存实现：Redis（key 前缀 hub:sc:）—— 阈值 0.85，scope 内上限 128 条，TTL PT24H
MemoryConfiguration : 会话记忆存储：Redis（key 前缀 hub:mem:，TTL PT168H）—— 重启不失忆、多实例共享
QuotaConfiguration  : 限流实现：Redis（Lua 令牌桶，key 前缀 hub:rl:）—— 多实例共享同一份桶状态
QuotaConfiguration  : 配额实现：Redis（key 前缀 hub:quota:）
```

**结论**：会话状态确实在 Redis 里，不在任何一个 JVM 的堆里 ——
否则第 3 步应该看到 `window 长度 = 2`（新实例从零开始）而不是 `6`。

---

## 8. 这一轮发现的一条语义耦合（尚未修改，待决定）

**缓存命中的那一轮，不会写进会话记忆。**

实测（租户 `tenant-cachex`、同一 session、同一个问题问两次）：

| 次数 | cacheHit | rounds | 事后 window 长度 |
| --- | --- | --- | --- |
| 第 1 次 | false | 2 | 2 |
| 第 2 次 | **true** | 0 | **2（没变）** |

原因在装配顺序：`ChatFacade` 命中缓存就直接构造一个零步骤的 `AgentRun` 返回，
**根本不会走到 `ChatService`**，而 `memory.record(...)` 恰恰只在 `ChatService` 里调用。

为什么值得单独记一笔：`ChatFacade` 的类注释详细解释了"命中时为什么不推进度事件"，
但对"命中时不写记忆"**一个字都没提** —— 说明这是漏掉的副作用，不是有意的取舍。

两个方向都说得通，所以没有擅自改：

- **改成"命中也记"**：更符合"会话记忆 = 这个会话说过什么"。尤其是
  缓存的 scope 是 `tenantId@corpusVersion`（**租户级**），而记忆是**会话级** ——
  同租户的 B 会话命中 A 会话存下的答案时，B 的记忆里就凭空少了一轮。
- **保持"命中不记"**：命中意味着"这条问答本租户最近已经答过"，
  不重复追加可以避免窗口被重复内容挤占（窗口的预算是 2000 token）。

我的倾向是**改**（一致性 > 省几条重复记录），但这是一个会影响线上行为的选择，
交给 master 定；定了之后改动很小：在 `ChatFacade` 的命中分支里补一次
`memory.record(tenantId, sessionId, question, cached.answer())` 即可。

---

## 9. 复跑时揪出的两条**测试基建**缺陷（已修，2026-09-27）

第 8 节之后再复跑一遍全量门禁，结果不是"又一次全绿"，而是**门禁红了**。
红得有价值：两条缺陷都在测试基建里，不在被测代码里。

### 9.1 「空桶立即再取必被拒」实际是在测 JVM 的启动开销

**症状**：`RedisBackedComponentsTest$RateLimiting.refillsOverTime` 稳定失败，
连跑 3 次 3 次都红（不是抖动），失败在"桶已空，立即再取必须被拒"这一句；
该用例耗时 0.35~0.42s —— **小于它自己那句 `Thread.sleep(1000)`**，
说明它在睡之前就退出了。

**取证顺序**（这一步是本节最值得复用的做法）：

1. **先在容器里手工跑同一段 Lua**，把实现摘干净。脚本 `_tmp/rl.lua` 是从
   `RedisRateLimiter` 的原样文本块复制出来的，`_tmp/rl_probe.sh` 用 Redis 自己的
   `TIME` 取毫秒时钟，同一串参数连调两次：

   | 调用 | 返回值 | 桶内状态 |
   | --- | --- | --- |
   | 取 10（cap 10） | `1 0 0` 放行、剩余 0 | `tokens=0 ts=…552` |
   | 16ms 后取 1 | `0 0 151` **被拒**、建议 151ms 后重试 | `tokens=0.096` |
   | 1014ms 后取 5 | `1 1 0` 放行、剩余 1 | `tokens=1.18` |

   → **脚本与实现都是对的**。到这里就可以判定问题在 Java 侧或测试侧，不必再读实现。

2. **让失败信息自己说话**：把返回的 `Result` 与桶内状态拼进断言描述。下一次运行就得到
   `Result[allowed=true, remaining=0, retryAfterMillis=0]`、桶内 `{tokens=0.871, ts=…138}`。
   反推：第二次调用**扣掉 1 个之前**桶里有 `0.871 + 1 = 1.871` 个令牌 →
   `1.871 ÷ 6 per s ≈ 312ms` —— **两次相邻调用之间流逝了约 312 毫秒**。

**根因**：那 312ms 不是网络、不是 Redis，而是**第一个 `assertThat` 触发的 AssertJ
首次类加载与初始化**，它恰好落在两次 Redis 调用之间。原写法用 `Policy(10, 6/s)`，
就等价于要求"两条相邻语句间隔 < 167ms"（1 个令牌 ÷ 6/s）才算通过 ——
**那是在断言 JVM 预热耗时，不是在断言限流器**。

**修法**：不用同一个桶验两件事，改用本身就带余量的参数：

| 要验的性质 | 参数 | 为什么这个参数是稳的 |
| --- | --- | --- |
| 空桶必须拒 | `Policy(10, **0.001**/s)` | 攒够 1 个令牌要 1000 秒；中间停顿 1 分钟也补不回 1 个 → 与停顿无关 |
| 补充有界 | `Policy(20, 4/s)`，睡 1s 后取 **3** 放行、取 **15** 被拒 | 睡满 1s 至少补 4 个（余量 1 个）；取 15 需再等 3.5s（远大于任何可想象的停顿） |

顺带这一改是**变严**而不是变松：新增的"取 15 必须被拒"能抓到
「桶状态压根没落盘、每次都被当成新桶」这种退化 —— 那种情况下每次调用都看到满桶，
取 15 照样放行，而原来那条断言对它是完全无感的。

复跑：单类连跑 3 次 **17/17 全绿**（`_tmp/_fix31.txt`）。

### 9.2 「跳过」在 surefire 报告里原本**看不见**（与本类注释的承诺相反）

本类注释（以及 `RetrievalRecallEvalTest` 的对应注释）都写着：
"中间件不可达时整类 skipped，**跳过与静默消失的区别就在这里 —— 前者看得见**"。
实测这句话**不成立**：

| 写法 | 中间件不可达时 surefire 的输出 |
| --- | --- |
| `@BeforeAll` + `Assumptions.abort`（原写法） | `Tests run: 0, Failures: 0, Errors: 0, Skipped: 0` ← **一个用例都没登记** |
| 外层 `@BeforeEach` + `Assumptions.assumeTrue`（现写法） | `Tests run: 17, Failures: 0, Errors: 0, Skipped: 17` |

容器级 abort 时子用例一个都不会被登记，于是**"整类因为没中间件而跳过"与
"这个类被删了 / 被 `-Dtest` 过滤掉了"在报告上完全无法区分** ——
这恰恰是那条注释想避免的情况。它只保证了"不失败"，没保证"看得见"。

**修法**：`@BeforeAll` 只负责探测并把失败原因记进一个静态字段（不再 abort），
由外层 `@BeforeEach` 对**每一个**用例（`@Nested` 内的也继承外层 `@BeforeEach`）
执行 `assumeTrue`。一处改动覆盖全部 17 个用例。

**附带收益（比"看得见"更重要）**：**用例总数不再随环境变化**。
改之前 Docker 不在时总数会从 161 掉到 **142**（那 19 个用例静默蒸发），
现在恒为 **161**、只是 `Skipped` 从 0 变成 19。**分母稳定，门禁的"全绿"才有意义。**

同一个修法也用在了 `RetrievalRecallEvalTest`（真 PG），并顺手纠正一处语义错误：
该类里的**评测集自检 `evalSetIsSound` 根本不碰数据库**，任何环境都该跑；
原来整类 abort 把它一起吞掉了 —— 等于"没 Docker 的机器上连尺子都不校验"。
现在 PG 不可达时报的是 `Tests run: 2, Skipped: 1`（自检照跑，只跳过对比）。

### 9.3 这一次的实测数字（三种环境）

| 场景 | 命令 | 结果 |
| --- | --- | --- |
| 中间件**在**（修前） | `clean test` | `app 161, Failures: **1**` → BUILD FAILURE（就是 9.1 那条） |
| 中间件**不在**（PG 单独不可达） | `-Dtest=RetrievalRecallEvalTest,RedisBackedComponentsTest` + 端口指向空端口 | `Tests run: 19, Failures: 0, Skipped: 18`，BUILD SUCCESS ← 跳过可见 |
| 中间件**不在**（全量） | `clean test`（Docker 引擎不在） | `app 161, Failures: 0, Errors: 0, Skipped: **18**`，BUILD SUCCESS，exit 0 |
| Redis **在**（修后） | `-Dtest=RedisBackedComponentsTest` ×3 | **17/17 全绿 ×3** |
| **中间件在（修后，单次全量）** | `_tmp/gate32.ps1`（含 6379/5432 预检） | reactor **344 run / 0 failure / 0 skipped**，`app 161 / 0 / 0`，BUILD SUCCESS，exit 0 |

> 上表第 4 行（2026-09-27 20:11 补跑，`gate32.log`）就是缺的那一格**控制组**：脚本先打
> `preflight port 6379 = True` / `preflight port 5432 = True` 自证中间件在场，再跑全量 ——
> 因此 `Skipped: 0` 是"真连上了"而非"悄悄跳过"。同一跑里 `RedisBackedComponentsTest` **17 个用例全跑**
> （含 9.1 修过的 `refillsOverTime`），`RetrievalRecallEvalTest` **2 个用例全跑**（真 PG）。
> 至此"中间件在 ↔ 不在"两侧都有**单次跑**的证据，不再是逐类合成。
>
> 上表第 3 行那次全量跑期间 Docker Desktop **自己退出了**（引擎管道 `dockerDesktopLinuxEngine`
> 消失、6379/5432/9876/9000 全部不可达），所以 18 个用例走了跳过分支。
> 它不是"环境正常"的绿灯，而是"环境缺失时门禁仍为绿且**如实报出跳过数**"的证据；
> 而"真中间件下 161 全绿"由第 4 行单独证明 —— 两格各司其职，互不代替。

### 9.4 证据文件

| 文件 | 内容 |
| --- | --- |
| `_tmp/rl.lua` / `_tmp/rl_probe.sh` / `_tmp/_probe31.txt` | 容器内手工复现限流脚本（证明实现无罪） |
| `_tmp/_diag31.txt` | 把 `Result` 与桶内状态打进失败信息后的真实取值（定位 312ms） |
| `_tmp/_fix31.txt` | 修后单类连跑 3 次 17/17 |
| `_tmp/skip31.log` / `_tmp/skip31b.log` | 修前 `Tests run: 0, Skipped: 0` ↔ 修后 `Skipped: 1` / `Skipped: 18` 对照 |
| `_tmp/gate31.log` / `_tmp/gate31b.log` | 全量门禁：红的那次与（Docker 掉线后）绿的那次 |
| `_tmp/gate32.ps1` / `_tmp/gate32.log` | **可复跑的对照 gate**：先预检 6379/5432，再全量 `clean test` → `344 run / 0 skipped / 0 failure` |
| `_tmp/verify31-skip.ps1` | 可复跑：把 PG/Redis 指向空端口，验证"跳过可见" |

