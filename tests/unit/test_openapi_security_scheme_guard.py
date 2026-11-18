"""OpenAPI 的 security 引用必须解析到同文件已声明的方案，且与 allowlist 的 auth 列对齐（D-A-291）。

背景：OpenAPI 的 `security` 要求列出「调用该 operation 必须带哪种认证方案」，每个方案名必须
在同文件 `components.securitySchemes` 里声明。`contracts/routes.allowlist.yaml` 的 `auth` 列是
同一事实的机器可读登记（`session` / `agent_credential` / `admin` / `relay_credential` / `none`）。

实测取证（先测后施工）：`GET /api/app/v1/conversations` 的
`security: - deviceSession: []` 有两种变异，**13 个守卫文件 24 项全 OK、CK-01 OK、CK-12 OK**：

1. 改成 `security: - agentCredential: []` —— app 面 `components.securitySchemes` 里**只有**
   `deviceSession`，这是**悬空方案引用**；
2. 改成 `security: []` —— **显式取消认证**，等于声明「匿名可读会话列表」。

后果：① 悬空引用让生成的 SDK 用不存在的方案类型（编译失败，或静默退化成匿名客户端）；
② `security: []` 使生成的客户端**不发 Authorization 头**，请求到实现侧落 `OCH-2001`
（入口类别不匹配），第三方照契约写的客户端 100% 不可用。allowlist 的 `auth` 与 OpenAPI 的
`security` 是同一事实的两处声明，此前**没有任何一层把它们对齐**。

判据：

1. 每处 `security` 要求（operation 级优先，缺省回落文档级）引用的方案名必须在同文件
   `components.securitySchemes` 里，违约逐条点名「文件 / operation / 方案名」；
2. allowlist 的 `auth` 必须与 operation 的有效 security 双向对齐：`none` ⇔ 无任何要求；
   其余四类 ⇔ 对应方案名在场（映射写死：`session`→`deviceSession`、`agent_credential`→
   `agentCredential`、`admin`→`adminCredential`、`relay_credential`→`relayCredential`）；
3. 扫描面非平凡 + 活体（五份文件 / >=125 operation / >=125 次 security 要求 / 四条活体：
   app conversations = deviceSession、agent conversations = agentCredential、
   admin sessions = adminCredential、server metadata = 匿名）；
4. 纯函数负向自证（悬空方案判红 / 匿名与 `auth: none` 一致放行 / `auth: session` 却匿名判红 /
   空文档不误报 / 缺 `securitySchemes` 段时任何引用判红）。

口径取舍（宁窄不宽，同 D-A-272 … 290）：

- 只判「方案名在场」，不判 `scopes` 内容——全仓 scope 都是空数组，判它恒真；
- 不判「文档级与 operation 级声明是否重复」——operation 级覆盖文档级是 OpenAPI 规范语义，
  强制一致会与本轮活体形态（文档级 `security` + 个别 operation `security: []`）冲突；
- 不判方案与 allowlist `auth` 之外的语义（不判 Bearer 头名、不判 token 形态）。
"""

from __future__ import annotations

import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

MIN_OPERATIONS = 125
MIN_REQUIREMENTS = 125

# allowlist auth -> 期望在有效 security 里出现的方案名
AUTH_TO_SCHEME = {
    "session": "deviceSession",
    "agent_credential": "agentCredential",
    "admin": "adminCredential",
    "relay_credential": "relayCredential",
}

# 活体：(文件, method, path, 期望方案名或 None 表示匿名)
LIVE = (
    ("openchat.app.v1.yaml", "GET", "/api/app/v1/conversations", "deviceSession"),
    ("openchat.agent.v1.yaml", "GET", "/api/agent/v1/conversations", "agentCredential"),
    ("openchat.admin.v1.yaml", "POST", "/api/admin/v1/sessions", "adminCredential"),
    ("openchat.server.v1.yaml", "GET", "/api/server/v1/metadata", None),
)

HTTP_METHODS = ("get", "put", "post", "delete", "patch", "head", "options", "trace")


def load_documents(directory: Path = OPENAPI_DIR) -> list[tuple[str, dict]]:
    docs: list[tuple[str, dict]] = []
    for path in sorted(directory.glob("*.yaml")):
        docs.append((path.name, yaml.safe_load(path.read_text(encoding="utf-8")) or {}))
    return docs


def load_allowlist(path: Path = ALLOWLIST) -> dict[tuple[str, str], dict]:
    data = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    entries: dict[tuple[str, str], dict] = {}
    for route in data.get("routes") or []:
        method = str(route.get("method", "")).strip().upper()
        path_value = str(route.get("path", "")).strip()
        entries[(method, path_value)] = route
    return entries


