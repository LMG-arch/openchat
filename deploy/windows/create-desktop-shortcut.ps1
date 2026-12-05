<#
.SYNOPSIS
为 openchat 电脑端一键启动与停止生成桌面快捷方式。
#>
[CmdletBinding()]
param(
    [string]$DesktopDir = "",
    [string]$RunDir = "",
    [switch]$NoPause
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

function New-OpenchatIcoFile {
    param([string]$OutPath)
    Add-Type -AssemblyName System.Drawing
    $bmp = New-Object System.Drawing.Bitmap(64, 64)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    try {
        $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
        $g.Clear([System.Drawing.Color]::Transparent)
        $bgBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 79, 70, 229))
        $g.FillEllipse($bgBrush, 2, 2, 60, 60)
        $bgBrush.Dispose()

        $fgBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::White)
        $g.FillEllipse($fgBrush, 15, 16, 34, 26)
        $tri = [System.Drawing.Point[]]@(
            (New-Object System.Drawing.Point(22, 38)),
            (New-Object System.Drawing.Point(18, 49)),
            (New-Object System.Drawing.Point(32, 40))
        )
        $g.FillPolygon($fgBrush, $tri)
        $fgBrush.Dispose()

        $dotBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 79, 70, 229))
        $g.FillEllipse($dotBrush, 22, 26, 5, 5)
        $g.FillEllipse($dotBrush, 30, 26, 5, 5)
        $g.FillEllipse($dotBrush, 38, 26, 5, 5)
        $dotBrush.Dispose()

        $msPng = New-Object System.IO.MemoryStream
        $bmp.Save($msPng, [System.Drawing.Imaging.ImageFormat]::Png)
        $pngBytes = $msPng.ToArray()
        $msPng.Dispose()

        $fs = [System.IO.File]::Open($OutPath, [System.IO.FileMode]::Create, [System.IO.FileAccess]::Write)
        $bw = New-Object System.IO.BinaryWriter($fs)
        $bw.Write([UInt16]0)
        $bw.Write([UInt16]1)
        $bw.Write([UInt16]1)
        $bw.Write([Byte]64)
        $bw.Write([Byte]64)
        $bw.Write([Byte]0)
        $bw.Write([Byte]0)
        $bw.Write([UInt16]1)
        $bw.Write([UInt16]32)
        $bw.Write([UInt32]$pngBytes.Length)
        $bw.Write([UInt32]22)
        $bw.Write($pngBytes)
        $bw.Flush()
        $bw.Dispose()
        $fs.Dispose()
    } finally {
        $g.Dispose()
        $bmp.Dispose()
    }
}

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
if ([string]::IsNullOrWhiteSpace($RunDir)) {
    $RunDir = Join-Path (Split-Path $RepoRoot -Parent) "openchat-local-run"
}
New-Item -ItemType Directory -Force -Path $RunDir | Out-Null

if ([string]::IsNullOrWhiteSpace($DesktopDir)) {
    $DesktopDir = [Environment]::GetFolderPath("Desktop")
}
if ([string]::IsNullOrWhiteSpace($DesktopDir)) {
    throw "未能解析桌面目录路径，请显式传入 -DesktopDir。"
}
New-Item -ItemType Directory -Force -Path $DesktopDir | Out-Null

$StartBat = Join-Path $RepoRoot "start-openchat-pc.bat"
$StopBat = Join-Path $RepoRoot "stop-openchat-pc.bat"
$IconPath = Join-Path $RunDir "openchat.ico"
try {
    New-OpenchatIcoFile -OutPath $IconPath
} catch {
    $IconPath = ""
}

if (-not (Test-Path -LiteralPath $StartBat)) {
    throw "未找到启动批处理：$StartBat"
}
if (-not (Test-Path -LiteralPath $StopBat)) {
    throw "未找到停止批处理：$StopBat"
}

$wsh = New-Object -ComObject WScript.Shell
try {
    $startLnkPath = Join-Path $DesktopDir "openchat 桌面端.lnk"
    $startShortcut = $wsh.CreateShortcut($startLnkPath)
    $startShortcut.TargetPath = $StartBat
    $startShortcut.WorkingDirectory = $RepoRoot
    $startShortcut.Description = "一键启动 openchat 本地服务端并打开桌面聊天窗口"
    $startShortcut.WindowStyle = 1
    if ($IconPath -and (Test-Path -LiteralPath $IconPath)) {
        $startShortcut.IconLocation = "$IconPath,0"
    }
    $startShortcut.Save()

    $stopLnkPath = Join-Path $DesktopDir "openchat 停止服务.lnk"
    $stopShortcut = $wsh.CreateShortcut($stopLnkPath)
    $stopShortcut.TargetPath = $StopBat
    $stopShortcut.WorkingDirectory = $RepoRoot
    $stopShortcut.Description = "安全停止本地 openchat 服务端"
    $stopShortcut.WindowStyle = 1
    if ($IconPath -and (Test-Path -LiteralPath $IconPath)) {
        $stopShortcut.IconLocation = "$IconPath,0"
    }
    $stopShortcut.Save()

    Write-Host ""
    Write-Host "[openchat] 已成功生成桌面快捷方式：" -ForegroundColor Green
    Write-Host "  1. $startLnkPath"
    Write-Host "  2. $stopLnkPath"
} finally {
    if ($null -ne $wsh) {
        [Runtime.InteropServices.Marshal]::ReleaseComObject($wsh) | Out-Null
    }
}

if ((-not $NoPause) -and [Environment]::UserInteractive) {
    Write-Host ""
    Read-Host "按 Enter 键关闭窗口" | Out-Null
}
exit 0
