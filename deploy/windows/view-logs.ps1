<#
.SYNOPSIS
实时查看 openchat 本地服务端与公网穿透后台日志。
#>
[CmdletBinding()]
param(
    [string]$RunDir = "",
    [int]$Tail = 40,
    [switch]$NoFollow,
    [switch]$NoPause
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
if ([string]::IsNullOrWhiteSpace($RunDir)) {
    $RunDir = Join-Path (Split-Path $RepoRoot -Parent) "openchat-local-run"
}
$LogsDir = Join-Path $RunDir "logs"
$OutLog = Join-Path $LogsDir "server.out.log"
$ErrLog = Join-Path $LogsDir "server.err.log"
$PidFile = Join-Path $RunDir "openchat.pid"
$TunnelStateFile = Join-Path $RunDir "tunnel.json"

Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host "  openchat 后台运行日志面板" -ForegroundColor Green
Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host "  运行目录 : $RunDir"

if (Test-Path -LiteralPath $PidFile) {
    $pidText = (Get-Content -LiteralPath $PidFile -ErrorAction SilentlyContinue | Select-Object -First 1)
    Write-Host "  服务 PID : $pidText"
} else {
    Write-Host "  服务 PID : 未运行" -ForegroundColor Yellow
}

if (Test-Path -LiteralPath $TunnelStateFile) {
    try {
        $t = Get-Content -LiteralPath $TunnelStateFile -Raw -Encoding UTF8 | ConvertFrom-Json
        if ($t.public_url) {
            Write-Host "  公网地址 : $($t.public_url)  [$($t.provider)]" -ForegroundColor Yellow
        }
    } catch { }
}

if (Test-Path -LiteralPath $ErrLog) {
    $errLines = @(Get-Content -LiteralPath $ErrLog -Tail 10 -ErrorAction SilentlyContinue)
    if ($errLines.Count -gt 0) {
        Write-Host ""
        Write-Host "--- 最近异常日志 ($ErrLog) ---" -ForegroundColor Red
        $errLines | ForEach-Object { Write-Host $_ }
    }
}

Write-Host ""
Write-Host "--- 服务端运行日志 ($OutLog) ---" -ForegroundColor Cyan
if (-not (Test-Path -LiteralPath $OutLog)) {
    Write-Host "[openchat] 尚无日志文件（请先双击 start-openchat-pc.bat 启动服务）。" -ForegroundColor Yellow
    if ((-not $NoPause) -and [Environment]::UserInteractive) {
        Read-Host "按 Enter 键关闭窗口" | Out-Null
    }
    exit 0
}

if ($NoFollow) {
    Get-Content -LiteralPath $OutLog -Tail $Tail -Encoding UTF8
    exit 0
}

Write-Host "提示：正在实时跟踪新日志（按 Ctrl+C 退出日志窗口，服务端将继续运行）..." -ForegroundColor DarkGray
Get-Content -LiteralPath $OutLog -Tail $Tail -Encoding UTF8 -Wait
exit 0
