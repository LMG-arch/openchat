"""docs/ 运维与接口文档里写的 `/api/...` 路径必须已登记（D-A-244）。

D-A-236 守住了「文档里点名的 CLI 命令必须真实注册」，但**接口路径**没有判据：
`docs/agent-guide.md` / `deployment.md` / `error-codes.md` 等是运维与第三方接入的
唯一书面依据，写一个未登记路径时门禁全绿，照做的人只会收到 404，还会怀疑是服务端故障。

判据口径：
- 只扫 `docs/*.md`，排除四份纯过程日志（`01-progress` / `working-notes` /
  `decisions-auto` / `worklog`）——它们记载历史与虚构探针，属过程证据而非使用说明；
- 只看路径不看方法（文档里的方法写在 `curl -X`、表格列或 curl 示例之外，
  按位置推断会造假阳性）；
- 归一化：`{param}` 与 `<param>` 均归一为 `{}`，查询串截断，裸前缀不计入。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"
DOCS = REPO_ROOT / "docs"
# 纯过程日志：记录历史虚构探针与逐轮叙述，不是使用说明（新增条目必须写明理由）
PROCESS_LOGS = {
    "01-progress.md",
    "working-notes.md",
    "decisions-auto.md",
    "worklog.md",
}
LITERAL = re.compile(r"/api/(?:server|app|agent|group|relay|admin)/v1[A-Za-z0-9_\-./{}<>]*")
REQUIRED = {
    "/api/server/v1/metadata",          # deployment / compatibility：部署探测
    "/api/agent/v1/webhooks/subscriptions",  # events-guide / self-registration-guide
    "/api/app/v1/auth/registrations",   # drill：注册链路演练
}


def normalize(path: str) -> str:
    path = re.sub(r"<[^>]*>", "{}", path)
    path = re.sub(r"\{[^}]*\}", "{}", path)
    path = path.split("?")[0]
    return re.sub(r"/+", "/", path).rstrip("/") or "/"


def registered_paths() -> set[str]:
    data = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))
    return {normalize(str(route["path"])) for route in data["routes"]}


def documented_paths() -> dict[str, set[str]]:
    found: dict[str, set[str]] = {}
    for path in sorted(DOCS.glob("*.md")):
        if path.name in PROCESS_LOGS:
            continue
        for match in LITERAL.finditer(path.read_text(encoding="utf-8")):
            normalized = normalize(match.group(0))
            if normalized.count("/") < 4:
                continue  # 裸前缀 /api/xxx/v1 不是一次完整调用
            found.setdefault(normalized, set()).add(path.name)
    return found


class DocsApiPathsGuardTest(unittest.TestCase):
    def test_every_documented_path_is_registered(self):
        registered = registered_paths()
        unregistered = {
            path: where for path, where in documented_paths().items() if path not in registered
        }
        rendered = "; ".join(
            f"{path} @ {', '.join(sorted(where)[:3])}"
            for path, where in sorted(unregistered.items())
        )
        self.assertEqual(unregistered, {}, f"文档写入了未登记路径：{rendered}")

    def test_scan_is_not_trivial(self):
        documented = documented_paths()
        self.assertGreaterEqual(
            len(documented), 8, "文档路径扫描面过小，判据可能恒真：" + ", ".join(sorted(documented))
        )
        self.assertEqual(
            REQUIRED - set(documented),
            set(),
            "扫描未覆盖运维 / 管理面的活体文档路径：" + ", ".join(sorted(REQUIRED - set(documented))),
        )
        for name in PROCESS_LOGS:
            self.assertTrue((DOCS / name).exists(), f"排除项 {name} 不存在，排除理由需复核")

    def test_fabricated_path_is_reported(self):
        registered = registered_paths()
        self.assertNotIn("/api/server/v1/fabricated-probe", registered)
        self.assertEqual(
            normalize("/api/server/v1/fabricated-probe"), "/api/server/v1/fabricated-probe"
        )

    def test_normalization_handles_braces_angles_and_queries(self):
        self.assertEqual(normalize("/api/app/v1/messages/{message_id}/self_view"), "/api/app/v1/messages/{}/self_view")
        self.assertEqual(normalize("/api/admin/v1/accounts/<account_id>/ban"), "/api/admin/v1/accounts/{}/ban")
        self.assertEqual(normalize("/api/app/v1/conversations?cursor=x"), "/api/app/v1/conversations")


if __name__ == "__main__":
    unittest.main()