def declared_schemes(document: dict) -> set[str]:
    schemes = (document.get("components") or {}).get("securitySchemes") or {}
    return {str(name).strip() for name in schemes}


def iter_operations(document: dict):
    for path_value, item in (document.get("paths") or {}).items():
        if not isinstance(item, dict):
            continue
        for method, operation in item.items():
            if method.lower() not in HTTP_METHODS or not isinstance(operation, dict):
                continue
            yield str(path_value), method.upper(), operation


def effective_security(document: dict, operation: dict) -> list[dict]:
    """operation 级 security 优先，缺省回落文档级（OpenAPI 语义）。"""
    if "security" in operation:
        return list(operation.get("security") or [])
    return list(document.get("security") or [])


def scheme_names(requirements: list[dict]) -> list[str]:
    names: list[str] = []
    for requirement in requirements or []:
        if isinstance(requirement, dict):
            names.extend(str(name).strip() for name in requirement)
    return names


def dangling_scheme_problems(documents: list[tuple[str, dict]]) -> list[str]:
    """security 引用的方案名必须已声明；纯函数便于自证。"""
    problems: list[str] = []
    for name, document in documents:
        declared = declared_schemes(document)
        doc_level = scheme_names(document.get("security") or [])
        for scheme in doc_level:
            if scheme not in declared:
                problems.append(
                    f"{name}: 文档级 security 引用了未声明的方案 `{scheme}`；"
                    f"components.securitySchemes 只有 {sorted(declared) or '[]'}"
                )
        for path_value, method, operation in iter_operations(document):
            if "security" not in operation:
                continue
            for scheme in scheme_names(operation.get("security") or []):
                if scheme not in declared:
                    problems.append(
                        f"{name}: {method} {path_value} 的 security 引用了未声明的方案 `{scheme}`；"
                        f"components.securitySchemes 只有 {sorted(declared) or '[]'}"
                    )
    return problems


def auth_alignment_problems(documents: list[tuple[str, dict]],
                            allowlist: dict[tuple[str, str], dict]) -> list[str]:
    """allowlist 的 auth 与 operation 的有效 security 必须双向对齐；纯函数便于自证。"""
    problems: list[str] = []
    for name, document in documents:
        for path_value, method, operation in iter_operations(document):
            route = allowlist.get((method, path_value))
            if route is None:
                continue
            auth = str(route.get("auth", "")).strip()
            names = scheme_names(effective_security(document, operation))
            if auth == "none":
                if names:
                    problems.append(
                        f"{name}: {method} {path_value} 在 allowlist 登记 auth=none，"
                        f"但 operation 的有效 security 要求 {names}；匿名入口不得声明认证方案"
                    )
                continue
            expected = AUTH_TO_SCHEME.get(auth)
            if expected is None:
                problems.append(
                    f"{name}: {method} {path_value} 的 allowlist auth=`{auth}` 不在已知类别表 "
                    f"{sorted(AUTH_TO_SCHEME)} 里，无法核对其 security 声明"
                )
                continue
            if expected not in names:
                problems.append(
                    f"{name}: {method} {path_value} 的 allowlist auth=`{auth}` 应对应方案 "
                    f"`{expected}`，但 operation 的有效 security 只有 {names or '[]'}；"
                    f"生成的客户端会带错凭证类别或不带凭证"
                )
    return problems


