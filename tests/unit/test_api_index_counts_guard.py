"""`docs/api/index.md` 自述的接口 / 错误码 / 入口文件规模必须与实际契约一致（D-A-348）。

`docs/api/index.md` 是 `docs/api/` 的入口导览，也是第三方最先读的一页。它在三处**自述规模**：

- §1 表格「逐接口参考（18 项）｜`docs/api/routes/*.md`｜135 份」；
- §4 标题「逐接口文档索引（135 份，按域分组）」；
- §1 表格「错误码参考｜…｜41 个 OCH- 错误码」；
- §1 / §3「五份入口文件」「五份 OpenAPI 3.1.0 文件」。

这些都是**可机械核验的承诺**，但此前没有任何判据：既有守卫只覆盖路径 / 方法 / 头名 / meta 字段 /
CFG 名 / 链接 / 裸路径等**内容登记性**（D-A-272…346），不核数字。实测取证：`docs/api/routes/*.md`
当前 135 份、`contracts/openapi/*.yaml` 当前 5 份、`contracts/errors.yaml` 当前 41 码，文档三处数字
**全部一致**——即当前无实测缺陷，本轮只补判据，零文档 / 契约改动。

后果（若数字漂移）：新增错误码 / 路由 / 入口文件后入口页仍写旧数字，读者与自动化脚本按旧规模核对
会**静默漏判**；反向（文档多写）则把不存在的规模承诺给第三方，验收与对账口径被污染。

判据口径（宁窄不宽，同 D-A-254 … 346 的「先实测、只认显式形态」纪律）：

1. 只认 `index.md` 中下列**显式句式**，逐条解析出计数并与实际规模比对：
   - `逐接口参考（18 项）… <N> 份` → `docs/api/routes/*.md` 数量；
   - `逐接口文档索引（<N> 份`（§4 标题）→ 同上；
   - `错误码参考 … <N> 个 OCH-` → `contracts/errors.yaml` 的 `errors` 数量；
   - `<中文数字>份入口文件` / `<中文数字>份 OpenAPI` → `contracts/openapi/*.yaml` 数量。
2. 每条句式必须至少命中一次、且解析结果不得为空——防止句式被改名后守卫恒真；
   中文数字只支持「一—十」，其余写法不认（避免把叙述性「一份」等误当规模声明）。
3. 纯函数自证：虚构计数必须逐条判红并点名「位置 / 写了什么 / 实际是多少」；
   合法文本必须零违约；中文数字解析错误必须判红。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
INDEX = REPO_ROOT / "docs" / "api" / "index.md"
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"
ERRORS = REPO_ROOT / "contracts" / "errors.yaml"

CN_DIGITS = {"一": 1, "二": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9, "十": 10}
CN_NUM = "一二三四五六七八九十"

# 句式（每条至少命中一次）：
# (名称, 正则, 计数分组号, 实际规模键)
CLAIM_PATTERNS: list[tuple[str, re.Pattern[str], int, str]] = [
    (
        "逐接口参考表格",
        re.compile(r"逐接口参考（\d+\s*项）[^\n]*?\|\s*(\d+)\s*份"),
        1,
        "route_docs",
    ),
    (
        "逐接口文档索引标题",
        re.compile(r"##\s*4\.[^\n]*?（\s*(\d+)\s*份"),
        1,
        "route_docs",
    ),
    (
        "错误码参考表格",
        re.compile(r"错误码参考[^\n]*?(\d+)\s*个 OCH-"),
        1,
        "error_codes",
    ),
    (
        "入口文件数量（中文数字）",
        re.compile(rf"([{CN_NUM}]+)\s*份\s*入口文件"),
        1,
        "openapi_files",
    ),
    (
        "OpenAPI 文件数量（中文数字）",
        re.compile(rf"([{CN_NUM}]+)\s*份\s*OpenAPI"),
        1,
        "openapi_files",
    ),
]


def cn_to_int(token: str) -> int | None:
    """把「一—十」的中文数字转成整数；其余形态返回 None（不认）。"""
    if token in CN_DIGITS:
        return CN_DIGITS[token]
    return None


def actual_counts() -> dict[str, int]:
    for path in (ROUTE_DOCS, OPENAPI_DIR, ERRORS):
        if not path.exists():
            raise AssertionError(f"守卫所需路径不存在：{path}")
    errors_doc = yaml.safe_load(ERRORS.read_text(encoding="utf-8"))
    errors = errors_doc.get("errors") if isinstance(errors_doc, dict) else None
    if not isinstance(errors, list):
        raise AssertionError("contracts/errors.yaml 缺少 errors 列表")
    return {
        "route_docs": len(sorted(ROUTE_DOCS.glob("*.md"))),
        "openapi_files": len(sorted(OPENAPI_DIR.glob("*.yaml"))),
        "error_codes": len(errors),
    }


def parse_claims(text: str) -> list[tuple[str, int | None, str, str]]:
    """返回 (句式名, 解析计数, 原始片段, 规模键)；解析失败时计数为 None。"""
    claims: list[tuple[str, int | None, str, str]] = []
    for name, pattern, group, key in CLAIM_PATTERNS:
        for match in pattern.finditer(text):
            raw = match.group(0)
            token = match.group(group)
            if key == "openapi_files":
                value = cn_to_int(token)
            else:
                value = int(token) if token.isdigit() else None
            claims.append((name, value, raw, key))
    return claims


def check_claims(text: str, counts: dict[str, int]) -> list[str]:
    """纯函数：返回逐条违约描述；合法文本返回空列表。"""
    violations: list[str] = []
    claims = parse_claims(text)
    seen_keys: set[str] = set()
    for name, value, raw, key in claims:
        seen_keys.add(key)
        if value is None:
            violations.append(f"{name}：无法解析计数（原文：{raw}）")
            continue
        expected = counts.get(key)
        if expected is None:
            violations.append(f"{name}：缺少实际规模 {key}")
            continue
        if value != expected:
            violations.append(f"{name}：写了 {value}，实际 {expected}（原文：{raw}）")
    for name, _pattern, _group, key in CLAIM_PATTERNS:
        if key not in seen_keys:
            violations.append(f"{name}：句式未命中（规模键 {key} 无任何声明）")
    return violations


class ApiIndexCountsGuardTest(unittest.TestCase):
    def test_index_self_declared_counts_match_contract(self) -> None:
        text = INDEX.read_text(encoding="utf-8")
        counts = actual_counts()
        violations = check_claims(text, counts)
        self.assertEqual([], violations, "\n".join(violations))

    def test_scan_surface_is_live_and_non_trivial(self) -> None:
        text = INDEX.read_text(encoding="utf-8")
        counts = actual_counts()
        claims = parse_claims(text)
        # 实际规模必须是非平凡的活体规模
        self.assertGreaterEqual(counts["route_docs"], 100, "路由文档数量异常偏小")
        self.assertGreaterEqual(counts["error_codes"], 40, "错误码数量异常偏小")
        self.assertEqual(5, counts["openapi_files"], "入口 OpenAPI 文件数量异常")
        # 每条句式都必须命中
        matched = {name for name, *_ in claims}
        for name, *_rest in CLAIM_PATTERNS:
            self.assertIn(name, matched, f"句式未命中：{name}")
        # 四类规模都被至少一条声明覆盖
        covered = {key for _name, _v, _raw, key in claims}
        self.assertEqual({"route_docs", "error_codes", "openapi_files"}, covered)
        self.assertGreaterEqual(len(claims), 4, "解析到的规模声明过少")

    def test_pure_function_negative_self_check(self) -> None:
        counts = {"route_docs": 135, "error_codes": 41, "openapi_files": 5}
        good = (
            "| 逐接口参考（18 项） | `docs/api/routes/*.md` | 135 份 |\n"
            "## 4. 逐接口文档索引（135 份，按域分组）\n"
            "| 错误码参考 | 生成 | 41 个 OCH- 错误码 |\n"
            "REST 契约源为五份 OpenAPI 3.1.0 文件，五份入口文件。\n"
        )
        self.assertEqual([], check_claims(good, counts))

        bad = (
            "| 逐接口参考（18 项） | `docs/api/routes/*.md` | 999 份 |\n"
            "## 4. 逐接口文档索引（135 份，按域分组）\n"
            "| 错误码参考 | 生成 | 42 个 OCH- 错误码 |\n"
            "REST 契约源为三份 OpenAPI 3.1.0 文件，三份入口文件。\n"
        )
        violations = check_claims(bad, counts)
        joined = "\n".join(violations)
        self.assertIn("写了 999，实际 135", joined)
        self.assertIn("写了 42，实际 41", joined)
        self.assertIn("写了 3，实际 5", joined)
        # 中文数字非法形态（十一）不认 → 解析失败并逐条点名
        bad_cn = good.replace("五份 OpenAPI", "十一份 OpenAPI").replace("五份入口文件", "十一份入口文件")
        joined_cn = "\n".join(check_claims(bad_cn, counts))
        self.assertIn("OpenAPI 文件数量（中文数字）：无法解析计数", joined_cn)
        self.assertIn("入口文件数量（中文数字）：无法解析计数", joined_cn)


if __name__ == "__main__":
    unittest.main()
