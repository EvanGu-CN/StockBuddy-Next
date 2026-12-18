<#
.SYNOPSIS
    一键生成（或重置并生成）本地示例数据（demo / admin_demo，全量标注为示例数据）。

.DESCRIPTION
    依赖本地 MySQL（通过 deploy/.env 连接 stockbuddy_v2）与运行中的 core-api（默认 http://127.0.0.1:8081）。
    若 ai-engine（8091）同时在运行，还会顺带上传 2 份示例 PDF 并生成离线 Eval 基线。
    绝不修改除 demo / admin_demo 之外的任何真实用户数据。

.EXAMPLE
    .\seed-demo.ps1
    .\seed-demo.ps1 -Reset
#>
[CmdletBinding()]
param(
    [string]$BaseUrl = 'http://127.0.0.1:8081',
    [switch]$Reset
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
if ([string]::IsNullOrEmpty($root)) { $root = (Get-Location).Path }

$py = Join-Path $root 'services\ai-engine\.venv\Scripts\python.exe'
$script = Join-Path $root 'scripts\demo_seed.py'
if (-not (Test-Path $py)) { throw "未找到 Python 虚拟环境：$py" }

if ($Reset) {
    Write-Host '正在清理旧演示账号数据（仅限 demo / admin_demo）...' -ForegroundColor Yellow
    & $py $script reset
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

Write-Host "正在向 $BaseUrl 注入本地示例数据（所有合成记录均标为【示例数据】）..." -ForegroundColor Cyan
& $py $script seed --base-url $BaseUrl
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host ''
Write-Host '演示账号已就绪：' -ForegroundColor Green
Write-Host '  普通演示用户：demo / Demo-2026'
Write-Host '  管理员示例号：admin_demo / Admin-2026'
