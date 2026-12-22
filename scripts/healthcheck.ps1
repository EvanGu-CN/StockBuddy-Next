<#
.SYNOPSIS
    StockBuddy-Next 本地开发三端健康自检（ai-engine 8091 / core-api 8081 / web 5173）。

.DESCRIPTION
    检查端口监听状态；任一服务离线时打印对应日志尾部（最近 20 行）与日志路径，并返回退出码 1。
    可由 start-dev.ps1 自动调用，也可单独执行用于排查“服务静默退出”。

.EXAMPLE
    .\scripts\healthcheck.ps1
#>
[CmdletBinding()]
param()

$logRoot = [System.IO.Path]::GetTempPath()
$services = @(
    @{ Name = 'ai-engine'; Port = 8091; Log = (Join-Path $logRoot 'sb2-ai-engine-dev.log') },
    @{ Name = 'core-api';  Port = 8081; Log = (Join-Path $logRoot 'sb2-core-api-dev.log') },
    @{ Name = 'web';       Port = 5173; Log = (Join-Path $logRoot 'sb2-web-dev.log') }
)

$down = @()
foreach ($svc in $services) {
    $up = [bool](Get-NetTCPConnection -State Listen -LocalPort $svc.Port -ErrorAction SilentlyContinue)
    if ($up) {
        Write-Host "[OK]   $($svc.Name) 端口 $($svc.Port) 正在监听" -ForegroundColor Green
    } else {
        Write-Host "[DOWN] $($svc.Name) 端口 $($svc.Port) 未监听（日志：$($svc.Log)）" -ForegroundColor Red
        $down += $svc
    }
}

if ($down.Count -gt 0) {
    foreach ($svc in $down) {
        if (Test-Path $svc.Log) {
            Write-Host "---- $($svc.Name) 日志尾部（$($svc.Log)）----" -ForegroundColor Yellow
            Get-Content -Path $svc.Log -Tail 20 -ErrorAction SilentlyContinue | ForEach-Object { Write-Host $_ }
        } else {
            Write-Host "---- $($svc.Name) 未找到日志文件：$($svc.Log) ----" -ForegroundColor Yellow
        }
    }
    Write-Host '可执行 .\start-dev.ps1 一键恢复。' -ForegroundColor Yellow
    exit 1
}

exit 0
