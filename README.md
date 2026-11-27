# 两个可运行的简历项目：AgentHub × TradeHub

这个仓库是我简历里两个项目的**完整实现**。不是 demo 片段：两个工程都能独立启动、能跑测试、
能部署到一台普通云服务器上。默认**不依赖任何中间件**（缓存/消息/向量库/对象存储全部有进程内替身），
所以 clone 下来两条命令就能打开界面；把开关打开才需要 Redis / MinIO / PostgreSQL。

| 项目 | 是什么 | 端口 |
| --- | --- | --- |
| **AgentHub**（`agenthub/`） | 企业级 AI Agent 平台：ReAct 编排、工具双向治理、RAG 混合检索、多租户隔离 | 8080 |
| **TradeHub**（`tradehub/`） | 高并发交易平台：订单状态机、Redis Lua 原子预扣 + 数据库行锁双层防超卖 | 8081 |

---

## 界面

截图是真跑出来的：起服务 → 用无头浏览器点一遍（下单、支付、取消、上传、越权申请）→ 截图。
脚本见 `docs/evidence/shoot-screenshots.cjs`，图在 `docs/screenshots/`。

**TradeHub · 商品目录 → 我的订单**

![TradeHub 商品目录](docs/screenshots/tradehub-catalog.png)

![TradeHub 我的订单（已支付 / 已取消 / 待支付）](docs/screenshots/tradehub-orders.png)

> 订单页右下角的两条提示就是这套库存设计的直接证据：支付时「已转实扣 1 件」、
> 取消时「已归还预扣 2 件」—— 一扣一还都记在库存流水上，不是状态字段里的装饰。

**AgentHub · 文档（预签名与归属校验）→ 对话（ReAct 轨迹）**

![AgentHub 文档页](docs/screenshots/agenthub-documents.png)

> 绿色那条是**用另一个租户申请同一份文件**的结果：`A0403 该文档不属于当前租户`。
> 这不是异常处理，是这一页存在的理由 —— 归属校验发生在签发之前，签发之后应用就管不着了。

![AgentHub 对话页](docs/screenshots/agenthub-chat.png)

**TradeHub · 运营自检（六本账）**

![TradeHub 运营自检](docs/screenshots/tradehub-ops.png)

---

## 30 秒跑起来（不需要 Docker，不需要任何中间件）

前置：JDK 21、Maven 3.9+、Node 22（Node 只在改了前端时才需要）。

```bash
# AgentHub
mvn -f agenthub/pom.xml -pl agenthub-app -am package -DskipTests
java -jar agenthub/agenthub-app/target/agenthub-app-1.0.0-SNAPSHOT.jar
# → http://localhost:8080

# TradeHub
mvn -f tradehub/pom.xml -pl tradehub-app -am package -DskipTests
java -jar tradehub/tradehub-app/target/tradehub-app-1.0.0-SNAPSHOT.jar
# → http://localhost:8081
```

界面是**同源托管**的：前端构建产物已经被打进 jar 的 `classpath:/static/`，
所以打开端口就是完整界面，不需要另起 Vite dev server。

## 一键起（含真实 Redis / MinIO）

```bash
docker compose up -d --build
```

起来之后：

- AgentHub <http://localhost:8080> — 知识库问答 / 工具治理 / 文档上传
- TradeHub <http://localhost:8081> — 商品下单 / 支付 / 取消 / 库存预扣
- MinIO 控制台 <http://localhost:9001> — `hubadmin` / `hub123456`

这个 compose 比"能跑"多做了一件事：它用命令行参数把**简历里写的那几条**真的接到真中间件上 ——
`--tradehub.stock.gate-enabled=true`（Redis Lua 原子预扣）和
`--agenthub.document.storage-enabled=true`（MinIO 预签名直连下载）。
配置文件描述"默认形态"，compose 描述"这次部署打开了什么"，两者不混在一起。

