<#
    AgentHub 本地启动脚本 —— 一键跑起来，不需要任何中间件。

    用法：
      powershell -NoProfile -ExecutionPolicy Bypass -File "E:\Projects\agenthub\run-app.ps1"
      powershell -NoProfile -ExecutionPolicy Bypass -File "E:\Projects\agenthub\run-app.ps1" -Port 9090 -SkipBuild
      powershell -NoProfile -ExecutionPolicy Bypass -File "E:\Projects\agenthub\run-app.ps1" -Stop

    为什么要有这个脚本（踩过的坑，别再踩）：
      1. 本机 `server.port` 会被环境里的变量覆盖成一个奇怪的值（实测被顶到 65024，
         而那个端口正好被别的进程占着，于是启动直接失败并提示 "port ... is already in use"，
         日志里完全看不出是被谁改的）。所以这里用**系统属性**显式钉死端口 ——
         系统属性优先级高于环境变量与 application.yml，是唯一稳妥的做法。
      2. Windows 上 `clean` 删不掉正在被 JVM 占用的 jar。所以重跑前必须先停掉旧进程，
         否则报"文件被另一个进程使用"。-Stop 就是干这个的，且只杀命令行里带 agenthub-app 的进程。
      3. PowerShell 会把 `-Dfile.encoding=UTF-8` 这类参数拆坏（`-Dfile` 被吃掉，
         java 报 "找不到或无法加载主类 .encoding=UTF-8"）。所以 -D 参数必须用单引号包住。
#>

[CmdletBinding()]
param(
    [int]$Port = 18080,
    [switch]$SkipBuild,
    [switch]$Stop
)

$ErrorActionPreference = "Stop"
$root = "E:\Projects\agenthub"
$jar = Join-Path $root "agenthub-app\target\agenthub-app-1.0.0-SNAPSHOT.jar"
$java = "E:\Java\jdk-21\bin\java.exe"
$env:JAVA_HOME = "E:\Java\jdk-21"

function Stop-AgentHub {
    $procs = Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.CommandLine -like "*agenthub-app*" }
    if ($procs) {
        foreach ($p in $procs) {
            Write-Host "停止进程 pid=$($p.ProcessId)"
            Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
        }
    } else {
        Write-Host "没有正在运行的 AgentHub 进程"
    }
}

function Stop-OnFailure {
    Stop-AgentHub
    Write-Host ""
    Write-Host "构建失败：本次没有启动任何新进程，旧进程也已清理。" -ForegroundColor Red
    exit 1
}

if ($Stop) {
    Stop-AgentHub
    exit 0
}

# 旧进程占着 jar，clean 会失败，所以先停
Stop-AgentHub

if (-not $SkipBuild) {
    Write-Host "构建中（含全部单测）..."
    # 注意：这里不能加 try/catch —— $ErrorActionPreference = "Stop" 下，
    # powershell.exe 的非零退出不会变成终止性错误，会静默走过去。
    # 所以按退出码显式判断，失败就停，绝不在构建失败的情况下启动一个旧 jar。
    powershell -NoProfile -ExecutionPolicy Bypass -File "E:\Projects\_tmp\run-mvn.ps1" `
        -PomDir $root -Goals "clean package" -LogFile "E:\Projects\_tmp\agenthub_run-app.log"
    if ($LASTEXITCODE -ne 0) { Stop-OnFailure }
}

if (-not (Test-Path $jar)) {
    Write-Host "找不到 $jar" -ForegroundColor Red
    exit 1
}

# ★ #26-1：提醒前端是否存在 —— 因为"jar 里有没有界面"取决于**打包时** dist 在不在。
#
# 为什么是提醒而不是失败：agenthub-app 的 pom 把 ../../agenthub-web/dist 并进了 classes/static/，
# 而那个目录**不存在时 Maven 只打一句 skip、不会失败**（刻意如此，见那段注释）。
# 于是会出现一种很难自查的状态：服务起得来、接口全通、但 GET / 是 404 ——
# 看起来像后端坏了，实际只是前端从没构建过。
# 这里把它说清楚：要么去构建，要么知道这个 jar 本来就没有界面。
$dist = "E:\Projects\agenthub-web\dist\index.html"
if (-not (Test-Path $dist)) {
    Write-Host "⚠️  前端 dist 不存在（$dist）" -ForegroundColor Yellow
    Write-Host "    → 这个 jar 里【没有界面】，浏览器打开 / 会是 404（接口不受影响）。" -ForegroundColor Yellow
    Write-Host "    → 要界面请先： cd E:\Projects\agenthub-web ; npm run build ; 再去 E:\Projects\agenthub 重新 package。" -ForegroundColor Yellow
} else {
    $age = (Get-Item $dist).LastWriteTime
    Write-Host "前端 dist 就绪（构建于 $age）—— jar 里应带界面，浏览器直接打开 根路径 即可。" -ForegroundColor Green
}

Write-Host ""
Write-Host "启动 AgentHub，端口 $Port"
Write-Host "  控制台界面 http://127.0.0.1:$Port/"
Write-Host "  健康检查   http://127.0.0.1:$Port/actuator/health"
Write-Host "  流式对话   http://127.0.0.1:$Port/api/chat/stream?tenantId=tenant-a&question=差旅报销住宿费上限"
Write-Host "  非流式     POST http://127.0.0.1:$Port/api/chat/ask"
Write-Host "  停止       powershell -File run-app.ps1 -Stop"
Write-Host ""

& $java '-Dfile.encoding=UTF-8' "-Dserver.port=$Port" -jar $jar
