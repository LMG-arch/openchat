"""电脑端全链路实测缺陷修复守卫（D-A-529）。

覆盖在本地真实 JVM 服务端（openchat-server.jar）+ openchatctl + Web 控制台实测中坐实的 4 项问题：
1. openchatctl media upload --file 两步上传不得复用同一 X-Openchat-Idempotency-Key，
   否则真实服务端 WriteIdempotencyService 必然返回 OCH-4001；第二步必须由用户幂等键确定性派生，
   使得单次上传两步互异、重复重试两步各自仍幂等。
2. ModerationPage.vue 的 loadReports() 在捕获 OCH-2001 时不得先写 listError 再由 setToken('')
   静默清空提示；退回登录态后必须写入 loginNotice，与写操作 D-A-399 口径一致。
3. ServerSettingsPage.vue 必须标注真实落盘路径 db/openchat.sqlite3（而非不存在的 openchat.db），
   commands.py 帮助文案不得含错别字「被伕用时」。
4. docker-compose.yml 与 docs/deployment.md 的身份密钥生成命令必须使用 EC P-256
   （与 IdentityCert.loadKeyPair 严格一致，避免运维按文档生成 RSA 私钥启动即崩溃）。
"""

from __future__ import annotations

import io
import json
import os
import re
import tempfile
import threading
import unittest
from contextlib import redirect_stderr, redirect_stdout
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from unittest import mock

from openchatctl import bizcmd

REPO_ROOT = Path(__file__).resolve().parents[2]
MODERATION_PAGE = REPO_ROOT / "web" / "console" / "src" / "pages" / "ModerationPage.vue"
SETTINGS_PAGE = REPO_ROOT / "web" / "console" / "src" / "pages" / "ServerSettingsPage.vue"
COMMANDS_PY = REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "commands.py"
COMPOSE_YML = REPO_ROOT / "docker-compose.yml"
DEPLOYMENT_MD = REPO_ROOT / "docs" / "deployment.md"

MEDIA_ID = "0195a000-0000-7000-8000-0000000000aa"


class _IdempotencyCheckingServer:
    """模拟真实服务端 WriteIdempotencyService 的跨端点幂等键冲突检查。"""

    def __init__(self) -> None:
        self.requests: list[dict] = []
        self._seen: dict[str, tuple[str, bytes]] = {}
        parent = self

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(length) if length else b""
                headers = {k.lower(): v for k, v in self.headers.items()}
                idem = headers.get("x-openchat-idempotency-key", "")
                parent.requests.append({
                    "path": self.path,
                    "headers": headers,
                    "raw": raw,
                })
                if idem in parent._seen:
                    prev_path, prev_raw = parent._seen[idem]
                    if prev_path != self.path or prev_raw != raw:
                        payload = json.dumps({
                            "data": None,
                            "meta": {"request_id": "r-conflict", "api_version": "v1"},
                            "error": {
                                "code": "OCH-4001",
                                "message": "幂等键重用但请求参数不同",
                                "retryable": False,
                                "doc_url": "contracts/generated/docs/api/errors.md#och-4001",
                            },
                        }).encode("utf-8")
                        self.send_response(409)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(payload)))
                        self.end_headers()
                        self.wfile.write(payload)
                        return
                else:
                    parent._seen[idem] = (self.path, raw)

                payload = json.dumps({
                    "data": {"media_id": MEDIA_ID, "status": "available"},
                    "meta": {"request_id": "r-ok", "api_version": "v1"},
                    "error": None,
                }).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

            def log_message(self, fmt: str, *args) -> None:
                return

        self._httpd = HTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self._httpd.server_port}"
        self._thread = threading.Thread(target=self._httpd.serve_forever, daemon=True)
        self._thread.start()

    def close(self) -> None:
        self._httpd.shutdown()
        self._httpd.server_close()


