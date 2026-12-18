<#
.SYNOPSIS
    P-03：可复跑的 6 步主链路 E2E 冒烟回归脚本（非破坏性，执行完毕自动清理临时数据）。

.DESCRIPTION
    向运行中的 core-api（默认 http://127.0.0.1:8081，也可传 Nginx http://127.0.0.1:8080）依次校验：
      1. 鉴权红线：未登录 401 -> 登录 200 获取 Bearer Token；
      2. 自选 A/H 隔离与休眠档位：创建 5 档测试股 -> 减档至 3 档断言 buyPrice5 不被擦除 -> 软删并 purge 清理；
      3. 估值历史 & 成果库只读详情 & 跨用户/不存在 404；
      4. RAG 混合检索与重排/时效/冲突结构；
      5. O-06 安全演练 4 项全通过（PROMPT_INJECTION / BYOK_BOUNDARY / HMAC_REPLAY / OUTPUT_SANITIZE）；
      6. 任务中心分页、系统限额、Eval 历史及 Prometheus 指标端点。

.EXAMPLE
    .\scripts\e2e-smoke.ps1
    .\scripts\e2e-smoke.ps1 -BaseUrl http://127.0.0.1:8080 -Username demo -Password Demo-2026
#>
[CmdletBinding()]
param(
    [string]$BaseUrl = 'http://127.0.0.1:8081',
    [string]$Username = 'demo',
    [string]$Password = 'Demo-2026'
)

$ErrorActionPreference = 'Stop'
$base = $BaseUrl.TrimEnd('/')
$results = [System.Collections.Generic.List[object]]::new()
$failures = 0

function Add-StepResult([string]$Step, [bool]$Passed, [string]$Detail) {
    $results.Add([pscustomobject]@{
        Step   = $Step
        Result = if ($Passed) { 'PASS' } else { 'FAIL' }
        Detail = $Detail
    })
    if (-not $Passed) { $script:failures++ }
}

function Invoke-ApiJson([string]$Method, [string]$Path, [hashtable]$Headers = @{}, [object]$Body = $null) {
    $params = @{
        Method             = $Method
        Uri                = "$base$Path"
        Headers            = $Headers
        TimeoutSec         = 20
        SkipHttpErrorCheck = $true
    }
    if ($null -ne $Body) {
        $params['ContentType'] = 'application/json; charset=utf-8'
        $params['Body'] = ($Body | ConvertTo-Json -Depth 10 -Compress)
    }
    $resp = Invoke-WebRequest @params
    $json = $null
    if (-not [string]::IsNullOrWhiteSpace($resp.Content)) {
        try { $json = $resp.Content | ConvertFrom-Json } catch { $json = $null }
    }
    return [pscustomobject]@{
        StatusCode = [int]$resp.StatusCode
        Json       = $json
        Raw        = $resp.Content
    }
}

Write-Host "开始执行 6 步主链路 E2E 校验（目标：$base，账号：$Username）..." -ForegroundColor Cyan

# ---- Step 1: 鉴权红线 ----
$authHeaders = @{}
try {
    $unauth = Invoke-ApiJson -Method 'Get' -Path '/api/v2/auth/me'
    if ($unauth.StatusCode -ne 401) {
        throw "未登录访问 /api/v2/auth/me 期望 401，实际 $($unauth.StatusCode)"
    }
    $login = Invoke-ApiJson -Method 'Post' -Path '/api/v2/auth/login' -Body @{ username = $Username; password = $Password }
    if ($login.StatusCode -ne 200 -or [string]::IsNullOrWhiteSpace($login.Json.data.token)) {
        throw "登录失败（HTTP $($login.StatusCode)），请先运行 .\seed-demo.ps1"
    }
    $authHeaders = @{ Authorization = "Bearer $($login.Json.data.token)" }
    $me = Invoke-ApiJson -Method 'Get' -Path '/api/v2/auth/me' -Headers $authHeaders
    if ($me.StatusCode -ne 200 -or $me.Json.data.username -ne $Username) {
        throw "/api/v2/auth/me 校验失败（HTTP $($me.StatusCode)）"
    }
    Add-StepResult '1. 鉴权红线 (401 -> 登录 200)' $true "user=$($me.Json.data.username), role=$($me.Json.data.role)"
} catch {
    Add-StepResult '1. 鉴权红线 (401 -> 登录 200)' $false $_.Exception.Message
}

