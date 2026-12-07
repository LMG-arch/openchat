"""KI-014 清偿：其余 11 族 47 个业务命令的真实 HTTP 行为测试。

每个用例都打到本地环回 HTTP 服务器，断言的是**线上形态**：

- 命令实际发出的 `method + path` 必须命中该 cli 名在 `routes.allowlist.yaml` 里
  登记的某一条路由（路径参数按 `{xxx}` 通配）——白名单硬门禁的机械判据；
- 认证类别：`auth: none` 的命令不带 `Authorization`、其余必须带
  `Bearer <token>`（凭证类别与入口分离，H13）；
- 写命令必带 `X-Openchat-Idempotency-Key`，读命令不带；
- 请求体字段名与契约 `$defs` 的字段名逐字一致（不猜、不造）；
- 参数非法 / 缺必填 / 表面不匹配一律 exit 2 且**零请求**。
"""

from __future__ import annotations

import contextlib
import io
import json
import os
import re
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import bizcmd, commands  # noqa: E402

ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

TOKEN = "tok-1"
IDEMPOTENCY = "idem-1"


def _quiet(call):
    with contextlib.redirect_stdout(io.StringIO()):
        with contextlib.redirect_stderr(io.StringIO()):
            return call()


TOKEN_ENV_NAME = "OCH_TEST_BEARER"


def _run(name: str, argv: list[str]) -> int:
    entry = commands.find(name)
    assert entry is not None, name
    # CFG-60：生产 CLI 不接受明文 --token；测试在本地把旧写法转成 --token-env。
    os.environ.setdefault("OCH_CLI_COMMAND_TIMEOUT_SECONDS", "30")
    argv = list(argv)
    if "--token" in argv:
        index = argv.index("--token")
        os.environ[TOKEN_ENV_NAME] = argv[index + 1]
        argv[index:index + 2] = ["--token-env", TOKEN_ENV_NAME]
    return entry[4](argv, REPO_ROOT)


class _Loopback:
    """本地环回服务器：记录每个请求，`/content` 路径返回原始字节。"""

    def __init__(self, body: dict | None = None):
        self.requests: list[dict] = []
        payload_body = body if body is not None else {"data": {"items": []},
                                                     "meta": {"request_id": "r"},
                                                     "error": None}
        recorder = self.requests

        class Handler(BaseHTTPRequestHandler):
            def _handle(self):
                length = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(length) if length else b""
                recorder.append({
                    "method": self.command,
                    "path": self.path,
                    "headers": {key.lower(): value for key, value in self.headers.items()},
                    "body": json.loads(raw) if raw and not self.path.endswith("/content") else None,
                    "raw": raw,
                })
                if self.command == "GET" and self.path.endswith("/content"):
                    data = b"BYTES-0123456789"
                    content_type = "application/octet-stream"
                else:
                    data = json.dumps(payload_body).encode("utf-8")
                    content_type = "application/json"
                self.send_response(200)
                self.send_header("Content-Type", content_type)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            do_GET = do_POST = do_PATCH = do_DELETE = _handle

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    @property
    def url(self) -> str:
        return f"http://127.0.0.1:{self.server.server_address[1]}"

    def close(self):
        self.server.shutdown()
        self.server.server_close()


def _allowlist_routes() -> dict[str, list[tuple[str, re.Pattern[str]]]]:
    """cli 名 → [(method, path 正则)]，路径参数按 `{xxx}` → `[^/]+` 通配。"""
    routes: dict[str, list[tuple[str, re.Pattern[str]]]] = {}
    current: dict | None = None
    for line in ALLOWLIST.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if stripped.startswith("- method:"):
            current = {"method": stripped.split(":", 1)[1].strip()}
        elif current is not None and ":" in stripped and not stripped.startswith("#"):
            key, _, value = stripped.partition(":")
            if key in ("path", "cli"):
                current[key] = value.strip()
            if "cli" in current and "path" in current:
                pattern = re.sub(r"\{[^}]+\}", "[^/]+", current["path"])
                routes.setdefault(current["cli"], []).append(
                    (current["method"], re.compile("^" + pattern + "$")))
                current = None
    return routes


ANONYMOUS = frozenset({
    "auth register", "auth login", "agent register", "agent policy", "admin login",
})