> ⚠️ 部署到云服务器时，预签名地址必须换成**浏览器能访问到**的地址：
> `MINIO_PUBLIC_ENDPOINT=http://<公网IP>:9000 docker compose up -d`。
> 预签名会把 Host 一起签进去，填容器内名（`minio:9000`）在浏览器里解析不了，
> 而报错是 `SignatureDoesNotMatch`，看起来像密钥错了。

---

## 简历条目 → 代码位置

面试时最容易被追问的是"你说的这个，代码在哪"。这张表就是答案。

### AgentHub

| 简历里的说法 | 代码位置 | 怎么验证 |
| --- | --- | --- |
| ReAct 编排（思考-行动-观察循环，带 deadline） | `agenthub-core/.../orchestration/ReActOrchestrator.java` | 对话页发一句话，看 SSE 流里的步骤 |
| 工具双向治理（入参校验 + 出参裁剪 + 权限） | `agenthub-core/.../tool/`、`ToolGovernance*` | `agenthub.security.denied-capabilities` 配一个工具名，立刻 403 |
| RAG 混合检索（向量 + 全文，RRF 融合，证据不足如实拒答） | `agenthub-app/.../kb/`、`RagRetrieval*` | 问库里没有的问题 → 明确拒答而不是编 |
| 多租户隔离（租户取自上下文，不接受客户端自报） | `agenthub-app/.../tenant/TenantContext.java` | 换 `X-Tenant-Id` 查不到别人的文档 |
| 语义缓存（余弦阈值，跨租户靠 scope 隔离） | `agenthub-app/.../cache/` | `/api/.../stats` 看命中率 |
| 限流 / 令牌配额 | `agenthub-app/.../quota/` | 连发 21 次对话 → 第 21 次被限流 |
| **文件下发改走 MinIO 预签名 URL 并校验归属** | `agenthub-app/.../doc/DocumentService.java` | 控制台「文档」页上传后点「用 tenant-b 申请」→ A0403；或 `GET /api/documents/{id}/url` |
| MCP 客户端（把远端工具挂成同名能力的备用实现） | `agenthub-app/.../mcp/` | `agenthub.mcp.client.enabled=true` |

### TradeHub

| 简历里的说法 | 代码位置 | 怎么验证 |
| --- | --- | --- |
| 订单状态机（CAS 唯一裁决点） | `tradehub-domain/.../order/OrderStatus.java`、`OrderLifecycleService` | 支付后再支付 → `code=102` 状态不允许 |
| **Redis Lua 原子预扣 + 数据库行锁双层防超卖** | `RedisLuaStockGate.java`、`StockGate.java`、`OrderTransactionExecutor` | 见 [`docs/VERIFY.md`](docs/VERIFY.md) |
| 闸门可错、数据库不可错（影子偏乐观时自愈） | 同上，`undoReserve` + `RollbackCause` | 把 Redis 里的库存改成 0 → 仍不超卖 |
| 本地消息表 + 定时补偿（关单消息与订单同事务） | `tradehub-app/.../localmessage/` | `/diagnostics` 看 `selected`/`failed` |
| 超时关单 | `OrderTimeoutCloseService` | 下单不付，等 30 分钟（联调可调成 1 秒档） |
| 商品详情多级缓存（L1 Caffeine + L2 Redis + 单飞） | `tradehub-app/.../product/cache/` | `--tradehub.cache.enabled=true` 后看命中率 |
| 六本账对账 | `tradehub-app/.../reconciliation/` | `/diagnostics` 里 `diffCount` 恒为 0 |
| 订单分库分表 | `tradehub-app/.../sharding/` | `--tradehub.sharding.enabled=true` |

---

## 验证证据

不是"我觉得它能跑"，是跑过的数字：

| 项目 | 单测/集成测试 | 结果 | 说明 |
| --- | --- | --- | --- |
| AgentHub | 457 | 0 失败 0 错误，27 跳过 | 跳过的是需要真 Redis / 真 PG 的用例（`assumeTrue`），设计如此 |
| TradeHub | 494 | 0 失败 0 错误，74 跳过 | 同上 |

端到端（TradeHub，起真服务后打接口，`docs/evidence/`）：

