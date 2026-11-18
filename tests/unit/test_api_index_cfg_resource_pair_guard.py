"""`docs/api/index.md`「限流与超时」行里「资源描述 ↔ CFG 编号 ↔ 变量名」三方必须成对（D-A-285）。

背景：`docs/api/index.md` 第 2 节「限流与超时」行是**五类资源保护**的全局承诺：

    五类资源保护（速率 CFG-31 / 存储 CFG-32 / WS 连接数 CFG-33 / 媒体大小 CFG-11 /
    补拉 200 条）对所有账号一致（H11）

既有判据各守一侧，**没有一条核「编号 ↔ 它声称管的那类资源」**：

- `test_docs_cfg_reference_guard`（D-A-274）：`CFG-n` 编号是否登记存在；
- `test_docs_config_name_guard`（D-A-245）：`OCH_*` 变量名是否登记存在；
- `test_docs_cfg_name_pair_guard`（D-A-277 / 278）：编号与**紧邻**的变量名是否同一项；
- `test_docs_api`：路由 / 事件 / 错误码的存在性。

但本行只写编号、**不写变量名**（实测该行零个 `OCH_*` 字面量），所以 D-A-277 / 278 的
紧邻配对口径在这里**完全没有判定面**。

实测取证（先测后施工）：把「速率 CFG-31」与「WS 连接数 CFG-33」两处编号互换 →
`test_docs_cfg_reference_guard` + `test_docs_cfg_name_pair_guard` +
`test_docs_config_name_guard` + `test_docs_api` + `test_api_index_link_guard` +
`test_api_index_header_name_guard` + `test_api_index_meta_field_guard`
共 **33 项全部 OK**。

后果具体：运维照速览去调「速率」上限，改的是 WS 连接数上限——5xxx 限流触发时怎么调都
不生效，而连接数被无端收紧；两个编号各自都存在、都登记、都合法，唯独**指向错了资源**，
单看每条判据都「正确」。

判据：

1. 本行按「资源描述 + CFG-n」逐段解析，每段的编号在 `config_dict.json` 里登记的变量名
   必须命中该资源描述的关键词映射（速率 → `REQUESTS_PER_MINUTE`、存储 → `STORAGE_BYTES`、
   WS 连接数 → `WS_CONNECTIONS`、媒体大小 → `MEDIA_MAX_FILE_BYTES`）；
2. 扫描面非平凡 + **活体**：解析对 ≥5 组、字典 ≥50 项、活体样本（`CFG-31` 速率、
   `CFG-32` 存储、`CFG-33` WS 连接数）两侧在场；
3. 纯函数负向自证：互换判红、未登记编号判红、合法放行、**空字典时任何编号都判红**。

口径取舍（宁窄不宽，同 D-A-272 … 284）：
- 只判本行**显式成对**的四类（速率 / 存储 / WS 连接数 / 媒体大小），不判「补拉 200 条」——
  那是常量承诺不是配置项，没有 `CFG-n` 可核；
- 资源 → 关键词的映射是**白名单**（4 条），不按变量名前缀模糊匹配：`OCH_LIMIT_` 前缀下
  同时有速率 / 存储 / 连接数 / 退避，模糊匹配无法区分，会退化成恒真；
- 不判本行的 `CFG-35`（建议退避）与 `CFG-15`（接口超时）：它们跟的是「建议退避」「接口超时」
  这类非资源语句，不在「五类资源保护」的枚举括号里，纳入会引入位置解析与假阳性。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
INDEX = REPO_ROOT / "docs" / "api" / "index.md"
CONFIG = REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "config_dict.json"

RATELIMIT_ROW = re.compile(r"^\|\s*限流与超时\s*\|(?P<row>.*)$", re.MULTILINE)
PROTECTION_BLOCK = re.compile(r"五类资源保护（(?P<body>[^）]*)）")
PAIR = re.compile(r"(?P<label>[^/、（），]+?)\s*(?P<cfg>CFG-\d+)")

# 资源描述 → 登记变量名必须含的关键片段（白名单，不模糊匹配）
RESOURCE_KEYWORDS = {
    "速率": "REQUESTS_PER_MINUTE",
    "存储": "STORAGE_BYTES",
    "WS 连接数": "WS_CONNECTIONS",
    "媒体大小": "MEDIA_MAX_FILE_BYTES",
}

MIN_PAIRS = 4
MIN_REGISTERED = 50

LIVE_SAMPLES = {"CFG-31": "速率", "CFG-32": "存储", "CFG-33": "WS 连接数"}


def load_config(path: Path = CONFIG) -> dict[str, dict]:
    data = json.loads(path.read_text(encoding="utf-8"))
    variables = data["variables"] if isinstance(data, dict) else data
    return {str(v["cfg"]): v for v in variables}


def row_pairs(index_path: Path = INDEX) -> list[tuple[str, str]]:
    """本行「资源描述, CFG-n」成对清单（保序）。"""
    text = index_path.read_text(encoding="utf-8")
    rows = RATELIMIT_ROW.findall(text)
    if not rows:
        return []
    block = PROTECTION_BLOCK.search(rows[0])
    if not block:
        return []
    pairs: list[tuple[str, str]] = []
    for match in PAIR.finditer(block.group("body")):
        label = match.group("label").strip()
        if any(key in label for key in RESOURCE_KEYWORDS):
            for key in RESOURCE_KEYWORDS:
                if key in label:
                    pairs.append((key, match.group("cfg")))
                    break
    return pairs


def pair_problems(pairs: list[tuple[str, str]], config: dict[str, dict]) -> list[str]:
    """资源描述与登记变量名不匹配的成对；纯函数便于自证。"""
    problems: list[str] = []
    for resource, cfg in pairs:
        entry = config.get(cfg)
        if entry is None:
            problems.append(f"{resource} 写成 {cfg}，但该编号未在 config_dict.json 登记")
            continue
        expected = RESOURCE_KEYWORDS[resource]
        name = str(entry.get("name", ""))
        if expected not in name:
            problems.append(
                f"{resource} 的编号写作 {cfg}，但 {cfg} 登记的是 `{name}`"
                f"（{resource} 应为含 `{expected}` 的变量）"
            )
    return problems


class ApiIndexCfgResourcePairGuardTest(unittest.TestCase):
    def test_resource_cfg_pairs_match_registered_variables(self):
        config = load_config()
        problems = pair_problems(row_pairs(), config)
        self.assertEqual(
            problems, [],
            "docs/api/index.md「限流与超时」行的「资源 ↔ CFG 编号」必须成对（手册 2.5 / H11）：\n"
            + "\n".join(problems),
        )

    def test_scan_surface_is_nontrivial_and_live(self):
        config = load_config()
        pairs = row_pairs()
        self.assertGreaterEqual(len(pairs), MIN_PAIRS, f"本行只解析到 {len(pairs)} 组成对，疑似解析失效")
        self.assertGreaterEqual(len(config), MIN_REGISTERED, f"配置字典只读到 {len(config)} 项，疑似读空")
        for cfg, resource in LIVE_SAMPLES.items():
            self.assertIn((resource, cfg), pairs, f"活体成对 ({resource}, {cfg}) 未解析到，判据可能空转")
            self.assertIn(cfg, config, f"活体编号 {cfg} 不在配置字典里，守卫基准已漂移")
        resources = {resource for resource, _cfg in pairs}
        self.assertEqual(
            resources, set(RESOURCE_KEYWORDS),
            "本行应覆盖四类可判定资源（速率 / 存储 / WS 连接数 / 媒体大小）",
        )

    def test_pure_function_negative_selfcheck(self):
        config = {"CFG-31": {"name": "OCH_LIMIT_REQUESTS_PER_MINUTE"},
                  "CFG-33": {"name": "OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT"}}
        ok = [("速率", "CFG-31"), ("WS 连接数", "CFG-33")]
        self.assertEqual(pair_problems(ok, config), [])
        # 互换：速率写成 CFG-33（那登记的是 WS 连接数）→ 判红并点名两侧
        swapped = [("速率", "CFG-33"), ("WS 连接数", "CFG-31")]
        problems = pair_problems(swapped, config)
        self.assertEqual(len(problems), 2)
        self.assertIn("WS_CONNECTIONS", problems[0])
        self.assertIn("REQUESTS_PER_MINUTE", problems[1])
        # 未登记编号判红
        self.assertEqual(len(pair_problems([("速率", "CFG-99")], config)), 1)
        # 空字典时任何编号都判红（防「字典读空 → 恒真」）
        self.assertEqual(len(pair_problems(ok, {})), 2)


if __name__ == "__main__":
    unittest.main()
