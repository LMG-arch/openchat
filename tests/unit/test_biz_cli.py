"""Unit tests for the openchatctl business command families (T-P2-09 / KI-005).

Real HTTP loopback: a local ThreadingHTTPServer records method / path / headers /
body and answers with the contract unified envelope. Every assertion is about
the wire form the CLI produces — authorization, version header, idempotency
header, query encoding, path encoding — plus the exit-code contract (manual 6.4)
and the command ↔ allowlist `cli:` cross-check.
"""

from __future__ import annotations

import contextlib
import io
import json
import os
import sys
import threading
import unittest
from unittest import mock
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import bizcmd, ck_checks, commands  # noqa: E402

ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

BUSINESS_COMMANDS = (
    "conversation list",
    "conversation history",
    "conversation send",
    "conversation read",
    "conversation sync",
    "message send",
    "message recall",
    "message delete",
    "message search",
    "event subscribe",
    "event deliveries",
    "event replay",
    "usage query",
)


def _quiet(call):
    with contextlib.redirect_stdout(io.StringIO()):
        with contextlib.redirect_stderr(io.StringIO()):
            return call()


TOKEN_ENV_NAME = "OCH_TEST_BEARER"


def _run(name: str, argv: list[str]) -> int:
    # CFG-60：生产 CLI 只接受环境变量名（不接受明文 --token）。测试把旧的
    # `--token <值>` 转成「设置测试环境变量 + --token-env」，以便逐条断言
    # 真实线上行为（Authorization 头、幂等键、退出码）而不在命令行出现明文。
    # CFG-61：生产 CLI 要求显式超时；测试统一给一个 30 秒默认值（专项用例另行覆盖）。
    os.environ.setdefault("OCH_CLI_COMMAND_TIMEOUT_SECONDS", "30")
    argv = list(argv)
    if "--token" in argv:
        index = argv.index("--token")
        os.environ[TOKEN_ENV_NAME] = argv[index + 1]
        argv[index:index + 2] = ["--token-env", TOKEN_ENV_NAME]
    return commands.find(name)[4](argv, REPO_ROOT)


def _ok_envelope(data: dict | None = None) -> dict:
    return {
        "data": data if data is not None else {"items": []},
        "meta": {"request_id": "req-1", "api_version": "v1"},
        "error": None,
    }


def _error_envelope(code: str = "OCH-3001") -> dict:
    return {
        "data": None,
        "meta": {"request_id": "req-2", "api_version": "v1"},
        "error": {"code": code, "message": "无权访问该资源", "details": None,
                  "retryable": False, "doc_url": "contracts/generated/docs/api/errors.md#och-3001"},
    }


class _Loopback:
    """Local HTTP server answering one canned response and recording requests."""

    def __init__(self, status: int = 200, body: dict | str | None = None):
        self.requests: list[dict] = []
        payload_body = body if body is not None else _ok_envelope()
        status_code = status
        recorder = self.requests

        class Handler(BaseHTTPRequestHandler):
            def _handle(self):  # noqa: PLR0915 - trivial handler
                length = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(length) if length else b""
                recorder.append({
                    "method": self.command,
                    "path": self.path,
                    "headers": {key.lower(): value for key, value in self.headers.items()},
                    "body": json.loads(raw) if raw else None,
                })
                payload = payload_body if isinstance(payload_body, str) else json.dumps(payload_body)
                data = payload.encode("utf-8")
                self.send_response(status_code)
                self.send_header("Content-Type", "application/json")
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


def _allowlist_entries(path: Path) -> list[dict]:
    """极小 allowlist 解析（只取本测试关心的五列；仓库无 PyYAML 依赖）。"""
    entries: list[dict] = []
    current: dict | None = None
    for line in path.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if stripped.startswith("- method:"):
            current = {"method": stripped.split(":", 1)[1].strip()}
            entries.append(current)
        elif current is not None and ":" in stripped and not stripped.startswith("#"):
            key, _, value = stripped.partition(":")
            if key in ("path", "surface", "cli", "auth", "fg", "ct"):
                current[key] = value.strip()
    return [entry for entry in entries if "cli" in entry]


