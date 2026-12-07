"""Windows 一键启动与部署脚本回归守卫（D-A-551）。

防止以下三类真实踩坑回潮：
1. PowerShell 5.1（中文 Windows GBK 默认代码页）解析无 UTF-8 BOM 的 `.ps1` 文件产生语法错误或中文乱码；
2. `OchRuntimeConfig.kt` 新增启动必填 `OCH_*` 变量后，`start-local.ps1` 漏配或只管新建、不给已有旧
   `openchat.env` 自动补齐，导致既有运行目录升级后启动直接抛 `ConfigValidationException`；
3. `openchat.pid` 缺失但端口仍有旧版 `openchat-server.jar` 运行时，漏做新 JAR 时间戳热重启检测。
"""

from __future__ import annotations

import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DEPLOY_WIN_DIR = REPO_ROOT / "deploy" / "windows"
START_LOCAL = DEPLOY_WIN_DIR / "start-local.ps1"
RUNTIME_CONFIG_KT = (
    REPO_ROOT / "server" / "jvm" / "src" / "main" / "kotlin" / "openchat" / "server" / "OchRuntimeConfig.kt"
)
UTF8_BOM = b"\xef\xbb\xbf"


class WindowsQuickstartScriptsTest(unittest.TestCase):
    def test_all_windows_ps1_scripts_have_utf8_bom_and_zero_parse_errors(self) -> None:
        ps1_files = sorted(DEPLOY_WIN_DIR.glob("*.ps1"))
        self.assertGreaterEqual(len(ps1_files), 7)
        missing_bom = [
            f.name for f in ps1_files if not f.read_bytes().startswith(UTF8_BOM)
        ]
        self.assertEqual(
            missing_bom,
            [],
            f"以下 Windows PowerShell 脚本缺少 UTF-8 BOM（在中文 Windows PS 5.1 下会导致解析/乱码失败）：{missing_bom}",
        )

        if os.name == "nt":
            probe = (
                "$files = Get-ChildItem -LiteralPath '"
                + str(DEPLOY_WIN_DIR)
                + "' -Filter '*.ps1'; "
                "$bad = @(); "
                "foreach ($f in $files) { "
                "  $t = $null; $e = $null; "
                "  $null = [System.Management.Automation.Language.Parser]::ParseFile($f.FullName, [ref]$t, [ref]$e); "
                "  if ($e.Count -gt 0) { $bad += ($f.Name + ':' + $e[0].Message) } "
                "}; "
                "if ($bad.Count -gt 0) { Write-Error ($bad -join '; '); exit 1 }"
            )
            res = subprocess.run(
                ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", probe],
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                res.returncode,
                0,
                f"PowerShell 5.1 语法解析失败：\n{res.stdout}\n{res.stderr}",
            )

    def test_root_bat_launchers_target_existing_ps1_scripts(self) -> None:
        bats = sorted(REPO_ROOT.glob("*.bat"))
        self.assertGreaterEqual(len(bats), 6)
        for bat in bats:
            text = bat.read_text(encoding="utf-8")
            m = re.search(r'%~dp0(deploy\\windows\\[A-Za-z0-9_.-]+\.ps1)', text)
            self.assertIsNotNone(m, f"{bat.name} 未引用 deploy\\windows\\*.ps1")
            target = REPO_ROOT / m.group(1).replace("\\", "/")
            self.assertTrue(target.is_file(), f"{bat.name} 引用目标不存在：{target}")

    def test_start_local_defaults_cover_all_required_runtime_config_vars(self) -> None:
        kt_text = RUNTIME_CONFIG_KT.read_text(encoding="utf-8")
        required_vars = sorted(set(re.findall(r'required\("(OCH_[A-Z0-9_]+)"\)', kt_text)))
        self.assertGreaterEqual(len(required_vars), 30)

        ps_text = START_LOCAL.read_text(encoding="utf-8-sig")
        missing = [name for name in required_vars if name not in ps_text]
        self.assertEqual(
            missing,
            [],
            f"start-local.ps1 未声明以下 OchRuntimeConfig 必填环境变量：{missing}",
        )

    def test_start_local_backfills_missing_required_keys_in_existing_env_file(self) -> None:
        ps_text = START_LOCAL.read_text(encoding="utf-8-sig")
        self.assertIn(
            "function Sync-EnvFileDefaults",
            ps_text,
            "start-local.ps1 必须提供 Sync-EnvFileDefaults，对已存在的旧 openchat.env 自动补齐新增必填配置",
        )
        if os.name != "nt":
            return

        with tempfile.TemporaryDirectory() as tmp:
            env_file = Path(tmp) / "openchat.env"
            # 模拟旧版本遗留的 openchat.env（含自定义值与 UTF-8 BOM，但缺失 D-A-550 新增 4 项必填变量）
            legacy_content = (
                "OCH_DATA_DIR=D:\\custom-data\n"
                "OCH_SERVER_BASE_URL=http://127.0.0.1:19090\n"
                "OCH_SERVER_DISPLAY_NAME=my-custom-server\n"
                "OCH_SERVER_IDENTITY_KEY_PATH=D:\\custom-secrets\\identity-key.pem\n"
            )
            env_file.write_bytes(UTF8_BOM + legacy_content.encode("utf-8"))

            # 从 start-local.ps1 解析并仅加载函数定义执行 Sync-EnvFileDefaults，不触发启动副作用
            runner = f"""
$ast = [System.Management.Automation.Language.Parser]::ParseFile('{START_LOCAL}', [ref]$null, [ref]$null)
$funcs = $ast.FindAll({{ param($n) $n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -in @('Get-DefaultEnvEntries','Read-EnvMap','Sync-EnvFileDefaults') }}, $true)
foreach ($fn in $funcs) {{ Invoke-Expression $fn.Extent.Text }}
$defaults = Get-DefaultEnvEntries -DataDir 'D:\\fallback-data' -Port 18080 -KeyPath 'D:\\fallback\\key.pem' -AdminAccount 'admin'
$map = Sync-EnvFileDefaults -EnvPath '{env_file}' -Defaults $defaults
Write-Output ("DISPLAY=" + $map['OCH_SERVER_DISPLAY_NAME'])
Write-Output ("DATA=" + $map['OCH_DATA_DIR'])
Write-Output ("TIMEOUT=" + $map['OCH_API_REQUEST_TIMEOUT_MS'])
Write-Output ("RET_DAYS=" + $map['OCH_EVENT_RETENTION_DAYS'])
Write-Output ("RET_MAX=" + $map['OCH_EVENT_RETENTION_MAX_PER_ACCOUNT'])
Write-Output ("PRIV_DAYS=" + $map['OCH_LOG_PRIVACY_RETENTION_DAYS'])
"""
            res = subprocess.run(
                ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", runner],
                capture_output=True,
                text=True,
            )
            self.assertEqual(res.returncode, 0, f"Sync-EnvFileDefaults 执行失败：\n{res.stdout}\n{res.stderr}")
            out = res.stdout
            # 既有用户自定义值绝不能被覆盖
            self.assertIn("DISPLAY=my-custom-server", out)
            self.assertIn("DATA=D:\\custom-data", out)
            # 缺失的新增必填项必须自动补齐并写回文件
            self.assertIn("TIMEOUT=15000", out)
            self.assertIn("RET_DAYS=7", out)
            self.assertIn("RET_MAX=10000", out)
            self.assertIn("PRIV_DAYS=30", out)
            saved = env_file.read_text(encoding="utf-8")
            self.assertFalse(env_file.read_bytes().startswith(UTF8_BOM), "写回的 openchat.env 不应带 UTF-8 BOM")
            self.assertIn("OCH_API_REQUEST_TIMEOUT_MS=15000", saved)
            self.assertIn("OCH_EVENT_RETENTION_DAYS=7", saved)
            self.assertIn("OCH_EVENT_RETENTION_MAX_PER_ACCOUNT=10000", saved)
            self.assertIn("OCH_LOG_PRIVACY_RETENTION_DAYS=30", saved)
            self.assertIn("OCH_SERVER_DISPLAY_NAME=my-custom-server", saved)

    def test_start_local_port_alive_branch_checks_jar_mtime_for_hot_restart(self) -> None:
        ps_text = START_LOCAL.read_text(encoding="utf-8-sig")
        idx = ps_text.find("if (Test-ServerAlive -CheckPort $EffectivePort)")
        self.assertGreater(idx, 0)
        branch = ps_text[idx : idx + 1600]
        self.assertIn(
            "$jarMtime",
            branch,
            "端口探活分支在 PID 文件缺失时也应比对占口 openchat-server.jar 进程创建时间与 $jarMtime 触发热重启",
        )

    def test_start_local_passes_utf8_encoding_flags_to_java(self) -> None:
        ps_text = START_LOCAL.read_text(encoding="utf-8-sig")
        for flag in ("-Dfile.encoding=UTF-8", "-Dsun.stdout.encoding=UTF-8", "-Dsun.stderr.encoding=UTF-8"):
            self.assertIn(flag, ps_text, f"start-local.ps1 应向 java.exe 传递 {flag}，避免 Windows 重定向日志中文乱码")

    def test_start_tunnel_probes_public_url_before_reusing_existing_process(self) -> None:
        start_tunnel = DEPLOY_WIN_DIR / "start-tunnel.ps1"
        ps_text = start_tunnel.read_text(encoding="utf-8-sig")
        self.assertIn("function Test-PublicUrlAlive", ps_text, "start-tunnel.ps1 必须定义 Test-PublicUrlAlive 真实探活公网 URL")
        reuse_idx = ps_text.find("if (Test-Path -LiteralPath $TunnelPidFile)")
        self.assertGreater(reuse_idx, 0)
        reuse_block = ps_text[reuse_idx : reuse_idx + 2200]
        self.assertIn(
            "Test-PublicUrlAlive",
            reuse_block,
            "复用已运行公网隧道前必须调用 Test-PublicUrlAlive 确认未变成 502，失效时自动重启刷新地址",
        )
        self.assertIn(
            "stop-tunnel.ps1",
            reuse_block,
            "公网地址探活失效时必须先停止旧僵死守护进程再新建隧道",
        )

    def test_start_tunnel_detects_expired_forwarding_and_recovers_primary_provider(self) -> None:
        start_tunnel = DEPLOY_WIN_DIR / "start-tunnel.ps1"
        ps_text = start_tunnel.read_text(encoding="utf-8-sig")
        self.assertIn("function Test-TunnelLineExpired", ps_text, "start-tunnel.ps1 必须识别 serveo 端口转发过期信号并立即重连")
        self.assertIn("expiredForwarding", ps_text)
        worker_idx = ps_text.find("if ($Worker)")
        self.assertGreater(worker_idx, 0)
        worker_block = ps_text[worker_idx:]
        self.assertRegex(
            worker_block,
            r"\$providerIndex\s*=\s*0",
            "auto 模式下备用通道断开/过期重连时必须回切首选通道 ($providerIndex = 0)，避免永久锁死在 serveo",
        )
        if os.name == "nt":
            probe = f"""
$ast = [System.Management.Automation.Language.Parser]::ParseFile('{start_tunnel}', [ref]$null, [ref]$null)
$fn = $ast.Find({{ param($n) $n -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq 'Test-TunnelLineExpired' }}, $true)
if (-not $fn) {{ Write-Error 'missing Test-TunnelLineExpired'; exit 2 }}
Invoke-Expression $fn.Extent.Text
$a = Test-TunnelLineExpired -Line 'Port forwarding for 9b0acc6675e6f248-82-26-72-158.serveousercontent.com expired'
$b = Test-TunnelLineExpired -Line 'Forwarding HTTP traffic from https://ok.serveousercontent.com'
Write-Output "EXPIRED=$a;NORMAL=$b"
"""
            res = subprocess.run(
                ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", probe],
                capture_output=True,
                text=True,
            )
            self.assertEqual(res.returncode, 0, f"Test-TunnelLineExpired 调用失败：\n{res.stdout}\n{res.stderr}")
            self.assertIn("EXPIRED=True;NORMAL=False", res.stdout)

    def test_start_tunnel_tolerates_slow_free_tier_and_tracks_rotated_url(self) -> None:
        start_tunnel = DEPLOY_WIN_DIR / "start-tunnel.ps1"
        ps_text = start_tunnel.read_text(encoding="utf-8-sig")

        fn_idx = ps_text.find("function Test-PublicUrlAlive")
        self.assertGreater(fn_idx, 0)
        fn_block = ps_text[fn_idx : fn_idx + 800]
        m_timeout = re.search(r"\[int\]\$TimeoutSec\s*=\s*(\d+)", fn_block)
        self.assertIsNotNone(m_timeout, "Test-PublicUrlAlive 必须显式设置默认超时")
        self.assertGreaterEqual(int(m_timeout.group(1)), 10, "免费隧道限速较多，默认探活超时应至少 10 秒")
        m_retries = re.search(r"\[int\]\$Retries\s*=\s*(\d+)", fn_block)
        self.assertIsNotNone(m_retries, "Test-PublicUrlAlive 必须支持重试以容忍免费通道瞬时慢响应")
        self.assertGreaterEqual(int(m_retries.group(1)), 2)

        worker_idx = ps_text.find("if ($Worker)")
        self.assertGreater(worker_idx, 0)
        worker_block = ps_text[worker_idx:]
        self.assertRegex(
            worker_block,
            r"\$u\s*-ne\s*\$foundUrl",
            "Worker 应在同会话域名轮换时持续识别新公网地址并更新 tunnel.json",
        )

        banner_idx = ps_text.find("function Show-TunnelBanner")
        self.assertGreater(banner_idx, 0)
        banner_block = ps_text[banner_idx : banner_idx + 1400]
        self.assertIn("localhost.run", banner_block, "Show-TunnelBanner 应对 localhost.run 免费域名周期轮换/限速给出明确提醒")


if __name__ == "__main__":
    unittest.main()