class PcE2eFixesDa529Test(unittest.TestCase):

    def test_media_upload_two_step_uses_distinct_deterministic_idempotency_keys(self) -> None:
        server = _IdempotencyCheckingServer()
        try:
            with tempfile.TemporaryDirectory() as tmp:
                sample = Path(tmp) / "tiny.png"
                sample.write_bytes(b"PNG-BYTES-DA529")
                argv = [
                    "--server", server.url,
                    "--token-env", "OCH_TEST_DA529_TOK",
                    "--timeout", "10",
                    "--media-type", "image",
                    "--format", "png",
                    "--file", str(sample),
                    "--idempotency-key", "idem-da529-upload-1",
                    "--json",
                ]
                with mock.patch.dict(os.environ, {"OCH_TEST_DA529_TOK": "tok-da529"}):
                    buf_out, buf_err = io.StringIO(), io.StringIO()
                    with redirect_stdout(buf_out), redirect_stderr(buf_err):
                        rc1 = bizcmd.runner("media upload")(argv)
                    self.assertEqual(0, rc1, f"两步上传被幂等冲突拒绝: {buf_out.getvalue()} {buf_err.getvalue()}")
                    self.assertEqual(2, len(server.requests))

                    key_declare = server.requests[0]["headers"]["x-openchat-idempotency-key"]
                    key_content = server.requests[1]["headers"]["x-openchat-idempotency-key"]
                    self.assertEqual("idem-da529-upload-1", key_declare)
                    self.assertNotEqual(key_declare, key_content, "第二步必须派生独立幂等键，避免触发 OCH-4001")
                    self.assertTrue(key_content.strip(), "第二步幂等键不得为空")

                    # 同一命令以相同 --idempotency-key 重试：两步各自复用原键，服务端判定为合法幂等重放
                    buf_out2, buf_err2 = io.StringIO(), io.StringIO()
                    with redirect_stdout(buf_out2), redirect_stderr(buf_err2):
                        rc2 = bizcmd.runner("media upload")(argv)
                    self.assertEqual(0, rc2, f"同一幂等键重试应成功重放: {buf_out2.getvalue()} {buf_err2.getvalue()}")
                    self.assertEqual(4, len(server.requests))
                    self.assertEqual(key_declare, server.requests[2]["headers"]["x-openchat-idempotency-key"])
                    self.assertEqual(key_content, server.requests[3]["headers"]["x-openchat-idempotency-key"])
        finally:
            server.close()

    def test_moderation_load_reports_2001_sets_login_notice_after_logout(self) -> None:
        source = MODERATION_PAGE.read_text(encoding="utf-8")
        match = re.search(
            r"async function loadReports\([\s\S]*?\n\}",
            source,
        )
        self.assertIsNotNone(match, "ModerationPage.vue 必须定义 loadReports")
        body = match.group(0)
        # 在 catch 分支遇到 OCH-2001 时，必须 setToken('') 之后写入 loginNotice.value
        self.assertRegex(
            body,
            r"exc\.code\s*===\s*['\"]OCH-2001['\"][\s\S]*?setToken\(['\"]['\"]\)[\s\S]*?loginNotice\.value\s*=",
            "loadReports() 遇 OCH-2001 退回登录态后必须设置 loginNotice.value，禁止被 setToken('') 静默清空",
        )

    def test_server_settings_page_and_cli_help_accuracy(self) -> None:
        settings = SETTINGS_PAGE.read_text(encoding="utf-8")
        self.assertNotIn("openchat.db", settings, "ServerSettingsPage.vue 不应引用不存在的 openchat.db")
        self.assertIn("db/openchat.sqlite3", settings, "ServerSettingsPage.vue 应标明真实数据库路径 db/openchat.sqlite3")

        commands_src = COMMANDS_PY.read_text(encoding="utf-8")
        self.assertNotIn("被伕用时", commands_src, "commands.py 帮助文案不应含错别字「被伕用时」")
        self.assertIn("被引用时", commands_src)

    def test_deployment_docs_and_compose_use_ec_p256_identity_key(self) -> None:
        for path in (COMPOSE_YML, DEPLOYMENT_MD):
            content = path.read_text(encoding="utf-8")
            self.assertNotIn(
                "-algorithm RSA",
                content,
                f"{path.name} 不得指导运维生成 RSA 身份密钥（IdentityCert 仅接受 EC P-256）",
            )
            self.assertIn(
                "openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256",
                content,
                f"{path.name} 必须指导运维生成 EC P-256 身份密钥",
            )


if __name__ == "__main__":
    unittest.main()
