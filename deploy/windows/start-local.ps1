<#
.SYNOPSIS
openchat 电脑端一键启动脚本（本地后台运行 openchat-server.jar 并自动拉起 Web 控制台）。

.DESCRIPTION
自动定位 JDK 21 与 server/jvm/build/libs/openchat-server.jar，在仓外隔离目录初始化
data / secrets / openchat.env 与 EC P-256 身份私钥，后台启动服务并完成健康探活、
可选的首次管理员账号初始化，最后在默认浏览器打开统一 Web 控制台。
#>
[CmdletBinding()]
param(
    [int]$Port = 18080,
    [string]$RunDir = "",
    [string]$AdminAccount = "admin",
    [string]$AdminPassword = "",
    [switch]$ConsoleOnly,
    [switch]$NoBrowser,
    [switch]$NoTunnel,
    [ValidateSet("auto", "cloudflared", "localhost.run", "serveo", "relay")]
    [string]$TunnelMode = "auto",
    [switch]$SkipAdminInit,
    [switch]$NoPause
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

function Resolve-Java21 {
    $candidates = New-Object System.Collections.Generic.List[string]
    if ($env:JAVA_HOME) {
        $candidates.Add((Join-Path $env:JAVA_HOME "bin\java.exe"))
    }
    if ($env:OPENCHATCTL_JAVA_HOME) {
        $candidates.Add((Join-Path $env:OPENCHATCTL_JAVA_HOME "bin\java.exe"))
    }
    if (Test-Path "D:\tools\jdk21") {
        Get-ChildItem "D:\tools\jdk21" -Directory -ErrorAction SilentlyContinue | ForEach-Object {
            $candidates.Add((Join-Path $_.FullName "bin\java.exe"))
        }
    }
    if ($env:ProgramFiles) {
        $adoptium = Join-Path $env:ProgramFiles "Eclipse Adoptium"
        if (Test-Path $adoptium) {
            Get-ChildItem $adoptium -Directory -Filter "jdk-21*" -ErrorAction SilentlyContinue | ForEach-Object {
                $candidates.Add((Join-Path $_.FullName "bin\java.exe"))
            }
        }
    }
    $cmdJava = Get-Command "java.exe" -ErrorAction SilentlyContinue
    if ($cmdJava) {
        $candidates.Add($cmdJava.Source)
    }

    foreach ($exe in ($candidates | Select-Object -Unique)) {
        if (-not $exe -or -not (Test-Path -LiteralPath $exe)) { continue }
        $verOut = (& cmd /c "`"$exe`" -version 2>&1") -join "`n"
        if ($verOut -match 'version\s+"(\d+)') {
            $major = [int]$Matches[1]
            if ($major -ge 21) {
                return $exe
            }
        }
    }
    throw "未找到 JDK 21+（请安装 Temurin JDK 21 或设置 JAVA_HOME 后重试）。"
}

function Test-ServerAlive {
    param([int]$CheckPort)
    try {
        $req = Invoke-WebRequest -Uri "http://127.0.0.1:$CheckPort/api/server/v1/metadata" `
            -Method Get -Headers @{ "X-Openchat-Api-Version" = "v1" } -TimeoutSec 2 -UseBasicParsing
        return ($req.StatusCode -eq 200)
    } catch {
        return $false
    }
}

function Test-DesktopAppReady {
    param([int]$CheckPort)
    try {
        $req = Invoke-WebRequest -Uri "http://127.0.0.1:$CheckPort/console/app/" `
            -Method Get -TimeoutSec 2 -UseBasicParsing
        return ($req.StatusCode -eq 200)
    } catch {
        return $false
    }
}

function Stop-StaleServerProcess {
    param(
        [int]$TargetPid,
        [int]$CheckPort
    )
    Stop-Process -Id $TargetPid -Force -ErrorAction SilentlyContinue
    for ($i = 0; $i -lt 20; $i++) {
        $still = Get-Process -Id $TargetPid -ErrorAction SilentlyContinue
        if (-not $still -and -not (Test-ServerAlive -CheckPort $CheckPort)) {
            return
        }
        Start-Sleep -Milliseconds 500
    }
}

function Ensure-EcPrivateKey {
    param([string]$JavaExe, [string]$KeyPath, [string]$TmpDir)
    if (Test-Path -LiteralPath $KeyPath) { return }
    $javaFile = Join-Path $TmpDir "GenEcKeyLocal.java"
    $beginTag = ("-" * 5) + "BEGIN PRIVATE KEY" + ("-" * 5)
    $endTag = ("-" * 5) + "END PRIVATE KEY" + ("-" * 5)
    $src = @"
import java.nio.file.*;
import java.security.*;
import java.security.spec.*;
import java.util.*;
public class GenEcKeyLocal {
  public static void main(String[] args) throws Exception {
    KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
    kpg.initialize(new ECGenParameterSpec("secp256r1"));
    KeyPair kp = kpg.generateKeyPair();
    String b64 = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(kp.getPrivate().getEncoded());
    String pem = "$beginTag\n" + b64 + "\n$endTag\n";
    Files.writeString(Path.of(args[0]), pem);
  }
}
"@
    try {
        Set-Content -LiteralPath $javaFile -Value $src -Encoding ASCII
        & $JavaExe $javaFile $KeyPath
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $KeyPath)) {
            throw "EC P-256 身份私钥生成失败，退出码：$LASTEXITCODE"
        }
    } finally {
        Remove-Item -LiteralPath $javaFile -Force -ErrorAction SilentlyContinue
    }
}