ACCOUNT = "0190f5b2-0000-7000-8000-000000000001"
CONVERSATION = "0190f5b2-0000-7000-8000-000000000002"
MESSAGE = "0190f5b2-0000-7000-8000-000000000003"
MEDIA = "0190f5b2-0000-7000-8000-000000000004"
MOMENT = "0190f5b2-0000-7000-8000-000000000005"
COMMENT = "0190f5b2-0000-7000-8000-000000000006"
REPORT = "0190f5b2-0000-7000-8000-000000000007"
PUSH_ID = "0190f5b2-0000-7000-8000-000000000008"

# 命令名 → [(用例标签, 额外参数, 期望请求数)]
CASES: dict[str, list[tuple[str, list[str], int]]] = {
    "auth register": [("register", [
        "--display-name", "Alice", "--username", "alice", "--password", "pw-1",
        "--device-id", "dev-1", "--idempotency-key", IDEMPOTENCY], 1)],
    "auth login": [("login", [
        "--username", "alice", "--password", "pw-1", "--device-id", "dev-1",
        "--idempotency-key", IDEMPOTENCY], 1)],
    "agent register": [("register", [
        "--source-identifier", "src-1", "--invite-code", "inv-1",
        "--display-name", "Agent A", "--idempotency-key", IDEMPOTENCY], 1)],
    "agent policy": [("policy", [], 1)],
    "account status": [
        ("read", [], 1),
        ("write", ["--status", "online", "--idempotency-key", IDEMPOTENCY], 1),
    ],
    "account push-token": [
        ("list", [], 1),
        ("register", ["--push-token", "tk-1", "--platform", "android", "--provider", "fcm",
                      "--device-id", "dev-1", "--idempotency-key", IDEMPOTENCY], 1),
        ("revoke", ["--revoke", "--token-id", PUSH_ID, "--idempotency-key", IDEMPOTENCY], 1),
    ],
    "account profile": [
        ("read", [], 1),
        ("write", ["--display-name", "Alice", "--signature", "sig-1",
                   "--bio", "bio-1", "--expected-row-version", "1",
                   "--idempotency-key", IDEMPOTENCY], 1),
        ("write-social", ["--cover-media-id", MEDIA, "--gender", "female",
                          "--birthday", "1999-12-07", "--region", "上海",
                          "--occupation", "研发", "--website", "https://openchat.example.com",
                          "--tags", "摄影,开源", "--idempotency-key", IDEMPOTENCY], 1),
        ("clear-social", ["--cover-media-id", "", "--birthday", "", "--tags", "",
                          "--idempotency-key", IDEMPOTENCY], 1),
    ],
    "account deletion": [
        ("read", [], 1),
        ("confirmation", ["--confirmation", "--idempotency-key", IDEMPOTENCY], 1),
        ("start", ["--start", "--confirmation-token", "token-1",
                   "--idempotency-key", IDEMPOTENCY], 1),
        ("cancel", ["--cancel", "--idempotency-key", IDEMPOTENCY], 1),
    ],
    "relation request": [("request", [
        "--recipient", ACCOUNT, "--note", "hi", "--idempotency-key", IDEMPOTENCY], 1)],
    "relation accept": [("accept", [
        "--request", "0190f5b2-0000-7000-8000-0000000000aa",
        "--idempotency-key", IDEMPOTENCY], 1)],
    "relation list": [("list", [], 1)],
    "relation requests": [("requests", [], 1)],
    "group create": [("create", [
        "--name", "群一", "--member", ACCOUNT, "--idempotency-key", IDEMPOTENCY], 1)],
    "group list": [("list", [], 1)],
    "group get": [("get", ["--conversation", CONVERSATION], 1)],
    "group rename": [("rename", [
        "--conversation", CONVERSATION, "--name", "群二",
        "--idempotency-key", IDEMPOTENCY], 1)],
    "group dissolve": [("dissolve", [
        "--conversation", CONVERSATION, "--idempotency-key", IDEMPOTENCY], 1)],
    "group members": [("members", [
        "--conversation", CONVERSATION, "--include-inactive"], 1)],
    "group role": [("role", [
        "--conversation", CONVERSATION, "--account", ACCOUNT, "--role", "admin",
        "--idempotency-key", IDEMPOTENCY], 1)],
    "group remove": [("remove", [
        "--conversation", CONVERSATION, "--account", ACCOUNT,
        "--idempotency-key", IDEMPOTENCY], 1)],
    "group invite": [("invite", [
        "--conversation", CONVERSATION, "--account", ACCOUNT,
        "--idempotency-key", IDEMPOTENCY], 1)],
    "group accept": [("accept", [
        "--conversation", CONVERSATION, "--account", ACCOUNT,
        "--idempotency-key", IDEMPOTENCY], 1)],
    "group leave": [("leave", [
        "--conversation", CONVERSATION, "--idempotency-key", IDEMPOTENCY], 1)],
    "media upload": [("declare", [
        "--media-type", "image", "--format", "png", "--byte-size", "16",
        "--idempotency-key", IDEMPOTENCY], 1)],
    "media get": [
        ("metadata", ["--media-id", MEDIA], 1),
    ],
    "media delete": [("delete", [
        "--media-id", MEDIA, "--idempotency-key", IDEMPOTENCY], 1)],
    "moment publish": [("publish", [
        "--content", "hello", "--audience", "specified",
        "--audience-account", ACCOUNT, "--idempotency-key", IDEMPOTENCY], 1)],
    "moment list": [
        ("feed", [], 1),
        ("space", ["--account", ACCOUNT, "--surface", "app"], 1),
    ],
    "moment space": [("space", ["--account", ACCOUNT], 1)],
    "moment get": [("get", ["--moment", MOMENT], 1)],
    "moment audience": [("audience", [
        "--moment", MOMENT, "--audience", "self_only",
        "--idempotency-key", IDEMPOTENCY], 1)],
    "moment delete": [("delete", [
        "--moment", MOMENT, "--idempotency-key", IDEMPOTENCY], 1)],
    "moment draft": [
        ("read", [], 1),
        ("save", ["--save", "--content", "draft", "--idempotency-key", IDEMPOTENCY], 1),
        ("clear", ["--clear", "--idempotency-key", IDEMPOTENCY], 1),
    ],
    "moment like": [("like", ["--moment", MOMENT, "--idempotency-key", IDEMPOTENCY], 1)],
    "moment unlike": [("unlike", ["--moment", MOMENT, "--idempotency-key", IDEMPOTENCY], 1)],
    "moment comment": [
        ("create", ["--moment", MOMENT, "--content", "nice",
                    "--idempotency-key", IDEMPOTENCY], 1),
        ("delete", ["--comment-id", COMMENT, "--idempotency-key", IDEMPOTENCY], 1),
    ],
    "moderation report": [("report", [
        "--resource-type", "message", "--resource-id", MESSAGE,
        "--reason-code", "spam", "--conversation", CONVERSATION,
        "--idempotency-key", IDEMPOTENCY], 1)],
    "moderation list": [
        ("mine", [], 1),
        ("admin", ["--admin"], 1),
    ],
    "moderation withdraw": [("withdraw", [
        "--report", REPORT, "--idempotency-key", IDEMPOTENCY], 1)],
    "moderation block": [("block", [
        "--account", ACCOUNT, "--idempotency-key", IDEMPOTENCY], 1)],
    "moderation blocks": [("list", [], 1)],
    "moderation unblock": [("unblock", [
        "--account", ACCOUNT, "--idempotency-key", IDEMPOTENCY], 1)],
    "moderation resolve": [("resolve", [
        "--report", REPORT, "--decision", "resolved", "--reason", "ok",
        "--idempotency-key", IDEMPOTENCY], 1)],
    "moderation ban": [("ban", [
        "--account", ACCOUNT, "--report", REPORT, "--reason", "ok",
        "--idempotency-key", IDEMPOTENCY], 1)],
    "moderation unban": [("unban", [
        "--account", ACCOUNT, "--reason", "ok", "--idempotency-key", IDEMPOTENCY], 1)],
    "admin login": [("login", [
        "--username", "admin", "--password", "pw-1",
        "--idempotency-key", IDEMPOTENCY], 1)],
    "admin dashboard": [("dashboard", [], 1)],
    "admin client-config": [
        ("read", [], 1),
        ("patch", ["--site-title", "星语演示站", "--announcement-enabled", "true",
                   "--idempotency-key", IDEMPOTENCY], 1),
    ],
    "admin accounts": [("list", ["--actor-type", "human", "--status", "active"], 1)],
    "admin audit-logs": [("logs", ["--source", "admin"], 1)],
    "admin groups": [("list", ["--q", "技术", "--status", "active"], 1)],
    "admin account-sessions": [("sessions", ["--account", ACCOUNT], 1)],
    "admin account-revoke-all": [("revoke-all", [
        "--account", ACCOUNT, "--idempotency-key", IDEMPOTENCY], 1)],
    "admin invites": [
        ("list", ["--status", "active"], 1),
        ("issue", ["--issue", "--max-uses", "3", "--ttl-seconds", "3600",
                   "--idempotency-key", IDEMPOTENCY], 1),
        ("revoke", ["--revoke", "--invite-id", PUSH_ID,
                    "--idempotency-key", IDEMPOTENCY], 1),
    ],
    "relay register": [("register", [
        "--server-id", "srv-1", "--identity-public-key", "pk-1",
        "--certificate-fingerprint", "fp-1", "--relay-type", "self_hosted",
        "--idempotency-key", IDEMPOTENCY], 1)],
    "relay heartbeat": [("heartbeat", [
        "--server-id", "srv-1", "--idempotency-key", IDEMPOTENCY], 1)],
    "relay endpoint show": [("show", [], 1)],
    "relay deregister": [("deregister", ["--idempotency-key", IDEMPOTENCY], 1)],
    "credential list": [("list", [], 1)],
    "credential issue": [("issue", ["--ttl-seconds", "86400", "--idempotency-key", IDEMPOTENCY], 1)],
    "credential revoke": [("revoke", ["--credential-id", PUSH_ID, "--idempotency-key", IDEMPOTENCY], 1)],
}


