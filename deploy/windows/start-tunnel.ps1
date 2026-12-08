<#
.SYNOPSIS
openchat 电脑端公网隧道穿透启动脚本（让外网手机 App 与手机浏览器直连本地服务器）。

.DESCRIPTION
支持四种后端模式（auto / cloudflared / localhost.run / serveo / relay），默认优先探测本机
cloudflared，若无则零下载使用 Windows 原生 OpenSSH (localhost.run / serveo.net) 建站 HTTPS 穿透。
守护进程运行状态保存在仓外运行目录 tunnel.pid 与 tunnel.json（严禁写入 data/ 目录）。
#>
[CmdletBinding()]
param(
    [int]$Port = 18080,
    [string]$RunDir = "",
    [ValidateSet("auto", "cloudflared", "localhost.run", "serveo", "relay")]
    [string]$Mode = "auto",
    [string]$CloudflareToken = "",
    [switch]$Worker,
    [int]$WaitSeconds = 20,
    [switch]$NoPause
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

function Resolve-CloudflaredExe {
    $cmd = Get-Command "cloudflared.exe" -ErrorAction SilentlyContinue
    if (-not $cmd) { $cmd = Get-Command "cloudflared" -ErrorAction SilentlyContinue }
    if ($cmd) { return $cmd.Source }
    $candidates = New-Object System.Collections.Generic.List[string]
    if ($env:USERPROFILE) {
        $candidates.Add((Join-Path $env:USERPROFILE "tools\cloudflared.exe"))
        $candidates.Add((Join-Path $env:USERPROFILE "tools\cloudflared\cloudflared.exe"))
    }
    if ($env:LOCALAPPDATA) {
        $candidates.Add((Join-Path $env:LOCALAPPDATA "cloudflared\cloudflared.exe"))
    }
    $candidates.Add("D:\work\toolchain\cloudflared\cloudflared.exe")
    $candidates.Add("D:\tools\cloudflared\cloudflared.exe")
    foreach ($p in $candidates) {
        if ($p -and (Test-Path -LiteralPath $p)) { return $p }
    }
    return $null
}

function Resolve-SshExe {
    $cmd = Get-Command "ssh.exe" -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $sysSsh = Join-Path $env:SystemRoot "System32\OpenSSH\ssh.exe"
    if (Test-Path -LiteralPath $sysSsh) { return $sysSsh }
    return $null
}

function Resolve-Java21Local {
    $candidates = New-Object System.Collections.Generic.List[string]
    if ($env:JAVA_HOME) { $candidates.Add((Join-Path $env:JAVA_HOME "bin\java.exe")) }
    if ($env:OPENCHATCTL_JAVA_HOME) { $candidates.Add((Join-Path $env:OPENCHATCTL_JAVA_HOME "bin\java.exe")) }
    if (Test-Path "D:\tools\jdk21") {
        Get-ChildItem "D:\tools\jdk21" -Directory -ErrorAction SilentlyContinue | ForEach-Object {
            $candidates.Add((Join-Path $_.FullName "bin\java.exe"))
        }
    }
    $cmdJava = Get-Command "java.exe" -ErrorAction SilentlyContinue
    if ($cmdJava) { $candidates.Add($cmdJava.Source) }
    foreach ($exe in ($candidates | Select-Object -Unique)) {
        if (-not $exe -or -not (Test-Path -LiteralPath $exe)) { continue }
        $verOut = (& cmd /c "`"$exe`" -version 2>&1") -join "`n"
        if ($verOut -match 'version\s+"(\d+)' -and ([int]$Matches[1] -ge 21)) {
            return $exe
        }
    }
    return $null
}

function Test-LocalMetadataAlive {
    param([int]$CheckPort)
    try {
        $req = Invoke-WebRequest -Uri "http://127.0.0.1:$CheckPort/api/server/v1/metadata" `
            -Method Get -Headers @{ "X-Openchat-Api-Version" = "v1" } -TimeoutSec 2 -UseBasicParsing
        return ($req.StatusCode -eq 200)
    } catch {
        return $false
    }
}

function Test-PublicUrlAlive {
    param(
        [string]$PublicUrl,
        [int]$TimeoutSec = 12,
        [int]$Retries = 2
    )
    if ([string]::IsNullOrWhiteSpace($PublicUrl)) { return $false }
    $target = $PublicUrl.TrimEnd('/') + "/api/server/v1/metadata"
    $attempts = [Math]::Max(1, $Retries)
    for ($attempt = 1; $attempt -le $attempts; $attempt++) {
        try {
            $req = Invoke-WebRequest -Uri $target `
                -Method Get -Headers @{ "X-Openchat-Api-Version" = "v1" } -TimeoutSec $TimeoutSec -UseBasicParsing
            if ($req.StatusCode -eq 200) {
                return $true
            }
        } catch {
        }
        if ($attempt -lt $attempts) {
            Start-Sleep -Milliseconds 1500
        }
    }
    return $false
}

function Test-TunnelLineExpired {
    param([string]$Line)
    if ([string]::IsNullOrWhiteSpace($Line)) { return $false }
    return ($Line -match '(?i)port forwarding.*expired|tunnel.*expired|forwarding failed')
}

function Write-TunnelJson {
    param(
        [string]$StatePath,
        [string]$Status,
        [string]$Provider,
        [string]$PublicUrl,
        [int]$WorkerPid,
        [int]$ChildPid,
        [int]$LocalPort,
        [string]$LastError = ""
    )
    $cleanUrl = if ($PublicUrl) { $PublicUrl.TrimEnd('/') } else { "" }
    $obj = [ordered]@{
        status = $Status
        provider = $Provider
        public_url = $cleanUrl
        mobile_web_url = if ($cleanUrl) { "$cleanUrl/console/app/" } else { "" }
        console_url = if ($cleanUrl) { "$cleanUrl/console/" } else { "" }
        worker_pid = $WorkerPid
        child_pid = $ChildPid
        local_port = $LocalPort
        last_error = $LastError
        updated_at = (Get-Date).ToString("o")
    }
    $json = $obj | ConvertTo-Json -Depth 4
    [System.IO.File]::WriteAllText($StatePath, $json, (New-Object System.Text.UTF8Encoding $false))
}

function Read-TunnelJson {
    param([string]$StatePath)
    if (-not (Test-Path -LiteralPath $StatePath)) { return $null }
    try {
        $raw = Get-Content -LiteralPath $StatePath -Raw -Encoding UTF8
        if ([string]::IsNullOrWhiteSpace($raw)) { return $null }
        return ($raw | ConvertFrom-Json)
    } catch {
        return $null
    }
}

function Extract-ProviderPublicUrl {
    param(
        [string]$Provider,
        [string]$Line
    )
    if ([string]::IsNullOrWhiteSpace($Line)) { return $null }
    if ($Provider -eq "cloudflared") {
        if ($Line -match '(https://[a-zA-Z0-9-]+\.trycloudflare\.com)') { return $Matches[1] }
    } elseif ($Provider -eq "localhost.run") {
        $matches = [regex]::Matches($Line, 'https://[a-zA-Z0-9.-]+\.lhr\.life')
        foreach ($m in $matches) {
            return $m.Value
        }
    } elseif ($Provider -eq "serveo") {
        $matches = [regex]::Matches($Line, 'https://[a-zA-Z0-9.-]+\.serveousercontent\.com')
        foreach ($m in $matches) {
            return $m.Value
        }
        $matches2 = [regex]::Matches($Line, 'https://[a-zA-Z0-9-]+\.serveo\.net')
        foreach ($m in $matches2) {
            if ($m.Value -ne "https://console.serveo.net" -and $m.Value -ne "https://serveo.net") {
                return $m.Value
            }
        }
    }
    return $null
}

function Load-EnvIntoProcess {
    param([string]$EnvPath)
    if (-not (Test-Path -LiteralPath $EnvPath)) { return }
    foreach ($raw in Get-Content -LiteralPath $EnvPath -Encoding UTF8) {
        $line = $raw.Trim()
        if ($line.Length -eq 0 -or $line.StartsWith("#")) { continue }
        $idx = $line.IndexOf("=")
        if ($idx -le 0) { continue }
        $k = $line.Substring(0, $idx).Trim()
        $v = $line.Substring($idx + 1).Trim()
        if (-not [Environment]::GetEnvironmentVariable($k, "Process")) {
            [Environment]::SetEnvironmentVariable($k, $v, "Process")
        }
    }
}

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
if ([string]::IsNullOrWhiteSpace($RunDir)) {
    $RunDir = Join-Path (Split-Path $RepoRoot -Parent) "openchat-local-run"
}
$LogsDir = Join-Path $RunDir "logs"
$EnvFile = Join-Path $RunDir "openchat.env"
$TunnelPidFile = Join-Path $RunDir "tunnel.pid"
$TunnelStateFile = Join-Path $RunDir "tunnel.json"
$TunnelOutLog = Join-Path $LogsDir "tunnel.out.log"
$TunnelErrLog = Join-Path $LogsDir "tunnel.err.log"

New-Item -ItemType Directory -Force -Path $RunDir, $LogsDir | Out-Null

# 若 openchat.env 存在且未显式通过非默认参数覆写，采用其端口
$EffectivePort = $Port
if (Test-Path -LiteralPath $EnvFile) {
    foreach ($raw in Get-Content -LiteralPath $EnvFile -Encoding UTF8) {
        $line = $raw.Trim()
        if ($line -match '^OCH_SERVER_BASE_URL\s*=\s*(.+)$') {
            try {
                $uri = [System.Uri]$Matches[1].Trim()
                if ($uri.Port -gt 0 -and -not $PSBoundParameters.ContainsKey("Port")) {
                    $EffectivePort = $uri.Port
                }
            } catch { }
            break
        }
    }
}

# ==================== 守护工作进程分支 ====================
if ($Worker) {
    Set-Content -LiteralPath $TunnelPidFile -Value $PID -Encoding ASCII
    $utf8NoBom = New-Object System.Text.UTF8Encoding $false
    $outWriter = New-Object System.IO.StreamWriter($TunnelOutLog, $false, $utf8NoBom)
    $errWriter = New-Object System.IO.StreamWriter($TunnelErrLog, $false, $utf8NoBom)
    $outWriter.AutoFlush = $true
    $errWriter.AutoFlush = $true

    function Log-Worker {
        param([string]$Msg, [bool]$IsErr = $false)
        $stamp = (Get-Date).ToString("HH:mm:ss")
        $line = "[$stamp] $Msg"
        if ($IsErr) { $errWriter.WriteLine($line) } else { $outWriter.WriteLine($line) }
    }

    try {
        if ($Mode -eq "relay") {
            Load-EnvIntoProcess -EnvPath $EnvFile
            $relayJar = Join-Path $RepoRoot "relay\client\build\libs\openchat-relay-client.jar"
            $javaExe = Resolve-Java21Local
            if (-not $javaExe -or -not (Test-Path -LiteralPath $relayJar)) {
                $errMsg = "缺少 JDK 21 或 openchat-relay-client.jar（请先执行 gradle :relay:client:jar）"
                Log-Worker $errMsg $true
                Write-TunnelJson -StatePath $TunnelStateFile -Status "failed" -Provider "relay" `
                    -PublicUrl "" -WorkerPid $PID -ChildPid 0 -LocalPort $EffectivePort -LastError $errMsg
                exit 1
            }
            [Environment]::SetEnvironmentVariable("LOCAL_HOST", "127.0.0.1", "Process")
            [Environment]::SetEnvironmentVariable("LOCAL_PORT", "$EffectivePort", "Process")
            $psi = New-Object System.Diagnostics.ProcessStartInfo
            $psi.FileName = $javaExe
            $psi.Arguments = "-jar `"$relayJar`""
            $psi.WorkingDirectory = $RunDir
            $psi.RedirectStandardOutput = $true
            $psi.RedirectStandardError = $true
            $psi.UseShellExecute = $false
            $psi.CreateNoWindow = $true
            $proc = [System.Diagnostics.Process]::Start($psi)
            Write-TunnelJson -StatePath $TunnelStateFile -Status "relay_running" -Provider "relay" `
                -PublicUrl "" -WorkerPid $PID -ChildPid $proc.Id -LocalPort $EffectivePort
            while (-not $proc.HasExited) {
                $line = $proc.StandardOutput.ReadLine()
                if ($null -ne $line) { Log-Worker $line $false }
                Start-Sleep -Milliseconds 100
            }
            Log-Worker ("relay-client exited with code " + $proc.ExitCode) ($proc.ExitCode -ne 0)
            exit $proc.ExitCode
        }

        $cfExe = Resolve-CloudflaredExe
        $sshExe = Resolve-SshExe
        $providerOrder = New-Object System.Collections.Generic.List[string]
        if ($Mode -eq "auto") {
            if ($cfExe) { $providerOrder.Add("cloudflared") }
            if ($sshExe) {
                $providerOrder.Add("localhost.run")
                $providerOrder.Add("serveo")
            }
        } else {
            $providerOrder.Add($Mode)
        }

        if ($providerOrder.Count -eq 0) {
            $errMsg = "未找到可用的穿透客户端（需要 Windows 内置 ssh.exe 或 cloudflared.exe）。"
            Log-Worker $errMsg $true
            Write-TunnelJson -StatePath $TunnelStateFile -Status "failed" -Provider "none" `
                -PublicUrl "" -WorkerPid $PID -ChildPid 0 -LocalPort $EffectivePort -LastError $errMsg
            exit 1
        }

        $backoff = 3
        $providerIndex = 0
        while ($true) {
            $provider = $providerOrder[$providerIndex % $providerOrder.Count]
            $exePath = $null
            $argLine = ""
            if ($provider -eq "cloudflared") {
                if (-not $cfExe) {
                    $errMsg = "指定了 cloudflared 模式但未找到 cloudflared.exe。"
                    Log-Worker $errMsg $true
                    Write-TunnelJson -StatePath $TunnelStateFile -Status "failed" -Provider $provider `
                        -PublicUrl "" -WorkerPid $PID -ChildPid 0 -LocalPort $EffectivePort -LastError $errMsg
                    exit 1
                }
                $exePath = $cfExe
                if (-not [string]::IsNullOrWhiteSpace($CloudflareToken)) {
                    $argLine = "tunnel --no-autoupdate run --token `"$CloudflareToken`""
                } else {
                    $argLine = "tunnel --no-autoupdate --config nul --protocol http2 --url http://127.0.0.1:$EffectivePort"
                }
            } elseif ($provider -eq "localhost.run") {
                $exePath = $sshExe
                $argLine = "-o StrictHostKeyChecking=no -o UserKnownHostsFile=NUL -o ConnectTimeout=10 -o ServerAliveInterval=30 -o ServerAliveCountMax=3 -o ExitOnForwardFailure=yes -T -R 80:127.0.0.1:$EffectivePort nokey@localhost.run"
            } elseif ($provider -eq "serveo") {
                $exePath = $sshExe
                $argLine = "-o StrictHostKeyChecking=no -o UserKnownHostsFile=NUL -o ConnectTimeout=10 -o ServerAliveInterval=30 -o ServerAliveCountMax=3 -o ExitOnForwardFailure=yes -T -R 80:127.0.0.1:$EffectivePort serveo.net"
            }

            Log-Worker "启动穿透后端 provider=$provider target=127.0.0.1:$EffectivePort"
            Write-TunnelJson -StatePath $TunnelStateFile -Status "connecting" -Provider $provider `
                -PublicUrl "" -WorkerPid $PID -ChildPid 0 -LocalPort $EffectivePort

            $psi = New-Object System.Diagnostics.ProcessStartInfo
            $psi.FileName = $exePath
            $psi.Arguments = $argLine
            $psi.WorkingDirectory = $RunDir
            $psi.RedirectStandardOutput = $true
            $psi.RedirectStandardError = $true
            $psi.RedirectStandardInput = $true
            $psi.UseShellExecute = $false
            $psi.CreateNoWindow = $true

            $proc = [System.Diagnostics.Process]::Start($psi)
            Write-TunnelJson -StatePath $TunnelStateFile -Status "connecting" -Provider $provider `
                -PublicUrl "" -WorkerPid $PID -ChildPid $proc.Id -LocalPort $EffectivePort

            $outTask = $proc.StandardOutput.ReadLineAsync()
            $errTask = $proc.StandardError.ReadLineAsync()
            $foundUrl = ""
            $connectDeadline = (Get-Date).AddSeconds(14)
            $timedOutConnecting = $false
            $expiredForwarding = $false
            $lastHealthCheck = Get-Date
            $consecutiveHealthFailures = 0

            while ($true) {
                $didWork = $false
                $pendingLines = New-Object System.Collections.Generic.List[object]
                if ($outTask.IsCompleted) {
                    $line = $outTask.Result
                    if ($null -ne $line) {
                        $pendingLines.Add([pscustomobject]@{ Text = $line; IsErr = $false })
                        $outTask = $proc.StandardOutput.ReadLineAsync()
                        $didWork = $true
                    }
                }
                if ($errTask.IsCompleted) {
                    $line = $errTask.Result
                    if ($null -ne $line) {
                        $pendingLines.Add([pscustomobject]@{ Text = $line; IsErr = $true })
                        $errTask = $proc.StandardError.ReadLineAsync()
                        $didWork = $true
                    }
                }

                foreach ($item in $pendingLines) {
                    $line = $item.Text
                    Log-Worker $line $item.IsErr
                    if ($foundUrl -and (Test-TunnelLineExpired -Line $line)) {
                        $expiredForwarding = $true
                        Log-Worker "检测到公网转发已过期，立即主动重建隧道：$line" $true
                        Write-TunnelJson -StatePath $TunnelStateFile -Status "reconnecting" -Provider $provider `
                            -PublicUrl "" -WorkerPid $PID -ChildPid $proc.Id -LocalPort $EffectivePort -LastError "公网转发已过期"
                        try { $proc.Kill() } catch { }
                        break
                    }
                    $u = Extract-ProviderPublicUrl -Provider $provider -Line $line
                    if ($u -and ($u -ne $foundUrl)) {
                        if (-not $foundUrl) {
                            Log-Worker "已获取公网穿透地址：$u"
                        } else {
                            Log-Worker "检测到公网穿透地址已轮换：$foundUrl -> $u"
                        }
                        $foundUrl = $u
                        $backoff = 3
                        $lastHealthCheck = Get-Date
                        $consecutiveHealthFailures = 0
                        Write-TunnelJson -StatePath $TunnelStateFile -Status "connected" -Provider $provider `
                            -PublicUrl $foundUrl -WorkerPid $PID -ChildPid $proc.Id -LocalPort $EffectivePort
                    }
                }
                if ($expiredForwarding) {
                    break
                }

                if ($foundUrl -and ((Get-Date) - $lastHealthCheck).TotalSeconds -ge 90) {
                    $lastHealthCheck = Get-Date
                    if (Test-PublicUrlAlive -PublicUrl $foundUrl -TimeoutSec 12 -Retries 2) {
                        $consecutiveHealthFailures = 0
                    } else {
                        $consecutiveHealthFailures += 1
                        if ($consecutiveHealthFailures -ge 2) {
                            $expiredForwarding = $true
                            Log-Worker "公网地址连续 2 次健康探活失败（可能 HTTP 502），立即主动重建隧道：$foundUrl" $true
                            Write-TunnelJson -StatePath $TunnelStateFile -Status "reconnecting" -Provider $provider `
                                -PublicUrl "" -WorkerPid $PID -ChildPid $proc.Id -LocalPort $EffectivePort -LastError "公网探活失败"
                            try { $proc.Kill() } catch { }
                            break
                        }
                    }
                }

                if (-not $foundUrl -and (Get-Date) -gt $connectDeadline -and $Mode -eq "auto" -and $providerOrder.Count -gt 1) {
                    Log-Worker "provider=$provider 在 14 秒内未返回公网地址，切换备用穿透通道。" $true
                    $timedOutConnecting = $true
                    try { $proc.Kill() } catch { }
                    break
                }

                if ($proc.HasExited) {
                    # 排空可能残留的已完成行
                    if ($outTask.IsCompleted -and $null -ne $outTask.Result) { Log-Worker $outTask.Result $false }
                    if ($errTask.IsCompleted -and $null -ne $errTask.Result) { Log-Worker $errTask.Result $true }
                    break
                }
                if (-not $didWork) {
                    Start-Sleep -Milliseconds 120
                }
            }

            if ($timedOutConnecting -or (-not $foundUrl -and -not $expiredForwarding -and $Mode -eq "auto" -and $providerOrder.Count -gt 1)) {
                $providerIndex += 1
                Start-Sleep -Milliseconds 600
                continue
            }

            if ($Mode -eq "auto" -and $providerOrder.Count -gt 1 -and ($expiredForwarding -or $foundUrl)) {
                $providerIndex = 0
                $backoff = 2
            }

            Log-Worker "穿透子进程已断开（ExitCode=$($proc.ExitCode)，expired=$expiredForwarding），$backoff 秒后重连..." $true
            Write-TunnelJson -StatePath $TunnelStateFile -Status "reconnecting" -Provider $provider `
                -PublicUrl "" -WorkerPid $PID -ChildPid 0 -LocalPort $EffectivePort -LastError $(if ($expiredForwarding) { "公网转发已过期" } else { "ExitCode=$($proc.ExitCode)" })
            Start-Sleep -Seconds $backoff
            if ($backoff -eq 3) { $backoff = 5 } elseif ($backoff -eq 5) { $backoff = 10 }
        }
    } finally {
        $outWriter.Dispose()
        $errWriter.Dispose()
    }
    exit 0
}

# ==================== 主入口分支（拉起守护进程并打印手机连接面板） ====================
if (-not (Test-LocalMetadataAlive -CheckPort $EffectivePort)) {
    throw "本地 openchat 服务端尚未监听 127.0.0.1:$EffectivePort，请先运行 start-openchat-pc.bat。"
}

function Show-TunnelBanner {
    param($StateObj)
    Write-Host ""
    Write-Host "==========================================================" -ForegroundColor Cyan
    Write-Host "  openchat 手机公网穿透隧道已就绪" -ForegroundColor Green
    Write-Host "==========================================================" -ForegroundColor Cyan
    Write-Host "  穿透通道模式             : $($StateObj.provider)"
    Write-Host "  手机 App 服务器地址填写  : $($StateObj.public_url)" -ForegroundColor Yellow
    Write-Host "  手机/外网浏览器聊天端    : $($StateObj.mobile_web_url)" -ForegroundColor Yellow
    Write-Host "  外网 Web 管理控制台      : $($StateObj.console_url)"
    Write-Host "  守护 PID / 隧道子进程    : $($StateObj.worker_pid) / $($StateObj.child_pid)"
    Write-Host "  运行日志                 : $TunnelOutLog"
    Write-Host "  停止公网穿透             : 双击 stop-openchat-tunnel.bat（stop-openchat-pc.bat 也会自动联动停止）"
    if ($StateObj.provider -eq "serveo") {
        Write-Host "  稳定性提醒               : serveo 免费域名约 10 分钟轮换（过期会报 HTTP 502）；同 Wi-Fi 建议优先填局域网地址，过期可双击 start-openchat-tunnel.bat 刷新。" -ForegroundColor Yellow
    } elseif ($StateObj.provider -eq "localhost.run") {
        Write-Host "  稳定性提醒               : localhost.run 免费匿名域名会周期轮换且高峰期可能限速；同 Wi-Fi 建议优先填局域网地址，长期稳定公网建议安装 cloudflared 或自建 relay。" -ForegroundColor Yellow
    }
    Write-Host "==========================================================" -ForegroundColor Cyan
}

if (Test-Path -LiteralPath $TunnelPidFile) {
    $pidText = (Get-Content -LiteralPath $TunnelPidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
    $existingPid = 0
    if ($pidText -and [int]::TryParse($pidText.Trim(), [ref]$existingPid)) {
        $procInfo = Get-CimInstance Win32_Process -Filter "ProcessId = $existingPid" -ErrorAction SilentlyContinue
        if ($procInfo -and $procInfo.CommandLine -match "start-tunnel\.ps1") {
            $state = Read-TunnelJson -StatePath $TunnelStateFile
            if ($state -and $state.status -eq "connected" -and $state.public_url) {
                if (Test-PublicUrlAlive -PublicUrl $state.public_url -TimeoutSec 12 -Retries 2) {
                    Write-Host "[openchat-tunnel] 检测到公网穿透已在运行且连通正常 (PID=$existingPid)，跳过重复启动。" -ForegroundColor Yellow
                    Show-TunnelBanner -StateObj $state
                    if ((-not $NoPause) -and [Environment]::UserInteractive) {
                        Read-Host "按 Enter 键关闭窗口（公网隧道将继续在后台运行）" | Out-Null
                    }
                    exit 0
                }
                Write-Host "[openchat-tunnel] 检测到旧公网地址 $($state.public_url) 已失效（如 HTTP 502），正在自动重启并刷新地址..." -ForegroundColor Yellow
                $stopTunnelScript = Join-Path $PSScriptRoot "stop-tunnel.ps1"
                if (Test-Path -LiteralPath $stopTunnelScript) {
                    & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $stopTunnelScript -RunDir $RunDir -NoPause
                }
            }
        }
    }
    Remove-Item -LiteralPath $TunnelPidFile -Force -ErrorAction SilentlyContinue
}

Remove-Item -LiteralPath $TunnelStateFile -Force -ErrorAction SilentlyContinue
$workerArgs = @(
    "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "`"$PSCommandPath`"",
    "-Port", "$EffectivePort", "-RunDir", "`"$RunDir`"", "-Mode", "$Mode", "-Worker"
)
if (-not [string]::IsNullOrWhiteSpace($CloudflareToken)) {
    $workerArgs += @("-CloudflareToken", "`"$CloudflareToken`"")
}

Write-Host "[openchat-tunnel] 正在建立公网 HTTPS 穿透隧道（mode=$Mode -> 127.0.0.1:$EffectivePort）..." -ForegroundColor Cyan
$wProc = Start-Process -FilePath "powershell.exe" -ArgumentList $workerArgs `
    -WorkingDirectory $RunDir -WindowStyle Hidden -PassThru
Set-Content -LiteralPath $TunnelPidFile -Value $wProc.Id -Encoding ASCII

$readyState = $null
for ($i = 0; $i -lt ($WaitSeconds * 2); $i++) {
    if ($wProc.HasExited) {
        break
    }
    $st = Read-TunnelJson -StatePath $TunnelStateFile
    if ($st -and $st.status -eq "connected" -and $st.public_url) {
        $readyState = $st
        break
    }
    if ($st -and $st.status -eq "relay_running") {
        $readyState = $st
        break
    }
    if ($st -and $st.status -eq "failed") {
        break
    }
    Start-Sleep -Milliseconds 500
}

if ($readyState -and $readyState.status -eq "relay_running") {
    Write-Host "[openchat-tunnel] 原生中继隧道客户端已在运行 (PID=$($readyState.worker_pid))，日志见 $TunnelOutLog。" -ForegroundColor Green
    exit 0
}

if (-not $readyState) {
    $stFail = Read-TunnelJson -StatePath $TunnelStateFile
    $errHint = if ($stFail -and $stFail.last_error) { $stFail.last_error } else { "等待 ${WaitSeconds} 秒未返回公网地址，请检查网络或日志。" }
    Write-Host "[openchat-tunnel] 警告：暂未取得公网地址（$errHint）。本地与局域网服务不受影响。" -ForegroundColor Yellow
    if (Test-Path -LiteralPath $TunnelErrLog) { Get-Content -LiteralPath $TunnelErrLog -Tail 12 }
    if (Test-Path -LiteralPath $TunnelOutLog) { Get-Content -LiteralPath $TunnelOutLog -Tail 12 }
    exit 1
}

Show-TunnelBanner -StateObj $readyState
if ((-not $NoPause) -and [Environment]::UserInteractive) {
    Write-Host ""
    Read-Host "按 Enter 键关闭此窗口（公网隧道将继续在后台运行）" | Out-Null
}
exit 0