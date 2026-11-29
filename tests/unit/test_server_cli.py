"""Unit tests for `openchatctl server info` / `server health` (T-P1-07, FG-01 / CT-01).

Real HTTP loopback: a local ThreadingHTTPServer serves the contract unified
envelope (fixture mirrors MetadataRoutesTest expectations), plus failure
cases — registered error envelope (exit 1), unreachable server (exit 5),
usage errors (exit 2).
"""

from __future__ import annotations

import contextlib
import io
import json
import os
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest import mock

from pathlib import Path

from openchatctl import commands  # noqa: E402
from openchatctl.servercmd import _parse_args, run_health, run_info  # noqa: E402

REPO_ROOT = Path(__file__).resolve().parents[2]

_SAVED_ENV: dict[str, str | None] = {}
_ENV_NAMES = ("OCH_CLI_DEFAULT_SERVER_URL", "OCH_CLI_COMMAND_TIMEOUT_SECONDS")


def setUpModule():
    """既有 HTTP 断言与配置接线断言分离：模块级提供合法超时，逐用例再覆盖。

    D-A-407 起 server 命令与业务命令同口径（CFG-61 无静默默认值），既有用例
    原本依赖内置 10 秒常量；这里显式给测试环境一个合法值，不改变生产语义。
    """
    for name in _ENV_NAMES:
        _SAVED_ENV[name] = os.environ.pop(name, None)
    os.environ["OCH_CLI_COMMAND_TIMEOUT_SECONDS"] = "30"


def tearDownModule():
    for name in _ENV_NAMES:
        os.environ.pop(name, None)
        saved = _SAVED_ENV.get(name)
        if saved is not None:
            os.environ[name] = saved


def _quiet(call):
    with contextlib.redirect_stdout(io.StringIO()):
        with contextlib.redirect_stderr(io.StringIO()):
            return call()


def _fixture_envelope() -> dict:
    return {
        "data": {
            "server_id": "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999",
            "display_name": "星语自建实例",
            "base_url": "https://home.example.internal",
            "cert_fingerprint": "aa11bb22cc33dd44ee55ff6677889900aabbccddeeff00112233445566778899",
            "server_version": "0.1.0",
            "contract_version": "0.1.0",
            "federation": {"enabled": False, "disabled_notice_enabled": True},
            "registration": {"self_enabled": False},
            "media": {"max_file_bytes": 20971520, "max_voice_seconds": 60,
                      "storage_bytes_per_account": 536870912},
        },
        "meta": {"request_id": "req-1", "api_version": "v1",
                 "server_id": "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"},
        "error": None,
    }


def _error_envelope() -> dict:
    return {
        "data": None,
        "meta": {"request_id": "req-2", "api_version": "v1"},
        "error": {"code": "OCH-4003", "message": "接口版本不兼容", "details": None,
                  "retryable": False, "doc_url": "contracts/generated/docs/api/errors.md#och-4003"},
    }


