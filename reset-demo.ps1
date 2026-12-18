<#
.SYNOPSIS
    P-01：清理演示账号（demo / admin_demo）生成的全部示例数据，不触碰其他用户。

.EXAMPLE
    .\reset-demo.ps1
#>
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
if ([string]::IsNullOrEmpty($root)) { $root = (Get-Location).Path }

$py = Join-Path $root 'services\ai-engine\.venv\Scripts\python.exe'
$script = Join-Path $root 'scripts\demo_seed.py'
if (-not (Test-Path $py)) { throw "未找到 Python 虚拟环境：$py" }

& $py $script reset
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
