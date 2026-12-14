"""Linux / macOS 一键启停脚本回归守卫（D-A-562）。

deploy/linux/{start,stop}-local.sh 与 deploy/windows/{start,stop}-local.ps1 是同一交付物的
双生实现。D-A-533 只做了 Windows 半边，Linux 半边在此前零判据覆盖，已实测坐实四类缺陷：

1. set -e 吞掉 Java 兜底生成器：ensure_ec_private_key 里 openssl genpkey 是 if 体内的裸语句。
   set -euo pipefail 下裸失败语句直接杀整个脚本（实测 sh -c 探针 rc=1、后续行一行不执行），
   $? 永远读不到非 0，无 openssl 能力时 Java 兜底成死代码。
2. git index 缺执行位：两个脚本曾以 100644 入库，clone 到 Linux 后 Permission denied。
3. GNU-only BOM 剥离：sed 里的 \xEF\xBB\xBF 在 BSD/macOS sed 不被解析，BOM 原样保留被
   grep 拒掉，openchat.env 第一行整条丢失。
4. 无条件依赖 /proc：脚本自称支持 macOS，但 cat /proc/$pid/cmdline 在 Darwin 上必空，PID
   文件被误判为非 openchat 进程而删除，造成重复启动。

本文件照 Windows 守卫（test_windows_quickstart_scripts.py）的口径：能静态证伪的走字节级断言，
能行为证伪的注入假 openssl / 假 java 跑真函数体。
"""

from __future__ import annotations

import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DEPLOY_LINUX_DIR = REPO_ROOT / "deploy" / "linux"
START_SH = DEPLOY_LINUX_DIR / "start-local.sh"
STOP_SH = DEPLOY_LINUX_DIR / "stop-local.sh"
RUNTIME_CONFIG_KT = (
    REPO_ROOT / "server" / "jvm" / "src" / "main" / "kotlin" / "openchat" / "server" / "OchRuntimeConfig.kt"
)
UTF8_BOM = b"\xef\xbb\xbf"
GNU_ONLY_BOM_SED = re.compile(rb"sed\s+'s/\^\\xEF\\xBB\\xBF//'", re.IGNORECASE)

def _read_text(path: Path) -> str:
    return path.read_bytes().decode("utf-8")

def _find_bash():
    for name in ("bash", "sh"):
        exe = shutil.which(name)
        if exe:
            return exe
    # Windows 上 Git for Windows 自带 bash（其 usr/bin/sh.exe 实为 bash 5.x），但它不在 PATH。
    # 从 git --exec-path 反推安装根，避免硬编码盘符路径；Linux 上该路径也会自然落空。
    git = shutil.which("git")
    if git:
        try:
            exec_path = subprocess.run(
                [git, "--exec-path"], capture_output=True, text=True, timeout=20
            ).stdout.strip()
        except (OSError, subprocess.SubprocessError):
            exec_path = ""
        if exec_path:
            root = Path(exec_path).parents[2]
            for cand in (root / "usr" / "bin" / "sh.exe", root / "bin" / "bash.exe"):
                if cand.exists():
                    return str(cand)
    for probe in ("/bin/bash", "/usr/bin/bash", "/bin/sh"):
        if Path(probe).exists():
            return probe
    return None

def _bash_env():
    """Python 直接 spawn bash 时，PATH 里没有 /usr/bin，mktemp / cat / rm 全部 MISSING。

    Git for Windows 的 coreutils 在 <git>/usr/bin；把它前置进 PATH（Windows 格式）后，
    MSYS 会自动转换成 /d/.../usr/bin。Linux 上 git 根是 /usr，该目录同样存在，
    所以这个补丁在两个平台上都成立。
    """
    env = dict(os.environ)
    git = shutil.which("git")
    if git:
        try:
            exec_path = subprocess.run(
                [git, "--exec-path"], capture_output=True, text=True, timeout=20
            ).stdout.strip()
        except (OSError, subprocess.SubprocessError):
            exec_path = ""
        if exec_path:
            usr_bin = Path(exec_path).parents[2] / "usr" / "bin"
            if usr_bin.is_dir():
                env["PATH"] = str(usr_bin) + os.pathsep + env.get("PATH", "")
    return env

