"""`docs/api/index.md` 里点名的 `X-Openchat-*` 头名必须在契约 `parameters` 里登记（D-A-282）。

背景：`docs/api/index.md` 是**第三方对接的第一入口**，第 2 节「统一约定速览」逐条声明
全局约定（前缀 / 主版本 / 方法语义 / **统一请求头** / 封装 / 分页 / 幂等 / 限流）。
这些是**全局承诺**，比单接口页更基础——单接口页写错只影响一个接口，速览写错会让所有
按它实现的客户端同时踩同一个坑。

既有判据对 index.md 的覆盖是分列建立的：
- `test_docs_api`：登记表里的路由 / 事件 / 错误码都要在文档里出现（存在性）；
- `test_docs_cfg_reference_guard`（D-A-274）：正文里的 `CFG-n` 必须登记；
- `test_docs_config_name_guard`（D-A-245）：正文里的 `OCH_*` 变量名必须登记；
- `test_api_index_link_guard`（D-A-273）/ `test_api_index_route_pair_guard`（D-A-275）：
  链接完整性 / 「方法 + 路径」二元组；
- `test_route_doc_header_name_guard`（D-A-281）：**单接口页**第 5 项的头名。

**唯独 index.md 里点名的头名无人核**。实测取证（先测后施工）：在第 2 节「统一请求头」
行插入 `` `X-Openchat-Ghost-Probe`（幽灵探针） `` → `test_route_doc_header_name_guard` +
`test_route_doc_header_guard` + `test_docs_api` + `test_api_index_link_guard` +
`test_api_index_route_pair_guard` + `test_docs_cfg_reference_guard` 共 **30 项全部 OK**。

后果：速览要求所有客户端带上一个服务端不认的头。按速览实现的第三方**全都**会带上它
（以为生效），而服务端静默忽略——这是「全局约定」级别的错误承诺。

判据：

1. `docs/api/index.md` 全文出现的每个 `X-Openchat-*` 头名，必须命中契约全部 OpenAPI
   文件的 `components.parameters` 里 `in: header` 的参数名；幽灵头名逐一实名点名；
2. 扫描面非平凡 + **活体**：速览里必须出现 ≥4 个不同头名、契约头参数 ≥4、且必须含
   活体头名（`X-Openchat-Api-Version` / `X-Openchat-Idempotency-Key` 两侧在场）；
3. 纯函数负向自证：幽灵头名判红 / 合法放行 / 非 `X-Openchat-` 前缀的标准头必须跳过。

口径取舍（宁窄不宽，同 D-A-272 … 281）：
- 只判 **`X-Openchat-` 前缀**的头，与 `test_route_doc_header_name_guard`（D-A-281）同口径。
  `Authorization` 在契约里以 `security` 方案表达而非 `parameters`，纳入会误报；
- 扫 **index.md 全文**而非只扫第 2 节那一行：实测全文只出现 5 个头名（第 2 节 5 个），
  全文口径不需要为「第 2 节在哪一行」写位置解析，且更能防「后面章节再点名」漏判；
- 只判「头名存在」，不判「必填性 / 适用范围是否与契约一致」——速览是中文摘要，
  必填性在契约是 `required: true`、在速览是「（除元信息、注册外必填）」这类自然语言，
  两侧表达力不对等，宽口径会产生大量假阳性（同 D-A-279 / 280 / 281）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
INDEX = REPO_ROOT / "docs" / "api" / "index.md"
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"

HEADER = re.compile(r"\b(X-Openchat-[A-Za-z0-9-]+)\b")

MIN_DISTINCT_HEADERS = 4
MIN_REGISTERED_HEADERS = 4

LIVE_HEADERS = ("X-Openchat-Api-Version", "X-Openchat-Idempotency-Key")


def registered_headers() -> set[str]:
    """契约全部 OpenAPI 文件里 `in: header` 的参数名。"""
    names: set[str] = set()
    for path in sorted(OPENAPI_DIR.glob("*.yaml")):
        doc = yaml.safe_load(path.read_text(encoding="utf-8"))
        for entry in (doc.get("components") or {}).get("parameters", {}).values():
            if isinstance(entry, dict) and entry.get("in") == "header" and "name" in entry:
                names.add(entry["name"])
    return names


def header_problems(text: str, registered: set[str]) -> list[str]:
    """逐名核对 index.md 里的 `X-Openchat-*` 头名。纯函数，供负向自证复用。"""
    problems: list[str] = []
    for header in sorted(set(HEADER.findall(text))):
        if header not in registered:
            problems.append(
                f"docs/api/index.md: 点名 `{header}`，契约 components.parameters 里没有"
                f"（已登记：{', '.join(sorted(registered))}）"
            )
    return problems


class ApiIndexHeaderNameGuardTest(unittest.TestCase):
    def setUp(self):
        self.registered = registered_headers()
        self.text = INDEX.read_text(encoding="utf-8")

    def test_every_named_header_in_index_is_registered(self):
        problems = header_problems(self.text, self.registered)
        self.assertEqual(problems, [], "index.md 头名未登记：\n" + "\n".join(problems))

    def test_scan_surface_is_not_trivial_and_alive(self):
        self.assertGreaterEqual(
            len(self.registered),
            MIN_REGISTERED_HEADERS,
            "契约头参数过少：" + str(len(self.registered)),
        )
        distinct = set(HEADER.findall(self.text))
        self.assertGreaterEqual(
            len(distinct), MIN_DISTINCT_HEADERS, "index.md 点名的头名过少：" + str(sorted(distinct))
        )
        # 活体：速览的两个核心头必须两侧在场，防解析口径失效后判据恒真
        for live in LIVE_HEADERS:
            self.assertIn(live, self.registered, "活体头名已不在契约：" + live)
            self.assertIn(live, self.text, "活体头名已不在 index.md：" + live)

    def test_detection_is_self_proving(self):
        """纯函数自证：幽灵头名判红 / 合法放行 / 标准头必须跳过。"""
        registered = {"X-Openchat-Api-Version", "X-Openchat-Client"}
        good = "| 统一请求头 | `X-Openchat-Api-Version`、`X-Openchat-Client` |"
        self.assertEqual(header_problems(good, registered), [])

        ghost = "| 统一请求头 | `X-Openchat-Api-Version`、`X-Openchat-Ghost-Probe` |"
        problems = header_problems(ghost, registered)
        self.assertEqual(len(problems), 1)
        self.assertIn("X-Openchat-Ghost-Probe", problems[0])

        # 标准头不归本判据（Authorization 在契约里是 security 方案，不是 parameters）
        standards = "| 统一请求头 | `Authorization`、`Content-Type` |"
        self.assertEqual(header_problems(standards, registered), [])

        # 空登记表时任何 X-Openchat- 头都必须判红（防「登记表读空 → 恒真」）
        self.assertEqual(len(header_problems(good, set())), 2)


if __name__ == "__main__":
    unittest.main()
