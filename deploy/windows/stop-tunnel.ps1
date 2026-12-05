<#
.SYNOPSIS
openchat 电脑端公网隧道穿透一键停止脚本。
#>
[CmdletBinding()]
param(
    [string]$RunDir = "",
    [switch]$NoPause
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
if ([string]::IsNullOrWhiteSpace($RunDir)) {
    $RunDir = Join-Path (Split-Path $RepoRoot -Parent) "openchat-local-run"
}
$TunnelPidFile = Join-Path $RunDir "tunnel.pid"
$TunnelStateFile = Join-Path $RunDir "tunnel.json"

$stoppedAny = $false

function Stop-VerifiedProcess {
    param(
        [int]$TargetPid,
        [string]$Pattern,
        [string]$Label
    )
    if ($TargetPid -le 0) { return $false }
    $procInfo = Get-CimInstance Win32_Process -Filter "ProcessId = $TargetPid" -ErrorAction SilentlyContinue
    if (-not $procInfo) { return $false }
    $cmd = [string]$procInfo.CommandLine
    $name = [string]$procInfo.Name
    if (($cmd -notmatch $Pattern) -and ($name -notmatch $Pattern)) {
        Write-Host "[openchat-tunnel] 跳过异常 PID=$TargetPid ($name)，不匹配校验规则。" -ForegroundColor Yellow
        return $false
    }
    Write-Host "[openchat-tunnel] 正在停止 $Label (PID=$TargetPid)..." -ForegroundColor Cyan
    Stop-Process -Id $TargetPid -Force -ErrorAction SilentlyContinue
    for ($i = 0; $i -lt 15; $i++) {
        if (-not (Get-Process -Id $TargetPid -ErrorAction SilentlyContinue)) { break }
        Start-Sleep -Milliseconds 300
    }
    return $true
}

$stateObj = $null
if (Test-Path -LiteralPath $TunnelStateFile) {
    try {
        $stateObj = (Get-Content -LiteralPath $TunnelStateFile -Raw -Encoding UTF8 | ConvertFrom-Json)
    } catch { $stateObj = $null }
}

if (Test-Path -LiteralPath $TunnelPidFile) {
    $pidText = (Get-Content -LiteralPath $TunnelPidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
    $wPid = 0
    if ($pidText -and [int]::TryParse($pidText.Trim(), [ref]$wPid)) {
        if (Stop-VerifiedProcess -TargetPid $wPid -Pattern "start-tunnel\.ps1" -Label "隧道守护进程") {
            $stoppedAny = $true
        }
    }
}

if ($stateObj -and $stateObj.child_pid) {
    $cPid = [int]$stateObj.child_pid
    if (Stop-VerifiedProcess -TargetPid $cPid -Pattern "ssh(\.exe)?|cloudflared|openchat-relay-client\.jar" -Label "隧道转发子进程") {
        $stoppedAny = $true
    }
}

Remove-Item -LiteralPath $TunnelPidFile -Force -ErrorAction SilentlyContinue
Remove-Item -LiteralPath $TunnelStateFile -Force -ErrorAction SilentlyContinue

if ($stoppedAny) {
    Write-Host "[openchat-tunnel] 公网隧道已安全停止。" -ForegroundColor Green
} else {
    Write-Host "[openchat-tunnel] 当前无运行中的公网隧道。" -ForegroundColor Yellow
}

if ((-not $NoPause) -and [Environment]::UserInteractive) {
    Read-Host "按 Enter 键关闭窗口" | Out-Null
}
exit 0