class RegistryWiringTest(unittest.TestCase):
    def test_every_business_command_is_registered_with_references(self):
        for name in BUSINESS_COMMANDS:
            self.assertIn(name, commands.COMMAND_NAMES, name)
            entry = commands.find(name)
            self.assertIn("FG-", entry[3], name)
            self.assertIn("CT-", entry[3], name)
            self.assertTrue(callable(entry[4]), name)

    def test_allowlist_cli_names_for_the_four_families_are_all_implemented(self):
        families = {"conversation", "message", "event", "usage"}
        entries = _allowlist_entries(ALLOWLIST)
        self.assertTrue(entries)
        covered = {
            entry["cli"] for entry in entries
            if entry["cli"].split(" ")[0] in families
        }
        self.assertEqual(set(BUSINESS_COMMANDS), covered)
        for name in covered:
            self.assertIn(name, commands.COMMAND_NAMES, name)

    def test_dual_surface_families_follow_the_allowlist_surfaces(self):
        entries = _allowlist_entries(ALLOWLIST)
        for name in ("conversation list", "message send"):
            surfaces = {entry["surface"] for entry in entries if entry["cli"] == name}
            self.assertEqual({"app", "agent"}, surfaces, name)
        for name in ("event subscribe", "usage query"):
            surfaces = {entry["surface"] for entry in entries if entry["cli"] == name}
            self.assertEqual({"agent"}, surfaces, name)


class ConversationCommandsTest(unittest.TestCase):
    def test_list_sends_authenticated_get_with_paging(self):
        server = _Loopback()
        try:
            self.assertEqual(0, _quiet(lambda: _run("conversation list", [
                "--server", server.url, "--token", "tok-1",
                "--cursor", "c1", "--limit", "20"])))
            request = server.requests[0]
            self.assertEqual("GET", request["method"])
            self.assertEqual("/api/agent/v1/conversations?cursor=c1&limit=20", request["path"])
            self.assertEqual("Bearer tok-1", request["headers"]["authorization"])
            self.assertEqual("v1", request["headers"]["x-openchat-api-version"])
            self.assertNotIn("x-openchat-idempotency-key", request["headers"])
        finally:
            server.close()

    def test_app_surface_selects_the_app_prefix(self):
        server = _Loopback()
        try:
            self.assertEqual(0, _quiet(lambda: _run("conversation list", [
                "--server", server.url, "--token", "tok-1", "--surface", "app"])))
            self.assertEqual("/api/app/v1/conversations", server.requests[0]["path"])
        finally:
            server.close()

    def test_history_encodes_conversation_id_and_queries(self):
        server = _Loopback(body=_ok_envelope({"items": [], "read_position": {"last_read_seq": 0},
                                              "unread_count": 0}))
        try:
            self.assertEqual(0, _quiet(lambda: _run("conversation history", [
                "--server", server.url, "--token", "tok-1", "--surface", "app",
                "--conversation", "c/1 x", "--limit", "5"])))
            self.assertEqual(
                "/api/app/v1/conversations/c%2F1%20x/messages?limit=5",
                server.requests[0]["path"])
        finally:
            server.close()

    def test_send_posts_body_with_idempotency_header(self):
        server = _Loopback()
        try:
            self.assertEqual(0, _quiet(lambda: _run("conversation send", [
                "--server", server.url, "--token", "tok-1", "--conversation", "conv-1",
                "--text", "你好", "--idempotency-key", "key-1"])))
            request = server.requests[0]
            self.assertEqual("POST", request["method"])
            self.assertEqual("/api/agent/v1/conversations/conv-1/messages", request["path"])
            self.assertEqual({"content": "你好"}, request["body"])
            self.assertEqual("key-1", request["headers"]["x-openchat-idempotency-key"])
            self.assertEqual("application/json", request["headers"]["content-type"])
        finally:
            server.close()

    def test_send_requires_exactly_one_of_text_media_forward_and_never_calls_the_server(self):
        for argv in (
            ["--conversation", "c1", "--idempotency-key", "k"],
            ["--conversation", "c1", "--text", "x", "--media", "m1", "--idempotency-key", "k"],
        ):
            server = _Loopback()
            try:
                self.assertEqual(2, _quiet(lambda: _run(
                    "conversation send", ["--server", server.url, "--token", "t"] + argv)))
                self.assertEqual([], server.requests)
            finally:
                server.close()

    def test_write_command_without_idempotency_key_is_usage_error(self):
        server = _Loopback()
        try:
            self.assertEqual(2, _quiet(lambda: _run("conversation send", [
                "--server", server.url, "--token", "t", "--conversation", "c1", "--text", "x"])))
            self.assertEqual([], server.requests)
        finally:
            server.close()

    def test_read_patches_last_read_seq_and_sync_pages(self):
        server = _Loopback()
        try:
            self.assertEqual(0, _quiet(lambda: _run("conversation read", [
                "--server", server.url, "--token", "t", "--conversation", "c1",
                "--seq", "12", "--idempotency-key", "k"])))
            read_request = server.requests[0]
            self.assertEqual("PATCH", read_request["method"])
            self.assertEqual("/api/agent/v1/conversations/c1/read_position", read_request["path"])
            self.assertEqual({"last_read_seq": 12}, read_request["body"])

            self.assertEqual(0, _quiet(lambda: _run("conversation sync", [
                "--server", server.url, "--token", "t", "--cursor", "s9"])))
            self.assertEqual("/api/agent/v1/sync?cursor=s9", server.requests[1]["path"])
        finally:
            server.close()