function Get-LanIpv4Addresses {
    try {
        Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
            Where-Object {
                $_.IPAddress -ne "127.0.0.1" -and
                -not $_.IPAddress.StartsWith("169.254.") -and
                $_.AddressState -eq "Preferred"
            } |
            Select-Object -ExpandProperty IPAddress -Unique
    } catch {
        @()
    }
}

function Resolve-DesktopBrowser {
    $candidates = @()
    if (${env:ProgramFiles(x86)}) {
        $candidates += (Join-Path ${env:ProgramFiles(x86)} "Microsoft\Edge\Application\msedge.exe")
        $candidates += (Join-Path ${env:ProgramFiles(x86)} "Google\Chrome\Application\chrome.exe")
    }
    if ($env:ProgramFiles) {
        $candidates += (Join-Path $env:ProgramFiles "Microsoft\Edge\Application\msedge.exe")
        $candidates += (Join-Path $env:ProgramFiles "Google\Chrome\Application\chrome.exe")
    }
    foreach ($exe in $candidates) {
        if ($exe -and (Test-Path -LiteralPath $exe)) {
            return $exe
        }
    }
    return $null
}

function Open-DesktopWindow {
    param(
        [string]$TargetUrl,
        [string]$RunPath
    )
    $browser = Resolve-DesktopBrowser
    if ($browser) {
        $profileDir = Join-Path $RunPath "browser-profile"
        New-Item -ItemType Directory -Force -Path $profileDir | Out-Null
        $args = @(
            "--app=$TargetUrl",
            "--user-data-dir=$profileDir",
            "--window-size=1200,800",
            "--no-first-run",
            "--no-default-browser-check"
        )
        Start-Process -FilePath $browser -ArgumentList $args | Out-Null
        return
    }
    Start-Process $TargetUrl
}

