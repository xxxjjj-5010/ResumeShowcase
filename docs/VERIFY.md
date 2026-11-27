# 验证手册：两件"离线测不出来"的事

这个仓库的单元测试覆盖了绝大部分逻辑，但有两件事**必须有真中间件**才能验证，
因为它们的正确性来自外部系统的行为，而不是本工程的代码：

1. **Redis Lua 原子预扣**在并发下真的不超卖（单线程 Lua 的原子性无法用 mock 证明）；
2. **MinIO 预签名 URL**真的能下载、且跨租户真的签不出来（`memory://` 替身不可下载）。

下面每一步都写了**预期输出**。如果你跑出来的数字与预期不同，那就是真有 bug，不要"看起来差不多"就算通过。

---

## 一、Redis Lua 原子预扣：并发下不超卖

### 1. 起 Redis

```bash
docker run -d --name hub-redis -p 6379:6379 redis:7-alpine \
  redis-server --requirepass hub123456 --appendonly yes

docker exec -it hub-redis redis-cli -a hub123456 ping     # 预期：PONG
```

### 2. 起 TradeHub，**打开闸门**

```bash
java -jar tradehub/tradehub-app/target/tradehub-app-1.0.0-SNAPSHOT.jar \
  --tradehub.stock.gate-enabled=true \
  --spring.data.redis.password=hub123456
```

启动日志里应当出现闸门预热成功的痕迹（`StockGateWarmer` 按 `tradehub.stock.seed` 写入 12 个 SKU）。
如果 Redis 连不上，**应用会启动失败** —— 这是刻意的，打开开关就等于声明"我确认它可用"。

```bash
curl.exe -s http://localhost:8081/api/stock-gate/stats
```

预期：

```json
{"code":0,"data":{"active":true,"admitted":0,"rejected":0,"bypassed":0,"errors":0,"execRejected":0}}
```

`active=true` 是这一步唯一要确认的事。`active=false` 说明参数没生效（还在单层模式）。

### 3. 并发打 50 单，买一件只有 2 件库存的商品

`SKU-P0006` 的种子库存就是 **2**（故意配成小值，为的就是能手工触发"库存不足"这条分支）。

```powershell
$body = @{ userId = "u-bench"; skuId = "SKU-P0006"; quantity = 1; amountCents = 9900 } | ConvertTo-Json
$results = 1..50 | ForEach-Object -Parallel {
    $b = $using:body
    try {
        Invoke-RestMethod -Uri "http://localhost:8081/api/orders" -Method Post `
            -ContentType "application/json; charset=utf-8" -Body $b
    } catch { $_.ErrorDetails.Message | ConvertFrom-Json }
} -ThrottleLimit 50