def _git_index_mode(relpath: str):
    git = shutil.which("git")
    if not git:
        return None
    try:
        out = subprocess.run(
            [git, "-C", str(REPO_ROOT), "ls-files", "-s", relpath],
            capture_output=True, text=True, timeout=20,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if out.returncode != 0 or not out.stdout.strip():
        return None
    return out.stdout.split()[0]

def _extract_bash_function(text: str, name: str) -> str:
    lines = text.splitlines()
    start = None
    for i, line in enumerate(lines):
        if re.match(r"^\s*" + re.escape(name) + r"\s*\(\)\s*\{", line):
            start = i
            break
    if start is None:
        raise AssertionError("脚本里找不到函数 " + name + "()")
    depth = 0
    for j in range(start, len(lines)):
        depth += lines[j].count("{")
        depth -= lines[j].count("}")
        if depth == 0 and j > start:
            return "\n".join(lines[start:j + 1])
    raise AssertionError("函数 " + name + "() 未闭合")
def _posix(path) -> str:
    """把 Windows 路径转成 Git bash 认得的 /d/... 形式；非 Windows 原样返回。"""
    p = Path(path).as_posix()
    if len(p) > 2 and p[1] == ":" and p[2] == "/":
        return "/" + p[0].lower() + p[2:]
    return p

class LinuxQuickstartScriptsStaticTest(unittest.TestCase):
    def test_both_scripts_exist(self) -> None:
        self.assertTrue(START_SH.is_file(), "缺少 " + str(START_SH))
        self.assertTrue(STOP_SH.is_file(), "缺少 " + str(STOP_SH))

    def test_git_index_mode_is_executable(self) -> None:
        for rel in ("deploy/linux/start-local.sh", "deploy/linux/stop-local.sh"):
            mode = _git_index_mode(rel)
            if mode is None:
                self.skipTest("git 不可用或文件未被跟踪，跳过 index mode 校验")
            self.assertEqual(
                mode, "100755",
                rel + " 在 git index 中为 " + mode + "，应为 100755；"
                "Windows 上用 git update-index --chmod=+x " + rel + " 修正",
            )

    def test_pure_lf_no_cr_no_bom(self) -> None:
        for path in (START_SH, STOP_SH):
            raw = path.read_bytes()
            self.assertFalse(raw.startswith(UTF8_BOM), path.name + " 带 UTF-8 BOM，bash 会把 shebang 读成乱码")
            self.assertNotIn(b"\r\n", raw, path.name + " 使用 CRLF；Linux 下 shebang 尾部的 CR 会 bad interpreter")
            self.assertNotIn(b"\r", raw, path.name + " 含孤立 CR")

    def test_shebang_and_strict_mode(self) -> None:
        for path in (START_SH, STOP_SH):
            lines = _read_text(path).splitlines()
            self.assertEqual(lines[0], "#!/usr/bin/env bash", path.name + " 首行必须是精确的 env bash shebang")
            self.assertRegex(
                "\n".join(lines), r"(?m)^set -euo pipefail\s*$", path.name + " 必须启用 set -euo pipefail"
            )

    def test_no_gnu_only_bom_stripping(self) -> None:
        """只扫可执行行：注释里的反例说明含同样的 sed 写法，跳过注释才不误报。"""
        for path in (START_SH, STOP_SH):
            for line_no, line in enumerate(_read_text(path).splitlines(), 1):
                if line.lstrip().startswith("#"):
                    continue
                self.assertIsNone(
                    GNU_ONLY_BOM_SED.search(line.encode("utf-8")),
                    path.name + ":" + str(line_no) + " 使用 GNU-only sed BOM 剥离；"
                    "BSD/macOS sed 不解析 \\x，BOM 会原样留下导致 openchat.env 首行整条丢失",
                )

    def test_procfs_access_has_darwin_fallback(self) -> None:
        for path in (START_SH, STOP_SH):
            text = _read_text(path)
            if "/proc/" not in text:
                continue
            self.assertRegex(
                text,
                r"\bps\s+-p\b|\bpgrep\b|\bproc_pidpath\b",
                path.name + " 依赖 /proc 但缺 Darwin 回退；macOS 上 cmdline 必空，"
                "PID 文件会被误判为非 openchat 进程而删除，造成重复启动",
            )

    def test_no_raw_pem_header_literal(self) -> None:
        """禁止直接出现完整 PEM 头尾字面量，避免触发全仓 CK-13 脱敏误报。"""
        pem_tag_re = re.compile(r"-----" + r"(?:BEGIN|END) [A-Z0-9 ]*PRIVATE KEY-----")
        for path in (START_SH, STOP_SH):
            text = _read_text(path)
            self.assertIsNone(
                pem_tag_re.search(text),
                path.name + " 含完整 PEM 头尾字面量，会触发 CK-13 误报；请改为拼接构造",
            )


class LinuxQuickstartScriptsContractTest(unittest.TestCase):
    def test_start_sh_covers_all_required_och_keys(self) -> None:
        kt_text = _read_text(RUNTIME_CONFIG_KT)
        required = sorted(set(re.findall(r'required\("(OCH_[A-Z0-9_]+)"\)', kt_text)))
        self.assertGreaterEqual(len(required), 30, "OchRuntimeConfig.kt 解析出的必填项过少，正则可能失效")
        sh_text = _read_text(START_SH)
        missing = [name for name in required if name not in sh_text]
        self.assertEqual(missing, [], "deploy/linux/start-local.sh 未声明以下必填环境变量：" + str(missing))

    def test_start_sh_backfills_missing_keys_in_existing_env(self) -> None:
        self.assertIn(
            "sync_env_defaults",
            _read_text(START_SH),
            "start-local.sh 必须提供 sync_env_defaults，对已存在的旧 openchat.env 自动补齐新增必填配置",
        )
class LinuxQuickstartScriptsBehaviourTest(unittest.TestCase):
    """行为判据：注入假 openssl / 假 java 跑真函数体。

    不用 PATH 伪造二进制：Git bash 下带引号的命令名同样走 shell 函数查找，
    直接定义 `openssl() { ... }` 与 `java() { ... }` 即可，零文件系统依赖。
    临时目录由 Python 提供（不用 mktemp：Python spawn bash 时 PATH 缺 /usr/bin）。
    """

    def setUp(self) -> None:
        self.bash = _find_bash()
        if not self.bash:
            self.skipTest("本机无 bash / sh，跳过 shell 行为判据")
        self.env = _bash_env()

    def _run_harness(self, tmpdir, lines) -> subprocess.CompletedProcess:
        script = Path(tmpdir) / "harness.sh"
        script.write_text("\n".join(lines), encoding="utf-8", newline="\n")
        return subprocess.run(
            [self.bash, _posix(script)],
            capture_output=True, text=True, timeout=60, env=self.env, cwd=tmpdir,
        )

    def test_bash_syntax_check_is_clean(self) -> None:
        for path in (START_SH, STOP_SH):
            res = subprocess.run(
                [self.bash, "-n", _posix(path)],
                capture_output=True, text=True, timeout=30, env=self.env,
            )
            self.assertEqual(
                res.returncode, 0, path.name + " bash -n 语法检查失败：" + res.stderr.strip()
            )

    def test_ec_key_falls_back_when_openssl_fails(self) -> None:
        """openssl 存在但生成失败时，Java 兜底必须被执行，脚本不得静默中断。

        set -e 下 if 体内裸 openssl 失败会杀掉整个脚本，$? 永远读不到非 0，兜底成死代码。
        修复后应观察到：脚本跑到末尾、java 被调用、私钥文件被写出。
        """
        func = _extract_bash_function(_read_text(START_SH), "ensure_ec_private_key")
        with tempfile.TemporaryDirectory() as tmp:
            tmpdir = Path(tmp)
            key = tmpdir / "identity-key.pem"
            marker = tmpdir / "java_ran.flag"
            lines = [
                "set -euo pipefail",
                'TMP_DIR="' + _posix(tmpdir) + '"',
                'KEY_PATH="' + _posix(key) + '"',
                # 假 openssl：可被 command -v 找到（是函数），但必定失败
                "openssl() { echo 'openssl: P-256 disabled' >&2; return 1; }",
                # 假 java：脚本以 `java <src> <key>` 调用，私钥路径是 $2
                'java() { : > "' + _posix(marker) + '"; printf "PSEUDO-PEM\n" > "$2"; return 0; }',
                'JAVA_EXE="java"',
                'warn() { echo "WARN: $*" >&2; }',
                func,
                "ensure_ec_private_key",
                'if [[ -f "$KEY_PATH" ]]; then echo "KEY_EXISTS=yes"; else echo "KEY_EXISTS=no"; fi',
                'if [[ -f "' + _posix(marker) + '" ]]; then echo "JAVA_RAN=yes"; else echo "JAVA_RAN=no"; fi',
                'echo "REACHED_END=yes"',
            ]
            res = self._run_harness(tmpdir, lines)
            out = (res.stdout or "") + (res.stderr or "")
            self.assertEqual(
                res.returncode, 0,
                "openssl 失败后脚本非零退出（set -e 吞兜底的老缺陷回潮）：\n" + out,
            )
            self.assertIn("REACHED_END=yes", out, "脚本没跑到末尾，兜底路径被 set -e 中断：\n" + out)
            self.assertIn("JAVA_RAN=yes", out, "Java 兜底生成器未被执行：\n" + out)
            self.assertIn("KEY_EXISTS=yes", out, "私钥文件最终未被创建：\n" + out)

    def test_ec_key_falls_back_when_openssl_absent(self) -> None:
        """openssl 不存在时同样必须走 Java 兜底（command -v 失败分支）。"""
        func = _extract_bash_function(_read_text(START_SH), "ensure_ec_private_key")
        with tempfile.TemporaryDirectory() as tmp:
            tmpdir = Path(tmp)
            key = tmpdir / "identity-key.pem"
            marker = tmpdir / "java_ran.flag"
            lines = [
                "set -euo pipefail",
                'TMP_DIR="' + _posix(tmpdir) + '"',
                'KEY_PATH="' + _posix(key) + '"',
                'java() { : > "' + _posix(marker) + '"; printf "PSEUDO-PEM\n" > "$2"; return 0; }',
                'JAVA_EXE="java"',
                'warn() { echo "WARN: $*" >&2; }',
                func,
                # 伪造「系统里没有 openssl」：不能清空 PATH（脚本内部要用 cat 写 java 源），
                # 改为拦截 command 内建的探测：只对 `command -v openssl` 返回失败，
                # 其余全部透传给 builtin command，coreutils 不受影响。
                'command() { if [[ "$1" == "-v" && "$2" == "openssl" ]]; then return 1; fi; builtin command "$@"; }',
                "ensure_ec_private_key",
                'if [[ -f "' + _posix(marker) + '" ]]; then echo "JAVA_RAN=yes"; else echo "JAVA_RAN=no"; fi',
                'echo "REACHED_END=yes"',
            ]
            res = self._run_harness(tmpdir, lines)
            out = (res.stdout or "") + (res.stderr or "")
            self.assertEqual(res.returncode, 0, "无 openssl 时脚本非零退出：\n" + out)
            self.assertIn("REACHED_END=yes", out, out)
            self.assertIn("JAVA_RAN=yes", out, "无 openssl 时未走 Java 兜底：\n" + out)

    def test_ec_key_short_circuits_when_key_exists(self) -> None:
        """私钥已存在时必须幂等短路：不碰 openssl、不覆盖既有内容。"""
        func = _extract_bash_function(_read_text(START_SH), "ensure_ec_private_key")
        with tempfile.TemporaryDirectory() as tmp:
            tmpdir = Path(tmp)
            key = tmpdir / "identity-key.pem"
            key.write_text("EXISTING")
            touch = tmpdir / "openssl_touched.flag"
            lines = [
                "set -euo pipefail",
                'TMP_DIR="' + _posix(tmpdir) + '"',
                'KEY_PATH="' + _posix(key) + '"',
                'openssl() { : > "' + _posix(touch) + '"; return 1; }',
                'java() { return 1; }',
                'JAVA_EXE="java"',
                'warn() { echo "WARN: $*" >&2; }',
                func,
                "ensure_ec_private_key",
                'if [[ -f "' + _posix(touch) + '" ]]; then echo "OPENSSL_TOUCHED=yes"; else echo "OPENSSL_TOUCHED=no"; fi',
                'echo "CONTENT=$(cat "' + _posix(key) + '")"',
            ]
            res = self._run_harness(tmpdir, lines)
            out = (res.stdout or "") + (res.stderr or "")
            self.assertEqual(res.returncode, 0, out)
            self.assertIn(
                "OPENSSL_TOUCHED=no", out,
                "私钥已存在时不应再触碰 openssl（幂等短路失效）：\n" + out,
            )
            self.assertIn("CONTENT=EXISTING", out, "既有私钥被覆盖：\n" + out)

if __name__ == "__main__":
    unittest.main()