function Ensure-PublicTunnelIfEnabled {
    param(
        [int]$ActivePort,
        [string]$RunPath,
        [string]$Mode,
        [bool]$SkipTunnel
    )
    if ($SkipTunnel) { return }
    $tunnelScript = Join-Path $PSScriptRoot "start-tunnel.ps1"
    if (-not (Test-Path -LiteralPath $tunnelScript)) { return }
    try {
        & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $tunnelScript `
            -Port $ActivePort -RunDir $RunPath -Mode $Mode -NoPause
        if ($LASTEXITCODE -ne 0) {
            Write-Host "[openchat] 提示：公网隧道未能自动就绪（本地与局域网服务照常可用，可稍后单独运行 start-openchat-tunnel.bat）。" -ForegroundColor Yellow
        }
    } catch {
        Write-Host "[openchat] 提示：拉起公网隧道时出现异常（本地服务照常可用）：$($_.Exception.Message)" -ForegroundColor Yellow
    }
}

function Show-PanelAndWait {
    param(
        [int]$ActivePort,
        [string]$RunPath,
        [string]$DataPath,
        [string]$KeyPath,
        [string]$LogPath,
        [string]$AdminName,
        [bool]$OpenBrowser,
        [bool]$LaunchConsoleOnly,
        [bool]$PauseAtEnd
    )
    $desktopAppUrl = "http://127.0.0.1:$ActivePort/console/app/"
    $consoleUrl = "http://127.0.0.1:$ActivePort/console/"
    $metaUrl = "http://127.0.0.1:$ActivePort/api/server/v1/metadata"
    $targetUrl = if ($LaunchConsoleOnly) { $consoleUrl } else { $desktopAppUrl }
    $lanIps = @(Get-LanIpv4Addresses)
    $tunnelInfo = $null
    $tunnelStatePath = Join-Path $RunPath "tunnel.json"
    if (Test-Path -LiteralPath $tunnelStatePath) {
        try {
            $tunnelInfo = (Get-Content -LiteralPath $tunnelStatePath -Raw -Encoding UTF8 | ConvertFrom-Json)
        } catch { $tunnelInfo = $null }
    }

    Write-Host ""
    Write-Host "==========================================================" -ForegroundColor Cyan
    Write-Host "  openchat 电脑端服务与桌面客户端已就绪" -ForegroundColor Green
    Write-Host "==========================================================" -ForegroundColor Cyan
    Write-Host "  桌面聊天窗口   : $desktopAppUrl"
    Write-Host "  Web 管理控制台 : $consoleUrl"
    Write-Host "  服务端元数据   : $metaUrl"
    foreach ($ip in $lanIps) {
        Write-Host "  局域网/手机接入: http://${ip}:$ActivePort"
    }
    if ($tunnelInfo -and $tunnelInfo.status -eq "connected" -and $tunnelInfo.public_url) {
        Write-Host "  手机公网穿透   : $($tunnelInfo.public_url)  [$($tunnelInfo.provider)]" -ForegroundColor Yellow
        Write-Host "  手机浏览器直连 : $($tunnelInfo.mobile_web_url)" -ForegroundColor Yellow
    }
    Write-Host "  管理员账号名   : $AdminName"
    Write-Host "  运行目录       : $RunPath"
    Write-Host "  数据目录       : $DataPath"
    Write-Host "  身份私钥       : $KeyPath"
    Write-Host "  运行日志       : $LogPath"
    Write-Host "  生成桌面图标   : 双击仓库根目录 create-openchat-shortcut.bat"
    Write-Host "  查看后台日志   : 双击仓库根目录 view-openchat-logs.bat"
    Write-Host "  公网隧道开关   : start-openchat-tunnel.bat / stop-openchat-tunnel.bat"
    Write-Host "  一键停止       : 双击仓库根目录 stop-openchat-pc.bat"
    Write-Host "==========================================================" -ForegroundColor Cyan

    if ($OpenBrowser) {
        try { Open-DesktopWindow -TargetUrl $targetUrl -RunPath $RunPath } catch { }
    }
    if ($PauseAtEnd -and [Environment]::UserInteractive) {
        Write-Host ""
        Read-Host "按 Enter 键关闭此引导窗口（服务与桌面窗口将继续运行）" | Out-Null
    }
}

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
if ([string]::IsNullOrWhiteSpace($RunDir)) {
    $RunDir = Join-Path (Split-Path $RepoRoot -Parent) "openchat-local-run"
}
$JarPath = Join-Path $RepoRoot "server\jvm\build\libs\openchat-server.jar"
if (-not (Test-Path -LiteralPath $JarPath)) {
    throw "未找到服务端构建产物：$JarPath（请先在仓库目录执行 gradle :server:jvm:jar）"
}

$JavaExe = Resolve-Java21
$DataDir = Join-Path $RunDir "data"
$SecretsDir = Join-Path $RunDir "secrets"
$LogsDir = Join-Path $RunDir "logs"
$TmpDir = Join-Path $RunDir "tmp"
$KeyPath = Join-Path $SecretsDir "identity-key.pem"
$EnvFile = Join-Path $RunDir "openchat.env"
$PidFile = Join-Path $RunDir "openchat.pid"
$AdminFlagFile = Join-Path $RunDir ".admin-initialized"
$OutLog = Join-Path $LogsDir "server.out.log"
$ErrLog = Join-Path $LogsDir "server.err.log"

New-Item -ItemType Directory -Force -Path $RunDir, $DataDir, $SecretsDir, $LogsDir, $TmpDir | Out-Null

function Get-DefaultEnvEntries {
    param(
        [string]$DataDir,
        [int]$Port,
        [string]$KeyPath,
        [string]$AdminAccount
    )
    return [ordered]@{
        "OCH_DATA_DIR"                            = $DataDir
        "OCH_SERVER_BASE_URL"                     = "http://127.0.0.1:$Port"
        "OCH_SERVER_DISPLAY_NAME"                 = "openchat-local"
        "OCH_SERVER_IDENTITY_KEY_PATH"            = $KeyPath
        "OCH_MEDIA_MAX_FILE_BYTES"                = "20971520"
        "OCH_MEDIA_MAX_VOICE_SECONDS"             = "60"
        "OCH_LIMIT_STORAGE_BYTES_PER_ACCOUNT"     = "1073741824"
        "OCH_CONTENT_MAX_MOMENT_CHARS"            = "2000"
        "OCH_CONTENT_MAX_MOMENT_IMAGES"           = "9"
        "OCH_REG_SELF_ENABLED"                    = "false"
        "OCH_REG_DAILY_QUOTA_PER_SOURCE"          = "100"
        "OCH_REG_RATE_LIMIT_PER_SOURCE"           = "30/60"
        "OCH_LIMIT_RETRY_AFTER_SECONDS"           = "5"
        "OCH_LIMIT_REQUESTS_PER_MINUTE"           = "600"
        "OCH_AUDIT_SOURCE_TAG_ENABLED"            = "true"
        "OCH_IDEMPOTENCY_RESULT_TTL_SECONDS"      = "86400"
        "OCH_PAGINATION_DEFAULT_LIMIT"            = "30"
        "OCH_PAGINATION_MAX_LIMIT"                = "200"
        "OCH_MESSAGE_RECALL_WINDOW_SECONDS"       = "120"
        "OCH_WEBHOOK_DELIVERY_TIMEOUT_MS"         = "5000"
        "OCH_WS_HEARTBEAT_SECONDS"                = "30"
        "OCH_ACCOUNT_DELETION_COOLDOWN_SECONDS"   = "86400"
        "OCH_EVENT_PULL_MAX_COUNT"                = "200"
        "OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT"    = "5"
        "OCH_GROUP_MAX_MEMBERS"                   = "100"
        "OCH_GROUP_MAX_PER_ACCOUNT"               = "50"
        "OCH_LOG_LEVEL"                           = "info"
        "OCH_API_REQUEST_TIMEOUT_MS"              = "15000"
        "OCH_EVENT_RETENTION_DAYS"                = "7"
        "OCH_EVENT_RETENTION_MAX_PER_ACCOUNT"     = "10000"
        "OCH_LOG_PRIVACY_RETENTION_DAYS"          = "30"
        "OCH_FEDERATION_DISABLED_NOTICE_ENABLED"  = "true"
        "OCH_PASSWORD_HASH_PARAMS"                = "210000/16/256"
        "OCH_SESSION_EXPIRES_SECONDS"             = "2592000"
        "OCH_CREDENTIAL_MAX_PER_ACCOUNT"          = "10"
        "OCH_ADMIN_INITIAL_ACCOUNT"               = $AdminAccount
    }
}

function Read-EnvMap {
    param([string]$EnvPath)
    $map = [ordered]@{}
    if (-not (Test-Path -LiteralPath $EnvPath)) { return $map }
    foreach ($raw in Get-Content -LiteralPath $EnvPath -Encoding UTF8) {
        $line = $raw.Trim().TrimStart([char]0xFEFF)
        if ($line.Length -eq 0 -or $line.StartsWith("#")) { continue }
        $idx = $line.IndexOf("=")
        if ($idx -le 0) { continue }
        $k = $line.Substring(0, $idx).Trim().TrimStart([char]0xFEFF)
        $v = $line.Substring($idx + 1).Trim()
        if ($k.Length -gt 0) {
            $map[$k] = $v
        }
    }
    return $map
}

function Sync-EnvFileDefaults {
    param(
        [string]$EnvPath,
        [System.Collections.IDictionary]$Defaults
    )
    $utf8NoBom = New-Object System.Text.UTF8Encoding $false
    if (-not (Test-Path -LiteralPath $EnvPath)) {
        $lines = New-Object System.Collections.Generic.List[string]
        $lines.Add("# openchat local desktop quickstart configuration (auto-generated)")
        foreach ($k in $Defaults.Keys) {
            $lines.Add("$k=$($Defaults[$k])")
        }
        [System.IO.File]::WriteAllLines($EnvPath, $lines, $utf8NoBom)
        return Read-EnvMap -EnvPath $EnvPath
    }

    $map = Read-EnvMap -EnvPath $EnvPath
    $addedKeys = New-Object System.Collections.Generic.List[string]
    foreach ($k in $Defaults.Keys) {
        if (-not $map.Contains($k) -or [string]::IsNullOrWhiteSpace([string]$map[$k])) {
            $map[$k] = $Defaults[$k]
            $addedKeys.Add($k)
        }
    }
    $rawBytes = [System.IO.File]::ReadAllBytes($EnvPath)
    $hasBom = ($rawBytes.Length -ge 3 -and $rawBytes[0] -eq 0xEF -and $rawBytes[1] -eq 0xBB -and $rawBytes[2] -eq 0xBF)
    if ($addedKeys.Count -gt 0 -or $hasBom) {
        $existingLines = New-Object System.Collections.Generic.List[string]
        foreach ($raw in Get-Content -LiteralPath $EnvPath -Encoding UTF8) {
            $existingLines.Add($raw.TrimStart([char]0xFEFF))
        }
        if ($addedKeys.Count -gt 0) {
            $existingLines.Add("# auto-backfilled required defaults on upgrade")
            foreach ($k in $addedKeys) {
                $existingLines.Add("$k=$($Defaults[$k])")
            }
            Write-Host ("[openchat] 检测到旧版 openchat.env 缺少必填配置，已自动补齐：" + ($addedKeys -join ", ")) -ForegroundColor Yellow
        }
        [System.IO.File]::WriteAllLines($EnvPath, $existingLines, $utf8NoBom)
    }
    return $map
}

# 若 openchat.env 不存在则按当前参数初始化；若已存在则保留用户配置并自动补齐升级新增的必填项
Ensure-EcPrivateKey -JavaExe $JavaExe -KeyPath $KeyPath -TmpDir $TmpDir
$defaultEnv = Get-DefaultEnvEntries -DataDir $DataDir -Port $Port -KeyPath $KeyPath -AdminAccount $AdminAccount
$envMap = Sync-EnvFileDefaults -EnvPath $EnvFile -Defaults $defaultEnv

$EffectivePort = $Port
if ($envMap.Contains("OCH_SERVER_BASE_URL")) {
    try {
        $uri = [System.Uri]$envMap["OCH_SERVER_BASE_URL"]
        if ($uri.Port -gt 0) { $EffectivePort = $uri.Port }
    } catch { }
}
$EffectiveAdmin = if ($envMap.Contains("OCH_ADMIN_INITIAL_ACCOUNT") -and $envMap["OCH_ADMIN_INITIAL_ACCOUNT"]) {
    $envMap["OCH_ADMIN_INITIAL_ACCOUNT"]
} else {
    $AdminAccount
}
$EffectiveData = if ($envMap.Contains("OCH_DATA_DIR")) { $envMap["OCH_DATA_DIR"] } else { $DataDir }
$EffectiveKey = if ($envMap.Contains("OCH_SERVER_IDENTITY_KEY_PATH")) { $envMap["OCH_SERVER_IDENTITY_KEY_PATH"] } else { $KeyPath }

# 防重复启动：PID 存活或端口已探活时核验版本与页面可用性；过期旧进程自动热重启
$jarMtime = (Get-Item -LiteralPath $JarPath).LastWriteTime
if (Test-Path -LiteralPath $PidFile) {
    $pidText = (Get-Content -LiteralPath $PidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
    $existingPid = 0
    if ($pidText -and [int]::TryParse($pidText.Trim(), [ref]$existingPid)) {
        $procInfo = Get-CimInstance Win32_Process -Filter "ProcessId = $existingPid" -ErrorAction SilentlyContinue
        if ($procInfo -and $procInfo.CommandLine -match "openchat-server\.jar") {
            $isOlderJar = $procInfo.CreationDate -and ($procInfo.CreationDate -lt $jarMtime)
            $appMissing = (-not $ConsoleOnly) -and (-not (Test-DesktopAppReady -CheckPort $EffectivePort))
            if ($isOlderJar -or $appMissing) {
                Write-Host "[openchat] 检测到新版服务端构建产物或桌面界面未就绪，正在自动重启旧进程 (PID=$existingPid)..." -ForegroundColor Yellow
                Stop-StaleServerProcess -TargetPid $existingPid -CheckPort $EffectivePort
            } else {
                Write-Host "[openchat] 检测到服务已在运行 (PID=$existingPid)，跳过重复启动。" -ForegroundColor Yellow
                Ensure-PublicTunnelIfEnabled -ActivePort $EffectivePort -RunPath $RunDir -Mode $TunnelMode -SkipTunnel ([bool]$NoTunnel)
                Show-PanelAndWait -ActivePort $EffectivePort -RunPath $RunDir -DataPath $EffectiveData `
                    -KeyPath $EffectiveKey -LogPath $OutLog -AdminName $EffectiveAdmin `
                    -OpenBrowser (-not $NoBrowser) -LaunchConsoleOnly ([bool]$ConsoleOnly) -PauseAtEnd (-not $NoPause)
                exit 0
            }
        }
    }
    Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue
}

if (Test-ServerAlive -CheckPort $EffectivePort) {
    $appMissing = (-not $ConsoleOnly) -and (-not (Test-DesktopAppReady -CheckPort $EffectivePort))
    $conn = Get-NetTCPConnection -LocalPort $EffectivePort -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    $ownerProc = if ($conn) {
        Get-CimInstance Win32_Process -Filter "ProcessId = $($conn.OwningProcess)" -ErrorAction SilentlyContinue
    } else { $null }
    $isOpenchatOwner = $ownerProc -and ($ownerProc.CommandLine -match "openchat-server\.jar")
    $isOlderJar = $isOpenchatOwner -and $ownerProc.CreationDate -and ($ownerProc.CreationDate -lt $jarMtime)
    if ($isOlderJar -or $appMissing) {
        if ($isOpenchatOwner) {
            Write-Host "[openchat] 检测到端口 $EffectivePort 上的旧版 openchat 服务早于最新构建产物或缺少桌面界面，正在自动重启 (PID=$($ownerProc.ProcessId))..." -ForegroundColor Yellow
            Stop-StaleServerProcess -TargetPid ([int]$ownerProc.ProcessId) -CheckPort $EffectivePort
        } else {
            Write-Host "[openchat] 错误：端口 $EffectivePort 已被其他进程占用且 /console/app/ 不可用，请释放端口或改用 -Port 参数。" -ForegroundColor Red
            exit 1
        }
    } else {
        Write-Host "[openchat] 检测到端口 $EffectivePort 已存在存活的 openchat 服务，跳过重复启动。" -ForegroundColor Yellow
        Ensure-PublicTunnelIfEnabled -ActivePort $EffectivePort -RunPath $RunDir -Mode $TunnelMode -SkipTunnel ([bool]$NoTunnel)
        Show-PanelAndWait -ActivePort $EffectivePort -RunPath $RunDir -DataPath $EffectiveData `
            -KeyPath $EffectiveKey -LogPath $OutLog -AdminName $EffectiveAdmin `
            -OpenBrowser (-not $NoBrowser) -LaunchConsoleOnly ([bool]$ConsoleOnly) -PauseAtEnd (-not $NoPause)
        exit 0
    }
}

# 将配置加载至当前进程环境，子进程 java.exe 自动继承，不污染系统环境变量
foreach ($k in $envMap.Keys) {
    [Environment]::SetEnvironmentVariable($k, $envMap[$k], "Process")
}
[Environment]::SetEnvironmentVariable("TEMP", $TmpDir, "Process")
[Environment]::SetEnvironmentVariable("TMP", $TmpDir, "Process")

Write-Host "[openchat] 正在启动本地服务端 ($JavaExe)..." -ForegroundColor Cyan
$proc = Start-Process -FilePath $JavaExe -ArgumentList @(
        "-Dfile.encoding=UTF-8",
        "-Dsun.stdout.encoding=UTF-8",
        "-Dsun.stderr.encoding=UTF-8",
        "-jar",
        $JarPath
    ) `
    -WorkingDirectory $RunDir `
    -RedirectStandardOutput $OutLog `
    -RedirectStandardError $ErrLog `
    -WindowStyle Hidden -PassThru
Set-Content -LiteralPath $PidFile -Value $proc.Id -Encoding ASCII

$alive = $false
for ($i = 1; $i -le 25; $i++) {
    if ($proc.HasExited) {
        Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue
        Write-Host "[openchat] 服务端进程意外退出（ExitCode=$($proc.ExitCode)）。错误日志如下：" -ForegroundColor Red
        if (Test-Path -LiteralPath $ErrLog) { Get-Content -LiteralPath $ErrLog -Tail 40 }
        if (Test-Path -LiteralPath $OutLog) { Get-Content -LiteralPath $OutLog -Tail 20 }
        exit 1
    }
    if (Test-ServerAlive -CheckPort $EffectivePort) {
        $alive = $true
        break
    }
    Start-Sleep -Seconds 1
}

if (-not $alive) {
    Write-Host "[openchat] 25 秒内未能探活 http://127.0.0.1:$EffectivePort/api/server/v1/metadata，请检查日志：$OutLog" -ForegroundColor Red
    if (Test-Path -LiteralPath $ErrLog) { Get-Content -LiteralPath $ErrLog -Tail 30 }
    if (Test-Path -LiteralPath $OutLog) { Get-Content -LiteralPath $OutLog -Tail 30 }
    exit 1
}

# 首次初始化管理员账号口令（经 /api/app/v1/auth/registrations 标准注册，H08 只用既有账号口令通道）
if (-not $SkipAdminInit -and -not (Test-Path -LiteralPath $AdminFlagFile)) {
    $plainPass = $AdminPassword
    if ([string]::IsNullOrEmpty($plainPass) -and (-not $NoPause) -and [Environment]::UserInteractive) {
        Write-Host ""
        Write-Host "[首次初始化] 请为管理员账号 '$EffectiveAdmin' 设置登录口令（至少 8 位；直接回车跳过，稍后自行注册）：" -ForegroundColor Yellow
        $sec = Read-Host -Prompt "管理员口令" -AsSecureString
        if ($sec -and $sec.Length -gt 0) {
            $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($sec)
            try { $plainPass = [Runtime.InteropServices.Marshal]::PtrToStringAuto($bstr) } finally {
                [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
            }
        }
    }
    if (-not [string]::IsNullOrEmpty($plainPass)) {
        $bodyObj = [ordered]@{
            display_name = "Local Admin"
            username = $EffectiveAdmin
            password = $plainPass
            device_id = "pc-quickstart"
        }
        $bodyJson = $bodyObj | ConvertTo-Json -Compress
        $bodyBytes = [System.Text.Encoding]::UTF8.GetBytes($bodyJson)
        $headers = @{
            "X-Openchat-Api-Version" = "v1"
            "X-Openchat-Idempotency-Key" = "quickstart-admin-" + ([guid]::NewGuid().ToString("N"))
        }
        try {
            $null = Invoke-RestMethod -Uri "http://127.0.0.1:$EffectivePort/api/app/v1/auth/registrations" `
                -Method Post -Headers $headers -ContentType "application/json; charset=utf-8" -Body $bodyBytes -TimeoutSec 10
            Set-Content -LiteralPath $AdminFlagFile -Value "initialized:$EffectiveAdmin" -Encoding ASCII
            Write-Host "[openchat] 管理员账号 '$EffectiveAdmin' 初始化完成，可用于登录 Web 控制台。" -ForegroundColor Green
        } catch [System.Net.WebException] {
            $status = 0
            if ($_.Exception.Response) {
                $status = [int]$_.Exception.Response.StatusCode
            }
            if ($status -eq 409) {
                Set-Content -LiteralPath $AdminFlagFile -Value "already-exists:$EffectiveAdmin" -Encoding ASCII
                Write-Host "[openchat] 管理员账号 '$EffectiveAdmin' 已存在于库中，保留既有口令。" -ForegroundColor Yellow
            } else {
                $errDetail = ""
                if ($_.Exception.Response) {
                    $sr = New-Object System.IO.StreamReader($_.Exception.Response.GetResponseStream())
                    $errDetail = $sr.ReadToEnd()
                }
                Write-Host "[openchat] 警告：初始化管理员账号未完成 (HTTP $status)：$errDetail" -ForegroundColor Yellow
            }
        }
    }
}

Ensure-PublicTunnelIfEnabled -ActivePort $EffectivePort -RunPath $RunDir -Mode $TunnelMode -SkipTunnel ([bool]$NoTunnel)

Show-PanelAndWait -ActivePort $EffectivePort -RunPath $RunDir -DataPath $EffectiveData `
    -KeyPath $EffectiveKey -LogPath $OutLog -AdminName $EffectiveAdmin `
    -OpenBrowser (-not $NoBrowser) -LaunchConsoleOnly ([bool]$ConsoleOnly) -PauseAtEnd (-not $NoPause)
exit 0