$ok   = ($results | Where-Object { $_.code -eq 0 }).Count
$fail = ($results | Where-Object { $_.code -ne 0 }).Count
"成功=$ok  失败=$fail"
```

> PowerShell 7 才有 `-Parallel`。Windows PowerShell 5.1 用
> `Start-Job`，或直接用 `docs/evidence/concurrent-orders.ps1`。

**预期**：`成功=2  失败=48`，失败消息都是 `库存不足: sku=SKU-P0006 请求 1 件，仅剩 0 件`。

**这一条是核心**：成功数**必须恰好等于库存**。若成功数是 3 或更多，说明闸门与数据库都没拦住，
就是超卖；这是本工程唯一不能容忍的失效模式。

### 4. 看闸门统计：拒绝发生在"进数据库之前"

```bash
curl.exe -s http://localhost:8081/api/stock-gate/stats
```

预期：

```json
{"code":0,"data":{"active":true,"admitted":2,"rejected":48,"bypassed":0,"errors":0,"execRejected":0}}
```

- `admitted=2`：只有 2 个请求通过了闸门，拿到了数据库行锁去扣减；
- `rejected=48`：48 个请求在 **Lua 脚本里**就被判为库存不足，**一条数据库连接都没占**；
- `bypassed=0`：没有走降级路径；
- `errors=0`：没有 Redis 异常。

这就是"把大部分并发挡在数据库之外"的实际含义 —— 不是"少查几次库"，是"这 48 个请求
连事务都没开始"。

### 5. 故障注入：Redis 停掉之后，还能不能超卖？

```bash
docker stop hub-redis
```

再打 10 单（库存已经是 0）：

```powershell
1..10 | ForEach-Object {
    Invoke-RestMethod -Uri "http://localhost:8081/api/orders" -Method Post `
        -ContentType "application/json" -Body '{"userId":"u-bench","skuId":"SKU-P0006","quantity":1,"amountCents":9900}'
}
```

**预期**：10 单全部失败（`code=201 库存不足`），并且

```json
{"active":true,"admitted":2,"rejected":48,"bypassed":10,"errors":10,...}
```

`bypassed` 与 `errors` 同时上升 = "闸门挂了 → 降级放行 → 数据库把它挡住了"。
**成功数仍然是 2，一单都没多卖。**

这条验证的是整个设计里最容易被误解的一点：

> 闸门是**性能层**，不是正确性层。它可以挂、可以被清空、可以主从切换后数据回退，
> 结果最多是"少卖"（偏保守）或"多放几个请求进数据库"（偏乐观），
> 真正的超卖裁决永远在数据库的行锁 + `sold + qty <= total` 那条 UPDATE 上。

如果你只是想看"Redis 挂了下单还能不能用"，答案是能用 —— 只是退化成单层防超卖，
QPS 会掉到数据库能扛的量。

---

## 二、MinIO 预签名：能下载，但只能本人下载

### 1. 起 MinIO

```bash
docker run -d --name hub-minio -p 9000:9000 -p 9001:9001 \
  -e MINIO_ROOT_USER=hubadmin -e MINIO_ROOT_PASSWORD=hub123456 \
  minio/minio server /data --console-address ":9001"
```

控制台 <http://localhost:9001>，用上面的账号能登进去 —— 这一步先确认对象存储本身是好的。

### 2. 起 AgentHub，**打开真存储**

```bash
java -jar agenthub/agenthub-app/target/agenthub-app-1.0.0-SNAPSHOT.jar \
  --agenthub.document.storage-enabled=true \
  --agenthub.document.endpoint=http://localhost:9000 \
  --agenthub.document.access-key=hubadmin \
  --agenthub.document.secret-key=hub123456
```

> ⚠️ `endpoint` 必须是**浏览器能访问到**的地址。预签名把 Host 一起签进去，
> 填 `http://minio:9000`（容器内名）会让签出来的 URL 在外网解析不了，
> 而报错是 `SignatureDoesNotMatch` —— 看起来像密钥错了，实际是地址错了。

```bash
curl.exe -s http://localhost:8080/api/documents/stats
```

预期 `"storage":"MinIO（bucket=agenthub-documents，预签名直连下载）"`。
如果是"进程内替身"，说明开关没生效。

### 3. 上传一份文件

```bash
echo "hello agenthub" > test.txt
curl.exe -s -X POST http://localhost:8080/api/documents \
  -H "X-Tenant-Id: tenant-a" \
  -F "file=@test.txt" \
  -F "chatId=chat-1"
```

预期（`objectKey` **不会**出现在响应里 —— 它是存储层内部坐标，泄漏它等于告诉调用方去翻桶）：

```json
{"code":0,"data":{"docId":"3f2a...","filename":"test.txt","contentType":"text/plain","sizeBytes":15,"chatId":"chat-1","createdAt":"..."}}
```

同时 MinIO 控制台里能看到 `agenthub-documents` 桶下这条对象
（`documents/tenant-a/chat-1/<docId>/test.txt`）。

### 4. 本人签发 → 浏览器能下载

```bash
curl.exe -s "http://localhost:8080/api/documents/<docId>/url?chatId=chat-1" -H "X-Tenant-Id: tenant-a"
```

把返回的 `url` 贴进浏览器，应该**直接下载到 test.txt**，内容是 `hello agenthub`。
注意这个请求**不经过 AgentHub**：它直连 MinIO，`Host` 与签名里的 Host 一致才能过。

响应里还有 `expiresAt` 与 `external:true` —— 前者让前端知道何时该重新申请
（而不是自己猜一个 15 分钟），后者让前端知道"这个地址真的能打开"。

### 5. 换一个租户：签不出来

```bash
curl.exe -s "http://localhost:8080/api/documents/<docId>/url?chatId=chat-1" -H "X-Tenant-Id: tenant-b"
```

预期：

```json
{"code":"A0403","message":"该文档不属于当前租户"}
```

并且 `stats` 里的 `denied` 变成 1。**这一步是这整套机制唯一的安全判据**：

> 预签名 URL 一旦签发，应用就失去了对那次访问的控制权，也无法撤销（只能等过期）。
> 所以归属校验只能在**签发之前**做，而且必须读登记表里的事实（`tenantId` 字段），
> 不能从对象 key 的前缀里猜 —— 前缀是我们自己拼的，拼错一次就是一次越权。

### 6. 换一个会话：也签不出来（同租户内）

```bash
curl.exe -s "http://localhost:8080/api/documents/<docId>/url?chatId=chat-2" -H "X-Tenant-Id: tenant-a"
```

预期 `A0403 该文档不属于当前会话`。

但 `chatId` **不带**时是放行的（同租户内升到租户作用域），
以及"租户级文档"（上传时没带 `chatId`）在任意会话里都放行 ——
这四种组合的语义写在 `DocumentService` 的类注释里，由
`DocumentServiceTest` 的 16 个用例钉住。

---

## 三、跑完记得收摊

```bash
docker rm -f hub-redis hub-minio
```

---

## 附：这些步骤为什么不能进单元测试

不是偷懒，是**mock 会让断言变成同义反复**：

- Lua 脚本的原子性来自 Redis 单线程执行，mock 掉 Redis 之后，"原子"这件事就只剩注释了；
- 预签名的正确性来自 S3 的签名校验，`memory://` 替身返回的地址永远"能下载"，
  于是"地址是否真的有效"这条断言恒为真。

所以这一层的做法是：**离线测契约**（TTL 上限、归属判定、文件名清洗、降级计数），
**真中间件测事实**（不超卖、能下载、跨租户 403）。两批用例的边界在
`MinioDocumentStorageTest` 与 `RedisLuaStockGateTest` 的类注释里都写明了。