class OpenApiSecuritySchemeGuardTest(unittest.TestCase):
    def test_security_references_resolve_to_declared_schemes(self):
        problems = dangling_scheme_problems(load_documents())
        self.assertEqual(
            problems, [],
            "security 引用的方案名必须在同文件 components.securitySchemes 里声明；"
            "悬空引用会让生成的客户端编译失败或静默退化为匿名客户端",
        )

    def test_allowlist_auth_matches_effective_security(self):
        problems = auth_alignment_problems(load_documents(), load_allowlist())
        self.assertEqual(
            problems, [],
            "allowlist 的 auth 与 OpenAPI 的有效 security 是同一事实的两处声明，必须对齐",
        )

    def test_scan_surface_is_nontrivial_and_live(self):
        documents = load_documents()
        self.assertEqual(len(documents), 5, f"只读到 {len(documents)} 份 OpenAPI，疑似解析失效")

        by_name = dict(documents)
        operations = 0
        requirements = 0
        for _name, document in documents:
            for _path, _method, operation in iter_operations(document):
                operations += 1
                requirements += len(scheme_names(effective_security(document, operation)))
                if "security" in operation:
                    requirements += len(scheme_names(operation.get("security") or []))

        self.assertGreaterEqual(operations, MIN_OPERATIONS,
                                f"只读到 {operations} 个 operation，疑似解析失效")
        self.assertGreaterEqual(requirements, MIN_REQUIREMENTS,
                                f"只读到 {requirements} 处 security 引用，疑似解析失效")

        for name, method, path_value, expected in LIVE:
            document = by_name[name]
            operation = None
            for candidate_path, candidate_method, candidate in iter_operations(document):
                if candidate_path == path_value and candidate_method == method:
                    operation = candidate
                    break
            self.assertIsNotNone(operation, f"活体 {method} {path_value} 不在 {name} 里，判据可能空转")
            names = scheme_names(effective_security(document, operation))
            if expected is None:
                self.assertEqual(names, [], f"活体 {method} {path_value} 应为匿名入口，实测要求 {names}")
            else:
                self.assertIn(expected, names,
                              f"活体 {method} {path_value} 应要求方案 `{expected}`，实测 {names}")

    def test_pure_function_negative_selfcheck(self):
        def document(declared: list[str], security: list[dict] | None = None,
                     operation_security: list[dict] | None = None) -> dict:
            operation: dict = {"operationId": "probe"}
            if operation_security is not None:
                operation["security"] = operation_security
            doc: dict = {
                "components": {"securitySchemes": {name: {"type": "http"} for name in declared}},
                "paths": {"/api/app/v1/probe": {"get": operation}},
            }
            if security is not None:
                doc["security"] = security
            return doc

        # 已声明 → 放行
        self.assertEqual(dangling_scheme_problems(
            [("probe.yaml", document(["deviceSession"], operation_security=[{"deviceSession": []}]))]), [])

        # 悬空方案 → 判红并点名
        problems = dangling_scheme_problems(
            [("probe.yaml", document(["deviceSession"], operation_security=[{"agentCredential": []}]))])
        self.assertEqual(len(problems), 1)
        self.assertIn("agentCredential", problems[0])
        self.assertIn("GET /api/app/v1/probe", problems[0])

        # 缺 securitySchemes 段时任何引用都判红
        bare = {"paths": {"/api/app/v1/probe": {"get": {"security": [{"deviceSession": []}]}}}}
        self.assertEqual(len(dangling_scheme_problems([("bare.yaml", bare)])), 1)

        # 空文档不误报
        self.assertEqual(dangling_scheme_problems([("empty.yaml", {})]), [])
        self.assertEqual(dangling_scheme_problems([]), [])

        # --- auth 对齐 ---
        allow = {("GET", "/api/app/v1/probe"): {"method": "GET", "path": "/api/app/v1/probe", "auth": "none"}}
        # auth=none + 无要求 → 放行
        self.assertEqual(auth_alignment_problems(
            [("probe.yaml", document(["deviceSession"], operation_security=[]))], allow), [])
        # auth=none + 有要求 → 判红
        self.assertEqual(len(auth_alignment_problems(
            [("probe.yaml", document(["deviceSession"], operation_security=[{"deviceSession": []}]))], allow)), 1)

        allow_session = {("GET", "/api/app/v1/probe"): {"method": "GET", "path": "/api/app/v1/probe",
                                                        "auth": "session"}}
        # auth=session + 方案在场 → 放行
        self.assertEqual(auth_alignment_problems(
            [("probe.yaml", document(["deviceSession"], operation_security=[{"deviceSession": []}]))],
            allow_session), [])
        # auth=session 却匿名 → 判红
        problems = auth_alignment_problems(
            [("probe.yaml", document(["deviceSession"], operation_security=[]))], allow_session)
        self.assertEqual(len(problems), 1)
        self.assertIn("deviceSession", problems[0])
        # 缺省回落文档级：operation 无 security 时取文档级
        self.assertEqual(auth_alignment_problems(
            [("probe.yaml", document(["deviceSession"], security=[{"deviceSession": []}]))], allow_session), [])
        # 未知 auth 类别 → 判红
        allow_ghost = {("GET", "/api/app/v1/probe"): {"method": "GET", "path": "/api/app/v1/probe",
                                                      "auth": "ghost"}}
        self.assertEqual(len(auth_alignment_problems(
            [("probe.yaml", document(["deviceSession"], operation_security=[]))], allow_ghost)), 1)
        # allowlist 未登记该 operation → 不做 auth 对齐判定（登记职责归 CK-03）
        self.assertEqual(auth_alignment_problems(
            [("probe.yaml", document(["deviceSession"], operation_security=[]))], {}), [])


if __name__ == "__main__":
    unittest.main()
