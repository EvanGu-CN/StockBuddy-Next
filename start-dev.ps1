<#
.SYNOPSIS
    一键启动 StockBuddy-Next 本地开发全栈（ai-engine 8091 + core-api 8081 + 前端 5173）。

.DESCRIPTION
    1. 从 deploy/.env 注入数据库 / Redis / HMAC / Fernet 等环境变量；
    2. 用 services/ai-engine/.venv 启动 ai-engine；
    3. 用 JDK 21 通过 mvn spring-boot:run 启动 core-api（每次都会重新编译，保证代码是最新的）；
    4. 用 npm 启动 Vite 前端；
    5. 日志写入 %TEMP%\sb2-ai-engine-dev.log、sb2-core-api-dev.log、sb2-web-dev.log。

.EXAMPLE
    .\start-dev.ps1
#>
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
if ([string]::IsNullOrEmpty($root)) { $root = (Get-Location).Path }
$logRoot = [System.IO.Path]::GetTempPath()

# 双击运行时资源管理器拉起进程后窗口会立刻消失，停在结尾等回车，方便看报错
$pauseOnExit = $false
try {
    $parentId = (Get-CimInstance Win32_Process -Filter "ProcessId = $PID" -ErrorAction Stop).ParentProcessId
    $pauseOnExit = (Get-Process -Id $parentId -ErrorAction Stop).ProcessName -eq 'explorer'
} catch {
    $pauseOnExit = $false
}

function Test-PortUp([int]$Port) {
    return [bool](Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue)
}

function Show-LogTail([string]$Path, [string]$Name) {
    if (Test-Path $Path) {
        Write-Host "---- $Name 日志尾部（$Path）----" -ForegroundColor Yellow
        Get-Content -Path $Path -Tail 20 -ErrorAction SilentlyContinue | ForEach-Object { Write-Host $_ }
    }
}

function Wait-PortUp([int]$Port, [string]$Name, [int]$TimeoutSeconds = 120) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-PortUp $Port) {
            Write-Host "  $Name 已就绪（端口 $Port）" -ForegroundColor Green
            return $true
        }
        Start-Sleep -Milliseconds 800
    }
    Write-Warning "$Name 在 $TimeoutSeconds 秒内未监听端口 $Port，请查看日志"
    return $false
}

