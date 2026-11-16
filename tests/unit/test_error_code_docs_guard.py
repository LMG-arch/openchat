"""封闭守卫：**规范性文档**里出现的每个 `OCH-xxxx` 都必须是 `contracts/errors.yaml` 登记过的码
（文档 → 字典方向），且导览表 `docs/error-codes.md` 与字典逐行一致（字典 → 导览方向）。

动机（第八族静默缺口，与 D-A-214 事件 / D-A-215 错误码可达 / D-A-224 配置变量同族）：
已有的判据只覆盖了这些方向——
  - `docs/error-codes.md` **包含**每个登记码（`test_docs_api.ErrorCodesDocTest`，子串断言）；
  - 实现侧抛出的码必须已登记（CK / `test_error_code_guard.py` 的反方向）。
**从来没有判据回答「文档里写的码是否真的存在」**。实测就抓到真实缺陷：
`RelationIdempotencyConflictException` 生产实际抛 `OCH_4001`
（`RelationModels.kt` 的 `errorCode = OchErrorCode.OCH_4001`），但
`docs/known-issues.md` KI-016 行与 `RelationDomainServiceTest` 注释都写成 `OCH-4009` ——
**一个根本不存在的码**。调用方照着文档写 `case "OCH-4009"` 永远进不去，且没有任何门禁会报错。

扫描面（口径，勿改）：
  证据面 = `docs/` 下全部 `.md`，**排除四份只追加的工程过程日志**：
    `docs/01-progress.md` / `docs/working-notes.md` / `docs/decisions-auto.md` / `docs/worklog.md`
  理由：这四份是**历史记录**，按 D-A-215 的负向验证要求必须能记载「注入 `OCH-1999` → 守卫 FAILED」
  这类**故意不存在**的探针码；若把它们算作规范面，负向自证与守卫本体互斥。排除清单是**白名单常量**，
  并在 `EXCLUDED_PROCESS_LOGS` 里逐条写明理由——**不得为了变绿临时往里加文件**。

判据**双向**：
  ① 规范性文档中出现未登记码 → FAILED（本文档直接点名文件与码）；
  ② 登记码必须在 `docs/error-codes.md` 有表格行，且 `HTTP` / `retryable` 与字典**逐行相等**、
     行数相等、无多余行 → 否则 FAILED（防止导览表与字典静默脱节）。

负向可验证：往任一规范性文档注入 `OCH-1999` → 本守卫必须 FAILED（见
`test_guard_detects_fabricated_code_in_normative_doc`，用内存文本自证，不改仓库文件）。
"""

from __future__ import annotations

import re
import sys
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl.contractgen.model import load_contract_model  # noqa: E402

DOCS_ROOT = REPO_ROOT / "docs"
GUIDE_MD = REPO_ROOT / "docs" / "error-codes.md"

# 只追加的工程过程日志：允许出现负向探针码与历史码。**白名单常量，禁止为变绿扩充**。
EXCLUDED_PROCESS_LOGS = {
    "01-progress.md": "进度表：按 D-A-215 / D-A-224 必须记载「注入 OCH-1999 → 守卫 FAILED」的负向验证",
    "working-notes.md": "跨轮笔记：同上，负向探针码与历史码逐笔留痕",
    "decisions-auto.md": "自动裁决记录：记载负向验证注入的虚构码",
    "worklog.md": "逐轮工作日志：历史码与探针码留痕",
}

CODE_RE = re.compile(r"OCH-\d{4}")
ROW_RE = re.compile(
    r"^\|\s*(OCH-\d{4})\s*\|\s*([^|]*?)\s*\|\s*([^|]*?)\s*\|\s*([^|]*?)\s*\|"
)


def normative_docs(root: Path | None = None) -> list[Path]:
    """规范性文档集合：`docs/**/*.md` 去掉 `EXCLUDED_PROCESS_LOGS` 中的四份过程日志。"""
    root = Path(root or DOCS_ROOT)
    return sorted(
        p
        for p in root.rglob("*.md")
        if p.name not in EXCLUDED_PROCESS_LOGS
    )


def unregistered_codes(texts: list[tuple[str, str]], registered: set[str]) -> dict[str, set[str]]:
    """(名字, 文本) 列表 → {未登记码: {出处名字}}。纯函数，供负向自证复用。"""
    bad: dict[str, set[str]] = {}
    for name, text in texts:
        for code in CODE_RE.findall(text):
            if code not in registered:
                bad.setdefault(code, set()).add(name)
    return bad