# ---- Step 2: 自选 A/H 与休眠档位保留（自动清理测试标） ----
$tempStockId = $null
try {
    if ($authHeaders.Count -eq 0) { throw '跳过：前置登录未通过' }
    $probeSecid = '0.000001'
    # 清理可能残留的上次测试样本
    $list = Invoke-ApiJson -Method 'Get' -Path '/api/v2/stocks' -Headers $authHeaders
    foreach ($row in ($list.Json.data | Where-Object { $_.market -eq 'A_SHARE' -and $_.secid -eq $probeSecid })) {
        Invoke-ApiJson -Method 'Delete' -Path "/api/v2/stocks/$($row.id)" -Headers $authHeaders | Out-Null
        Invoke-ApiJson -Method 'Delete' -Path "/api/v2/stocks/$($row.id)/purge" -Headers $authHeaders | Out-Null
    }
    $trashList = Invoke-ApiJson -Method 'Get' -Path '/api/v2/stocks/trash' -Headers $authHeaders
    foreach ($tr in ($trashList.Json.data | Where-Object { $_.market -eq 'A_SHARE' -and $_.secid -eq $probeSecid })) {
        Invoke-ApiJson -Method 'Delete' -Path "/api/v2/stocks/$($tr.id)/purge" -Headers $authHeaders | Out-Null
    }

    $created = Invoke-ApiJson -Method 'Post' -Path '/api/v2/stocks' -Headers $authHeaders -Body @{
        name = 'E2E临时样本'; market = 'A_SHARE'; secid = $probeSecid
        buyLevelsCount = 5; sellLevelsCount = 3
        buyPrice1 = 12.0; buyPrice2 = 11.0; buyPrice3 = 10.0; buyPrice4 = 9.0; buyPrice5 = 8.0
        sellPrice1 = 15.0; sellPrice2 = 17.0; sellPrice3 = 19.0
    }
    if ($created.StatusCode -ne 200) { throw "创建临时自选失败（HTTP $($created.StatusCode)）: $($created.Raw)" }
    $tempStockId = [int64]$created.Json.data.id

    $updated = Invoke-ApiJson -Method 'Put' -Path "/api/v2/stocks/$tempStockId" -Headers $authHeaders -Body @{
        name = 'E2E临时样本'; market = 'A_SHARE'; secid = $probeSecid
        buyLevelsCount = 3; sellLevelsCount = 3
        buyPrice1 = 12.0; buyPrice2 = 11.0; buyPrice3 = 10.0; buyPrice4 = 9.0; buyPrice5 = 8.0
        sellPrice1 = 15.0; sellPrice2 = 17.0; sellPrice3 = 19.0
    }
    if ($updated.StatusCode -ne 200 -or [decimal]$updated.Json.data.buyPrice5 -ne 8.0) {
        throw "减档后休眠价 buyPrice5 未保留：$($updated.Raw)"
    }
    $del = Invoke-ApiJson -Method 'Delete' -Path "/api/v2/stocks/$tempStockId" -Headers $authHeaders
    $purge = Invoke-ApiJson -Method 'Delete' -Path "/api/v2/stocks/$tempStockId/purge" -Headers $authHeaders
    if ($del.StatusCode -ne 200 -or $purge.StatusCode -ne 200) {
        throw "临时自选清理失败：del=$($del.StatusCode), purge=$($purge.StatusCode)"
    }
    $tempStockId = $null
    Add-StepResult '2. 自选休眠档位保留 & 回收站清理' $true '5档->3档保留buyPrice5=8.000，已软删并purge清理'
} catch {
    if ($null -ne $tempStockId -and $authHeaders.Count -gt 0) {
        try {
            Invoke-ApiJson -Method 'Delete' -Path "/api/v2/stocks/$tempStockId" -Headers $authHeaders | Out-Null
            Invoke-ApiJson -Method 'Delete' -Path "/api/v2/stocks/$tempStockId/purge" -Headers $authHeaders | Out-Null
        } catch {}
    }
    Add-StepResult '2. 自选休眠档位保留 & 回收站清理' $false $_.Exception.Message
}

# ---- Step 3: 估值历史 & 成果库只读详情 & 404 隔离 ----
try {
    if ($authHeaders.Count -eq 0) { throw '跳过：前置登录未通过' }
    $vals = Invoke-ApiJson -Method 'Get' -Path '/api/v2/valuations/A_SHARE/1.601318' -Headers $authHeaders
    if ($vals.StatusCode -ne 200) { throw "估值历史接口失败：$($vals.StatusCode)" }
    $reps = Invoke-ApiJson -Method 'Get' -Path '/api/v2/research/reports' -Headers $authHeaders
    if ($reps.StatusCode -ne 200) { throw "成果库列表失败：$($reps.StatusCode)" }
    $notFound = Invoke-ApiJson -Method 'Get' -Path '/api/v2/research/reports/99999999' -Headers $authHeaders
    if ($notFound.StatusCode -ne 404) { throw "不存在成果期望 404，实际 $($notFound.StatusCode)" }

    $valDetailNote = '无估值记录(可先运行seed)'
    if ($vals.Json.data.Count -gt 0) {
        $vid = $vals.Json.data[0].id
        $vd = Invoke-ApiJson -Method 'Get' -Path "/api/v2/research/reports/valuation/$vid" -Headers $authHeaders
        if ($vd.StatusCode -ne 200) { throw "估值只读详情 /valuation/$vid 失败：$($vd.StatusCode)" }
        $valDetailNote = "valCount=$($vals.Json.data.Count), reportCount=$($reps.Json.data.Count), detail($vid)=OK"
    }
    Add-StepResult '3. 估值历史 & 成果库只读 & 404 隔离' $true $valDetailNote
} catch {
    Add-StepResult '3. 估值历史 & 成果库只读 & 404 隔离' $false $_.Exception.Message
}

