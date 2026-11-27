# TradeHub × RocketMQ 4.9.7 真中间件联调报告（#37 收尾证据）

> 本文是 **#25-6 / #37（六本账交叉对账）** 的收尾证据档。
> 前面十二轮（§1.8–§1.11）的探针都是**零中间件**的进程内替身；
> 这一轮把 RocketMQ 4.9.7 与 PostgreSQL 16 都换成真的，因为"对账"这件事
> 只有在**账本是一张真库**时才值得相信。

---

## 0. 结论与证据索引

**`probe25h.ps1` 全绿：`PASS=43 FAIL=0`，退出码 `0`。**

| 证据 | 文件 |
| --- | --- |
| 联调探针输出（43 条断言逐条留痕） | `E:\Projects\_tmp\probe25h-run-final.txt` |
| 退出码 | `E:\Projects\_tmp\probe25h-run-final-exitcode.txt`（`probe exit code = 0`） |
| 探针脚本 / 启动脚本 | `E:\Projects\_tmp\probe25h.ps1` / `E:\Projects\_tmp\boot25h.ps1` |
| 无中间件实例启动器 | `E:\Projects\_tmp\boot25h-nomw.ps1` |
| **修复前**的 broker 报错日志（4.6 MB / 529 KB） | `E:\Projects\_tmp\evidence-broker-remoting-before-fix.log`、`E:\Projects\_tmp\evidence-broker-transaction-before-fix.log` |
| 全量单测日志（**复跑全绿那次**） | `E:\Projects\_tmp\_full-test-13b.log`（`tradehub-domain` 119 + `tradehub-app` 133 = **252**，`Skipped: 0`，`BUILD SUCCESS`） |
| PG 集成测试"跳过"证据（死端口） | `E:\Projects\_tmp\pg-skip-evidence2.log` |
| PG 集成测试回归（真库） | `E:\Projects\_tmp\pg-real-regression.log` |

---

## 1. 这一轮跑的到底是什么

```powershell
java -jar tradehub-app-1.0.0-SNAPSHOT.jar `
  --server.port=8082 `
  --tradehub.mq.enabled=true `
  --tradehub.storage.enabled=true `
  --tradehub.storage.schema=tradehub_probe `
  --tradehub.order.timeout-delay-level=3 `
  --tradehub.reconciliation.enabled=true `
  --tradehub.reconciliation.interval-ms=2000 `
  --tradehub.reconciliation.initial-delay-ms=1000 `
  --tradehub.local-message.sweep-interval-ms=1000 `
  --tradehub.local-message.sweep-initial-delay-ms=500
```

| 组件 | 是不是真的 | 怎么证明 |
| --- | --- | --- |
| RocketMQ | ✅ broker 4.9.7 + NameServer（`apache/rocketmq:4.9.7`，`127.0.0.1:9876`） | `/api/mq/info` 返回 `publisherImpl=RocketMqMessagePublisher`、`subscriberImpl=RocketMqMessageSubscriber`（不是 `InProcessMessageBus`） |
| PostgreSQL | ✅ 16 + pgvector（`hub-postgres` 容器），专用 schema `tradehub_probe`（跑前 `DROP SCHEMA … CASCADE`） | 探针的每条断言都是 `docker exec hub-postgres psql` 直接从库里读出来的，不经过应用 |

**跑之前先清干净，否则"账平"是假象**：`boot25h.ps1` 第一件事是
`DROP SCHEMA IF EXISTS tradehub_probe CASCADE`（对账读的是整个 schema，
上一轮留下的行会让冷启动那一轮的"差异 0"变得毫无意义）。

---

## 2. 43 条断言，分组看结果

### 2.1 接线是真的（4 条）

`mqEnabled=true`、publisher/subscriber 都是 RocketMQ 实现、namesrv 是本地 broker。

### 2.2 冷账套：分母非 0 的"差异率 0"（7 条）—— **本轮最关键的口径**

```
cold report: checkedItems=6 discrepancies=0 rate=0.000000 clean=True emptyScope=False
```