```
INDEX     200 页面含 TradeHub 标题
CATALOG   total=12
PLACE     accepted=True
ACTIONS   PAY_SUCCESS, TIMEOUT_CLOSE, USER_CANCEL
PAY       APPLIED  CREATED -> PAID      已转实扣 2 件（sku=SKU-P0000）
PAY_AGAIN code=102 已支付不接受事件[支付成功]
CANCEL    APPLIED  CREATED -> CANCELLED 已归还预扣 1 件（sku=SKU-P0001）
OVERSELL  code=201 库存不足: sku=SKU-P0006 请求 999 件，仅剩 2 件
MISSING   code=1   SKU 不存在：SKU-NOPE
ASSET     js 200 len=84950
```

AgentHub 文档模块（新增，本次实现）：

```
DocumentServiceTest        16 例  归属校验 / 文件名清洗 / TTL / 统计
MinioDocumentStorageTest    5 例  构造期不连接 / TTL 7 天硬上限 / 边界放行
```

---

## 目录结构

```
.
├── agenthub/              AgentHub 后端（4 个 Maven 模块）
├── agenthub-web/          AgentHub 前端（Vue3 + Vite，产物由 Maven 拷进 static）
├── tradehub/              TradeHub 后端（3 个 Maven 模块，前端产物已提交在 static）
├── tradehub-web/          TradeHub 前端源码
├── docs/
│   ├── index.html         GitHub Pages 展示页
│   ├── VERIFY.md          真 Redis / 真 MinIO 的验证步骤（含预期输出）
│   └── evidence/          并发下单探针、e2e 探针脚本
├── docker-compose.yml     redis + minio + 两个应用
└── README.md
```

## 发布到 GitHub

```bash
git remote add origin https://github.com/xxxjjj-5010/ResumeShowcase.git
git push -u origin main
```

**开启展示页**：仓库 Settings → Pages → Source 选 `Deploy from a branch`，
分支 `main`、目录 `/docs`，保存后等一分钟，访问
`https://xxxjjj-5010.github.io/ResumeShowcase/`。

> Pages 只能托管静态页面 —— 它不能跑 Java 后端。要给别人一个"能点的界面"，
> 后端得跑在云服务器上（见上一节）。这两件事不冲突：Pages 做门面，服务器做演示。

---

## 部署到云服务器

```bash
git clone <this-repo> && cd <repo>
# 只起应用（最省资源，不需要中间件）
docker compose up -d --build agenthub tradehub

# 连中间件一起起，并把预签名地址换成公网地址
MINIO_PUBLIC_ENDPOINT=http://<公网IP>:9000 docker compose up -d --build
```

安全清单（部署到公网前请逐条确认）：

1. `docker-compose.yml` 里的口令是**演示用**的，换掉；生产用环境变量或密钥管理。
2. Redis / MinIO 的端口不要直接暴露到公网，前面放 Nginx 并只允许 80/443。
3. AgentHub 的 `X-Tenant-Id` 过滤器**不做身份校验**（它是演示用的租户注入点），
   生产必须由网关鉴权后剥离该头再注入。
4. 两个应用的 `/actuator` 只暴露 `health,info,metrics`；需要时再加鉴权。

---

## 已知边界（写在前面，比被问出来好）

- **默认形态是"单机可跑"**：缓存、消息、向量库、对象存储默认走进程内替身，
  重启即丢。真实现都写了，但要打开开关才会生效 —— 开关与地址见各自的 `application.yml`，
  每一节都写清了"打开它要付什么代价"。
- **AgentHub 的模型默认是离线的**（规则对话 + 哈希向量），所以回答质量不代表接了真模型的效果。
  接 OpenAI 兼容端点只需 `AGENTHUB_MODEL_REMOTE_ENABLED=true` + base-url + api-key。
- **GitHub Pages 只能放静态页**，跑不了 Java 后端。仓库里的 `docs/` 可以开 Pages 做说明页，
  真正可点的界面需要跑在云服务器（或本地）上。
