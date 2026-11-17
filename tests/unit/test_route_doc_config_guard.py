"""单接口页里点名的 `OCH_*` 变量必须已登记，`CFG-nn` 必须与该变量名配对（D-A-262）。

`docs/api/routes/` 的 135 个单接口页第 12 项「限流与超时」会点名运行时配置变量
（`OCH_API_REQUEST_TIMEOUT_MS（CFG-15）`、`OCH_MESSAGE_RECALL_WINDOW_SECONDS（CFG-37）` 等），
这是第三方与运维确认「要调哪个变量才能改变这个接口的超时 / 速率」的唯一书面依据。此前的守卫链
都不扫这 135 个页：D-A-234 只扫**源码**的变量字面量；D-A-237 只扫**源码字面量**里的 CFG ↔ 变量配对；
D-A-245 只扫 `docs/*.md` **顶层**；D-A-246 只扫 `docs/*.md` **顶层**的 CFG / KI 编号。于是页面把变量名
写成 `OCH_LIMIT_REQUEST_PER_MINUTE`（少个 S）或把 `CFG-15` 配到别的变量名上时，全部门禁仍绿，
运维照页面设置一个不存在的变量 → **静默无效**（与 KI-018 同一类故障）。

实测（先测后施工）：135 页共 **7 个**不同变量名 / **9 处**引用，逐条对照
`tools/openchatctl/openchatctl/config_dict.json` 的 64 项字典 —— **全部已登记**；
**4 处**「同一行内 `CFG-nn` 与唯一变量名同现」的紧邻配对 **0 处不匹配** → **当前无实测缺陷**，
故本轮零文档改动，只把这次核对固化为可重跑判据（同 D-A-243 / 244 / 246 / 250 / 252 / 253 口径）。

判据：

1. 页面里点名的 `OCH_*` 变量名必须已登记，违约点名变量名 + 页面；
2. 同一行内「恰好一个 `CFG-nn` + 恰好一个变量名」时，变量名必须等于该编号登记名，违者点名页面 /
   变量 / 编号 / 登记名；
3. 扫描面非平凡（≥130 页 / 字典 64 项 / 变量引用 ≥9 处且 ≥5 个不同名字 / 同编号配对 ≥4 组），
   并断言本轮实测的三条活体引用（`OCH_API_REQUEST_TIMEOUT_MS` + `CFG-15`、
   `OCH_MESSAGE_RECALL_WINDOW_SECONDS` + `CFG-38`、`OCH_LIMIT_REQUESTS_PER_MINUTE` + `CFG-31`）；
4. 纯函数自证（虚构变量判红 / 已登记通过 / 配对错判红 / 同一行多个变量不误判 / 错误码形态不计入）。

口径取舍（宁窄不宽，同 D-A-237 / 245 / 246 / 247 / 249 / 250 / 251 / 252 / 253 / 254 / 255 / 257 /
258 / 259 / 260 / 261）：

- 变量名正则收紧为 `OCH_[A-Z][A-Z0-9_]*[A-Z0-9]`（至少两位、以字母数字结尾），并显式排除
  `OCH_\\d{4}` 错误码形态——错误码在页面第 8 项密集出现（29 个不同码），不排除则判据恒红。
- 配对只认「同一行内**恰好一个**编号 + **恰好一个**变量名」。页面上多变量并列的行（如中继注册页
  同时提 `OCH_RELAY_URL` / `OCH_RELAY_TYPE` / `OCH_RELAY_CREDENTIAL_ENV`）无法机械归因到某个编号，
  按它判红等于逼人删掉正确说明（同 D-A-237 的「跨行拼接把不同语句混在一起」教训）。
- 不否定式豁免：页面里不存在「某变量未登记」这类**正确**表述（变量字典是封闭 64 项，页面只会正面
  引用），故不引入 D-A-261 式的否定词表；若将来出现，按新实测再加。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
CONFIG_DICT = REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "config_dict.json"

VAR = re.compile(r"\bOCH_[A-Z][A-Z0-9_]*[A-Z0-9]\b")
ERROR_CODE = re.compile(r"OCH_\d{4}")
CFG = re.compile(r"CFG-(\d+)")

NL = chr(10)


def config_entries() -> dict[str, str]:
    data = json.loads(CONFIG_DICT.read_text(encoding="utf-8"))
    return {entry["cfg"].replace("CFG-", ""): entry["name"] for entry in data["variables"]}


def declared_names(registry: dict[str, str]) -> set[str]:
    return set(registry.values())


def variables_in(text: str) -> list[str]:
    """行内出现的变量名（已剔除 `OCH_1234` 错误码形态）。"""
    return [name for name in VAR.findall(text) if not ERROR_CODE.fullmatch(name)]


def check_line(line: str, registry: dict[str, str]) -> list[str]:
    """纯函数：单行问题清单（空表示通过）。"""
    problems = []
    names = variables_in(line)
    for name in sorted(set(names)):
        if name not in declared_names(registry):
            problems.append("未登记变量 `" + name + "`")
    cfgs = sorted({int(n) for n in CFG.findall(line)})
    if len(set(names)) == 1 and len(cfgs) == 1:
        key = "%02d" % cfgs[0]
        expected = registry.get(key)
        if expected is not None and expected != names[0]:
            problems.append(
                "CFG-" + key + " 登记名是 `" + expected + "`，页面写的 `" + names[0] + "` 与之不匹配"
            )
    return problems


def check_page(text: str, stem: str, registry: dict[str, str]) -> list[str]:
    problems = []
    for number, line in enumerate(text.splitlines(), start=1):
        for problem in check_line(line, registry):
            problems.append(stem + ".md:" + str(number) + ": " + problem)
    return problems


class RouteDocConfigGuardTest(unittest.TestCase):
    # 页内变量名必须已登记；同一行 CFG 与变量名必须配对。

    def setUp(self):
        self.registry = config_entries()
        self.pages = sorted(ROUTE_DOCS.glob("*.md"))

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "页面数异常，扫描面可能已空")
        self.assertEqual(len(self.registry), 64, "配置字典条数异常：" + str(len(self.registry)))
        seen: set[str] = set()
        references = 0
        pairs = 0
        for page in self.pages:
            for line in page.read_text(encoding="utf-8").splitlines():
                names = variables_in(line)
                references += len(names)
                seen.update(names)
                if len(set(names)) == 1 and len(set(CFG.findall(line))) == 1:
                    pairs += 1
        self.assertGreaterEqual(references, 9, "页内变量引用仅 " + str(references) + " 处")
        self.assertGreaterEqual(len(seen), 5, "页内变量名仅 " + repr(sorted(seen)))
        self.assertGreaterEqual(pairs, 4, "同编号配对仅 " + str(pairs) + " 组")
        # 活体覆盖：本轮实测的三条页内引用形态
        self.assertIn("OCH_API_REQUEST_TIMEOUT_MS", seen)
        self.assertIn("OCH_MESSAGE_RECALL_WINDOW_SECONDS", seen)
        self.assertIn("OCH_LIMIT_REQUESTS_PER_MINUTE", seen)
        self.assertEqual(self.registry["15"], "OCH_API_REQUEST_TIMEOUT_MS")
        self.assertEqual(self.registry["31"], "OCH_LIMIT_REQUESTS_PER_MINUTE")
        self.assertEqual(self.registry["38"], "OCH_MESSAGE_RECALL_WINDOW_SECONDS")

    def test_every_page_variable_is_registered(self):
        problems = []
        for page in self.pages:
            problems.extend(check_page(page.read_text(encoding="utf-8"), page.stem, self.registry))
        self.assertEqual(problems, [], NL.join(problems))


class RouteDocConfigGuardSelfProofTest(unittest.TestCase):
    # 负向自证：虚构变量 / 配对错 / 多变量并列 / 错误码形态 / 已登记通过。

    def setUp(self):
        self.registry = config_entries()

    def test_registered_variable_with_matching_cfg_passes(self):
        self.assertEqual(check_line("接口超时 OCH_API_REQUEST_TIMEOUT_MS（CFG-15）", self.registry), [])

    def test_fabricated_variable_is_flagged(self):
        # 未登记名 + 该行唯一变量与 CFG-15 登记名不符，两条都必须点名（同 D-A-237 的双向判据）
        problems = check_line("接口超时 OCH_FABRICATED_TIMEOUT_MS（CFG-15）", self.registry)
        self.assertEqual(len(problems), 2)
        self.assertTrue(any("OCH_FABRICATED_TIMEOUT_MS" in p for p in problems))
        self.assertTrue(any("CFG-15" in p for p in problems))
        # 裸未登记名（无 CFG 编号）只点名一条
        self.assertEqual(len(check_line("接口超时 OCH_FABRICATED_TIMEOUT_MS", self.registry)), 1)

    def test_cfg_mismatch_is_flagged(self):
        # CFG-15 登记名是 OCH_API_REQUEST_TIMEOUT_MS，写成别的已登记变量必须判红
        problems = check_line("OCH_MESSAGE_RECALL_WINDOW_SECONDS（CFG-15）", self.registry)
        self.assertEqual(len(problems), 1)
        self.assertIn("CFG-15", problems[0])
        self.assertIn("OCH_API_REQUEST_TIMEOUT_MS", problems[0])

    def test_multiple_variables_on_one_line_are_not_attributed(self):
        # 中继注册页的多变量并列是正确写法，不得判成配对错
        line = "`OCH_RELAY_URL` / `OCH_RELAY_TYPE` / `OCH_RELAY_CREDENTIAL_ENV`（CFG-27）"
        self.assertEqual(check_line(line, self.registry), [])

    def test_error_code_form_is_not_a_variable(self):
        self.assertEqual(check_line("缺键即 OCH_1002（400）", self.registry), [])

    def test_page_level_message_points_at_line(self):
        page = "| 12 | 限流与超时 | OCH_NO_SUCH_VARIABLE |" + NL
        problems = check_page(page, "p", self.registry)
        self.assertEqual(len(problems), 1)
        self.assertIn("p.md:1:", problems[0])
        self.assertIn("OCH_NO_SUCH_VARIABLE", problems[0])