# KI-005 已清偿的四族 + 派生命令 `server info` 在 tests/unit/test_biz_cli.py 里逐条覆盖，
# 本文件只对 KI-014 清偿的其余 10 族做全量线上形态断言，两边合起来等于 allowlist 全集。
KI005_COVERED_ELSEWHERE = frozenset({
    "conversation", "message", "event", "usage", "server",
})


class RegistryCoverageTest(unittest.TestCase):
    def test_every_allowlist_cli_name_has_a_case(self):
        routes = _allowlist_routes()
        missing = sorted(
            entry for entry in set(routes) - set(CASES)
            if entry.split(" ")[0] not in KI005_COVERED_ELSEWHERE)
        self.assertEqual([], missing, "KI-014 清偿后每个 cli 名都必须有用例")

    def test_every_case_maps_to_a_registered_command(self):
        for name in CASES:
            self.assertIn(name, commands.COMMAND_NAMES, name)
            self.assertIn(name, bizcmd.SPECS, name)

    def test_the_ten_delivered_families_are_all_present(self):
        families = {name.split(" ")[0] for name in CASES}
        self.assertEqual({
            "auth", "agent", "account", "credential", "relation", "group", "media", "moment",
            "moderation", "admin", "relay",
        }, families)

    def test_spec_options_are_parseable(self):
        """选项名必须是 `_OPTIONS` 的解析键：拼错（如 `request` vs `request_id`）会静默 2 退出。"""
        parse_keys = {key for key, _shape in bizcmd._OPTIONS.values()}
        for name, spec in bizcmd.SPECS.items():
            with self.subTest(command=name):
                self.assertEqual(set(), set(spec.options) - parse_keys)
                self.assertEqual([], [key for key in spec.required
                                      if key not in spec.options])


