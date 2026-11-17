"""contracts/ 契约源里的 CFG 编号与变量名必须真实且配对（D-A-251）。

已有的四条守卫各守一面，唯独**契约源自己**没有判据：
- `test_config_name_literals_guard.py`（D-A-234）守**源码**里点名但字典里不存在的变量；
- `test_cfg_reference_guard.py`（D-A-237）守**源码字符串字面量**里的「`CFG-n` 与非错误码 `OCH_` 名」配对；
- `test_docs_config_name_guard.py`（D-A-245）守**文档**里的变量名必须已登记；
- `test_docs_cfg_ki_reference_guard.py`（D-A-246）守**文档**里的 CFG / KI 编号真实且紧邻配对。

而 `contracts/` 是**唯一真相源**：写错会经生成器扩散到 Kotlin 模型注释与
`contracts/generated/docs/api/schemas.md`，第三方照着设环境变量时**永不生效且无任何报错**
（与 KI-018 同一类「静默无效」故障）。本轮实测即抓到一例真实缺陷：
`envelope.schema.json` 的 `RateLimitInfo.retry_after_seconds` 曾写「来源
`OCH_RESOURCE_PROTECTION_BACKOFF_SECONDS`（CFG-35）」，而 CFG-35 的登记名是
`OCH_LIMIT_RETRY_AFTER_SECONDS`——该幽灵名全仓只在契约源与两个生成物里出现。

判据口径（宁窄不宽，同 D-A-237 / 245 / 246）：
- 只扫 `contracts/` **源**（`*.yaml` / `*.json` / `*.md`，排除 `contracts/generated/`）——
  生成物是派生物，改它不算修复，且它必然跟随源；
- 配对只认**紧邻**：`OCH_NAME` 之后紧跟「（CFG-nn）」或「CFG-nn」之后紧跟 `OCH_NAME`。
  宽口径会造假阳性：`server.schema.json` 写「`OCH_MEDIA_TRANSCRIBE_ADAPTER`（CFG-13）或
  `OCH_PUSH_ADAPTER`（CFG-45）」是**正确**写法（两个名字各跟自己的编号），
  按「CFG-nn 附近出现任意变量名」判就会把它误判成张冠李戴；
- `OCH_\\d{4}` 错误码形态显式排除（它不是变量）；
- 三个方向都判：编号必须在字典 / 名字必须已登记 / 紧邻配对必须相等。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
CONTRACTS = REPO_ROOT / "contracts"
GENERATED = CONTRACTS / "generated"
CONFIG_DICT = REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "config_dict.json"

# 变量名在前、编号在后：`OCH_FOO`（CFG-35）
NAME_THEN_CFG = re.compile(r"OCH_[A-Z][A-Z0-9_]*[A-Z0-9][`）)\s]{0,6}[（(]?(CFG-\d{2})")
# 编号在前、变量名在后：CFG-35 `OCH_FOO`
CFG_THEN_NAME = re.compile(r"(CFG-\d{2})[`）)\s]{0,6}[（(]?(OCH_[A-Z][A-Z0-9_]*[A-Z0-9])")
ANY_CFG = re.compile(r"CFG-(\d{2})")
ANY_NAME = re.compile(r"OCH_[A-Z][A-Z0-9_]*[A-Z0-9]")
ERROR_CODE = re.compile(r"OCH_\d{4}")

REQUIRED_PAIRS = {
    ("OCH_LIMIT_RETRY_AFTER_SECONDS", "CFG-35"),   # envelope：退避秒数来源（本轮修复处）
    ("OCH_MEDIA_TRANSCRIBE_ADAPTER", "CFG-13"),    # server：适配器标识之一
    ("OCH_PUSH_ADAPTER", "CFG-45"),                # server：适配器标识之二
}


def registry() -> dict[str, str]:
    data = json.loads(CONFIG_DICT.read_text(encoding="utf-8"))
    return {str(entry["cfg"]): str(entry["name"]) for entry in data["variables"]}


def contract_sources() -> list[Path]:
    files: list[Path] = []
    for pattern in ("*.yaml", "*.json", "*.md"):
        files.extend(CONTRACTS.rglob(pattern))
    return sorted(
        path
        for path in files
        if GENERATED not in path.parents and path.is_file()
    )


def is_variable(name: str) -> bool:
    return ERROR_CODE.fullmatch(name) is None


def scan_pairs() -> tuple[dict[tuple[str, str], set[str]], set[str], set[str]]:
    """返回 (配对, 未登记编号, 未登记变量名)。"""
    table = registry()
    pairs: dict[tuple[str, str], set[str]] = {}
    unknown_cfg: set[str] = set()
    unknown_name: set[str] = set()
    for path in contract_sources():
        rel = path.relative_to(REPO_ROOT).as_posix()
        for line in path.read_text(encoding="utf-8").splitlines():
            for match in NAME_THEN_CFG.finditer(line):
                name, cfg = match.group(0).split("（")[0].split("(")[0].strip("` )"), match.group(1)
                name = ANY_NAME.match(name).group(0)
                if not is_variable(name):
                    continue
                pairs.setdefault((name, cfg), set()).add(rel)
            for match in CFG_THEN_NAME.finditer(line):
                cfg, name = match.group(1), match.group(2)
                if not is_variable(name):
                    continue
                pairs.setdefault((name, cfg), set()).add(rel)
            for match in ANY_CFG.finditer(line):
                cfg = "CFG-" + match.group(1)
                if cfg not in table:
                    unknown_cfg.add(f"{cfg} @ {rel}")
            for match in ANY_NAME.finditer(line):
                name = match.group(0)
                if is_variable(name) and name not in table.values():
                    unknown_name.add(f"{name} @ {rel}")
    return pairs, unknown_cfg, unknown_name


class ContractCfgReferenceGuardTest(unittest.TestCase):
    def test_neighbouring_pairs_match_registry(self):
        table = registry()
        pairs, _, _ = scan_pairs()
        mismatched = {
            pair: where
            for pair, where in pairs.items()
            if table.get(pair[1]) != pair[0]
        }
        rendered = "; ".join(
            f"{name} 配 {cfg}（字典 {cfg} = {table.get(cfg)}）@ {', '.join(sorted(where)[:2])}"
            for (name, cfg), where in sorted(mismatched.items())
        )
        self.assertEqual(mismatched, {}, f"契约源把 CFG 编号与变量名配错：{rendered}")

    def test_every_cfg_id_exists(self):
        _, unknown_cfg, _ = scan_pairs()
        self.assertEqual(unknown_cfg, set(), "契约源引用了不存在的 CFG 编号：" + str(sorted(unknown_cfg)))

    def test_every_variable_name_is_registered(self):
        _, _, unknown_name = scan_pairs()
        self.assertEqual(
            unknown_name, set(), "契约源点名了字典里不存在的变量：" + str(sorted(unknown_name))
        )

    def test_scan_is_not_trivial(self):
        pairs, _, _ = scan_pairs()
        self.assertGreaterEqual(len(pairs), 3, "契约源 CFG 配对扫描面过小：" + str(sorted(pairs)))
        missing = REQUIRED_PAIRS - set(pairs)
        self.assertEqual(missing, set(), "扫描未覆盖活体配对：" + str(sorted(missing)))
        self.assertGreaterEqual(len(registry()), 60, "配置字典规模异常")
        self.assertTrue(GENERATED.is_dir(), "generated/ 目录不存在，排除理由需复核")
        self.assertTrue(contract_sources(), "contracts/ 源文件为空")

    def test_ghost_name_is_reported(self):
        table = registry()
        # 本轮修复的幽灵名：不得再作为「CFG-35 的来源」出现，且字典里确无此名
        self.assertNotIn("OCH_RESOURCE_PROTECTION_BACKOFF_SECONDS", table.values())
        self.assertEqual(table["CFG-35"], "OCH_LIMIT_RETRY_AFTER_SECONDS")
        pairs, _, unknown_name = scan_pairs()
        self.assertNotIn(("OCH_RESOURCE_PROTECTION_BACKOFF_SECONDS", "CFG-35"), pairs)

    def test_two_names_two_ids_on_one_line_are_not_cross_matched(self):
        # 同一行写两个「名字（编号）」是正确写法，不得判成张冠李戴（实测踩到的假阳性）
        line = "来源 OCH_MEDIA_TRANSCRIBE_ADAPTER（CFG-13）或 OCH_PUSH_ADAPTER（CFG-45）"
        pairs = set()
        for match in NAME_THEN_CFG.finditer(line):
            name = ANY_NAME.match(match.group(0)).group(0)
            pairs.add((name, match.group(1)))
        self.assertEqual(
            pairs,
            {("OCH_MEDIA_TRANSCRIBE_ADAPTER", "CFG-13"), ("OCH_PUSH_ADAPTER", "CFG-45")},
        )

    def test_error_code_shape_is_not_treated_as_variable(self):
        self.assertFalse(is_variable("OCH_4001"))
        self.assertTrue(is_variable("OCH_LIMIT_RETRY_AFTER_SECONDS"))


if __name__ == "__main__":
    unittest.main()