try {
    # ---- 1. 注入 deploy/.env（明文密钥不进仓库、不打印） ----
    $envFile = Join-Path $root 'deploy\.env'
    if (-not (Test-Path $envFile)) { throw "未找到 $envFile，请先从 deploy/.env.example 复制一份" }
    Get-Content -Encoding UTF8 $envFile | ForEach-Object {
        if ($_ -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$') {
            [Environment]::SetEnvironmentVariable($matches[1], $matches[2].Trim(), 'Process')
        }
    }

    # ---- 2. 锁定 JDK 21 ----
    # Windows PowerShell 5.1 会把原生命令的 stderr 转成错误流：在 ErrorActionPreference='Stop' 下，
    # java -version（版本信息固定写 stderr）会直接抛 NativeCommandError，消息就是 stderr 首行，
    # 例如 java version "1.8.0_202"，导致脚本还没判断版本就失败。因此调用期间临时放宽该偏好。
    function Get-JavaVersionText([string]$JavaExe) {
        $prevPreference = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            return (& $JavaExe -version 2>&1 | Out-String)
        } catch {
            return ''
        } finally {
            $ErrorActionPreference = $prevPreference
        }
    }

    function Test-IsJava21([string]$JavaHomeDir) {
        if ([string]::IsNullOrWhiteSpace($JavaHomeDir)) { return $false }
        $javaExe = Join-Path $JavaHomeDir 'bin\java.exe'
        if (-not (Test-Path $javaExe)) { return $false }
        return ((Get-JavaVersionText $javaExe) -match 'version\s+"21\.')
    }

    if (-not (Test-IsJava21 $env:JAVA_HOME)) {
        $detectedJdk = $null
        $jdkRoot = Join-Path $HOME '.jdks'
        if (Test-Path $jdkRoot) {
            $detectedJdk = Get-ChildItem -Path $jdkRoot -Directory -Filter 'jdk-21*' |
                Sort-Object Name -Descending |
                Where-Object { Test-IsJava21 $_.FullName } |
                Select-Object -First 1 -ExpandProperty FullName
        }
        if ($detectedJdk) {
            $env:JAVA_HOME = $detectedJdk
        } else {
            $javaOnPath = Get-Command java -ErrorAction SilentlyContinue
            if ($javaOnPath -and ((Get-JavaVersionText $javaOnPath.Source) -match 'version\s+"21\.')) {
                $env:JAVA_HOME = Split-Path (Split-Path $javaOnPath.Source -Parent) -Parent
            } else {
                throw '未找到 JDK 21，请先安装 JDK 21 并设置 JAVA_HOME'
            }
        }
    }
    $env:Path = "$env:JAVA_HOME\bin;$env:Path"

    # ---- 3. ai-engine（8091） ----
    $aiDir = Join-Path $root 'services\ai-engine'
    $aiPython = Join-Path $aiDir '.venv\Scripts\python.exe'
    $aiLog = Join-Path $logRoot 'sb2-ai-engine-dev.log'
    if (-not (Test-Path $aiPython)) { throw "未找到 $aiPython，请先创建 services/ai-engine/.venv" }
    if (Test-PortUp 8091) {
        Write-Host 'ai-engine 已在运行（8091），跳过启动' -ForegroundColor Yellow
    } else {
        Write-Host '启动 ai-engine（8091）...'
        $aiCommand = "`$env:PYTHONPATH='$aiDir'; & '$aiPython' -m uvicorn main:app --host 127.0.0.1 --port 8091 *> '$aiLog'"
        Start-Process -FilePath 'powershell.exe' -ArgumentList '-NoProfile', '-Command', $aiCommand `
            -WorkingDirectory $aiDir -WindowStyle Hidden | Out-Null
        if (-not (Wait-PortUp 8091 'ai-engine' 90)) {
            Show-LogTail $aiLog 'ai-engine'
        }
    }

    # ---- 4. core-api（8081） ----
    $coreLog = Join-Path $logRoot 'sb2-core-api-dev.log'
    if (Test-PortUp 8081) {
        Write-Host 'core-api 已在运行（8081），跳过启动' -ForegroundColor Yellow
    } else {
        Write-Host '启动 core-api（8081，首次需重新编译，约 20~60 秒）...'
        $coreCommand = "mvn -f services/core-api/pom.xml spring-boot:run *> '$coreLog'"
        Start-Process -FilePath 'powershell.exe' -ArgumentList '-NoProfile', '-Command', $coreCommand `
            -WorkingDirectory $root -WindowStyle Hidden | Out-Null
        if (-not (Wait-PortUp 8081 'core-api' 180)) {
            Show-LogTail $coreLog 'core-api'
        }
    }

    # ---- 5. 前端（5173） ----
    $webLog = Join-Path $logRoot 'sb2-web-dev.log'
    if (Test-PortUp 5173) {
        Write-Host '前端已在运行（5173），跳过启动' -ForegroundColor Yellow
    } else {
        if (-not (Get-Command npm -ErrorAction SilentlyContinue)) { throw '未找到 npm，请先安装 Node.js' }
        if (-not (Test-Path (Join-Path $root 'apps\web\node_modules'))) {
            Write-Host '未检测到 apps/web/node_modules，先执行 npm install ...'
            # 同 java -version：npm 的告警走 stderr，PS 5.1 下会被 Stop 偏好当成终止错误
            $prevPreference = $ErrorActionPreference
            $ErrorActionPreference = 'Continue'
            try {
                & npm --prefix apps/web install
            } finally {
                $ErrorActionPreference = $prevPreference
            }
            if ($LASTEXITCODE -ne 0) { throw "npm install 失败（退出码 $LASTEXITCODE），请检查 Node.js 环境" }
        }
        Write-Host '启动前端（5173）...'
        $webCommand = "npm --prefix apps/web run dev *> '$webLog'"
        Start-Process -FilePath 'powershell.exe' -ArgumentList '-NoProfile', '-Command', $webCommand `
            -WorkingDirectory $root -WindowStyle Hidden | Out-Null
        if (-not (Wait-PortUp 5173 'web' 120)) {
            Show-LogTail $webLog 'web'
        }
    }

    Write-Host ''
    Write-Host '启动完成：' -ForegroundColor Cyan
    Write-Host "  ai-engine  http://127.0.0.1:8091  日志 $aiLog"
    Write-Host "  core-api   http://127.0.0.1:8081  日志 $coreLog"
    Write-Host "  web        http://localhost:5173  日志 $webLog"
    $healthScript = Join-Path $root 'scripts\healthcheck.ps1'
    if (Test-Path $healthScript) {
        & $healthScript
        if ($LASTEXITCODE -ne 0) {
            Write-Warning '健康自检发现服务未就绪，请根据上方日志排查后执行 .\start-dev.ps1 恢复'
        }
    }
    Write-Host '停止服务：.\stop-dev.ps1  健康自检：.\scripts\healthcheck.ps1' -ForegroundColor Cyan
} catch {
    Write-Host "启动失败：$($_.Exception.Message)" -ForegroundColor Red
    $pauseOnExit = $true
} finally {
    if ($pauseOnExit) { Read-Host '按回车键关闭窗口' | Out-Null }
}