- `checkedItems=6` 来自**三个种子 SKU**（`4×订单数 + 2×SKU并集 + 占用数 + 消息数 + 流水里的订单数`，冷启动时 `2×3=6`）。
  也就是说这个 `rate=0` 是"**真的平**"，而不是"没东西可比"。
- `emptyScope=false` 是**单独暴露**的一个字段：空账套差异率恒为 0，
  若把它当"平"上报，就等于用一个永远好看的数骗自己。
- 判读口径随报告一起下发（`note` 字段），不藏在源码注释里。

### 2.3 真链路下单，库存流水与余额在同一个本地事务里落（5 条）

```
[RESERVE rows=1] [journalled qty=2] [reserved=2] [journalNet=2 reserved=2]
```

**第六本账 `stock_journal` 是本轮新增的 append-only 流水账**，`RESERVE` 与余额在**同一个 SQL 事务**里写。
所以"存活态"下两本独立的账必须互相印证：`reserved == journal 净额`。

### 2.4 延迟消息真的从 broker 回来了（3 条）

```
[order still CREATED right after placement] -> [10s later] status=CANCELLED
```

这条是本轮**唯一曾经全红**的断言 —— 它在修复前从来没过（见 §5）。
它抓的是"延迟消息被写成了立即投递"这类错（`sendDelay` 被换成 `send`）。

### 2.5 关单后两本账都归 0（5 条）

`RESERVE=1, RELEASE=1`（append-only，没有任何 UPDATE）、订单流水净额 0、余额 0。

### 2.6 对账在真库上判"干净"（7 条）

```
after cycle: checkedItems=13 discrepancies=0 rate=0.000000 clean=True byKind={}
```

分母从 6 涨到 13 —— 新订单的 4 项 + 流水的 1 项 + 消息的 2 项 **真的进了分母**，
所以"干净"这件事是有内容的。

### 2.7 双向断言：库里的差异必须被抓到，还原后必须恢复（7 条）

直接改库，绕开应用：

```sql
UPDATE tradehub_probe.sku_stock SET reserved = reserved + 7 WHERE sku_id='SKU-IPHONE-15';
```

下一轮对账（间隔 2 秒）结果：

```json
{"checkedItems":13,"discrepancyCount":2,"discrepancyRate":0.153846,"clean":false,
 "byKind":{"STOCK_BALANCE_VS_JOURNAL":1,"STOCK_BALANCE_VS_ORDERS":1},
 "discrepancies":[{"kind":"STOCK_BALANCE_VS_JOURNAL","subject":"SKU-IPHONE-15","expected":"0","actual":"7", ...},
                  {"kind":"STOCK_BALANCE_VS_ORDERS","subject":"SKU-IPHONE-15","expected":"0","actual":"7", ...}]}
```

- `rate = 2 / 13 = 0.153846` —— **分母真的在除**（不是"有差异就报 1.0"）。
- `byKind` 指出**是哪两本账**不平：余额 vs 流水、余额 vs 订单。
- `subject=SKU-IPHONE-15` —— **可归因**，不是一个孤零零的计数。
- 还原（`reserved -= 7`）后下一轮恢复 `discrepancyCount=0`：**没有粘性告警**。

### 2.8 真 broker 投递侧没有伤亡（3 条）

```
byState: INIT=0 SENT=0 CONFIRMED=1 FAILED=0
visibilityViolations=0
```

`visibilityViolations` 数的是"下游收到了半消息但本地事务还没提交"——
这个数不为 0 就说明事务消息的可见性承诺被破坏了。整轮跑完是 0。

### 2.9 broker 侧日志（额外核验，不属于探针的 43 条）

整轮联调跑完后，broker 容器内所有日志文件里
`StoreUtil` / `NoClassDefFoundError` 的出现次数 **全部为 0**：

```
$ docker exec hub-rmq-broker sh -c 'grep -rc "StoreUtil\|NoClassDefFoundError" /home/rocketmq/logs/rocketmqlogs/*.log | grep -v ":0"'
（无输出 = 零出现）
```