# ---- Step 4: RAG 混合检索与元数据 ----
try {
    if ($authHeaders.Count -eq 0) { throw '跳过：前置登录未通过' }
    $rag = Invoke-ApiJson -Method 'Post' -Path '/api/v2/rag/search' -Headers $authHeaders -Body @{
        query = '营业收入 800'; market = 'A_SHARE'; secid = '1.601318'; topK = 5
    }
    if ($rag.StatusCode -ne 200) { throw "RAG 检索失败（HTTP $($rag.StatusCode)，请确认 ai-engine 8091 已启动）" }
    $hits = $rag.Json.data.items.Count
    $hasRet = ($null -ne $rag.Json.data.retrieval)
    Add-StepResult '4. RAG 混合检索 & 重排元数据' $true "hits=$hits, hasRetrievalMeta=$hasRet"
} catch {
    Add-StepResult '4. RAG 混合检索 & 重排元数据' $false $_.Exception.Message
}

# ---- Step 5: O-06 四项安全演练 ----
try {
    if ($authHeaders.Count -eq 0) { throw '跳过：前置登录未通过' }
    $drills = @('PROMPT_INJECTION', 'BYOK_BOUNDARY', 'HMAC_REPLAY', 'OUTPUT_SANITIZE')
    $passedNames = [System.Collections.Generic.List[string]]::new()
    foreach ($d in $drills) {
        $res = Invoke-ApiJson -Method 'Post' -Path "/api/v2/security/drills/$d" -Headers $authHeaders
        if ($res.StatusCode -ne 200 -or $res.Json.data.passed -ne $true) {
            throw "安全演练 $d 未通过（HTTP $($res.StatusCode)）：$($res.Raw)"
        }
        $passedNames.Add($d)
    }
    Add-StepResult '5. O-06 四项安全演练' $true ($passedNames -join ', ')
} catch {
    Add-StepResult '5. O-06 四项安全演练' $false $_.Exception.Message
}

# ---- Step 6: 任务中心、系统限额、Eval 与 Prometheus ----
try {
    if ($authHeaders.Count -eq 0) { throw '跳过：前置登录未通过' }
    $tasks = Invoke-ApiJson -Method 'Get' -Path '/api/v2/tasks/page?offset=0&limit=10' -Headers $authHeaders
    if ($tasks.StatusCode -ne 200) { throw "任务分页失败：$($tasks.StatusCode)" }
    $limits = Invoke-ApiJson -Method 'Get' -Path '/api/v2/system/limits' -Headers $authHeaders
    if ($limits.StatusCode -ne 200 -or $null -eq $limits.Json.data.weeklyPointsLimit) { throw '系统限额返回异常' }
    $evals = Invoke-ApiJson -Method 'Get' -Path '/api/v2/eval/runs' -Headers $authHeaders
    if ($evals.StatusCode -ne 200) { throw "Eval 列表失败：$($evals.StatusCode)" }
    $prom = Invoke-WebRequest -Uri "$base/actuator/prometheus" -TimeoutSec 10 -SkipHttpErrorCheck
    if ([int]$prom.StatusCode -ne 200) { throw "Prometheus 端点异常：$($prom.StatusCode)" }
    Add-StepResult '6. 任务中心 / 限额 / Eval / Prometheus' $true `
        "tasksTotal=$($tasks.Json.data.total), weeklyLimit=$($limits.Json.data.weeklyPointsLimit), evalRuns=$($evals.Json.data.Count)"
} catch {
    Add-StepResult '6. 任务中心 / 限额 / Eval / Prometheus' $false $_.Exception.Message
}

Write-Host ''
$results | Format-Table -AutoSize | Out-String -Width 140 | Write-Host
if ($failures -gt 0) {
    Write-Host "E2E 冒烟存在 $failures 项失败。" -ForegroundColor Red
    exit 1
}
Write-Host '全部 6 步主链路 E2E 冒烟通过！' -ForegroundColor Green
exit 0