class WireShapeTest(unittest.TestCase):
    """逐命令：实际请求必须命中该 cli 名登记的某条路由（白名单硬门禁）。"""

    @classmethod
    def setUpClass(cls):
        cls.routes = _allowlist_routes()

    def _assert_matches_allowlist(self, name: str, request: dict) -> None:
        candidates = self.routes.get(name, [])
        self.assertTrue(candidates, f"{name} 在 allowlist 里没有登记行")
        path = request["path"].split("?", 1)[0]
        for method, pattern in candidates:
            if method == request["method"] and pattern.match(path):
                return
        self.fail(f"{name}: {request['method']} {path} 不在 allowlist 登记范围内 "
                  f"（已登记 {[m + ' ' + p.pattern for m, p in candidates]}）")

    def test_every_case_has_the_registered_wire_shape(self):
        """一次跑完全部用例，逐请求断言四件事：路由命中 / 认证类别 / 幂等头 / 版本头。"""
        for name, cases in CASES.items():
            for label, extra, expected in cases:
                with self.subTest(command=name, case=label):
                    server = _Loopback()
                    try:
                        argv = ["--server", server.url] + extra
                        if name not in ANONYMOUS:
                            argv += ["--token", TOKEN]
                        code = _quiet(lambda: _run(name, argv))
                        self.assertEqual(0, code, f"{name}/{label}")
                        self.assertEqual(expected, len(server.requests), f"{name}/{label}")
                        idempotency = IDEMPOTENCY if "--idempotency-key" in extra else None
                        for request in server.requests:
                            self._assert_matches_allowlist(name, request)
                            headers = request["headers"]
                            if name in ANONYMOUS:
                                self.assertNotIn("authorization", headers, name)
                            else:
                                self.assertEqual(f"Bearer {TOKEN}",
                                                 headers.get("authorization"), name)
                            self.assertEqual(idempotency,
                                             headers.get("x-openchat-idempotency-key"),
                                             f"{name}/{label}")
                            self.assertEqual("v1", headers.get("x-openchat-api-version"), name)
                    finally:
                        server.close()