---

## 3. 客户端选型：为什么是原生 `rocketmq-client`，不是 `rocketmq-spring-boot-starter`

`rocketmq-client` **4.9.7**，与 broker 同版本（4.x 客户端连 4.x broker 是官方支持组合；
5.x 的 `rocketmq-client-java` 走 gRPC，连 4.9.7 broker **根本不通**）。

不用 starter 的理由不是习惯，是**硬约束**：

> 本工程的硬约束是"**没有中间件也要能起进程、能跑测试**"。

`rocketmq-spring-boot-starter` 2.3.x 的 `RocketMQAutoConfiguration` 会在**启动期**
就创建并 `start()` 一个 `TransactionMQProducer` —— 而 producer 启动要连 NameServer。
于是"broker 没起"会从"某个功能不可用"升级成"**整个应用起不来**"，
直接违反这条硬约束。

改用原生客户端后，由 `@ConditionalOnProperty("tradehub.mq.enabled")` 的配置类
在开关打开时才显式创建 Bean；开关关着时这些 Bean **连解析都不会发生**，
NameServer 不会被动一次。

**实证（本次实测，不是推理）**：`boot25h-nomw.ps1` 把两个开关都关掉起进程，
全程**没有任何中间件在跑**：

```json
GET /api/mq/info
{"mqEnabled":false,"publisherImpl":"InProcessMessageBus","subscriberImpl":"InProcessMessageBus",
 "inProcessStats":{"accepted":0,"delivered":0,...}}

GET /api/trade/diagnostics
{"enabled":true,"stats":{"runs":63,"failures":0,"lastEmptyScope":false},
 "lastReport":{"checkedItems":6,"discrepancyCount":0,"discrepancyRate":0.000000,"clean":true,"emptyScope":false}}
```

注意后一段：**对账在无中间件的装配下照样跑**（它只读仓储），
且分母依然是 6、`emptyScope=false` —— 换装配不改变判读口径。

---

## 4. RocketMQ 4.9.7 的延迟等级限制

### 4.1 只有 18 档，而且是 broker 协议的一部分

4.x 发出去的**不是一个毫秒数，而是一个档位号** `delayLevel = 1..18`。
broker 把消息改写进内部主题 `SCHEDULE_TOPIC_XXXX` 的第 `delayLevel - 1` 号队列，
由定时任务往后投递。所以**档位与时间的对应关系由 broker 的 `messageDelayLevel` 配置决定，客户端无法自定义**。

本机 `infra/rocketmq/broker.conf` 没有覆盖这一项，用的就是默认表：

| 档 | 1 | 2 | 3 | 4 | 5 | 6 | 7 | 8 | 9 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 延迟 | 1s | 5s | 10s | 30s | 1m | 2m | 3m | 4m | 5m |

| 档 | 10 | 11 | 12 | 13 | 14 | 15 | 16 | 17 | 18 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 延迟 | 6m | 7m | 8m | 9m | 10m | 20m | **30m** | 1h | 2h |

这张表以 `DelayLevel`（领域层）为**唯一口径来源**，进程内替身与真实现共用它 ——
于是"选了 30 分钟档"这件事在**离线单测**里就能被断言，不必连 broker。

生产用 `DelayLevel.MINUTES_30 = 16`；联调用 `SECONDS_1 = 1` / `SECONDS_10 = 3`。

### 4.2 越界值不会报错，只会**静默按 1 秒处理**

这是本节真正要记的事：4.9.x 收到非法的 `delayLevel` **不抛异常**，
而是当成 1 秒档。症状是"30 分钟后关单"变成"下单 1 秒后关单"，
**而日志里一切正常**。所以非法档位必须在**装配期直接炸掉**
（`OrderTimeoutProperties` 抛 `IllegalStateException`，不回落到默认值）——
把一次线上事故换成一次部署失败。

### 4.3 联调为什么用档位 3（10s）而不是档位 1（1s）