class MessageCommandsTest(unittest.TestCase):
    def test_send_carries_recipient_and_quote(self):
        server = _Loopback()
        try:
            self.assertEqual(0, _quiet(lambda: _run("message send", [
                "--server", server.url, "--token", "t", "--to", "acct-2",
                "--text", "hi", "--quoted", "m0", "--idempotency-key", "k"])))
            request = server.requests[0]
            self.assertEqual("/api/agent/v1/messages", request["path"])
            self.assertEqual({"to_account_id": "acct-2", "content": "hi",
                              "quoted_message_id": "m0"}, request["body"])
            self.assertEqual("k", request["headers"]["x-openchat-idempotency-key"])
        finally:
            server.close()

    def test_recall_and_self_view_delete_use_distinct_paths(self):
        server = _Loopback()
        try:
            self.assertEqual(0, _quiet(lambda: _run("message recall", [
                "--server", server.url, "--token", "t", "--message", "m1",
                "--idempotency-key", "k"])))
            self.assertEqual(0, _quiet(lambda: _run("message delete", [
                "--server", server.url, "--token", "t", "--message", "m1",
                "--idempotency-key", "k"])))
            self.assertEqual(("DELETE", "/api/agent/v1/messages/m1"),
                             (server.requests[0]["method"], server.requests[0]["path"]))
            self.assertEqual("/api/agent/v1/messages/m1/self_view", server.requests[1]["path"])
        finally:
            server.close()

    def test_search_requires_query_and_encodes_it(self):
        server = _Loopback()
        try:
            self.assertEqual(2, _quiet(lambda: _run("message search", [
                "--server", server.url, "--token", "t"])))
            self.assertEqual([], server.requests)
            self.assertEqual(0, _quiet(lambda: _run("message search", [
                "--server", server.url, "--token", "t", "--q", "星 语", "--limit", "3"])))
            self.assertEqual("/api/agent/v1/messages/search?q=%E6%98%9F+%E8%AF%AD&limit=3",
                             server.requests[0]["path"])
        finally:
            server.close()