class _LoopbackServer:
    """Local HTTP server returning a canned response; records request headers."""

    def __init__(self, status: int, body: dict | str):
        captured = {}

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802
                captured["path"] = self.path
                captured["api_version"] = self.headers.get("X-Openchat-Api-Version")
                payload = body if isinstance(body, (bytes, str)) else json.dumps(body)
                data = payload.encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.captured = captured

    @property
    def url(self) -> str:
        return f"http://127.0.0.1:{self.server.server_address[1]}"

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class ServerInfoTest(unittest.TestCase):
    def test_registered_in_command_registry(self):
        for name in ("server info", "server health"):
            self.assertIn(name, commands.COMMAND_NAMES, name)
            entry = commands.find(name)
            self.assertIn("FG-01", entry[3], name)

    def test_info_prints_metadata_from_real_http(self):
        server = _LoopbackServer(200, _fixture_envelope())
        try:
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(0, run_info(["--server", server.url]))
            text = out.getvalue()
            self.assertIn("01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999", text)
            self.assertIn("未启用", text)
            self.assertIn("aa11bb22cc33dd44ee55ff6677889900aabbccddeeff00112233445566778899", text)
            # 请求必须带版本头（OCH-4003 版本门的客户端义务）
            self.assertEqual("v1", server.captured["api_version"])
            self.assertEqual("/api/server/v1/metadata", server.captured["path"])
        finally:
            server.close()

    def test_info_json_outputs_raw_unified_envelope(self):
        fixture = _fixture_envelope()
        server = _LoopbackServer(200, fixture)
        try:
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(0, run_info(["--server", server.url, "--json"]))
            self.assertEqual(fixture, json.loads(out.getvalue()))
        finally:
            server.close()

    def test_registered_error_envelope_is_exit_1_with_code_and_doc_url(self):
        server = _LoopbackServer(409, _error_envelope())
        try:
            out, err = io.StringIO(), io.StringIO()
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                self.assertEqual(1, run_info(["--server", server.url, "--json"]))
            self.assertEqual(_error_envelope(), json.loads(out.getvalue()))
            self.assertEqual("", err.getvalue())
        finally:
            server.close()

    def test_unreachable_server_is_exit_5(self):
        # 关闭端口上没有监听者 → 连接拒绝 → 环境 / 依赖不可用
        server = _LoopbackServer(200, _fixture_envelope())
        url = server.url
        server.close()
        self.assertEqual(5, _quiet(lambda: run_info(["--server", url])))

    def test_malformed_response_is_exit_5(self):
        server = _LoopbackServer(200, "not-json-at-all")
        try:
            self.assertEqual(5, _quiet(lambda: run_info(["--server", server.url])))
        finally:
            server.close()


class ServerHealthTest(unittest.TestCase):
    def test_healthy_server_reports_identity_and_federation_disabled(self):
        server = _LoopbackServer(200, _fixture_envelope())
        try:
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(0, run_health(["--server", server.url]))
            text = out.getvalue()
            self.assertIn("正常", text)
            self.assertIn("01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999", text)
        finally:
            server.close()

    def test_health_json_shape(self):
        server = _LoopbackServer(200, _fixture_envelope())
        try:
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(0, run_health(["--server", server.url, "--json"]))
            payload = json.loads(out.getvalue())
            self.assertEqual({"data", "meta", "error"}, set(payload))
            self.assertTrue(payload["data"]["reachable"])
            self.assertIsNone(payload["error"])
            self.assertFalse(payload["data"]["federation_enabled"])
        finally:
            server.close()

    def test_federation_enabled_violates_first_version_contract(self):
        fixture = _fixture_envelope()
        fixture["data"]["federation"]["enabled"] = True  # AC-38 / H12 违例
        server = _LoopbackServer(200, fixture)
        try:
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(1, run_health(["--server", server.url]))
            self.assertIn("AC-38", out.getvalue())
        finally:
            server.close()

    def test_unreachable_is_exit_5(self):
        server = _LoopbackServer(200, _fixture_envelope())
        url = server.url
        server.close()
        self.assertEqual(5, _quiet(lambda: run_health(["--server", url])))


class UsageErrorsTest(unittest.TestCase):
    def test_missing_or_invalid_server_argument_is_exit_2(self):
        self.assertEqual(2, _quiet(lambda: run_info([])))
        self.assertEqual(2, _quiet(lambda: run_health(["--server"])))
        self.assertEqual(2, _quiet(lambda: run_info(["--server", "home.example.internal"])))
        self.assertEqual(2, _quiet(lambda: run_health(["--server", "http://x", "--timeout", "0"])))
        self.assertEqual(2, _quiet(lambda: run_info(["--server", "http://x", "--bogus"])))