探针要证明"**存活态下余额与流水互相印证**"，为此必须从真库里读两个标量，
而每个标量是一次 `docker exec hub-postgres psql` 往返（本机 0.5–1s）。
**档位 1 的窗口（1s）比探针自己的观测成本还短**，于是三次读落到了关单之后，
看到的是已经归还的状态（`reserved=0`）。

这不是产品缺陷，是**取证装置的时序缺陷**：实测 2026-09-28 12:53 因此红了一条断言。
改用档位 3 后窗口 10s，同一套断言稳定通过，而"**真延迟消息回来关单**"这件事的形状完全没变。
规律记在这里：**观测窗口必须比观测动作本身宽**，否则断言就是在赌时序。

---

## 5. 本轮最大的坑：broker 能收写、**不能被拉取**

这一条不属于应用代码缺陷，但它是本轮**唯一**卡住"全绿"的东西，
而且症状极具误导性，所以必须完整留档。

### 5.1 症状

- 消息投得进 broker：延迟 1s 的消息在 `SCHEDULE_TOPIC_XXXX` 后被重新投回真实 topic，
  `Max Offset = 1`，客户端拿到 `CONFIRMED`；
- 但消费端 offset **恒为 0**，`Diff = 1`，订单**永远不被关单**；
- 客户端日志：

```
MQBrokerException: CODE: 1  DESC: java.lang.NoClassDefFoundError:
  Could not initialize class org.apache.rocketmq.store.StoreUtil, ...
  checkInDiskByCommitOffset(DefaultMessageStore.java:1264)
```

### 5.2 根因链（完整）

```
ConsumerManageProcessor.queryConsumerOffset
  → DefaultMessageStore.checkInDiskByConsumeOffset / checkInDiskByCommitOffset
    → org.apache.rocketmq.store.StoreUtil.<clinit>              ← 静态初始化
      → StoreUtil.getTotalPhysicalMemorySize()
        → jdk.internal.platform.SystemMetrics.instance
          → jdk.internal.platform.CgroupMetrics.getInstance
            → jdk.internal.platform.CgroupSubsystemFactory.create
              → jdk.internal.platform.cgroupv2.CgroupV2Subsystem.getInstance(CgroupV2Subsystem.java:81)
                → NullPointerException
```

三点必须知道：

1. **镜像里的 JDK 是 Red Hat 的 OpenJDK 8u372**，它把 JDK 11 的容器感知
   （`jdk.internal.platform.*`）回迁到了 8u。这套代码要读 cgroup 去算容器内存上限，
   而 Docker Desktop / WSL2 这边 cgroup v2 的层次（容器里 `/proc/self/cgroup` 只有 `0::/`，
   `/sys/fs/cgroup` 是只读挂载且缺 cgroup v2 接口文件）让它直接 NPE。
2. **`StoreUtil` 是静态初始化**：第一次失败后，该 JVM 生命周期内**永久**
   `NoClassDefFoundError`（`Could not initialize class …`），**重试无用，只能重启 JVM**。
3. 它被 `checkInDiskByCommitOffset` / `checkInDiskByConsumeOffset` 调用，于是
   **`queryConsumerOffset` 全线报错 → 消费端永远读不到 offset**，
   表现就成了"投得进、拉不出来"；事务回查
   （`TransactionalMessageServiceImpl.check`）也一路失败。

### 5.3 容器内对照实验（决定性）

同一镜像、同一 classpath，**只差一个参数**，触发 `StoreUtil` 类初始化：

| 参数 | 结果 |
| --- | --- |
| （无） | `PROBE_RESULT=FAIL` `ExceptionInInitializerError` → `NPE at CgroupV2Subsystem.getInstance:81` |
| `-XX:-UseContainerSupport` | `PROBE_RESULT=OK`，`StoreUtil` 正常初始化，读到物理内存 `8177483776` B（7.6 GiB） |

### 5.4 修法（已固化进 `E:\Projects\infra\docker-compose.yml`）