class EventAndUsageCommandsTest(unittest.TestCase):
    def test_subscribe_lists_without_url_and_creates_with_url(self):
        server = _Loopback()
        try:
            self.assertEqual(0, _quiet(lambda: _run("event subscribe", [
                "--server", server.url, "--token", "t"])))
            self.assertEqual("GET", server.requests[0]["method"])
            self.assertEqual("/api/agent/v1/webhooks/subscriptions", server.requests[0]["path"])

            self.assertEqual(0, _quiet(lambda: _run("event subscribe", [
                "--server", server.url, "--token", "t", "--url", "https://bot.example/hook",
                "--event-type", "message.created", "--event-type", "relation.request_created",
                "--idempotency-key", "k"])))
            created = server.requests[1]
            self.assertEqual("POST", created["method"])
            self.assertEqual({"url": "https://bot.example/hook",
                              "event_types": ["message.created", "relation.request_created"]},
                             created["body"])
            self.assertEqual("k", created["headers"]["x-openchat-idempotency-key"])
        finally:
            server.close()

    def test_subscribe_creation_still_requires_an_idempotency_key(self):
        server = _Loopback()
        try:
            self.assertEqual(2, _quiet(lambda: _run("event subscribe", [
                "--server", server.url, "--token", "t", "--url", "https://bot.example/hook"])))
            self.assertEqual([], server.requests)
        finally:
            server.close()

    def test_event_and_usage_commands_refuse_the_app_surface(self):
        for name, extra in (("event subscribe", []), ("event deliveries", []),
                            ("event replay", ["--event", "e1"]), ("usage query", [])):
            server = _Loopback()
            try:
                self.assertEqual(2, _quiet(lambda: _run(name, [
                    "--server", server.url, "--token", "t", "--surface", "app"] + extra)))
                self.assertEqual([], server.requests, name)
            finally:
                server.close()

    def test_deliveries_replay_and_usage_hit_registered_routes(self):
        server = _Loopback()
        try:
            self.assertEqual(0, _quiet(lambda: _run("event deliveries", [
                "--server", server.url, "--token", "t", "--cursor", "s1"])))
            self.assertEqual(0, _quiet(lambda: _run("event replay", [
                "--server", server.url, "--token", "t", "--event", "ev-1",
                "--idempotency-key", "k"])))
            self.assertEqual(0, _quiet(lambda: _run("usage query", [
                "--server", server.url, "--token", "t", "--limit", "10"])))
            paths = [(request["method"], request["path"]) for request in server.requests]
            self.assertEqual([
                ("GET", "/api/agent/v1/webhooks/deliveries?cursor=s1"),
                ("POST", "/api/agent/v1/webhooks/deliveries/ev-1/replay"),
                ("GET", "/api/agent/v1/usage?limit=10"),
            ], paths)
            self.assertEqual("k", server.requests[1]["headers"]["x-openchat-idempotency-key"])
        finally:
            server.close()


