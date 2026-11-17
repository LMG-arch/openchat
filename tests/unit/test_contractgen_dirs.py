"""CFG-62 / CFG-63 接线判据（KI-018 / D-A-232）。

附录 I 登记两个契约工具目录变量：
  - CFG-62 `OCH_CONTRACTS_DIR`：契约源目录；
  - CFG-63 `OCH_CONTRACTS_GENERATED_DIR`：只读生成物目录。

此前两者在实现侧零读取点（模块内写死 `REPO_ROOT / "contracts"`），运维按附录 I 设置后
**静默无效**——既不生效也不报错。本文件把「真的读了」「读了之后真的换了目录」
「配置非法时启动即报错并点名变量」固化为可重跑判据，判据双向：

  - 只做路径解析不算接线：必须证明 `load_contract_model` 读到的是被覆盖目录里的内容；
  - 只认「不报错」不算接线：非法配置必须**点名变量**失败，不能被静默回落掩盖。
"""

from __future__ import annotations

import io
import os
import shutil
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest import mock

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl.contractgen import check as contract_check  # noqa: E402
from openchatctl.contractgen import generate as contract_generate  # noqa: E402
from openchatctl.contractgen.model import (  # noqa: E402
    ContractError,
    contracts_dir,
    generated_dir,
    load_contract_model,
)

# 系统盘空间紧张，临时目录优先落在工具链缓存盘（不存在时回落系统临时目录）。
TMP_BASE = Path("D:/work/toolchain/tmp")


def _tmp_dir(prefix: str) -> Path:
    base = TMP_BASE if TMP_BASE.is_dir() else Path(tempfile.gettempdir())
    return Path(tempfile.mkdtemp(prefix=prefix, dir=str(base)))


class _TempRepoTest(unittest.TestCase):
    """每个用例一份独立临时目录，避免环境变量与磁盘内容互相污染。"""

    def setUp(self) -> None:
        self.tmp = _tmp_dir("och-cfg-g-")
        self.addCleanup(shutil.rmtree, self.tmp, True)

    def copy_contracts(self, name: str = "contracts-src") -> Path:
        target = self.tmp / name
        shutil.copytree(REPO_ROOT / "contracts", target)
        return target

    def env(self, **values: str):
        clean = {k: v for k, v in os.environ.items() if not k.startswith("OCH_CONTRACTS")}
        clean.update(values)
        return mock.patch.dict(os.environ, clean, clear=True)


class DefaultDirectoryTest(_TempRepoTest):
    def test_defaults_are_repo_relative(self):
        with self.env():
            self.assertEqual(contracts_dir(REPO_ROOT), REPO_ROOT / "contracts")
            self.assertEqual(generated_dir(REPO_ROOT), REPO_ROOT / "contracts" / "generated")
            # 空值 / 纯空白等同未设置：不得把仓库根当成契约源。
            for blank in ("", "   "):
                with mock.patch.dict(os.environ, {"OCH_CONTRACTS_DIR": blank,
                                                  "OCH_CONTRACTS_GENERATED_DIR": blank}):
                    self.assertEqual(contracts_dir(REPO_ROOT), REPO_ROOT / "contracts")
                    self.assertEqual(generated_dir(REPO_ROOT),
                                     REPO_ROOT / "contracts" / "generated")

    def test_relative_override_resolves_against_root(self):
        root = self.tmp / "repo-root"
        with self.env(OCH_CONTRACTS_DIR="spec/contracts",
                      OCH_CONTRACTS_GENERATED_DIR="spec/generated"):
            self.assertEqual(contracts_dir(root), root / "spec" / "contracts")
            self.assertEqual(generated_dir(root), root / "spec" / "generated")

    def test_absolute_override_is_used_verbatim(self):
        src = self.tmp / "abs-src"
        gen = self.tmp / "abs-gen"
        with self.env(OCH_CONTRACTS_DIR=str(src), OCH_CONTRACTS_GENERATED_DIR=str(gen)):
            self.assertEqual(contracts_dir(REPO_ROOT), src)
            self.assertEqual(generated_dir(REPO_ROOT), gen)


