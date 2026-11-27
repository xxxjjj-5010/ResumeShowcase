$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

$base = 'http://127.0.0.1:8081'
$out = New-Object System.Collections.Generic.List[string]
function Log($s) { $out.Add($s) }

# 1. wait ready
$ready = $false
$deadline = (Get-Date).AddSeconds(90)
while ((Get-Date) -lt $deadline) {
    try {
        $r = Invoke-WebRequest -Uri "$base/api/catalog?page=0&size=1" -TimeoutSec 3 -UseBasicParsing
        if ($r.StatusCode -eq 200) { $ready = $true; break }
    } catch { Start-Sleep -Seconds 2 }
}
Log "READY=$ready"
if (-not $ready) { $out -join "`n" | Out-File -FilePath 'E:\Projects\ResumeShowcase\e2e-result.txt' -Encoding utf8; exit 1 }

# 2. index.html served (same-origin UI)
$idx = Invoke-WebRequest -Uri "$base/" -TimeoutSec 10 -UseBasicParsing
Log ("INDEX status={0} containsTradeHub={1} len={2}" -f $idx.StatusCode, ($idx.Content -match 'TradeHub'), $idx.Content.Length)

# 3. catalog
$cat = Invoke-RestMethod -Uri "$base/api/catalog?page=0&size=3" -TimeoutSec 10
Log ("CATALOG code={0} total={1} returned={2} first={3}" -f $cat.code, $cat.data.total, $cat.data.items.Count, $cat.data.items[0].skuId)

# 4. place order
$body = @{ userId = 'u-e2e'; skuId = 'SKU-P0000'; quantity = 2; amountCents = 19800 } | ConvertTo-Json
$placed = Invoke-RestMethod -Uri "$base/api/orders" -Method Post -Body $body -ContentType 'application/json' -TimeoutSec 15
Log ("PLACE code={0} accepted={1} orderId={2} detail={3}" -f $placed.code, $placed.data.accepted, $placed.data.orderId, $placed.data.detail)
$oid = $placed.data.orderId

# 5. get order + actions
$o1 = Invoke-RestMethod -Uri "$base/api/orders/$oid" -TimeoutSec 10
Log ("ORDER status={0} qty={1}" -f $o1.data.status, $o1.data.quantity)
$acts = Invoke-RestMethod -Uri "$base/api/orders/$oid/actions" -TimeoutSec 10
Log ("ACTIONS " + (($acts.data | ForEach-Object { $_.event }) -join ','))

# 6. pay
$pay = Invoke-RestMethod -Uri "$base/api/orders/$oid/pay" -Method Post -TimeoutSec 15
Log ("PAY code={0} outcome={1} {2}->{3} detail={4}" -f $pay.code, $pay.data.outcome, $pay.data.statusBefore, $pay.data.statusAfter, $pay.data.detail)

# 7. illegal transition: pay again -> STATUS_ILLEGAL
$pay2 = Invoke-RestMethod -Uri "$base/api/orders/$oid/pay" -Method Post -TimeoutSec 15
Log ("PAY_AGAIN code={0} message={1}" -f $pay2.code, $pay2.message)

# 8. ship + confirm
$ship = Invoke-RestMethod -Uri "$base/api/orders/$oid/ship" -Method Post -TimeoutSec 15
Log ("SHIP code={0} outcome={1} ->{2}" -f $ship.code, $ship.data.outcome, $ship.data.statusAfter)
$conf = Invoke-RestMethod -Uri "$base/api/orders/$oid/confirm" -Method Post -TimeoutSec 15
Log ("CONFIRM code={0} outcome={1} ->{2}" -f $conf.code, $conf.data.outcome, $conf.data.statusAfter)

# 9. cancel path on a fresh order
$placed2 = Invoke-RestMethod -Uri "$base/api/orders" -Method Post -Body (@{ userId='u-e2e'; skuId='SKU-P0001'; quantity=1; amountCents=9900 } | ConvertTo-Json) -ContentType 'application/json' -TimeoutSec 15
$oid2 = $placed2.data.orderId
$cancel = Invoke-RestMethod -Uri "$base/api/orders/$oid2/cancel" -Method Post -TimeoutSec 15
Log ("CANCEL code={0} outcome={1} {2}->{3} detail={4}" -f $cancel.code, $cancel.data.outcome, $cancel.data.statusBefore, $cancel.data.statusAfter, $cancel.data.detail)

# 10. oversell attempt: SKU-P0006 has 2 in stock, ask 999
$over = Invoke-RestMethod -Uri "$base/api/orders" -Method Post -Body (@{ userId='u-e2e'; skuId='SKU-P0006'; quantity=999; amountCents=100 } | ConvertTo-Json) -ContentType 'application/json' -TimeoutSec 15
Log ("OVERSELL code={0} message={1}" -f $over.code, $over.message)

# 11. missing sku
$miss = Invoke-RestMethod -Uri "$base/api/orders" -Method Post -Body (@{ userId='u-e2e'; skuId='SKU-NOPE'; quantity=1; amountCents=100 } | ConvertTo-Json) -ContentType 'application/json' -TimeoutSec 15
Log ("MISSING_SKU code={0} message={1}" -f $miss.code, $miss.message)

# 12. gate stats
$gate = Invoke-RestMethod -Uri "$base/api/stock-gate/stats" -TimeoutSec 10
Log ("GATE code={0} active={1} admitted={2} rejected={3} bypassed={4} errors={5} execRejected={6} lifecycle.applied={7}" -f `
    $gate.code, $gate.data.active, $gate.data.admitted, $gate.data.rejected, $gate.data.bypassed, $gate.data.errors, $gate.data.executorRejected, $gate.data.lifecycle.applied)

# 13. diagnostics reachable
$diag = Invoke-RestMethod -Uri "$base/api/trade/diagnostics" -TimeoutSec 15
Log ("DIAG code={0} keys={1}" -f $diag.code, ($diag.data.PSObject.Properties.Name.Count))

# 14. static asset reachable
$js = (Invoke-WebRequest -Uri "$base/" -UseBasicParsing).Content
if ($js -match 'assets/index-[A-Za-z0-9_-]+\.js') {
    $m = $Matches[0]
    $asset = Invoke-WebRequest -Uri "$base/$m" -UseBasicParsing
    Log ("ASSET {0} status={1} len={2}" -f $m, $asset.StatusCode, $asset.RawContentLength)
} else { Log "ASSET not referenced in index.html" }

$out -join "`n" | Out-File -FilePath 'E:\Projects\ResumeShowcase\e2e-result.txt' -Encoding utf8
