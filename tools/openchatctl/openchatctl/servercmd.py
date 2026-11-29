"""`openchatctl server info` / `openchatctl server health` — FG-01 / CT-01 clients.

Both commands are read-only HTTP clients of the single registered server
surface route `GET /api/server/v1/metadata` (routes.allowlist.yaml). No
local state is read or written.

目标服务器与超时遵循附录 I（与业务命令同一口径，D-A-229 / D-A-231 / D-A-407）：
`--server` 优先，未传时取 `OCH_CLI_DEFAULT_SERVER_URL`（空值仍要求显式参数）；
`--timeout` 优先，未传时取 `OCH_CLI_COMMAND_TIMEOUT_SECONDS`（两者皆缺或非正整数
即用法错误，禁止静默内置默认值）。

- `server info`: print metadata / capability negotiation (human table, or
  the raw unified envelope with `--json`).
- `server health`: reachability + identity self-check; reports federation
  declaration (first version must declare disabled, AC-38) and version pair.

Exit codes (manual 6.4): 0 ok, 1 server answered a registered error
envelope (code + doc_url printed), 2 usage, 5 environment / dependency
unavailable (connection failure, timeout, malformed response).
"""

from __future__ import annotations

import json
import os
import sys
import urllib.error
import urllib.request

METADATA_PATH = "/api/server/v1/metadata"
API_VERSION = "v1"

EXIT_OK = 0
EXIT_BUSINESS = 1
EXIT_USAGE = 2
EXIT_ENV = 5

# 元信息字段展示顺序（与 server.schema.json ServerMetadata required 顺序一致）
_INFO_FIELDS = [
    ("server_id", "稳定服务器 ID"),
    ("display_name", "显示名"),
    ("base_url", "基础地址"),
    ("cert_fingerprint", "证书指纹 (SHA-256)"),
    ("server_version", "服务版本"),
    ("contract_version", "契约版本"),
]


def _parse_args(argv: list[str]) -> tuple[str, bool, float] | None:
    """返回 (server_url, json_mode, timeout)；用法错误返回 None（exit 2）。"""
    server: str | None = None
    json_mode = False
    timeout: float | None = None
    i = 0
    while i < len(argv):
        arg = argv[i]
        if arg == "--server":
            if i + 1 >= len(argv):
                print("openchatctl server: --server 需要一个 URL 参数", file=sys.stderr)
                return None
            server = argv[i + 1]
            i += 2
        elif arg == "--json":
            json_mode = True
            i += 1
        elif arg == "--timeout":
            if i + 1 >= len(argv) or not _positive_float(argv[i + 1]):
                print("openchatctl server: --timeout 需要一个正数（秒）", file=sys.stderr)
                return None
            timeout = float(argv[i + 1])
            i += 2
        else:
            print(f"openchatctl server: 未登记的参数 '{arg}'", file=sys.stderr)
            return None
    # CFG-59：显式 --server 永远优先；未传时取环境默认值（空值仍要求显式参数）。
    server_source = "--server"
    if server is None:
        server_source = "OCH_CLI_DEFAULT_SERVER_URL"
        server = os.environ.get("OCH_CLI_DEFAULT_SERVER_URL", "").strip() or None
    if server is None:
        print(
            "openchatctl server: 缺少必填参数 --server <url>"
            "（OCH_CLI_DEFAULT_SERVER_URL 未设置）",
            file=sys.stderr,
        )
        return None
    if not (server.startswith("http://") or server.startswith("https://")):
        print(
            f"openchatctl server: {server_source} 必须是 http(s) URL: {server}",
            file=sys.stderr,
        )
        return None
    # CFG-61：显式 --timeout 优先；未传时取环境值，缺失 / 非正整数即用法错误，
    # 不保留任何静默内置默认值（D-A-231 同一口径，D-A-407 补齐 server 命令）。
    if timeout is None:
        raw_timeout = os.environ.get("OCH_CLI_COMMAND_TIMEOUT_SECONDS", "").strip() or None
        if raw_timeout is None:
            print(
                "openchatctl server: 缺少超时：请用 --timeout <秒> 或设置 "
                "OCH_CLI_COMMAND_TIMEOUT_SECONDS（禁止无限等待）",
                file=sys.stderr,
            )
            return None
        if not _positive_float(raw_timeout):
            print(
                f"openchatctl server: OCH_CLI_COMMAND_TIMEOUT_SECONDS 需要一个正数（秒）: "
                f"{raw_timeout}",
                file=sys.stderr,
            )
            return None
        timeout = float(raw_timeout)
    return server.rstrip("/"), json_mode, timeout


