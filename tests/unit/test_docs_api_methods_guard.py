"""docs/ 里「方法 + 接口路径」二元组必须已登记（D-A-249）。

`test_docs_api_paths_guard.py`（D-A-244）只比对**路径**，并把方法维度显式排除（文档里的
方法散落在 `curl -X`、表格列与相邻行，按位置推断会造假阳性）。但这条口子留下两处真实盲区：

1. **集合写法不被扫描**：该守卫的路径正则只认字面 surface（`server|app|agent|group|relay|admin`），
   而 `docs/agent-guide.md` 用 `GET` / `PATCH /api/{app,agent}/v1/accounts/status` 这种
   **花括号集合**写法描述成对接口。把它改成 `/api/{app,agent}/v1/fabricated` 时，
   旧守卫**一个字符都匹配不到**，门禁全绿、第三方照做只收到 404。
2. **方法维度无判据**：把 `PATCH` 写成 `POST`（或对只登记 GET 的路径写 DELETE）同样全绿，
   运行期 405。

判据口径（宁窄不宽，同 D-A-237 / D-A-245 / D-A-247）：
- 只扫 `docs/*.md`，排除四份纯过程日志（`01-progress` / `working-notes` /
  `decisions-auto` / `worklog`）——它们记载历史与虚构探针，属过程证据而非使用说明；
- 方法只认**紧邻**路径前、由 `` ` `` / 空格 / `/` / `,` / `、` 连接的方法串
  （`GET` / `PATCH /api/...`、`POST` `/api/...`）；表格里方法单列一栏的形态不参与
  归因——那种碎片无法确定方法归属，猜它只会造假阳性，其字面路径仍由 D-A-244 覆盖；
- 花括号集合 `{a,b}` 递归展开为多条真实路径，与 allowlist 的 `(method, 归一路径)` 登记对逐对核对；
- `{param}` / `<param>` / `:param` / `${expr}` 均归一为 `{}`，查询串与锚点截断。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"
DOCS = REPO_ROOT / "docs"
# 纯过程日志：记录历史与虚构探针，不是使用说明（新增条目必须写明理由）
PROCESS_LOGS = {
    "01-progress.md",
    "working-notes.md",
    "decisions-auto.md",
    "worklog.md",
}
METHODS = ("GET", "POST", "PUT", "PATCH", "DELETE")
# surface 既可以是字面量，也可以是 {app,agent} 这样的集合
SURFACE = r"(?:server|app|agent|group|relay|admin|\{[a-z]+(?:,[a-z]+)+\})"
LITERAL = re.compile(rf"/api/{SURFACE}/v1[A-Za-z0-9_\-./{{}}<>$:]*")
# 紧邻路径之前的「方法串」尾段：只由方法名与连接符（空白 / 反引号 / `/` / `,` / `、`）构成
METHOD_RUN = re.compile(r"(?:(?:GET|POST|PUT|PATCH|DELETE)[\s`/,、]*)+$")
METHOD_TOKEN = re.compile(r"GET|POST|PUT|PATCH|DELETE")
BRACE_SET = re.compile(r"\{([a-z]+(?:,[a-z]+)+)\}")

# 活体覆盖：这三条只有集合写法展开后才存在，证明本判据确实吃到了盲区
REQUIRED_PAIRS = {
    ("PATCH", "/api/app/v1/accounts/status"),
    ("POST", "/api/agent/v1/accounts/deletion"),
    ("DELETE", "/api/agent/v1/accounts/deletion"),
}
REQUIRED_LITERAL_PAIRS = {
    ("GET", "/api/server/v1/metadata"),
    ("POST", "/api/relay/v1/registrations"),
}


def expand_brace_sets(path: str) -> list[str]:
    """`/api/{app,agent}/v1/x` → 两条真实路径（递归支持多处集合）。"""
    match = BRACE_SET.search(path)
    if not match:
        return [path]
    expanded: list[str] = []
    for option in match.group(1).split(","):
        expanded.extend(expand_brace_sets(path[: match.start()] + option + path[match.end():]))
    return expanded


def normalize(path: str) -> str:
    path = re.sub(r"<[^>]*>", "{}", path)
    path = re.sub(r"\$\{[^}]*\}", "{}", path)
    path = re.sub(r"\{[^}]*\}", "{}", path)
    path = re.sub(r":([A-Za-z_][A-Za-z0-9_]*)", "{}", path)
    path = path.split("?")[0].split("#")[0]
    return re.sub(r"/+", "/", path).rstrip(".,;:)`") or "/"


def normalize_registered(path: str) -> str:
    return re.sub(r"\{[^}]*\}", "{}", path.split("?")[0]).rstrip("/") or "/"


def registered_pairs() -> set[tuple[str, str]]:
    data = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))
    return {(route["method"], normalize_registered(str(route["path"]))) for route in data["routes"]}


def extract_pairs(text: str) -> list[tuple[str, str]]:
    """从一段文本抽出 (方法, 归一路径)，集合写法已展开。"""
    pairs: list[tuple[str, str]] = []
    for line in text.splitlines():
        for match in LITERAL.finditer(line):
            prefix = line[: match.start()]
            run = METHOD_RUN.search(prefix)
            if run is None:
                continue  # 方法不在紧邻位置 → 不归因（见模块说明）
            methods = METHOD_TOKEN.findall(run.group(0))
            # 必须先展开集合再归一：归一化会把 `{app,agent}` 直接压成 `{}`，集合信息就丢了
            for path in expand_brace_sets(match.group(0)):
                path = normalize(path)
                if path.count("/") < 4:
                    continue  # 裸前缀 /api/xxx/v1 不是一次完整调用
                for method in methods:
                    pairs.append((method, path))
    return pairs


def documented_pairs() -> dict[tuple[str, str], set[str]]:
    found: dict[tuple[str, str], set[str]] = {}
    for path in sorted(DOCS.glob("*.md")):
        if path.name in PROCESS_LOGS:
            continue
        for pair in extract_pairs(path.read_text(encoding="utf-8")):
            found.setdefault(pair, set()).add(path.name)
    return found


class DocsApiMethodsGuardTest(unittest.TestCase):
    def test_every_documented_method_path_pair_is_registered(self):
        registered = registered_pairs()
        unregistered = {
            pair: where for pair, where in documented_pairs().items() if pair not in registered
        }
        rendered = "; ".join(
            f"{method} {path} @ {', '.join(sorted(where)[:3])}"
            for (method, path), where in sorted(unregistered.items())
        )
        self.assertEqual(unregistered, {}, f"文档写入了未登记的方法+路径：{rendered}")

    def test_scan_is_not_trivial_and_covers_brace_sets(self):
        documented = documented_pairs()
        self.assertGreaterEqual(
            len(documented), 12, "方法+路径扫描面过小，判据可能恒真：" + str(sorted(documented))
        )
        self.assertEqual(
            REQUIRED_PAIRS - set(documented),
            set(),
            "扫描未覆盖「集合写法展开后」的活体调用点：" + str(sorted(REQUIRED_PAIRS - set(documented))),
        )
        self.assertEqual(
            REQUIRED_LITERAL_PAIRS - set(documented),
            set(),
            "扫描未覆盖活体字面调用点：" + str(sorted(REQUIRED_LITERAL_PAIRS - set(documented))),
        )
        for name in PROCESS_LOGS:
            self.assertTrue((DOCS / name).exists(), f"排除项 {name} 不存在，排除理由需复核")

    def test_brace_set_expansion_and_blind_spot(self):
        self.assertEqual(
            expand_brace_sets("/api/{app,agent}/v1/accounts/status"),
            ["/api/app/v1/accounts/status", "/api/agent/v1/accounts/status"],
        )
        # 只有集合写法的两条路径都不以字面 surface 出现：旧守卫一个字符都匹配不到
        old = re.compile(r"/api/(?:server|app|agent|group|relay|admin)/v1[A-Za-z0-9_\-./{}<>]*")
        self.assertIsNone(old.search("`GET` / `PATCH /api/{app,agent}/v1/accounts/status`"))
        # 归一化四形态
        self.assertEqual(normalize("/api/agent/v1/webhooks/deliveries/{delivery_id}/replay"),
                         "/api/agent/v1/webhooks/deliveries/{}/replay")
        self.assertEqual(normalize("/api/admin/v1/accounts/<account_id>/ban"),
                         "/api/admin/v1/accounts/{}/ban")
        self.assertEqual(normalize("/api/app/v1/conversations?cursor=x"),
                         "/api/app/v1/conversations")
        self.assertEqual(normalize("/api/app/v1/accounts/${accountId}/profile"),
                         "/api/app/v1/accounts/{}/profile")

    def test_fabricated_pair_is_reported(self):
        registered = registered_pairs()
        self.assertNotIn(("GET", "/api/app/v1/fabricated-methods-probe"), registered)
        pairs = extract_pairs("`GET` / `POST /api/app/v1/fabricated-methods-probe`")
        self.assertEqual(
            sorted(pairs),
            [("GET", "/api/app/v1/fabricated-methods-probe"),
             ("POST", "/api/app/v1/fabricated-methods-probe")],
        )
        # 集合写法里的虚构端点也必须被抽出（证明盲区已被覆盖）
        self.assertEqual(
            extract_pairs("`DELETE` /api/{app,agent}/v1/fabricated-set-probe"),
            [("DELETE", "/api/app/v1/fabricated-set-probe"),
             ("DELETE", "/api/agent/v1/fabricated-set-probe")],
        )
        # 方法不在紧邻位置时不归因（防假阳性）
        self.assertEqual(extract_pairs("用 GET 请求下面这个接口：`/api/server/v1/metadata`"), [])


if __name__ == "__main__":
    unittest.main()
