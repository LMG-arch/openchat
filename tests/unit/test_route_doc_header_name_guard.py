"""单接口页第 5 项「请求头」点名的 `X-Openchat-*` 头名必须在契约 `parameters` 里登记（D-A-281）。

背景：第 5 项是第三方**唯一**能看到「这接口要带哪些头」的地方。既有
`test_route_doc_header_guard`（D-A-252）守的是**三态一致性**——写接口必须有幂等键、
读接口不得要求幂等键、`auth=none` 的页面不得要求 `Authorization`——守的是「有没有写对某一类」，
**不守「写的头名是否真实存在」**。

实测取证（先测后施工）：在 `get-api-app-v1-conversations.md` 第 5 项插入
`` `X-Openchat-Ghost-Probe`（可选） `` → `test_route_doc_header_guard` + `test_docs_api` +
`test_route_doc_pair_guard` + `test_route_doc_ct_guard` + `test_openapi_path_param_guard`
共 **37 项全部 OK**。

后果：页面要求一个服务端根本不认的头。第三方照着带上去，轻则被忽略（以为生效了），
重则被当作未知头拒绝；如果页面写错的是**必填**头，第三方永远拿不到成功响应。
反方向（契约有、页面漏写）会让第三方漏带必填头，只能靠撞错发现。

判据：

1. 页面第 5 项里出现的每个 `X-Openchat-*` 头名，必须命中契约 OpenAPI 全部
   `components.parameters` 里 `in: header` 的参数名；幽灵头名逐页点名（附「契约已登记的头」）；
2. 扫描面非平凡 + **活体**：135 页、契约头参数 ≥4、可判定头名实例 ≥400，且必须含活体名
   （`X-Openchat-Api-Version` / `X-Openchat-Idempotency-Key` 两侧在场）；
3. 纯函数负向自证：幽灵头名判红 / 合法头名放行 / 非 `X-Openchat-` 前缀的标准头必须跳过。

口径取舍（宁窄不宽，实测否决的宽口径）：
- 只判 **`X-Openchat-` 前缀**的头。实测第 5 项里还有 `Authorization`（2 + 12 页）与
  `Content-Type`（2 页）：前者是标准头、在契约里以 `security` 方案表达而非 `parameters`；
  后者是 `requestBody` 的 media type，也不在 `parameters` 里。把它们纳入会报假阳性，
  且它们本就由 `test_route_doc_header_guard` 的三态一致性判据覆盖（`Authorization`）。
- 只判「头名存在」，不判「必填性是否与契约一致」——必填性在页面是中文描述、在契约是
  `required: true`，两侧表达力不对等，宽口径会产生大量假阳性（同 D-A-279 / 280）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"

# 只认 X-Openchat- 前缀（见模块注释的口径取舍）
HEADER = re.compile(r"\b(X-Openchat-[A-Za-z0-9-]+)\b")

MIN_PAGES = 130
MIN_REGISTERED_HEADERS = 4
MIN_HEADER_OCCURRENCES = 400

LIVE_HEADERS = ("X-Openchat-Api-Version", "X-Openchat-Idempotency-Key")


def cell(text: str, index: str) -> str | None:
    for line in text.splitlines():
        parts = line.split("|")
        if len(parts) > 3 and parts[1].strip() == index:
            return parts[3]
    return None


def registered_headers() -> set[str]:
    """契约全部 OpenAPI 文件里 `in: header` 的参数名。"""
    names: set[str] = set()
    for path in sorted(OPENAPI_DIR.glob("*.yaml")):
        doc = yaml.safe_load(path.read_text(encoding="utf-8"))
        for entry in (doc.get("components") or {}).get("parameters", {}).values():
            if isinstance(entry, dict) and entry.get("in") == "header" and "name" in entry:
                names.add(entry["name"])
    return names


def header_problems(pages: list[tuple[str, str]], registered: set[str]) -> list[str]:
    """逐页核对第 5 项的 `X-Openchat-*` 头名。纯函数，供负向自证复用。"""
    problems: list[str] = []
    for name, text in pages:
        content = cell(text, "5")
        if content is None:
            continue
        for header in sorted(set(HEADER.findall(content))):
            if header not in registered:
                problems.append(
                    f"{name}: 第 5 项点名 `{header}`，契约 components.parameters 里没有"
                    f"（已登记：{', '.join(sorted(registered))}）"
                )
    return problems


class RouteDocHeaderNameGuardTest(unittest.TestCase):
    def setUp(self):
        self.registered = registered_headers()
        self.pages = [
            (p.name, p.read_text(encoding="utf-8")) for p in sorted(ROUTE_DOCS.glob("*.md"))
        ]

    def test_every_named_header_is_registered(self):
        self.assertGreaterEqual(
            len(self.registered),
            MIN_REGISTERED_HEADERS,
            "契约头参数过少：" + str(len(self.registered)),
        )
        problems = header_problems(self.pages, self.registered)
        self.assertEqual(problems, [], "页面头名未登记：\n" + "\n".join(problems))

    def test_scan_surface_is_not_trivial_and_alive(self):
        self.assertGreaterEqual(len(self.pages), MIN_PAGES, "页面数异常：" + str(len(self.pages)))
        occurrences = sum(
            len(HEADER.findall(cell(text, "5") or "")) for _name, text in self.pages
        )
        self.assertGreaterEqual(
            occurrences, MIN_HEADER_OCCURRENCES, "可判定头名实例过少：" + str(occurrences)
        )
        for live in LIVE_HEADERS:
            self.assertIn(live, self.registered, "活体头名已不在契约：" + live)
        # 活体：至少一页必须真的点名该头（防「登记了但页面没人写」后判据恒真）
        self.assertTrue(
            any(live in (cell(text, "5") or "") for _n, text in self.pages for live in LIVE_HEADERS),
            "活体头名已不在任何页面第 5 项",
        )

    def test_detection_is_self_proving(self):
        """纯函数自证：幽灵头名判红 / 合法放行 / 标准头必须跳过。"""
        registered = {"X-Openchat-Api-Version", "X-Openchat-Client"}
        good = [
            ("a.md", "| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`X-Openchat-Client`（可选） |")
        ]
        self.assertEqual(header_problems(good, registered), [])

        ghost = [("a.md", "| 5 | 请求头 | `X-Openchat-Ghost-Probe`（可选） |")]
        problems = header_problems(ghost, registered)
        self.assertEqual(len(problems), 1)
        self.assertIn("X-Openchat-Ghost-Probe", problems[0])

        # 标准头不归本判据（Authorization 由 D-A-252 三态判据守，Content-Type 是 media type）
        standards = [
            ("a.md", "| 5 | 请求头 | `Authorization`（必填）；`Content-Type`（必填） |")
        ]
        self.assertEqual(header_problems(standards, registered), [])

        # 多个头名逐一核对，只有幽灵被点名
        multi = [
            (
                "a.md",
                "| 5 | 请求头 | `X-Openchat-Api-Version`（必填）；`X-Openchat-Nope`（必填） |",
            )
        ]
        problems = header_problems(multi, registered)
        self.assertEqual(len(problems), 1)
        self.assertIn("X-Openchat-Nope", problems[0])


if __name__ == "__main__":
    unittest.main()
