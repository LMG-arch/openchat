"""错误码的 `class` 必须与码段一致，且 HTTP 状态必须在该类的默认可选集里（D-A-284）。

背景：手册 2.5 与 `docs/api/index.md` 第 2 节「错误模型」行共同声明「**七类码段**
OCH-1xxx—7xxx」，`contracts/errors.yaml` 的 `classes` 逐条给出段位：

    input 1xxx / auth 2xxx / permission 3xxx / conflict 4xxx / capacity 5xxx /
    dependency 6xxx / platform 7xxx

每条错误同时带 `class` 与 `http_status`，`classes.<name>.default_http` 给出该类的
默认可选状态集。**这两个交叉约束一直无人核**：

- `test_error_code_guard`：只守「码值 / 前缀 / 四位数 / 唯一」这类形态；
- `test_error_code_docs_guard` / `test_error_doc_url_guard` / `test_docs_error_semantics_guard`：
  守文档覆盖、`doc_url`、语义措辞；
- `test_docs_api`：守「41 个错误码都在文档里出现」的存在性；
- `CK-01`（`openchatctl contract validate`）：实测**只做结构校验**，不比对 class ↔ 码段。

实测取证（先测后施工）：把 `OCH-1001`（input / 1xxx / 422）的 `class` 改成 `auth`
→ `test_error_code_guard` + `test_error_code_docs_guard` + `test_error_doc_url_guard` +
`test_docs_error_semantics_guard` + `test_docs_api` + `test_docs_registry_reverse_guard`
共 **35 项全部 OK**，且 `openchatctl contract validate` 仍报 `OK (CK-01)`。

后果具体：第三方按**码段**分流（1xxx 改参数、2xxx 重新登录、5xxx 退避重试……）是手册
明确推荐的唯一稳定判据，而 `class` 是服务端选 HTTP 状态与 `retryable` 语义的依据。
两者不一致时：客户端按码段做法与响应实际语义相反——最坏情形是 `capacity` 类被写成
`input` 段，客户端把「该退避重试」当成「参数写错」，无限重试同一请求。

判据：

1. 每条错误的 `class` 必须在 `classes` 里登记，且其码段（`OCH-<seg>` 的首位）必须等于
   `classes[class].segment` 的首位；违约逐条点名「码值 / 登记类 / 类段位 / 实际码段」；
2. 每条错误的 `http_status` 必须落在 `classes[class].default_http` 里；违约逐条点名；
3. 扫描面非平凡 + **活体**：错误条目 ≥40、类 ≥7、段位覆盖 1xxx—7xxx 七段、
   活体样本（`OCH-1001` = input / 422、`OCH-4001` = conflict / 409）两侧在场；
4. 纯函数负向自证：段位错判红 / 状态越界判红 / 合法放行 / **空登记时任何错误都判红**。

口径取舍（宁窄不宽，同 D-A-272 … 283）：
- 只比对**段位首位**（`1xxx` → `1`），不比对后三位语义。后三位是类内序列号，
  契约没有「类内连续 / 无空洞」的承诺（实测 41 个码值在类内确实不连续），
  强制连续性会造出契约并不存在的约束；
- 不判 `retryable` 与类是否匹配：`retryable` 是逐条的语义判断（同一类里既有可重试
  也有不可重试，例如 `OCH-4001` 同键异参不可重试、`OCH-4003` 版本不符不可重试），
  按类一刀切会报大量假阳性；
- 只读 `contracts/errors.yaml`（唯一真相源），不读生成物——生成物由 CK-02 守。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ERRORS = REPO_ROOT / "contracts" / "errors.yaml"

CODE = re.compile(r"^OCH-(\d)\d{3}$")

MIN_ERRORS = 40
MIN_CLASSES = 7
EXPECTED_SEGMENTS = {"1xxx", "2xxx", "3xxx", "4xxx", "5xxx", "6xxx", "7xxx"}

LIVE_SAMPLES = {"OCH-1001": ("input", 422), "OCH-4001": ("conflict", 409)}


def load_errors(path: Path = ERRORS) -> tuple[dict, list[dict]]:
    data = yaml.safe_load(path.read_text(encoding="utf-8"))
    return data["classes"], data["errors"]


def segment_problems(classes: dict, errors: list[dict]) -> list[str]:
    """码段与 class 段位不一致的错误；纯函数便于自证。"""
    problems: list[str] = []
    for entry in errors:
        code = str(entry.get("code", ""))
        cls = str(entry.get("class", ""))
        match = CODE.match(code)
        if not match:
            problems.append(f"{code!r} 码值形态不合法（应为 OCH-<七类码段>-四位数）")
            continue
        if cls not in classes:
            problems.append(f"{code} 的 class `{cls}` 未在 classes 里登记")
            continue
        declared = str(classes[cls].get("segment", ""))
        if match.group(1) != declared[:1]:
            problems.append(
                f"{code} 的码段是 {match.group(1)}xxx，但 class `{cls}` 登记的段位是 {declared}"
            )
    return problems


def http_problems(classes: dict, errors: list[dict]) -> list[str]:
    """http_status 不在 class 默认状态集里的错误；纯函数便于自证。"""
    problems: list[str] = []
    for entry in errors:
        code = str(entry.get("code", ""))
        cls = str(entry.get("class", ""))
        if cls not in classes:
            continue
        allowed = classes[cls].get("default_http") or []
        status = entry.get("http_status")
        if status not in allowed:
            problems.append(
                f"{code}（class `{cls}`）的 http_status {status} 不在该类默认可选集 {allowed} 里"
            )
    return problems


class ErrorClassSegmentGuardTest(unittest.TestCase):
    def test_error_class_matches_code_segment(self):
        classes, errors = load_errors()
        problems = segment_problems(classes, errors)
        self.assertEqual(
            problems, [],
            "contracts/errors.yaml 里错误的 class 必须与码段一致（手册 2.5 七类码段）：\n"
            + "\n".join(problems),
        )

    def test_error_http_status_within_class_defaults(self):
        classes, errors = load_errors()
        problems = http_problems(classes, errors)
        self.assertEqual(
            problems, [],
            "错误码的 http_status 必须在所属 class 的 default_http 里：\n" + "\n".join(problems),
        )

    def test_scan_surface_is_nontrivial_and_live(self):
        classes, errors = load_errors()
        self.assertGreaterEqual(len(errors), MIN_ERRORS, f"错误条目只读到 {len(errors)} 条，疑似读空")
        self.assertGreaterEqual(len(classes), MIN_CLASSES, f"错误类只读到 {len(classes)} 个，疑似读空")
        segments = {str(spec.get("segment", "")) for spec in classes.values()}
        self.assertEqual(
            segments, EXPECTED_SEGMENTS,
            "classes 的段位必须恰好覆盖 1xxx—7xxx 七段（手册 2.5 / index.md 第 2 节错误模型行）",
        )
        by_code = {str(e.get("code")): e for e in errors}
        for code, (cls, status) in LIVE_SAMPLES.items():
            self.assertIn(code, by_code, f"活体样本 {code} 不在契约里，判据基准已漂移")
            self.assertEqual(by_code[code].get("class"), cls, f"活体样本 {code} 的 class 已漂移")
            self.assertEqual(by_code[code].get("http_status"), status, f"活体样本 {code} 的状态已漂移")

    def test_pure_function_negative_selfcheck(self):
        classes = {"input": {"segment": "1xxx", "default_http": [400, 422]},
                   "auth": {"segment": "2xxx", "default_http": [401]}}
        ok = [{"code": "OCH-1001", "class": "input", "http_status": 422},
              {"code": "OCH-2001", "class": "auth", "http_status": 401}]
        self.assertEqual(segment_problems(classes, ok), [])
        self.assertEqual(http_problems(classes, ok), [])
        # 段位错：1xxx 码值登记成 auth
        wrong_seg = [{"code": "OCH-1001", "class": "auth", "http_status": 401}]
        seg = segment_problems(classes, wrong_seg)
        self.assertEqual(len(seg), 1)
        self.assertIn("OCH-1001", seg[0])
        # 状态越界：input 类用了 401
        wrong_http = [{"code": "OCH-1001", "class": "input", "http_status": 401}]
        http = http_problems(classes, wrong_http)
        self.assertEqual(len(http), 1)
        self.assertIn("401", http[0])
        # 未登记类 / 畸形码值都要判红
        self.assertEqual(len(segment_problems(classes, [{"code": "OCH-1001", "class": "ghost"}])), 1)
        self.assertEqual(len(segment_problems(classes, [{"code": "OCH-10001", "class": "input"}])), 1)
        # 空登记表时任何错误都判红（防「登记表读空 → 恒真」）
        self.assertEqual(len(segment_problems({}, ok)), 2)


if __name__ == "__main__":
    unittest.main()