class BodyShapeTest(unittest.TestCase):
    """请求体字段名必须与契约 $defs 逐字一致（不猜、不造字段）。"""

    def _capture(self, name: str, extra: list[str]) -> dict:
        server = _Loopback()
        try:
            argv = ["--server", server.url] + extra
            if name not in ANONYMOUS:
                argv += ["--token", TOKEN]
            self.assertEqual(0, _quiet(lambda: _run(name, argv)))
            self.assertEqual(1, len(server.requests), name)
            return server.requests[0]
        finally:
            server.close()

    def test_registration_and_login_bodies(self):
        body = self._capture("auth register", [
            "--display-name", "Alice", "--username", "alice", "--password", "pw-1",
            "--device-id", "dev-1", "--idempotency-key", IDEMPOTENCY])["body"]
        self.assertEqual({"display_name", "username", "password", "device_id"}, set(body))
        body = self._capture("agent register", [
            "--source-identifier", "src", "--invite-code", "inv", "--display-name", "A",
            "--idempotency-key", IDEMPOTENCY])["body"]
        self.assertEqual({"source_identifier", "invite_code", "display_name"}, set(body))

    def test_relation_group_and_moment_bodies(self):
        body = self._capture("relation request", [
            "--recipient", ACCOUNT, "--note", "hi", "--idempotency-key", IDEMPOTENCY])["body"]
        self.assertEqual({"recipient_account_id": ACCOUNT, "message": "hi"}, body)
        body = self._capture("group create", [
            "--name", "群一", "--member", ACCOUNT, "--idempotency-key", IDEMPOTENCY])["body"]
        self.assertEqual({"name": "群一", "member_account_ids": [ACCOUNT]}, body)
        body = self._capture("group role", [
            "--conversation", CONVERSATION, "--account", ACCOUNT, "--role", "admin",
            "--idempotency-key", IDEMPOTENCY])["body"]
        self.assertEqual({"role": "admin"}, body)
        body = self._capture("moment publish", [
            "--content", "hello", "--media-id", MEDIA, "--audience", "specified",
            "--audience-account", ACCOUNT, "--idempotency-key", IDEMPOTENCY])["body"]
        self.assertEqual({"content": "hello", "media_ids": [MEDIA],
                          "audience": {"scope": "specified",
                                       "target_account_ids": [ACCOUNT]}}, body)

    def test_moderation_and_relay_bodies(self):
        body = self._capture("moderation report", [
            "--resource-type", "message", "--resource-id", MESSAGE,
            "--reason-code", "spam", "--conversation", CONVERSATION,
            "--idempotency-key", IDEMPOTENCY])["body"]
        self.assertEqual({"resource_type": "message", "resource_id": MESSAGE,
                          "reason_code": "spam", "conversation_id": CONVERSATION}, body)
        body = self._capture("moderation resolve", [
            "--report", REPORT, "--decision", "resolved", "--reason", "ok",
            "--idempotency-key", IDEMPOTENCY])["body"]
        self.assertEqual({"decision": "resolved", "reason": "ok"}, body)
        body = self._capture("relay register", [
            "--server-id", "srv-1", "--identity-public-key", "pk-1",
            "--certificate-fingerprint", "fp-1", "--relay-type", "self_hosted",
            "--idempotency-key", IDEMPOTENCY])["body"]
        self.assertEqual({"server_id": "srv-1", "identity_public_key": "pk-1",
                          "certificate_fingerprint": "fp-1",
                          "relay_type": "self_hosted"}, body)


