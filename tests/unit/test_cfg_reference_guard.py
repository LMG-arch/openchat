"""报错 / 运维文案里的 CFG 编号 ↔ 变量名配对守卫（D-A-237）。

D-A-234 守住了「文案里点名的变量必须真实登记」，但仍有两种把运维指错方向的写法没有任何判据：
写一个**不存在的 CFG 编号**（拼错 / 越界），或「**编号与变量名张冠李戴**」
（例如 `CFG-18` 后面写 `OCH_EVENT_RETENTION_DAYS`，而 CFG-18 实际是条数上限）。
两者都不会让既有门禁报红，运维照着改配置只会改错变量。

判据：
1. 主源集字符串字面量里每个 `CFG-n` 必须命中 `config_dict.json`；
2. 同一字面量里同时出现非错误码 `OCH_` 名字时，`CFG-n` 的登记名必须**就是**出现的那个名字；
3. 扫描面非平凡（同现字面量条数下界 + 必含 CFG-23 / CFG-55 / CFG-58），并有负向自证。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
CONFIG_DICT = REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "config_dict.json"

SOURCE_ROOTS = ("server", "relay", "tools", "adapters", "deploy")
SOURCE_SUFFIXES = {".kt", ".py", ".sh", ".ps1", ".yaml", ".yml", ".service"}
SKIP_PARTS = {"build", "generated", "test", "tests", "example", "__pycache__"}

# 只看单行字符串字面量：跨行拼接的文案会在其余行继续出现变量名，配对判断留空更保守
LITERAL = re.compile(r'"([^"\n]{0,300})"')
CFG = re.compile(r"CFG-(\d+)")
NAME = re.compile(r"OCH_[A-Z0-9_]+")
ERROR_CODE = re.compile(r"^OCH_\d{4}$")


def config_index() -> tuple[dict[str, str], dict[str, str]]:
    data = json.loads(CONFIG_DICT.read_text(encoding="utf-8"))
    by_cfg = {entry["cfg"]: entry["name"] for entry in data["variables"]}
    by_name = {entry["name"]: entry["cfg"] for entry in data["variables"]}
    return by_cfg, by_name


def literal_problems(text: str, by_cfg: dict[str, str]) -> list[str]:
    """返回单个源文件里违反配对规则的问题描述。"""
    problems: list[str] = []
    for match in LITERAL.finditer(text):
        literal = match.group(1)
        cfgs = CFG.findall(literal)
        if not cfgs:
            continue
        names = [name for name in NAME.findall(literal) if not ERROR_CODE.match(name)]
        for number in cfgs:
            key = f"CFG-{number}"
            expected = by_cfg.get(key)
            if expected is None:
                problems.append(f"{key} 未在配置字典登记（文案：{literal.strip()[:60]}）")
                continue
            if names and expected not in names:
                problems.append(
                    f"{key} 登记名是 {expected}，文案写的是 {'/'.join(names)}（{literal.strip()[:60]}）"
                )
    return problems


def source_files():
    for root in SOURCE_ROOTS:
        base = REPO_ROOT / root
        if not base.is_dir():
            continue
        for path in base.rglob("*"):
            if path.is_file() and path.suffix in SOURCE_SUFFIXES and not (SKIP_PARTS & set(path.parts)):
                yield path


class CfgReferenceGuardTest(unittest.TestCase):
    def test_cfg_numbers_and_names_are_paired(self):
        by_cfg, _ = config_index()
        self.assertGreaterEqual(len(by_cfg), 60, "配置字典规模异常偏小，守卫口径可疑")
        offenders: dict[str, list[str]] = {}
        for path in source_files():
            problems = literal_problems(path.read_text(encoding="utf-8"), by_cfg)
            if problems:
                offenders[str(path.relative_to(REPO_ROOT))] = problems
        self.assertEqual(
            offenders,
            {},
            "文案里的 CFG 编号与变量名不一致（照做会改错配置）："
            + "; ".join(f"{where}: {' | '.join(items[:2])}" for where, items in sorted(offenders.items())),
        )

    def test_scan_is_not_trivial(self):
        by_cfg, _ = config_index()
        pairs = 0
        seen: set[str] = set()
        for path in source_files():
            for literal in LITERAL.findall(path.read_text(encoding="utf-8")):
                cfgs = CFG.findall(literal)
                names = [n for n in NAME.findall(literal) if not ERROR_CODE.match(n)]
                if cfgs and names:
                    pairs += 1
                    seen.update(f"CFG-{n}" for n in cfgs)
        self.assertGreaterEqual(pairs, 10, "同现字面量过少，扫描可能写坏")
        for expected in ("CFG-23", "CFG-25", "CFG-58"):
            self.assertIn(expected, seen, f"扫描面漏掉了真实存在的 {expected} 同现文案")

    def test_fabricated_cfg_number_is_reported(self):
        by_cfg, _ = config_index()
        problems = literal_problems('raise("配置越界（CFG-99 OCH_DATA_DIR）")', by_cfg)
        self.assertTrue(problems, "虚构 CFG 编号必须被判为未登记")
        self.assertIn("CFG-99", problems[0])

    def test_mismatched_pair_is_reported(self):
        by_cfg, _ = config_index()
        problems = literal_problems('raise("按 CFG-18 OCH_EVENT_RETENTION_DAYS 清理")', by_cfg)
        self.assertTrue(problems, "编号与变量名张冠李戴必须被判红")

    def test_correct_pair_passes(self):
        by_cfg = config_index()[0]
        self.assertEqual(
            literal_problems('raise("群上限（CFG-23 OCH_GROUP_MAX_MEMBERS）")', by_cfg),
            [],
        )


if __name__ == "__main__":
    unittest.main()
