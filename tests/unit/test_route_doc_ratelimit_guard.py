"""单接口页第 12 项「限流与超时」引用的 CFG / 错误码必须真实登记（D-A-269）。

手册 3.1 十八项模板第 12 项要求写明限流与超时。既有守卫链已覆盖第 1 / 4 / 5 / 8 / 9 / 10 / 11 / 13 /
14 / 15 / 16 / 17 / 18 项（D-A-254 … D-A-268），**第 12 项始终无判据**。缺陷后果：第 12 项是全页唯一
把「速率保护 / 超时」落到**配置号**的地方，配置号是运维调参与合规审计的抓手。若页面引用一个未登记的
CFG 号（或幽灵错误码），运维按页面去改配置会改不到任何东西，合规评估也拿不到对应阈值。

判据口径（只守能机器判定的登记面，宁窄不宽）：

1. 第 12 项引用的每个 `CFG-nnnn` 必须能在 `config/*` 的注释登记里找到（运行时配置登记面）；
2. 第 12 项引用的每个 `OCH-nnnn` 必须能在 `contracts/errors.yaml` 找到（错误码唯一真相源）；
3. 第 12 项必须非空。

实测（先测后施工，结论：**零违约**）：135 页第 12 项共引用 9 个不同 CFG 号
（11 / 15 / 25 / 27 / 28 / 31 / 35 / 51 / 52），全部在 `config/*` 有登记，**幽灵 CFG 0 个**；
引用的错误码全部在 `contracts/errors.yaml` 登记，**幽灵错误码 0 个**。故本轮**零页面改动**、
零契约源改动，只把核对固化为判据。

明确**不**校验的部分（重要，避免以判据逼迫改文档）：

- **不**要求第 12 项必须写 `OCH-5xxx`。实测 **11 页**（`get-api-*-v1-conversations` / `messages-search` /
  `sync` / `usage` / `webhooks-*` 等）写「读接口暂未挂请求速率中间件（读限流随 T-P5-03 资源保护批次
  评估）」。经实现核实：限流只在 `WritePipeline` 第 4 步触发，读路由**确实**不经过该管线，这 11 页是
  **如实陈述实现现状**，不是缺陷。逼它们写限流错码＝让文档说谎。
- **不**要求第 12 项必须写 `CFG-15`。`post-api-relay-v1-heartbeats` 写「严格小于 `lease_seconds` 的
  间隔发送；速率保护按 server_id 计（CFG-52）」——心跳的「超时」语义由 `lease_seconds` 承载，
  比 CFG-15 通用超时更精确，逼它改是降级。
- **不**校验限流阈值数值与退避秒数（各配置项自定，无页面级登记面）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
CONFIG_DIR = REPO_ROOT / "config"
ERRORS = REPO_ROOT / "contracts" / "errors.yaml"

LABEL_LIMIT = "限流与超时"

CFG_REF = re.compile(r"CFG-(\d+)")
OCH_REF = re.compile(r"OCH-(\d{4})")


def parse_rows(text: str) -> dict[str, str]:
    """18 项模板表格 -> 「标签(去空格) -> 内容」，与 D-A-254 … D-A-268 同口径。"""
    rows: dict[str, str] = {}
    for line in text.splitlines():
        if not line.startswith("|"):
            continue
        cells = line.split("|")
        if len(cells) < 4:
            continue
        if not cells[1].strip().isdigit():
            continue
        rows[cells[2].strip().replace(" ", "")] = "|".join(cells[3:-1]).strip()
    return rows


def registered_cfg() -> set[str]:
    """config/* 里的 CFG-nnnn 登记（运行时配置的唯一登记面）。"""
    found: set[str] = set()
    for path in sorted(CONFIG_DIR.iterdir()):
        if not path.is_file():
            continue
        try:
            text = path.read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        found.update(CFG_REF.findall(text))
    return found


def registered_errors() -> set[str]:
    yaml.safe_load(ERRORS.read_text(encoding="utf-8"))
    return set(OCH_REF.findall(ERRORS.read_text(encoding="utf-8")))


def check_page(text: str, stem: str, cfgs: set[str], codes: set[str]) -> list[str]:
    """纯函数：返回该页面的问题清单（空列表表示通过）。磁盘扫描与负向自证共用。"""
    rows = parse_rows(text)
    if LABEL_LIMIT not in rows:
        return [stem + ".md: 缺「" + LABEL_LIMIT + "」项"]
    cell = rows[LABEL_LIMIT]
    problems: list[str] = []
    if not cell.strip():
        problems.append(stem + ".md: 第 12 项为空")
    for number in sorted(set(CFG_REF.findall(cell))):
        if number not in cfgs:
            problems.append(stem + ".md: 第 12 项引用未登记的 CFG-" + number)
    for number in sorted(set(OCH_REF.findall(cell))):
        if number not in codes:
            problems.append(stem + ".md: 第 12 项引用未登记的错误码 OCH-" + number)
    return problems


class RouteDocRateLimitGuardTest(unittest.TestCase):
    # 第 12 项引用的 CFG / 错误码必须真实登记。

    def setUp(self):
        self.pages = sorted(ROUTE_DOCS.glob("*.md"))
        self.cfgs = registered_cfg()
        self.codes = registered_errors()

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "页面数异常，扫描面可能已空")
        self.assertGreaterEqual(len(self.cfgs), 40, "CFG 登记面异常：" + str(len(self.cfgs)))
        self.assertGreaterEqual(len(self.codes), 30, "错误码登记面异常：" + str(len(self.codes)))
        # 登记面必须真的能判红：一个必然不存在的号不得在册
        self.assertNotIn("9999", self.cfgs, "CFG-9999 不应登记，否则判据失效")
        self.assertNotIn("9999", self.codes, "OCH-9999 不应登记，否则判据失效")
        # 活体：真实页面引用的 CFG-31 / CFG-15 必须在册（防登记面解析失效后判据恒真）
        self.assertIn("31", self.cfgs, "CFG-31 未解析到，登记面解析可能已失效")
        self.assertIn("15", self.cfgs, "CFG-15 未解析到，登记面解析可能已失效")

    def test_every_page_cfg_and_code_is_registered(self):
        problems: list[str] = []
        for page in self.pages:
            problems.extend(
                check_page(page.read_text(encoding="utf-8"), page.stem, self.cfgs, self.codes)
            )
        self.assertEqual(problems, [], chr(10).join(problems))


class RouteDocRateLimitGuardSelfProofTest(unittest.TestCase):
    # 负向自证：幽灵 CFG / 幽灵错误码 / 空列 / 缺项必须判红，合法引用必须放行。

    CFGS = {"15", "31", "35"}
    CODES = {"5001", "7002"}

    def _page(self, cell: str) -> str:
        nl = chr(10)
        return (
            "| # | 项目 | 内容 |"
            + nl
            + "|---|---|---|"
            + nl
            + "| 12 | "
            + LABEL_LIMIT
            + " | "
            + cell
            + " |"
            + nl
        )

    def test_valid_refs_pass(self):
        cell = "经速率保护（CFG-31）；超限 OCH-5001 带退避（CFG-35）；接口超时 CFG-15"
        self.assertEqual(check_page(self._page(cell), "p", self.CFGS, self.CODES), [])

    def test_ghost_cfg_is_flagged(self):
        problems = check_page(self._page("经速率保护（CFG-77）"), "p", self.CFGS, self.CODES)
        self.assertEqual(len(problems), 1)
        self.assertIn("CFG-77", problems[0])

    def test_ghost_code_is_flagged(self):
        problems = check_page(self._page("超限 OCH-5099"), "p", self.CFGS, self.CODES)
        self.assertEqual(len(problems), 1)
        self.assertIn("OCH-5099", problems[0])

    def test_both_ghosts_are_flagged(self):
        problems = check_page(self._page("CFG-88 + OCH-5088"), "p", self.CFGS, self.CODES)
        self.assertEqual(len(problems), 2)

    def test_empty_cell_is_flagged(self):
        problems = check_page(self._page("   "), "p", self.CFGS, self.CODES)
        self.assertEqual(len(problems), 1)
        self.assertIn("为空", problems[0])

    def test_missing_row_is_flagged(self):
        page = "| # | 项目 | 内容 |" + chr(10) + "|---|---|---|" + chr(10) + "| 1 | 接口名称 | x |" + chr(10)
        problems = check_page(page, "p", self.CFGS, self.CODES)
        self.assertEqual(len(problems), 1)
        self.assertIn("缺「" + LABEL_LIMIT + "」项", problems[0])

    def test_no_refs_is_allowed(self):
        # 无登记号但陈述实现现状（如「读接口暂未挂请求速率中间件」）属合法写法，不判红
        self.assertEqual(check_page(self._page("读接口暂未挂请求速率中间件；接口超时 CFG-15"), "p", self.CFGS, self.CODES), [])


if __name__ == "__main__":
    unittest.main()