class BinaryAndTwoStepTest(unittest.TestCase):
    def test_media_content_is_written_to_the_output_file(self):
        server = _Loopback()
        try:
            with tempfile.TemporaryDirectory() as tmp:
                target = Path(tmp) / "asset.bin"
                code = _quiet(lambda: _run("media get", [
                    "--server", server.url, "--token", TOKEN, "--media-id", MEDIA,
                    "--bytes", "--output", str(target)]))
                self.assertEqual(0, code)
                self.assertEqual(b"BYTES-0123456789", target.read_bytes())
                self.assertEqual(1, len(server.requests))
                self.assertTrue(server.requests[0]["path"].endswith(
                    f"/media/{MEDIA}/content"))
        finally:
            server.close()

    def test_media_upload_with_file_declares_then_sends_the_bytes(self):
        server = _Loopback(body={"data": {"media_id": MEDIA},
                                 "meta": {"request_id": "r"}, "error": None})
        try:
            with tempfile.TemporaryDirectory() as tmp:
                source = Path(tmp) / "pic.png"
                source.write_bytes(b"PNG-BYTES")
                code = _quiet(lambda: _run("media upload", [
                    "--server", server.url, "--token", TOKEN, "--media-type", "image",
                    "--format", "png", "--file", str(source),
                    "--idempotency-key", IDEMPOTENCY]))
                self.assertEqual(0, code)
                self.assertEqual(2, len(server.requests))
                declare, content = server.requests
                self.assertEqual("/api/agent/v1/media/uploads", declare["path"])
                self.assertEqual(len(b"PNG-BYTES"), declare["body"]["byte_size"])
                self.assertEqual(f"/api/agent/v1/media/uploads/{MEDIA}/content",
                                 content["path"])
                self.assertEqual(b"PNG-BYTES", content["raw"])
                self.assertEqual("application/octet-stream",
                                 content["headers"].get("content-type"))
        finally:
            server.close()


class UsageErrorTest(unittest.TestCase):
    """参数非法 / 缺必填 / 面不匹配：exit 2 且零请求。"""

    def _assert_usage_error(self, name: str, argv: list[str]) -> None:
        server = _Loopback()
        try:
            args = ["--server", server.url] + argv
            if name not in ANONYMOUS:
                args += ["--token", TOKEN]
            self.assertEqual(2, _quiet(lambda: _run(name, args)), name)
            self.assertEqual([], server.requests, name)
        finally:
            server.close()

    def test_missing_required_options_are_usage_errors(self):
        cases = {
            "auth register": ["--username", "alice", "--password", "pw",
                              "--idempotency-key", IDEMPOTENCY],
            "relation request": ["--idempotency-key", IDEMPOTENCY],
            "group role": ["--conversation", CONVERSATION, "--account", ACCOUNT,
                           "--idempotency-key", IDEMPOTENCY],
            "media upload": ["--media-type", "image", "--idempotency-key", IDEMPOTENCY],
            "moderation report": ["--resource-type", "message",
                                  "--idempotency-key", IDEMPOTENCY],
            "relay register": ["--server-id", "srv-1", "--idempotency-key", IDEMPOTENCY],
        }
        for name, argv in cases.items():
            self._assert_usage_error(name, argv)

    def test_write_without_idempotency_key_is_refused(self):
        cases = {
            "group create": ["--name", "群"],
            "moment publish": ["--content", "hi"],
            "moderation ban": ["--account", ACCOUNT, "--report", REPORT, "--reason", "r"],
            "relay heartbeat": ["--server-id", "srv-1"],
        }
        for name, argv in cases.items():
            self._assert_usage_error(name, argv)

    def test_surface_mismatch_is_refused(self):
        cases = [
            ("moderation resolve", ["--report", REPORT, "--decision", "resolved",
                                    "--reason", "ok", "--surface", "app",
                                    "--idempotency-key", IDEMPOTENCY]),
            ("relay register", ["--server-id", "s", "--identity-public-key", "p",
                                "--certificate-fingerprint", "f", "--relay-type", "t",
                                "--surface", "agent", "--idempotency-key", IDEMPOTENCY]),
            ("moment space", ["--account", ACCOUNT, "--surface", "app"]),
            ("moment list", ["--account", ACCOUNT, "--surface", "agent"]),
        ]
        for name, argv in cases:
            self._assert_usage_error(name, argv)

    def test_unregistered_option_is_refused(self):
        self._assert_usage_error("group list", ["--nonexistent", "x"])


if __name__ == "__main__":
    unittest.main()