class ExitCodeAndOutputTest(unittest.TestCase):
    def test_registered_error_envelope_is_exit_1_with_code_and_doc_url(self):
        server = _Loopback(403, _error_envelope())
        try:
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(1, _run("usage query", [
                    "--server", server.url, "--token", "t"]))
            self.assertIn("OCH-3001", out.getvalue())
            self.assertIn("doc_url", out.getvalue())
        finally:
            server.close()

    def test_json_mode_prints_the_raw_envelope(self):
        envelope = _ok_envelope({"items": [{"conversation_id": "c1"}]})
        server = _Loopback(200, envelope)
        try:
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(0, _run("conversation list", [
                    "--server", server.url, "--token", "t", "--json"]))
            self.assertEqual(envelope, json.loads(out.getvalue()))
        finally:
            server.close()

    def test_human_mode_lists_items(self):
        server = _Loopback(200, _ok_envelope({"items": [
            {"conversation_id": "c1", "unread_count": 2}]}))
        try:
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(0, _run("conversation list", [
                    "--server", server.url, "--token", "t"]))
            text = out.getvalue()
            self.assertIn("conversation_id=c1", text)
            self.assertIn("request_id: req-1", text)
        finally:
            server.close()

    def test_unreachable_and_malformed_responses_are_exit_5(self):
        server = _Loopback()
        url = server.url
        server.close()
        self.assertEqual(5, _quiet(lambda: _run("conversation list", [
            "--server", url, "--token", "t"])))
        malformed = _Loopback(200, "not-json-at-all")
        try:
            self.assertEqual(5, _quiet(lambda: _run("conversation list", [
                "--server", malformed.url, "--token", "t"])))
        finally:
            malformed.close()

    def test_usage_errors_never_reach_the_server(self):
        server = _Loopback()
        try:
            cases = [
                # 未登记选项 / 本命令不接受的选项
                ["--server", server.url, "--token", "t", "--bogus"],
                ["--server", server.url, "--token", "t", "--text", "x"],
                # 缺 server / token / URL 形态不合法
                ["--token", "t"],
                ["--server", server.url],
                ["--server", "example.internal", "--token", "t"],
                # 取值校验
                ["--server", server.url, "--token", "t", "--limit", "0"],
                ["--server", server.url, "--token", "t", "--timeout", "0"],
                ["--server", server.url, "--token", "t", "--surface", "web"],
            ]
            for argv in cases:
                self.assertEqual(2, _quiet(lambda: _run("message recall", argv)), argv)
            self.assertEqual([], server.requests)
        finally:
            server.close()

    def test_every_spec_is_reachable_from_the_registry(self):
        self.assertEqual(set(bizcmd.SPECS), set(commands.COMMAND_NAMES) & set(bizcmd.SPECS))
        self.assertTrue(set(BUSINESS_COMMANDS) <= set(bizcmd.SPECS))
        for name, spec in bizcmd.SPECS.items():
            self.assertEqual(name, spec.name)
            self.assertIn(spec.surface, ("agent", "app", "both", "admin", "relay"), name)
            self.assertTrue(spec.options, name)


class CliWiringCheckTest(unittest.TestCase):
    """CK-10「接口有命令、命令有接口、无孤儿命令」的机械判据（手册 6.10 / 6.11）。"""

    @staticmethod
    def _baseline(*extra: str) -> set[str]:
        """全量已注册命令名 + 探针，隔离掉孤儿判定对单点探针的干扰。"""
        return set(commands.COMMAND_NAMES) | set(extra)

    def test_delivered_family_without_implementation_is_a_failure(self):
        pending, problems = ck_checks.check_cli_wiring(
            self._baseline("conversation unsupported_subcommand"))
        self.assertEqual(set(), pending)
        self.assertEqual(1, len(problems))
        self.assertIn("接口有命令但命令未实现", problems[0])
        self.assertIn("conversation unsupported_subcommand", problems[0])

    def test_pending_families_are_reported_not_failed(self):
        # CHG-031 后 credential 族也已清偿实现，所有已登记族均已交付；
        # 仍通过 patch 验证「待实现族报告而非失败」语义未被破坏
        from unittest import mock
        with mock.patch.object(ck_checks, "PENDING_CLI_FAMILIES", frozenset({"future_family"})):
            pending, problems = ck_checks.check_cli_wiring(
                self._baseline("future_family probe"))
        self.assertEqual({"future_family probe"}, pending)
        self.assertEqual([], problems)
        self.assertNotIn("group", ck_checks.PENDING_CLI_FAMILIES)
        self.assertNotIn("moment", ck_checks.PENDING_CLI_FAMILIES)
        self.assertNotIn("credential", ck_checks.PENDING_CLI_FAMILIES)

    def test_unknown_family_is_a_failure_not_silently_ignored(self):
        pending, problems = ck_checks.check_cli_wiring(self._baseline("teleport beam"))
        self.assertEqual(set(), pending)
        self.assertEqual(1, len(problems))
        self.assertIn("未登记的命令族", problems[0])

    def test_orphan_registered_command_is_a_failure(self):
        # 只登记 server info：已实现的四族命令都成了孤儿；server health 是派生命令不算
        pending, problems = ck_checks.check_cli_wiring({"server info"})
        self.assertEqual(set(), pending)
        orphans = [problem for problem in problems if "孤儿命令" in problem]
        self.assertTrue(orphans)
        self.assertFalse([p for p in orphans if "server health" in p])

    def test_real_repository_is_consistent(self):
        entries = _allowlist_entries(ALLOWLIST)
        pending, problems = ck_checks.check_cli_wiring(
            {entry["cli"] for entry in entries if entry.get("cli")})
        self.assertEqual([], problems)
        # KI-014 清偿口径：allowlist 里每条 cli 名都必须有真实命令（双向核对，无孤儿）
        self.assertEqual(set(), pending, "allowlist 里的命令名必须全部有实现")
        cli_names = {entry["cli"] for entry in entries if entry.get("cli")}
        self.assertTrue(cli_names)
        self.assertEqual(set(), cli_names - set(commands.COMMAND_NAMES))
        for name in pending:
            self.assertIn(name.split(" ")[0], ck_checks.PENDING_CLI_FAMILIES, name)