def guide_rows(text: str) -> dict[str, tuple[str, str, str]]:
    """`docs/error-codes.md` 表格行 → {码: (summary, http, retryable)}。纯函数。"""
    rows: dict[str, tuple[str, str, str]] = {}
    for line in text.splitlines():
        m = ROW_RE.match(line)
        if m:
            rows[m.group(1)] = (m.group(2), m.group(3).strip(), m.group(4).strip())
    return rows


class ErrorCodeDocsClosednessTest(unittest.TestCase):
    """文档 → 字典方向：规范性文档不得出现未登记码。"""

    def setUp(self):
        self.model = load_contract_model(REPO_ROOT)
        self.registered = {e["code"] for e in self.model.error_codes()}

    def test_registry_is_non_empty_and_parses(self):
        # 守卫自检：字典必须真的读到了（否则下面的断言恒真）
        self.assertGreaterEqual(len(self.registered), 41)
        self.assertIn("OCH-1007", self.registered)

    def test_normative_docs_only_use_registered_codes(self):
        docs = normative_docs()
        self.assertGreater(len(docs), 20, "规范性文档面异常少，扫描面可能配错")
        texts = [(str(p.relative_to(REPO_ROOT)).replace("\\", "/"), p.read_text(encoding="utf-8"))
                 for p in docs]
        bad = unregistered_codes(texts, self.registered)
        self.assertEqual(
            bad,
            {},
            "规范性文档出现未登记的 OCH- 码（文档 → 字典方向不封闭）：\n"
            + "\n".join(f"  {code} <- {sorted(where)}" for code, where in sorted(bad.items())),
        )

    def test_exclusion_list_is_documented_and_minimal(self):
        # 排除面必须逐条有理由，且不得顺手排除真实规范文档
        self.assertEqual(4, len(EXCLUDED_PROCESS_LOGS))
        for name, reason in EXCLUDED_PROCESS_LOGS.items():
            self.assertTrue((DOCS_ROOT / name).exists(), f"排除项不存在，说明清单陈旧: {name}")
            self.assertGreater(len(reason), 10, f"排除项 {name} 缺理由")
        names = {p.name for p in normative_docs()}
        self.assertIn("error-codes.md", names)
        self.assertIn("known-issues.md", names)

    def test_guard_detects_fabricated_code_in_normative_doc(self):
        """负向自证：虚构码落在规范性文本里 → 扫描器必须点名它。"""
        probe = "| 示例 | 说明 |\n| OCH-1999 | 虚构码 |\n"
        bad = unregistered_codes([("docs/probe.md", probe)], self.registered)
        self.assertIn("OCH-1999", bad)
        # 反向：把同一个码登记进集合后，同一段文本必须变干净
        self.assertEqual({}, unregistered_codes([("docs/probe.md", probe)], self.registered | {"OCH-1999"}))


class GuideMatchesDictionaryTest(unittest.TestCase):
    """字典 → 导览表方向：行集合与 HTTP / retryable 逐行相等。"""

    @classmethod
    def setUpClass(cls):
        cls.model = load_contract_model(REPO_ROOT)
        cls.rows = guide_rows(GUIDE_MD.read_text(encoding="utf-8"))

    def test_every_registered_code_has_exactly_one_guide_row(self):
        registry = {e["code"] for e in self.model.error_codes()}
        self.assertEqual(set(), registry - set(self.rows), f"导览缺行: {sorted(registry - set(self.rows))}")
        self.assertEqual(set(), set(self.rows) - registry, f"导览多出未登记码: {sorted(set(self.rows) - registry)}")

    def test_http_status_and_retryable_match_registry(self):
        mismatches = []
        for err in self.model.error_codes():
            code = err["code"]
            _summary, http, retryable = self.rows[code]
            expected_http = str(err["http_status"])
            expected_retryable = "是" if err["retryable"] else "否"
            if (http, retryable) != (expected_http, expected_retryable):
                mismatches.append(
                    f"{code}: 导览 HTTP={http} retryable={retryable} / 字典 "
                    f"HTTP={expected_http} retryable={expected_retryable}"
                )
        self.assertEqual([], mismatches, "导览表与 errors.yaml 不一致：\n" + "\n".join(mismatches))

    def test_guide_row_count_matches_registry(self):
        self.assertEqual(len(self.model.error_codes()), len(self.rows))


if __name__ == "__main__":
    unittest.main()