class SourceOverrideIsReallyReadTest(_TempRepoTest):
    def test_model_reads_version_from_overridden_source_dir(self):
        src = self.copy_contracts()
        version_file = src / "version.yaml"
        original = version_file.read_text(encoding="utf-8")
        probe = "9.9.9-cfg62-probe"
        rewritten = []
        for line in original.splitlines():
            if line.startswith("contract_version:"):
                rewritten.append(f"contract_version: {probe}")
            else:
                rewritten.append(line)
        self.assertIn(f"contract_version: {probe}", rewritten, "version.yaml 形状改变，用例需同步")
        version_file.write_text("\n".join(rewritten) + "\n", encoding="utf-8")

        with self.env(OCH_CONTRACTS_DIR=str(src),
                      OCH_CONTRACTS_GENERATED_DIR=str(self.tmp / "gen")):
            model = load_contract_model(REPO_ROOT)

        # 读到的是被覆盖目录的内容，而不是仓库内那份契约源。
        self.assertEqual(model.contract_version, probe)
        self.assertGreater(len(model.schemas), 0)
        self.assertGreaterEqual(len(model.allowlist_routes()), 100)

    def test_generate_writes_into_overridden_generated_dir(self):
        src = self.copy_contracts()
        gen = self.tmp / "gen-out"
        gen.mkdir()
        repo_before = sorted(p.name for p in (REPO_ROOT / "contracts" / "generated").iterdir())

        buf = io.StringIO()
        with self.env(OCH_CONTRACTS_DIR=str(src), OCH_CONTRACTS_GENERATED_DIR=str(gen)):
            with redirect_stdout(buf):
                code = contract_generate.run_generate(REPO_ROOT)

        self.assertEqual(code, 0, buf.getvalue())
        self.assertTrue((gen / "manifest.json").is_file(), "生成物没有写进被覆盖目录")
        self.assertTrue((gen / "routes" / "routes.json").is_file())
        self.assertIn(str(gen), buf.getvalue(), "回显应指出实际生成物目录")
        # 仓库内既有生成物一个都不应被这次生成改动（目录清单未变）。
        repo_after = sorted(p.name for p in (REPO_ROOT / "contracts" / "generated").iterdir())
        self.assertEqual(repo_before, repo_after)


class GeneratedDirDiagnosticsTest(_TempRepoTest):
    """目录误配时必须点名**实际**路径与变量，不能退化成「144 个文件全缺失」的噪声。"""

    def test_missing_generated_dir_is_named_with_the_variable(self):
        missing = self.tmp / "gen-not-there"
        buf = io.StringIO()
        with self.env(OCH_CONTRACTS_GENERATED_DIR=str(missing)):
            with redirect_stdout(buf):
                code = contract_check.run_check(REPO_ROOT)
        output = buf.getvalue()
        self.assertEqual(code, 4, output)
        self.assertIn(str(missing), output)
        self.assertIn("OCH_CONTRACTS_GENERATED_DIR", output)
        self.assertNotIn("missing generated file", output, "目录不存在不应退化为逐文件缺失")

    def test_missing_manifest_names_the_actual_path(self):
        gen = self.tmp / "gen-empty"
        gen.mkdir()
        buf = io.StringIO()
        with self.env(OCH_CONTRACTS_GENERATED_DIR=str(gen)):
            with redirect_stdout(buf):
                code = contract_check.run_check(REPO_ROOT)
        output = buf.getvalue()
        self.assertEqual(code, 4, output)
        self.assertIn(str(gen / "manifest.json"), output)

    def test_default_directories_still_check_green(self):
        buf = io.StringIO()
        with self.env():
            with redirect_stdout(buf):
                code = contract_check.run_check(REPO_ROOT)
        output = buf.getvalue()
        self.assertEqual(code, 0, output)
        self.assertIn("reproduce byte-identically", output)


class InvalidConfigurationTest(_TempRepoTest):
    def test_missing_source_dir_fails_naming_the_variable(self):
        missing = self.tmp / "no-such-contracts"
        with self.env(OCH_CONTRACTS_DIR=str(missing),
                      OCH_CONTRACTS_GENERATED_DIR=str(self.tmp / "gen")):
            with self.assertRaises(ContractError) as ctx:
                load_contract_model(REPO_ROOT)
        message = str(ctx.exception)
        self.assertIn("OCH_CONTRACTS_DIR", message)
        self.assertIn(str(missing), message)

    def test_generated_dir_equal_to_source_is_rejected(self):
        src = self.copy_contracts()
        with self.env(OCH_CONTRACTS_DIR=str(src), OCH_CONTRACTS_GENERATED_DIR=str(src)):
            with self.assertRaises(ContractError) as ctx:
                load_contract_model(REPO_ROOT)
        message = str(ctx.exception)
        self.assertIn("OCH_CONTRACTS_GENERATED_DIR", message)
        self.assertIn("只读", message)

    # 负向自证：判据若对任何目录都放行，上面两条断言会恒真。
    def test_probe_that_configuration_is_not_silently_ignored(self):
        src = self.copy_contracts()
        with self.env(OCH_CONTRACTS_DIR=str(src),
                      OCH_CONTRACTS_GENERATED_DIR=str(self.tmp / "gen")):
            self.assertEqual(contracts_dir(REPO_ROOT), src)
        with self.env(OCH_CONTRACTS_DIR=str(self.tmp / "nope")):
            self.assertNotEqual(contracts_dir(REPO_ROOT), REPO_ROOT / "contracts")


if __name__ == "__main__":
    unittest.main()