class DefaultServerUrlTest(unittest.TestCase):
    """CFG-59 `OCH_CLI_DEFAULT_SERVER_URL`（KI-018 / D-A-229）。"""

    def test_env_supplies_server_when_flag_omitted(self):
        server = _Loopback()
        try:
            with mock.patch.dict(os.environ, {"OCH_CLI_DEFAULT_SERVER_URL": server.url}):
                self.assertEqual(0, _quiet(lambda: _run(
                    "conversation list", ["--token", "tok-1"])))
            self.assertEqual("/api/agent/v1/conversations", server.requests[0]["path"])
        finally:
            server.close()

    def test_explicit_flag_wins_over_env(self):
        server = _Loopback()
        try:
            with mock.patch.dict(os.environ,
                                 {"OCH_CLI_DEFAULT_SERVER_URL": "https://ignored.invalid"}):
                self.assertEqual(0, _quiet(lambda: _run(
                    "conversation list", ["--server", server.url, "--token", "t"])))
            self.assertEqual(1, len(server.requests))
            self.assertEqual("/api/agent/v1/conversations", server.requests[0]["path"])
        finally:
            server.close()

    def test_invalid_env_url_names_the_variable(self):
        with mock.patch.dict(os.environ, {"OCH_CLI_DEFAULT_SERVER_URL": "ftp://bad"}):
            stderr = io.StringIO()
            with contextlib.redirect_stderr(stderr):
                code = _run("conversation list", ["--token", "t"])
        self.assertEqual(2, code)
        self.assertIn("OCH_CLI_DEFAULT_SERVER_URL", stderr.getvalue())

    def test_empty_env_still_requires_explicit_flag(self):
        with mock.patch.dict(os.environ, {"OCH_CLI_DEFAULT_SERVER_URL": ""}):
            stderr = io.StringIO()
            with contextlib.redirect_stderr(stderr):
                code = _run("conversation list", ["--token", "t"])
        self.assertEqual(2, code)
        self.assertIn("--server", stderr.getvalue())


