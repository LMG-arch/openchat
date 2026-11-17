"""配置变量名真实性守卫（D-A-234）。

D-A-224 的守卫只覆盖「字典 → 实现」方向（登记了却零读取点）；本守卫覆盖反方向的
**第三种漂移**：实现 / 运维提示里出现了**字典未登记**的 `OCH_` 变量名。

这类缺陷不会让任何既有门禁变红，却直接误导运维：
`OCH_MEMBER_MAX_PER_GROUP` 从未登记过，按它去设环境变量永远是静默无效；
`OCH_BACKUP_PASSPHRASE` 曾被硬编码进保护备份清单的 `key_env_name`，
而规格 CFG-58 要求记「操作者实际配置的变量名」，灾难恢复时按错误变量名设口令会一直解不开。

判据（双向）：
1. 主源集里出现的非错误码形态 `OCH_` 名字必须命中配置字典 64 项之一；
2. 扫描面必须非平凡（防止正则写坏后退化成恒真）。
注释里的通配写法（例如 `OCH_RELAY_*`）先剥注释再扫，不算变量名。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
CONFIG_DICT = REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "config_dict.json"

SOURCE_ROOTS = ("server", "relay", "tools", "adapters", "deploy")
SOURCE_SUFFIXES = {".kt", ".py", ".sh", ".yaml", ".yml", ".service"}
SKIP_PARTS = {"build", "generated", "test", "tests", "example", "__pycache__"}

# 错误码常量（`OchErrorCode.OCH_1001`）不是配置变量，按形态显式排除
ERROR_CODE = re.compile(r"^OCH_\d{4}$")
NAME = re.compile(r"OCH_[A-Z0-9_]+")

BLOCK_COMMENT = re.compile(r"/\*.*?\*/", re.S)
LINE_COMMENT = re.compile(r"(?m)(//|#).*$")


def registered_names() -> set[str]:
    data = json.loads(CONFIG_DICT.read_text(encoding="utf-8"))
    return {entry["name"] for entry in data["variables"]}


def strip_comments(text: str, suffix: str) -> str:
    if suffix == ".kt":
        return LINE_COMMENT.sub("", BLOCK_COMMENT.sub("", text))
    return LINE_COMMENT.sub("", text)


def main_source_tokens() -> dict[str, set[str]]:
    """主源集里出现的 `OCH_` 名字 → 出处文件集合。"""
    found: dict[str, set[str]] = {}
    for root in SOURCE_ROOTS:
        base = REPO_ROOT / root
        if not base.is_dir():
            continue
        for path in base.rglob("*"):
            if not path.is_file() or path.suffix not in SOURCE_SUFFIXES:
                continue
            if SKIP_PARTS & set(path.parts):
                continue
            try:
                raw = path.read_text(encoding="utf-8")
            except (UnicodeDecodeError, OSError):
                continue
            text = strip_comments(raw, path.suffix)
            for match in NAME.finditer(text):
                name = match.group(0)
                if ERROR_CODE.match(name):
                    continue
                found.setdefault(name, set()).add(str(path.relative_to(REPO_ROOT)))
    return found


class ConfigNameLiteralsGuardTest(unittest.TestCase):
    def test_every_source_literal_is_a_registered_variable(self):
        registered = registered_names()
        self.assertGreaterEqual(len(registered), 60, "配置字典规模异常偏小，守卫口径可疑")
        found = main_source_tokens()
        unknown = {name: sorted(where) for name, where in found.items() if name not in registered}
        self.assertEqual(
            unknown,
            {},
            "主源集出现了字典未登记的 OCH_ 变量名（运维照此设置必然静默无效）："
            + "; ".join(f"{name} @ {', '.join(where[:3])}" for name, where in sorted(unknown.items())),
        )

    def test_scan_is_not_trivial(self):
        found = main_source_tokens()
        self.assertGreaterEqual(len(found), 20, "扫描面过窄，正则或跳目录规则可能写坏")
        # 反向自证：真的扫到了代码里实际读取的变量
        for expected in ("OCH_DATA_DIR", "OCH_GROUP_MAX_MEMBERS", "OCH_LOG_LEVEL"):
            self.assertIn(expected, found, f"扫描面漏掉了实现里真实读取的 {expected}")

    def test_detector_actually_flags_unregistered_names(self):
        """负向自证：守卫自身的判定逻辑对虚构名字必须报红（否则恒真）。"""
        registered = registered_names()
        synthetic = {"OCH_FABRICATED_PROBE": {"server/sample/Probe.kt"}}
        unknown = {name: where for name, where in synthetic.items() if name not in registered}
        self.assertEqual(list(unknown), ["OCH_FABRICATED_PROBE"])

    def test_comments_are_not_treated_as_variable_names(self):
        text = "/** 附录 I 的 `OCH_RELAY_*`（封闭清单） */\nval KEY = \"OCH_RELAY_TYPE\" // OCH_FAKE_IN_LINE_COMMENT"
        stripped = strip_comments(text, ".kt")
        names = NAME.findall(stripped)
        self.assertEqual(names, ["OCH_RELAY_TYPE"])

    def test_stale_group_limit_name_is_gone(self):
        """回归：`OCH_MEMBER_MAX_PER_GROUP` 是曾出现在报错文案里的虚构名字。"""
        self.assertNotIn("OCH_MEMBER_MAX_PER_GROUP", registered_names())
        self.assertNotIn("OCH_MEMBER_MAX_PER_GROUP", main_source_tokens())


if __name__ == "__main__":
    unittest.main()
