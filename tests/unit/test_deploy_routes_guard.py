"""部署资产（deploy/）里出现的 /api/... 路径必须已登记（D-A-243）。

容器健康检查、systemd / Windows 服务脚本与容器编排文件都在**生产环境**直接调用服务端。
它们写一个未登记路径时，门禁全绿、容器起来后健康检查失败或探针超时，属于最贵的一类故障：
`deploy/container/healthcheck.sh` 的注释已明文承诺「必须打已登记路由」，但这条承诺此前
没有任何判据守着（D-A-235—242 只覆盖 web/console、tools/mock-agent、relay/server）。

判据口径：只扫部署资产（脚本 / 编排 / 服务定义），只看路径不看方法——健康检查用裸
`/dev/tcp` 手写 HTTP 请求行、编排文件用 command 数组，方法散落在不同位置，按位置推断
会造假阳性。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"
DEPLOY = REPO_ROOT / "deploy"
SUFFIXES = {".sh", ".bash", ".ps1", ".cmd", ".bat", ".yml", ".yaml", ".service", ".txt"}
LITERAL = re.compile(r"(/api/[A-Za-z0-9_\-./{}$]*)")
REQUIRED = "/api/server/v1/metadata"


def normalize(path: str) -> str:
    path = re.sub(r"/\$\{[^}]*\}", "/{}", path)
    path = path.split("${")[0]
    path = re.sub(r"\{[^}]*\}", "{}", path)
    path = re.sub(r"\$\{?[A-Za-z_][\w]*\}?", "{}", path)  # shell 变量占位（如 ${port}）
    path = path.split("?")[0]
    return re.sub(r"/+", "/", path).rstrip("/") or "/"


def registered_paths() -> set[str]:
    data = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))
    return {normalize(str(route["path"])) for route in data["routes"]}


def deploy_paths() -> dict[str, set[str]]:
    found: dict[str, set[str]] = {}
    for path in sorted(DEPLOY.rglob("*")):
        if not path.is_file() or path.suffix.lower() not in SUFFIXES:
            continue
        where = str(path.relative_to(REPO_ROOT))
        for match in LITERAL.finditer(path.read_text(encoding="utf-8", errors="replace")):
            normalized = normalize(match.group(1))
            if normalized.rstrip("{}").endswith("/v1") or normalized.count("/") < 4:
                continue  # 裸前缀不是一次完整调用
            found.setdefault(normalized, set()).add(where)
    return found


class DeployRoutesGuardTest(unittest.TestCase):
    def test_every_deploy_path_is_registered(self):
        registered = registered_paths()
        unregistered = {
            path: where for path, where in deploy_paths().items() if path not in registered
        }
        rendered = "; ".join(
            f"{path} @ {', '.join(sorted(where)[:3])}"
            for path, where in sorted(unregistered.items())
        )
        self.assertEqual(unregistered, {}, f"部署资产调用了未登记路径：{rendered}")

    def test_scan_is_not_trivial(self):
        called = deploy_paths()
        self.assertIn(REQUIRED, called, "扫描未覆盖容器健康检查的探测路径")
        self.assertGreaterEqual(
            len(called), 1, "部署资产路径扫描面为空，判据可能恒真"
        )

    def test_fabricated_path_is_reported_unregistered(self):
        registered = registered_paths()
        self.assertNotIn("/api/server/v1/fabricated-probe", registered)
        self.assertEqual(
            normalize("/api/server/v1/fabricated-probe"), "/api/server/v1/fabricated-probe"
        )

    def test_normalization_handles_shell_variables_and_queries(self):
        # 路径字面量本身从 `/api/` 起算（基址拼接在前面的 shell 变量不计入）
        self.assertEqual(
            [normalize(m) for m in LITERAL.findall('curl "${base_url}/api/app/v1/conversations?cursor=x"')],
            ["/api/app/v1/conversations"],
        )
        self.assertEqual(normalize("/api/admin/v1/accounts/${id}/ban"), "/api/admin/v1/accounts/{}/ban")


if __name__ == "__main__":
    unittest.main()