```yaml
rocketmq-broker:
  environment:
    NAMESRV_ADDR: rocketmq-namesrv:9876
    # -XX:-UseContainerSupport 不是"省内存"，是修 broker 的致命 bug，别删。理由见长注释。
    JAVA_OPT_EXT: "-Xms512m -Xmx512m -Xmn256m -XX:-UseContainerSupport"
```

关掉容器感知后 JVM 改读宿主物理内存。`StoreUtil` 只是拿它做个"页缓存装得下多少"的估算，
**功能无影响**。

**修复后核验**：整轮联调跨过完整事务回查周期，broker 全部日志
`StoreUtil` / `NoClassDefFoundError` 出现次数为 **0**；
修复前的 2808 次（`remoting.log`）与 16 次（`transaction.log`）已导出留档
（`evidence-broker-remoting-before-fix.log` / `evidence-broker-transaction-before-fix.log`）。

### 5.5 顺带学到的两条 broker 运维事实

- **`SCHEDULE_TOPIC_XXXX` 是系统 topic，`mqadmin` 拒删**（`deleteTopic` / `updateTopic` 都报
  `The topic is conflict with system topic`）。所以"清干净 broker"不能靠删这个 topic ——
  要么用 `mqadmin resetOffsetByTime`，要么**直接重建存储卷**：
  `docker rm -f hub-rmq-broker hub-rmq-volumes && docker volume rm hub-infra_rmq-broker-store` 再 `up -d`
  （`hub-rmq-volumes` 这个一次性服务会重新 chown 新卷）。
- **消费失败重投会经过延迟主题**（`sendMessageBack` 用 `delayLevel = 3 + reconsumeTimes`）。
  于是"上一轮没消费完的残留消息"会在 `SCHEDULE_TOPIC_XXXX` 里以 10s/30s/1m 三档各留一批，
  新进程一启动就重新消费、重新失败 —— **会污染 `visibilityViolations` 断言**。
  做"零残留"基线只能重建存储卷，删 topic 删不掉这个。

---

## 6. 中间件不在时，"跳过"必须是**看得见**的

这是 #37 收尾的另一项要求。分两件事。

### 6.1 PG 集成测试：连不上 → 报告里数得出 skipped

`PgStorageIntegrationTest` 需要一台真 PostgreSQL。**这里发现并修掉了一个真实的证据缺陷**：

最初的写法是在 `@BeforeAll` 里直接 `Assumptions.abort(...)`，类注释声称
"连不上 → 整类报告为 skipped"。**实测（2026-09-28，surefire 3.x + JUnit 5，
`-Dtradehub.pg.url=jdbc:postgresql://localhost:5499/agenthub`）它并没有变成 skipped**：

```
[INFO] Tests run: 0, Failures: 0, Errors: 0, Skipped: 0     <-- 注意 Skipped 是 0
XML:   <testsuite ... tests="0" errors="0" skipped="0" failures="0">
```

报告里既没有跳过计数，也**一个字都没留下**中止原因（XML 里连 `<skipped>` 元素都没有）。
那正是这个类想避免的"跳过=通过"的暧昧态，甚至更糟：
`Tests run: 0` 与"这个类本来就没有测试"无法分辨。

**修法**：`@BeforeAll` 只探测、不中止，把原因存进 `unavailableReason`；
每个用例在 `@BeforeEach` 里 `Assumptions.assumeTrue(unavailableReason == null, unavailableReason)`
消费一次。于是 surefire 把每个用例如实计成 Skipped，原因进报告：

```
[WARNING] Tests run: 11, Failures: 0, Errors: 0, Skipped: 11
<skipped type="org.opentest4j.TestAbortedException"><![CDATA[
  Assumption failed: PostgreSQL 不可达（jdbc:postgresql://localhost:5499/agenthub），跳过 PG 集成测试。
  本机起库的方式见 E:\Projects\infra\README.md。原因：Connection to localhost:5499 refused. …]]>
```

反向回归（真库在跑，`pg-real-regression.log`）：`Tests run: 11, Skipped: 0`，全绿。
**两个方向都验过**才算这条证据成立 —— 只验"跳过"有可能把"其实一直是红的"误读成跳过。