class TokenEnvTest(unittest.TestCase):
    """CFG-60 `OCH_CLI_TOKEN_ENV`：凭证只经环境变量，命令行不得出现明文。"""

    @staticmethod
    def _call(argv: list[str]) -> int:
        os.environ.setdefault("OCH_CLI_COMMAND_TIMEOUT_SECONDS", "30")
        return commands.find("conversation list")[4](argv, REPO_ROOT)

    def test_plaintext_token_is_rejected(self):
        stderr = io.StringIO()
        with contextlib.redirect_stderr(stderr):
            code = self._call(["--server", "http://127.0.0.1:1", "--token", "secret"])
        self.assertEqual(2, code)
        self.assertIn("--token-env", stderr.getvalue())
        self.assertNotIn("secret", stderr.getvalue())

    def test_token_env_reads_the_named_variable(self):
        server = _Loopback()
        try:
            with mock.patch.dict(os.environ, {"MY_BEARER": "tok-9"}):
                self.assertEqual(0, _quiet(lambda: self._call(
                    ["--server", server.url, "--token-env", "MY_BEARER"])))
            self.assertEqual("Bearer tok-9", server.requests[0]["headers"]["authorization"])
        finally:
            server.close()

    def test_cfg60_supplies_the_variable_name_by_default(self):
        server = _Loopback()
        try:
            with mock.patch.dict(os.environ,
                                 {"OCH_CLI_TOKEN_ENV": "DEFAULT_BEARER",
                                  "DEFAULT_BEARER": "tok-d"}):
                self.assertEqual(0, _quiet(lambda: self._call(["--server", server.url])))
            self.assertEqual("Bearer tok-d", server.requests[0]["headers"]["authorization"])
        finally:
            server.close()

    def test_missing_referenced_variable_fails_naming_it(self):
        stderr = io.StringIO()
        with mock.patch.dict(os.environ, {"OCH_CLI_TOKEN_ENV": ""}):
            with contextlib.redirect_stderr(stderr):
                code = self._call(["--server", "http://127.0.0.1:1", "--token-env", "NOPE_VAR"])
        self.assertEqual(2, code)
        self.assertIn("NOPE_VAR", stderr.getvalue())


class TimeoutConfigTest(unittest.TestCase):
    """CFG-61 `OCH_CLI_COMMAND_TIMEOUT_SECONDS`：缺失或非正整数必须报错（禁止无限等待）。"""

    @staticmethod
    def _call(argv: list[str]) -> int:
        return commands.find("conversation list")[4](argv, REPO_ROOT)

    def test_missing_timeout_fails_naming_the_variable(self):
        stderr = io.StringIO()
        with mock.patch.dict(os.environ,
                             {"OCH_CLI_COMMAND_TIMEOUT_SECONDS": "", "TOK_T": "t"}):
            with contextlib.redirect_stderr(stderr):
                code = self._call(
                    ["--server", "http://127.0.0.1:1", "--token-env", "TOK_T"])
        self.assertEqual(2, code)
        self.assertIn("OCH_CLI_COMMAND_TIMEOUT_SECONDS", stderr.getvalue())

    def test_non_positive_timeout_is_rejected(self):
        stderr = io.StringIO()
        with mock.patch.dict(os.environ,
                             {"OCH_CLI_COMMAND_TIMEOUT_SECONDS": "0", "TOK_T": "t"}):
            with contextlib.redirect_stderr(stderr):
                code = self._call(
                    ["--server", "http://127.0.0.1:1", "--token-env", "TOK_T"])
        self.assertEqual(2, code)
        self.assertIn("OCH_CLI_COMMAND_TIMEOUT_SECONDS", stderr.getvalue())

    def test_env_timeout_is_used_for_real_requests(self):
        server = _Loopback()
        try:
            with mock.patch.dict(os.environ,
                                 {"OCH_CLI_COMMAND_TIMEOUT_SECONDS": "7", "TOK_T": "t"}):
                self.assertEqual(0, _quiet(lambda: self._call(
                    ["--server", server.url, "--token-env", "TOK_T"])))
            self.assertEqual(1, len(server.requests))
        finally:
            server.close()

    def test_explicit_timeout_wins_over_invalid_env(self):
        server = _Loopback()
        try:
            with mock.patch.dict(os.environ,
                                 {"OCH_CLI_COMMAND_TIMEOUT_SECONDS": "0", "TOK_T": "t"}):
                self.assertEqual(0, _quiet(lambda: self._call(
                    ["--server", server.url, "--token-env", "TOK_T", "--timeout", "30"])))
            self.assertEqual(1, len(server.requests))
        finally:
            server.close()


if __name__ == "__main__":
    unittest.main()