def _positive_float(raw: str) -> bool:
    try:
        return float(raw) > 0
    except ValueError:
        return False


def _fetch_envelope(server_url: str, timeout: float) -> tuple[int, dict | None, str | None]:
    """GET 元信息。返回 (exit_code, envelope, message)。

    exit_code 0：envelope 是契约统一三段封装；1：服务器返回登记错误封装（envelope
    携带 error）；5：网络不可达 / 响应不是合法 JSON 封装（message 点明原因）。
    """
    request = urllib.request.Request(
        server_url + METADATA_PATH,
        headers={"X-Openchat-Api-Version": API_VERSION, "Accept": "application/json"},
        method="GET",
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read().decode("utf-8")
    except urllib.error.HTTPError as exc:
        # 服务器按契约返回了错误封装：读出 OCH- 码与 doc_url（手册 6.4）
        raw = exc.read().decode("utf-8", errors="replace")
        envelope = _decode_envelope(raw)
        if envelope is None:
            return EXIT_ENV, None, f"服务器返回 HTTP {exc.code}，响应体不是合法 JSON"
        if not isinstance(envelope.get("error"), dict):
            return EXIT_ENV, None, f"服务器返回 HTTP {exc.code}，响应缺少 error 段"
        return EXIT_BUSINESS, envelope, None
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        return EXIT_ENV, None, f"服务器不可达: {exc}"
    envelope = _decode_envelope(raw)
    if envelope is None:
        return EXIT_ENV, None, "响应不是合法 JSON（契约统一封装 data/meta/error）"
    if not isinstance(envelope.get("data"), dict) or "meta" not in envelope:
        return EXIT_ENV, None, "响应缺少统一封装的 data / meta 段"
    return EXIT_OK, envelope, None


def _decode_envelope(raw: str) -> dict | None:
    try:
        value = json.loads(raw)
    except ValueError:
        return None
    return value if isinstance(value, dict) else None


def _error_from(envelope: dict) -> dict:
    return envelope.get("error") if isinstance(envelope.get("error"), dict) else {}


def print_business_error(envelope: dict) -> None:
    error = _error_from(envelope)
    code = error.get("code", "<缺失>")
    print(f"服务器返回错误 {code}: {error.get('message', '')}")
    if error.get("retryable") is not None:
        print(f"  retryable: {error['retryable']}")
    if error.get("doc_url"):
        print(f"  doc_url: {error['doc_url']}")


def print_envelope(envelope: dict) -> None:
    print(json.dumps(envelope, ensure_ascii=False, indent=2))


def run_info(argv: list[str], _root=None) -> int:
    parsed = _parse_args(argv)
    if parsed is None:
        return EXIT_USAGE
    server_url, json_mode, timeout = parsed
    code, envelope, message = _fetch_envelope(server_url, timeout)
    if code == EXIT_ENV:
        print(f"openchatctl server info: {message}", file=sys.stderr)
        return EXIT_ENV
    if code == EXIT_BUSINESS:
        if json_mode:
            # --json 与 REST 同构：错误时 data 段为 null，error 段承载登记错误（手册 6.4）
            print_envelope(envelope)
        else:
            print_business_error(envelope)
        return EXIT_BUSINESS
    data = envelope["data"]
    if json_mode:
        print_envelope(envelope)
        return EXIT_OK
    meta = envelope["meta"] if isinstance(envelope.get("meta"), dict) else {}
    print(f"服务器元信息（来自 {server_url}）")
    for key, label in _INFO_FIELDS:
        value = data.get(key)
        if value is None:
            continue  # 可省略字段省略而不是填假值（手册 2.4）
        print(f"  {label:<16} {value}")
    federation = data.get("federation") or {}
    if federation:
        fed = federation
        state = "启用" if fed.get("enabled") else "未启用"
        notice = "（显式声明）" if fed.get("disabled_notice_enabled") else "（未写声明）"
        print(f"  {'联邦能力':<16} {state}{notice}")
    registration = data.get("registration") or {}
    if registration:
        state = "开启" if registration.get("self_enabled") else "关闭"
        suffix = f"（验证方式 {registration['method']}）" if registration.get("method") else ""
        print(f"  {'自助注册':<16} {state}{suffix}")
    media = data.get("media") or {}
    if media:
        print(f"  {'媒体限制':<16} 单文件 {media.get('max_file_bytes')} 字节 / "
              f"语音 {media.get('max_voice_seconds')} 秒 / "
              f"每账号存储 {media.get('storage_bytes_per_account')} 字节")
    for key, label in (("transcription", "转写适配器"), ("push", "推送适配器"), ("relay", "中继端点")):
        value = data.get(key)
        if value is None:
            continue
        detail = value.get("adapter") or (f"{value.get('relay_type')} {value.get('url')}" if key == "relay" else value)
        print(f"  {label:<16} {detail}")
    if meta.get("request_id"):
        print(f"  request_id: {meta['request_id']}")
    return EXIT_OK


def run_health(argv: list[str], _root=None) -> int:
    parsed = _parse_args(argv)
    if parsed is None:
        return EXIT_USAGE
    server_url, json_mode, timeout = parsed
    code, envelope, message = _fetch_envelope(server_url, timeout)
    data = (envelope or {}).get("data") if isinstance(envelope, dict) else None
    error = _error_from(envelope or {})

    if json_mode:
        if code == EXIT_OK:
            health = {
                "reachable": True,
                "server_id": data.get("server_id"),
                "api_version": (envelope.get("meta") or {}).get("api_version"),
                "server_version": data.get("server_version"),
                "contract_version": data.get("contract_version"),
                "federation_enabled": (data.get("federation") or {}).get("enabled"),
            }
            print_envelope({"data": health, "meta": envelope.get("meta"), "error": None})
        else:
            print_envelope({"data": None,
                         "meta": {"server": server_url},
                         "error": error or {"code": None, "message": message, "retryable": False}})
        return code

    if code == EXIT_ENV:
        print(f"openchatctl server health: 不可达 — {message}", file=sys.stderr)
        return EXIT_ENV
    if code == EXIT_BUSINESS:
        print("openchatctl server health: 服务器应答错误")
        print_business_error(envelope or {})
        return EXIT_BUSINESS

    meta = envelope["meta"] if isinstance(envelope.get("meta"), dict) else {}
    federation = data.get("federation") or {}
    print(f"openchatctl server health（{server_url}）")
    print(f"  可达性        正常（api_version={meta.get('api_version')}）")
    print(f"  稳定身份      server_id={data.get('server_id')}")
    fingerprint = data.get("cert_fingerprint")
    print(f"  证书指纹      {'在场（SHA-256，64 位十六进制）' if fingerprint else '缺失'}")
    print(f"  版本          server={data.get('server_version')} / contract={data.get('contract_version')}")
    fed = federation
    if fed.get("enabled") is True:
        # 首版契约硬边界（AC-38）：元信息把联邦标成已启用即违反 H12，健康检查不放过
        print("  联邦声明      异常：违反首版契约（AC-38 / H12），元信息不得声明联邦为启用")
        return EXIT_BUSINESS
    notice = "（显式声明未启用）" if fed.get("disabled_notice_enabled") else "（未写显式声明）"
    print(f"  联邦声明      未启用{notice}")
    return EXIT_OK
