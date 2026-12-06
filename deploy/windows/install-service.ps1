<#
.SYNOPSIS
openchat 服务端 Windows 服务安装 / 卸载（T-P7-01 / AC-23）。

.DESCRIPTION
三端同产物：本脚本注册的服务与容器镜像、Linux systemd 单元跑**同一份**
openchat-server.jar（打包侧一次性构建，不在目标机重新编译）。

运行期配置全部来自 openchat.env（附录 I 的 OCH_ 变量），脚本逐行读入后写成机器级
环境变量 —— Windows 服务只能读到机器 / 服务级环境变量，这是平台约束，不是本工程
新增配置项。数据根目录（CFG-64）必须是绝对路径且不得等于安装目录；身份私钥
（CFG-04）放在数据根目录之外，数据根目录内不得出现 secrets/ 与 backups/。

.PARAMETER Uninstall
停止并删除服务（数据目录与环境变量保留，删除前先确认备份）。

.PARAMETER NoStart
只注册不启动（升级换包时先停服务再换 jar，然后单独启动）。
#>
[CmdletBinding()]
param(
    [string]$JarPath = 'C:\openchat\openchat-server.jar',
    [string]$EnvFile = 'C:\openchat\openchat.env',
    [string]$ServiceName = 'openchat',
    [string]$DisplayName = 'openchat server',
    [string]$JavaPath = 'java',
    [switch]$Uninstall,
    [switch]$NoStart
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Assert-Administrator {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = New-Object Security.Principal.WindowsPrincipal($identity)
    if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
        throw '需要管理员权限：请以管理员身份运行 PowerShell 后重试。'
    }
}

function Get-OpenchatService {
    Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
}

Assert-Administrator

if ($Uninstall) {
    $existing = Get-OpenchatService
    if ($null -eq $existing) {
        Write-Host "服务 $ServiceName 未安装，无需卸载。"
        return
    }
    if ($existing.Status -ne 'Stopped') {
        Stop-Service -Name $ServiceName -Force
        $existing.WaitForStatus('Stopped', [TimeSpan]::FromSeconds(30))
    }
    & sc.exe delete $ServiceName | Out-Null
    Write-Host "服务 $ServiceName 已删除；环境变量与数据目录保留（删除前请先确认备份，CFG-55）。"
    return
}

if (-not (Test-Path -LiteralPath $JarPath)) {
    throw "未找到服务端 jar：$JarPath（先在打包侧构建 server/jvm/build/libs/openchat-server.jar 再复制过来）"
}
if (-not (Test-Path -LiteralPath $EnvFile)) {
    throw "未找到配置文件：$EnvFile（由 config/*.example 复制并逐项填值生成）"
}

# ---- 读取 EnvironmentFile 并写为机器级环境变量（跳过注释与空行）----
$settings = @{}
foreach ($line in Get-Content -LiteralPath $EnvFile) {
    $trimmed = $line.Trim()
    if ($trimmed.Length -eq 0) { continue }
    if ($trimmed.StartsWith('#')) { continue }
    $index = $trimmed.IndexOf('=')
    if ($index -le 0) { continue }
    $name = $trimmed.Substring(0, $index).Trim()
    $value = $trimmed.Substring($index + 1).Trim()
    $settings[$name] = $value
}

if (-not $settings.ContainsKey('OCH_DATA_DIR')) {
    throw 'OCH_DATA_DIR 缺失（CFG-64）：服务账号下无法可靠推断默认数据目录，请显式指定绝对路径'
}
$dataDir = $settings['OCH_DATA_DIR']
if (-not [System.IO.Path]::IsPathRooted($dataDir)) {
    throw "OCH_DATA_DIR 必须是绝对路径（CFG-64），收到：$dataDir"
}
$installDir = Split-Path -Parent $JarPath
if ($dataDir.TrimEnd('\') -eq $installDir.TrimEnd('\')) {
    throw 'OCH_DATA_DIR 不得等于安装目录：数据根目录与程序目录分离（规格 10.16.1）'
}

foreach ($name in $settings.Keys) {
    [Environment]::SetEnvironmentVariable($name, $settings[$name], 'Machine')
}

# ---- 注册服务（已存在则先停再改配置，避免半新半旧）----
$existing = Get-OpenchatService
if ($null -ne $existing) {
    if ($existing.Status -ne 'Stopped') {
        Stop-Service -Name $ServiceName -Force
        $existing.WaitForStatus('Stopped', [TimeSpan]::FromSeconds(30))
    }
    & sc.exe config $ServiceName binPath= "`"$JavaPath`" -jar `"$JarPath`"" | Out-Null
} else {
    New-Service -Name $ServiceName `
        -BinaryPathName "`"$JavaPath`" -jar `"$JarPath`"" `
        -DisplayName $DisplayName `
        -Description 'openchat server (Ktor JVM)' `
        -StartupType Automatic | Out-Null
}

# 异常退出自动重启（与 systemd Restart=on-failure 同语义：只拉起崩溃，不掩盖配置错误）
& sc.exe failure $ServiceName reset= 86400 actions= restart/5000/restart/15000/restart/60000 | Out-Null

if (-not $NoStart) {
    Start-Service -Name $ServiceName
    (Get-Service -Name $ServiceName).WaitForStatus('Running', [TimeSpan]::FromSeconds(60))
    Write-Host "服务 $ServiceName 已启动；健康检查：openchatctl server health --server <OCH_SERVER_BASE_URL>"
}