class ConfigWiringTest(unittest.TestCase):
    """CFG-59 / CFG-61 对 server 命令真实生效（D-A-407，KI-018 同族静默缺口）。"""

    def _errored(self, argv):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = run_info(argv)
        return code, out.getvalue(), err.getvalue()

    def test_parse_defaults_timeout_from_env(self):
        with mock.patch.dict(
            os.environ,
            {"OCH_CLI_DEFAULT_SERVER_URL": "", "OCH_CLI_COMMAND_TIMEOUT_SECONDS": "7"},
            clear=False,
        ):
            self.assertEqual(("http://x", False, 7.0), _parse_args(["--server", "http://x"]))
            self.assertEqual(("http://x", True, 7.0), _parse_args(["--server", "http://x", "--json"]))

    def test_missing_timeout_and_env_is_exit_2_naming_variable(self):
        with mock.patch.dict(
            os.environ,
            {"OCH_CLI_DEFAULT_SERVER_URL": "", "OCH_CLI_COMMAND_TIMEOUT_SECONDS": ""},
            clear=False,
        ):
            code, _, err = self._errored(["--server", "http://127.0.0.1:1"])
        self.assertEqual(2, code)
        self.assertIn("OCH_CLI_COMMAND_TIMEOUT_SECONDS", err)
        self.assertIn("禁止无限等待", err)

    def test_non_positive_timeout_env_is_exit_2(self):
        with mock.patch.dict(
            os.environ,
            {"OCH_CLI_DEFAULT_SERVER_URL": "", "OCH_CLI_COMMAND_TIMEOUT_SECONDS": "0"},
            clear=False,
        ):
            code, _, err = self._errored(["--server", "http://127.0.0.1:1"])
        self.assertEqual(2, code)
        self.assertIn("OCH_CLI_COMMAND_TIMEOUT_SECONDS", err)

    def test_explicit_timeout_overrides_invalid_env(self):
        server = _LoopbackServer(200, _fixture_envelope())
        try:
            with mock.patch.dict(
                os.environ,
                {"OCH_CLI_DEFAULT_SERVER_URL": "", "OCH_CLI_COMMAND_TIMEOUT_SECONDS": "0"},
                clear=False,
            ):
                self.assertEqual(
                    0, _quiet(lambda: run_info(["--server", server.url, "--timeout", "5"]))
                )
        finally:
            server.close()

    def test_default_server_url_used_when_server_omitted(self):
        server = _LoopbackServer(200, _fixture_envelope())
        try:
            out = io.StringIO()
            with mock.patch.dict(
                os.environ,
                {
                    "OCH_CLI_DEFAULT_SERVER_URL": server.url,
                    "OCH_CLI_COMMAND_TIMEOUT_SECONDS": "5",
                },
                clear=False,
            ):
                with contextlib.redirect_stdout(out):
                    self.assertEqual(0, run_info([]))
            self.assertEqual("/api/server/v1/metadata", server.captured["path"])
            self.assertIn("01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999", out.getvalue())
        finally:
            server.close()

    def test_explicit_server_overrides_default_url_env(self):
        server = _LoopbackServer(200, _fixture_envelope())
        try:
            with mock.patch.dict(
                os.environ,
                {
                    "OCH_CLI_DEFAULT_SERVER_URL": "http://127.0.0.1:1",
                    "OCH_CLI_COMMAND_TIMEOUT_SECONDS": "5",
                },
                clear=False,
            ):
                self.assertEqual(0, _quiet(lambda: run_info(["--server", server.url])))
        finally:
            server.close()

    def test_invalid_default_server_url_is_exit_2_naming_variable(self):
        with mock.patch.dict(
            os.environ,
            {
                "OCH_CLI_DEFAULT_SERVER_URL": "home.example.internal",
                "OCH_CLI_COMMAND_TIMEOUT_SECONDS": "5",
            },
            clear=False,
        ):
            code, _, err = self._errored([])
        self.assertEqual(2, code)
        self.assertIn("OCH_CLI_DEFAULT_SERVER_URL", err)

    def test_empty_default_url_still_requires_explicit_server(self):
        with mock.patch.dict(
            os.environ,
            {"OCH_CLI_DEFAULT_SERVER_URL": "", "OCH_CLI_COMMAND_TIMEOUT_SECONDS": "5"},
            clear=False,
        ):
            code, _, err = self._errored([])
        self.assertEqual(2, code)
        self.assertIn("缺少必填参数 --server", err)
