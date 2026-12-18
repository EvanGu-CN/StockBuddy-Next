<#
.SYNOPSIS
    N-08 接口 p95 基线：登录后对关键只读接口做串行采样，输出 p50 / p95 / p99。

.DESCRIPTION
    仅使用已存在的只读接口，不写入任何业务数据（不发起估值、不改自选）。
    默认先预热再采样，避免把首次冷启动（连接池、Redis、上游缓存）算进基线。

    采样口径：
      - 串行请求，单请求包含 TCP/HTTP 往返与响应体读取；
      - 任一次返回 >= 400 立即失败并打印状态码，不把错误响应当成快照；
      - K 线第一次可能回源上游，预热阶段会把它填进缓存，采样反映稳态。

.EXAMPLE
    .\perf-baseline.ps1 -Username demo -Password Demo-2026

.EXAMPLE
    .\perf-baseline.ps1 -Username demo -Password Demo-2026 -Iterations 50 -OutFile docs/perf-baseline.md
#>
[CmdletBinding()]
param(
    [string]$BaseUrl = 'http://127.0.0.1:8080',
    [Parameter(Mandatory = $true)][string]$Username,
    [Parameter(Mandatory = $true)][string]$Password,
    [int]$Iterations = 30,
    [int]$Warmup = 5,
    [string]$OutFile = ''
)

$ErrorActionPreference = 'Stop'

function Get-Percentile {
    param([double[]]$Values, [double]$Percent)
    if ($Values.Count -eq 0) { return 0 }
    $sorted = $Values | Sort-Object
    $rank = [int][math]::Ceiling($Percent / 100 * $sorted.Length) - 1
    if ($rank -lt 0) { $rank = 0 }
    return [math]::Round($sorted[$rank], 1)
}

$loginBody = @{ username = $Username; password = $Password } | ConvertTo-Json -Compress
try {
    $login = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/v2/auth/login" `
        -ContentType 'application/json' -Body $loginBody -TimeoutSec 15
} catch {
    throw "登录失败（$BaseUrl）：$($_.Exception.Message)。请先启动 core-api 并确认账号存在。"
}
$token = $login.data.token
if ([string]::IsNullOrWhiteSpace($token)) { throw '登录响应里没有 token，无法继续采样' }
$headers = @{ Authorization = "Bearer $token" }

# 用账号自己的第一只自选作为 K 线 / 估值历史的样本，避免写死某个 secid。
$stocks = (Invoke-RestMethod -Uri "$BaseUrl/api/v2/stocks" -Headers $headers -TimeoutSec 15).data
$sample = $null
if ($null -ne $stocks -and $stocks.Count -gt 0) { $sample = $stocks[0] }

$targets = [System.Collections.Generic.List[object]]::new()
$targets.Add([pscustomobject]@{ Name = '自选列表'; Path = '/api/v2/stocks' })
$targets.Add([pscustomobject]@{ Name = '市场快照'; Path = '/api/v2/market/overview' })
$targets.Add([pscustomobject]@{ Name = '任务中心分页'; Path = '/api/v2/tasks/page?type=ALL&status=ALL&offset=0&limit=20' })
if ($null -ne $sample) {
    $market = [uri]::EscapeDataString($sample.market)
    $secid = [uri]::EscapeDataString($sample.secid)
    $targets.Add([pscustomobject]@{
        Name = "K 线（$($sample.market) $($sample.secid)）"
        Path = "/api/v2/quotes/$market/$secid/kline?range=1y"
    })
    $targets.Add([pscustomobject]@{
        Name = "估值历史（$($sample.market) $($sample.secid)）"
        Path = "/api/v2/valuations/$market/$secid"
    })
} else {
    Write-Warning '该账号没有自选，跳过 K 线与估值历史两项采样'
}

Write-Output "采样目标：$($targets.Count) 个接口 × $Iterations 次（预热 $Warmup 次），串行只读请求"
Write-Output "服务：$BaseUrl  账号：$Username  时间：$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')"
Write-Output ''

$rows = foreach ($target in $targets) {
    $samples = [System.Collections.Generic.List[double]]::new()
    for ($i = 0; $i -lt ($Warmup + $Iterations); $i++) {
        $watch = [System.Diagnostics.Stopwatch]::StartNew()
        $response = Invoke-WebRequest -Uri "$BaseUrl$($target.Path)" -Headers $headers `
            -SkipHttpErrorCheck -TimeoutSec 30
        $watch.Stop()
        if ($response.StatusCode -ge 400) {
            throw "$($target.Name) 返回 HTTP $($response.StatusCode)：$($target.Path)"
        }
        if ($i -ge $Warmup) { $samples.Add($watch.Elapsed.TotalMilliseconds) }
    }
    $values = $samples.ToArray()
    [pscustomobject]@{
        接口 = $target.Name
        次数 = $values.Length
        p50 = Get-Percentile -Values $values -Percent 50
        p95 = Get-Percentile -Values $values -Percent 95
        p99 = Get-Percentile -Values $values -Percent 99
        最大 = [math]::Round(($values | Measure-Object -Maximum).Maximum, 1)
        均值 = [math]::Round(($values | Measure-Object -Average).Average, 1)
    }
}

$rows | Format-Table -AutoSize | Out-String -Width 120 | Write-Output

if ($OutFile -ne '') {
    $lines = [System.Collections.Generic.List[string]]::new()
    $lines.Add('# 接口 p95 基线（N-08）')
    $lines.Add('')
    $lines.Add("- 生成时间：$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')（Asia/Shanghai）")
    $lines.Add("- 服务地址：$BaseUrl")
    $lines.Add("- 采样方式：串行只读请求，预热 $Warmup 次后采样 $Iterations 次；单请求含网络往返与响应体读取")
    $lines.Add('- 口径：p95 为 nearest-rank；>400 的响应直接失败，不计入样本')
    $lines.Add('')
    $lines.Add('| 接口 | 次数 | p50 (ms) | p95 (ms) | p99 (ms) | 最大 (ms) | 均值 (ms) |')
    $lines.Add('| --- | --- | --- | --- | --- | --- | --- |')
    foreach ($row in $rows) {
        $lines.Add("| $($row.接口) | $($row.次数) | $($row.p50) | $($row.p95) | $($row.p99) | $($row.最大) | $($row.均值) |")
    }
    $parent = Split-Path -Parent $OutFile
    if ($parent -ne '' -and -not (Test-Path $parent)) { New-Item -ItemType Directory -Path $parent | Out-Null }
    Set-Content -Path $OutFile -Value ($lines -join [Environment]::NewLine) -Encoding utf8
    Write-Output "已写入 $OutFile"
}
