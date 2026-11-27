<#
.SYNOPSIS
    并发下单探针：验证 "Redis Lua 原子预扣 + 数据库行锁" 双层防超卖。

.DESCRIPTION
    为什么不用 Start-Job：
      PS 5.1 的 Start-Job 每个作业要起一个独立 PowerShell 进程，50 个作业光是
      启动就要十几秒，而且请求会**错开**发出 —— 那样测出来的是"顺序下单"，
      根本没有并发压力，超卖自然也不会发生。用"并发"验防超卖，前提是请求
      真的同时在飞。

    这里改用 HttpClient 一次性把 N 个 POST 全部发出（SendAsync 不等待），
    再用 Task.WaitAll 统一收口。所有请求共用连接池、几乎同一时刻到达服务端。

.EXAMPLE
    # 库存 2 件，打 50 单，每单 1 件 → 预期 成功=2 失败=48
    .\concurrent-orders.ps1 -SkuId SKU-P0006 -Count 50

.EXAMPLE
    # 同时观察闸门统计（另开一个窗口）
    .\concurrent-orders.ps1 -SkuId SKU-P0006 -Count 50 -ShowStats
#>
[CmdletBinding()]
param(
    [string]$BaseUrl = "http://localhost:8081",
    [string]$SkuId = "SKU-P0006",
    [int]$Count = 50,
    [int]$Quantity = 1,
    [long]$AmountCents = 9900,
    [string]$UserId = "u-bench",
    # 打完之后顺便拉一次闸门统计：active/admitted/rejected/bypassed 四个数
    # 才是"挡在数据库之外"这句话的证据，光看成功数只能证明没超卖。
    [switch]$ShowStats
)

$ErrorActionPreference = "Stop"

function Get-Stats {
    try {
        $r = Invoke-RestMethod -Uri "$BaseUrl/api/stock-gate/stats" -Method Get -TimeoutSec 5
        return $r.data
    } catch {
        return $null
    }
}

$before = Get-Stats
if ($null -ne $before) {
    Write-Host ("闸门初始状态: active={0} admitted={1} rejected={2} bypassed={3}" -f `
        $before.active, $before.admitted, $before.rejected, $before.bypassed)
    if (-not $before.active) {
        Write-Warning "active=false：闸门没打开，这次测的是单层（数据库行锁）。启动时加 --tradehub.stock.gate-enabled=true"
    }
}

$body = @{
    userId      = $UserId
    skuId       = $SkuId
    quantity    = $Quantity
    amountCents = $AmountCents
} | ConvertTo-Json -Compress

# 一个 HttpClient 复用到所有请求：每次 New-Object 会各自建连接池，
# 那样 50 个请求会先花时间在 TCP/TLS 握手上，反而把并发打散。
$handler = New-Object System.Net.Http.HttpClientHandler
$handler.MaxConnectionsPerServer = [int]::MaxValue
$client = New-Object System.Net.Http.HttpClient($handler)
$client.Timeout = [TimeSpan]::FromSeconds(30)

Write-Host ("并发下单 {0} 笔：sku={1} qty={2} → {3}/api/orders" -f $Count, $SkuId, $Quantity, $BaseUrl)

$sw = [System.Diagnostics.Stopwatch]::StartNew()
$tasks = @()
for ($i = 1; $i -le $Count; $i++) {
    # 每次都要新建 StringContent：同一个 Content 对象被第二次 SendAsync 使用时
    # 会抛 InvalidOperationException（流已被读过），而那个异常看起来像业务报错。
    $content = New-Object System.Net.Http.StringContent($body, [System.Text.Encoding]::UTF8, "application/json")
    $tasks += $client.PostAsync("$BaseUrl/api/orders", $content)
}
[System.Threading.Tasks.Task]::WaitAll($tasks)
$sw.Stop()

$ok = 0
$fail = 0
$reasons = @{}
foreach ($t in $tasks) {
    $resp = $t.Result
    $text = $resp.Content.ReadAsStringAsync().Result
    try { $json = $text | ConvertFrom-Json } catch { $json = $null }

    if ($null -ne $json -and $json.code -eq 0) {
        $ok++
    } else {
        $fail++
        $msg = if ($null -ne $json) { "$($json.code) $($json.message)" } else { "HTTP $([int]$resp.StatusCode)" }
        if ($reasons.ContainsKey($msg)) { $reasons[$msg]++ } else { $reasons[$msg] = 1 }
    }
}

$client.Dispose()

Write-Host ""
Write-Host ("耗时 {0:N0} ms  成功={1}  失败={2}" -f $sw.ElapsedMilliseconds, $ok, $fail)
if ($reasons.Count -gt 0) {
    Write-Host "失败原因分布："
    $reasons.GetEnumerator() | Sort-Object -Property Value -Descending | ForEach-Object {
        Write-Host ("  {0} × {1}" -f $_.Value, $_.Key)
    }
}

$after = Get-Stats
if ($null -ne $after) {
    Write-Host ""
    Write-Host ("闸门状态: active={0} admitted={1} rejected={2} bypassed={3} errors={4}" -f `
        $after.active, $after.admitted, $after.rejected, $after.bypassed, $after.errors)
    if ($null -ne $before) {
        Write-Host ("本次增量: admitted +{0}  rejected +{1}  bypassed +{2}" -f `
            ($after.admitted - $before.admitted), ($after.rejected - $before.rejected), ($after.bypassed - $before.bypassed))
    }
    if ($after.bypassed -gt 0) {
        Write-Warning "bypassed>0：有请求走了降级放行（Redis 不可用）。此时仍不超卖，因为数据库是最终裁决方。"
    }
}

# 判据：成功数不能超过库存。脚本不知道库存是多少，所以把判断留给调用者 ——
# 但把"成功数"打印在最显眼的位置，避免看了一堆日志却漏掉这一个数字。
Write-Host ""
Write-Host ("结论：成功 {0} 笔。" -f $ok) -ForegroundColor Cyan