### 6.2 无中间件时应用的自述（见 §3）

`mqEnabled=false` + `publisherImpl=InProcessMessageBus`：**应用不假装自己有 broker**，
而是把真实装配报出来；对账照跑，分母、`emptyScope` 口径不变。

### 6.3 真中间件探针为什么**不在** `mvn test` 里

`probe25h.ps1` 是一条**显式运行**的脚本（自带 `PASS/FAIL` 与退出码 0/2），
不是测试套件的一部分。这是有意的：把它塞进 `mvn test` 会让
"代码健康度"变成"这台机器上有没有起 docker + broker"的探测。
现在的关系是：**中间件不在 → 那 43 条断言根本不会被报告成"通过"，而是根本没跑**，
而 PG 侧的条件测试会**如实报 skipped**。两者都不会伪装成绿。

---

## 7. 已知边界与残留风险

| 项 | 说明 |
| --- | --- |
| **fastjson 1.2.x** | `rocketmq-client` 4.9.x 的传递依赖，是历史 CVE 集中区。本工程里它只用于客户端内部少量 JSON 序列化，**且不解析任何来自外部的不可信内容**（消息体由我们自己生产）。若要做对外网关，应排除它并显式引入 fastjson2 |
| **broker 是单机 ASYNC_MASTER** | `autoCreateTopicEnable=true` / `autoCreateSubscriptionGroup=true` 只为开发顺手；上生产必须关掉并预先规划 topic 与队列数 |
| **重投退避不加抖动** | 刻意取舍（见 `RetryPolicy`）：中继扩到多副本时**必须**加抖动，且随机源要从构造参数注入 |
| **对账是"盘点"不是"实时"** | 默认 60s 间隔，刻意比本地消息表扫描（5s）大得多 —— 来得太快，假差异会淹没真差异。所以它**不能**当作"订单状态的一致性屏障"，一致性靠事务与 CAS，对账负责捞漏网的 |
| **延迟档位表与 broker 配置绑定** | 若改了 broker 的 `messageDelayLevel`，`DelayLevel` 那张表**不再成立，且不会有任何编译/启动报错**，只会表现为"关单早了几分钟或晚了几小时"。所以日志里打的是 `describe(level)`（"30m"）而不是裸档位号 |

---

## 8. 复现步骤

```powershell
# 1) 起中间件（broker 已修 cgroup 参数，见 §5.4）
cd E:\Projects\infra; docker compose up -d

# 2) 打包（跳过测试，测试单独跑）
powershell -File E:\Projects\_tmp\run-mvn.ps1 -PomDir E:\Projects\tradehub -Goals "-o clean test"

# 3) 起应用（真 RocketMQ + 真 PG，全新 schema tradehub_probe）
powershell -File E:\Projects\_tmp\boot25h.ps1      # 前台；或后台起

# 4) 跑 43 条断言（退出码 0 = 全过 / 2 = 有失败）
powershell -File E:\Projects\_tmp\probe25h.ps1

# 5) 「零残留」基线（可选；mqadmin 删不掉 SCHEDULE_TOPIC_XXXX，只能重建存储卷）
docker rm -f hub-rmq-broker hub-rmq-volumes
docker volume rm hub-infra_rmq-broker-store
cd E:\Projects\infra; docker compose up -d rocketmq-broker

# 6) 「跳过必须是看得见的」证据：指向一个没人监听的 PG 端口
powershell -File E:\Projects\_tmp\run-mvn.ps1 -PomDir E:\Projects\tradehub `
  -Goals "-o -am -pl tradehub-app test -Dtest=PgStorageIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false -Dtradehub.pg.url=jdbc:postgresql://localhost:5499/agenthub"
```

> ⚠️ 两个本机事实（前几轮已固化）：shell 里的 `java` 是 Java 8 的残留跳板，
> 必须显式用 `E:\Java\jdk-21\bin\java.exe`；后台任务通道会注入端口并覆盖 `--server.port`，
> 所以端口必须写在**命令行**上（优先级最高）。
