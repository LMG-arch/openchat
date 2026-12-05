<#
.SYNOPSIS
openchat 电脑端一键停止脚本（优雅停止 start-local.ps1 拉起的后台 openchat-server.jar）。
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
$TunnelStopScript = Join-Path $PSScriptRoot "stop-tunnel.ps1"

function Stop-LinkedTunnel {
    param([string]$TargetRunDir, [string]$ScriptPath)
    if (Test-Path -LiteralPath $ScriptPath) {
        try {
            & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $ScriptPath -RunDir $TargetRunDir -NoPause
        } catch { }
    }
}

Stop-LinkedTunnel -TargetRunDir $RunDir -ScriptPath $TunnelStopScript

$PidFile = Join-Path $RunDir "openchat.pid"

if (-not (Test-Path -LiteralPath $PidFile)) {
    Write-Host "[openchat] 未发现运行中的 PID 文件（$PidFile），当前无受管的电脑端本地服务。" -ForegroundColor Yellow
    if ((-not $NoPause) -and [Environment]::UserInteractive) {
        Read-Host "按 Enter 键关闭窗口" | Out-Null
    }
    exit 0
}

$pidText = (Get-Content -LiteralPath $PidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
$targetPid = 0
if (-not ($pidText -and [int]::TryParse($pidText.Trim(), [ref]$targetPid))) {
    Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue
    Write-Host "[openchat] PID 文件无效，已清理。" -ForegroundColor Yellow
    exit 0
}

$procInfo = Get-CimInstance Win32_Process -Filter "ProcessId = $targetPid" -ErrorAction SilentlyContinue
if (-not $procInfo) {
    Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue
    Write-Host "[openchat] 进程 PID=$targetPid 已不存在，已清理陈旧 PID 文件。" -ForegroundColor Yellow
    if ((-not $NoPause) -and [Environment]::UserInteractive) {
        Read-Host "按 Enter 键关闭窗口" | Out-Null
    }
    exit 0
}

if ($procInfo.CommandLine -notmatch "openchat-server\.jar") {
    throw "安全校验拒绝：PID=$targetPid 命令行不包含 openchat-server.jar（$($procInfo.CommandLine)）。"
}

Write-Host "[openchat] 正在停止本地服务端进程 (PID=$targetPid)..." -ForegroundColor Cyan
Stop-Process -Id $targetPid -ErrorAction SilentlyContinue

$stopped = $false
for ($i = 1; $i -le 20; $i++) {
    if (-not (Get-Process -Id $targetPid -ErrorAction SilentlyContinue)) {
        $stopped = $true
        break
    }
    Start-Sleep -Milliseconds 500
}

if (-not $stopped) {
    Write-Host "[openchat] 进程未在 10 秒内退出，尝试强制终止 PID=$targetPid..." -ForegroundColor Yellow
    Stop-Process -Id $targetPid -Force -ErrorAction SilentlyContinue
    Start-Sleep -Milliseconds 500
}

Remove-Item -LiteralPath $PidFile -Force -ErrorAction SilentlyContinue
Write-Host "[openchat] 电脑端服务已停止（数据目录已完整保留于 $RunDir\data）。" -ForegroundColor Green

if ((-not $NoPause) -and [Environment]::UserInteractive) {
    Read-Host "按 Enter 键关闭窗口" | Out-Null
}
exit 0
