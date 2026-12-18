<#
.SYNOPSIS
    停止 StockBuddy-Next 本地开发全栈（ai-engine 8091 + core-api 8081 + 前端 5173）。

.DESCRIPTION
    逐个端口查找监听进程并强制结束；未在运行的端口直接跳过。

.EXAMPLE
    .\stop-dev.ps1
#>
[CmdletBinding()]
param()

$pauseOnExit = $false
try {
    $parentId = (Get-CimInstance Win32_Process -Filter "ProcessId = $PID" -ErrorAction Stop).ParentProcessId
    $pauseOnExit = (Get-Process -Id $parentId -ErrorAction Stop).ProcessName -eq 'explorer'
} catch {
    $pauseOnExit = $false
}

function Stop-PortService([int]$Port, [string]$Name) {
    $ownerIds = Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue |
        Select-Object -ExpandProperty OwningProcess -Unique
    if ($null -eq $ownerIds) {
        Write-Host "$Name 未在运行（端口 $Port）" -ForegroundColor DarkGray
        return
    }
    foreach ($ownerId in $ownerIds) {
        try {
            Stop-Process -Id $ownerId -Force -ErrorAction Stop
            Write-Host "$Name 已停止（端口 $Port，进程 $ownerId）" -ForegroundColor Green
        } catch {
            Write-Host "$Name 停止失败（端口 $Port，进程 $ownerId）：$($_.Exception.Message)" -ForegroundColor Red
        }
    }
}

try {
    Stop-PortService 8081 'core-api'
    Stop-PortService 8091 'ai-engine'
    Stop-PortService 5173 'web'
} finally {
    if ($pauseOnExit) { Read-Host '按回车键关闭窗口' | Out-Null }
}
