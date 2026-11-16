"""`openchatctl` 业务命令族（KI-005 / T-P2-09）：conversation / message / event / usage。

全部命令都是契约白名单中已登记路由的真实 HTTP 客户端（手册 6.10 / R18）：
不直连数据库、不绕过契约、不发明路径。每个命令名都与 `routes.allowlist.yaml`
的 `cli:` 列逐字对应，App / Agent 双面路由由 `--surface` 选择（缺省 agent），
只有 Agent 凭证入口的命令（event / usage）拒绝 `--surface app`。

统一请求约定（手册 2.2 / 2.3 / 2.7）：

- `Authorization: Bearer <token>`：Agent 凭证或设备会话令牌，服务端按凭证类别推导
  来源（客户端不传 source）；
- `X-Openchat-Api-Version: v1`：版本门（OCH-4003）的客户端义务；
- 写命令必带 `X-Openchat-Idempotency-Key`，幂等键由调用方给出（`--idempotency-key`），
  CLI 不自造随机键掩盖重复提交（D-A-194）。

退出码与 `server` 族一致（手册 6.4）：0 成功，1 服务器返回登记错误封装（打印 OCH-
码与 doc_url），2 用法错误，5 环境 / 依赖不可用（不可达、超时、响应不是统一封装）。
"""

from __future__ import annotations

import json
import sys
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path

from .servercmd import (
    API_VERSION,
    DEFAULT_TIMEOUT_SECONDS,
    EXIT_BUSINESS,
    EXIT_ENV,
    EXIT_OK,
    EXIT_USAGE,
    print_business_error,
    print_envelope,
)

IDEMPOTENCY_HEADER = "X-Openchat-Idempotency-Key"

# 公共选项：全部业务命令共有
_COMMON = frozenset({"server", "token", "json", "timeout"})
_PAGING = frozenset({"cursor", "limit"})
_DUAL_SURFACE = frozenset({"surface"})

# 选项 → (解析键, 形态)。value 取下一个 token，switch 只置位，list 可重复累积。
_OPTIONS: dict[str, tuple[str, str]] = {
    "--server": ("server", "value"),
    "--token": ("token", "value"),
    "--surface": ("surface", "value"),
    "--json": ("json", "switch"),
    "--timeout": ("timeout", "value"),
    "--idempotency-key": ("idempotency_key", "value"),
    "--cursor": ("cursor", "value"),
    "--limit": ("limit", "value"),
    "--conversation": ("conversation", "value"),
    "--message": ("message", "value"),
    "--to": ("to", "value"),
    "--text": ("text", "value"),
    "--media": ("media", "value"),
    "--forward-from": ("forward_from", "value"),
    "--quoted": ("quoted", "value"),
    "--seq": ("seq", "value"),
    "--q": ("q", "value"),
    "--url": ("url", "value"),
    "--event-type": ("event_type", "list"),
    "--event": ("event", "value"),
}


@dataclass(frozen=True)
class Request:
    """一次已登记路由调用（路径已含 surface 前缀与路径参数）。"""

    method: str
    path: str
    query: dict[str, str] = field(default_factory=dict)
    body: dict | None = None
    idempotent: bool = False


@dataclass(frozen=True)
class Command:
    """命令行为定义：surface 约束、可接受选项、必填选项、请求构造。"""

    name: str
    surface: str  # "agent"（仅 Agent 凭证入口）或 "both"
    options: frozenset[str]
    build: Callable[[dict], Request | None]
    required: tuple[str, ...] = ()


# ---------------- 参数解析（未登记选项 / 缺失必填一律 exit 2） ----------------


def _parse(spec: Command, argv: list[str]) -> dict | None:
    parsed: dict = {
        "server": None,
        "token": None,
        "json": False,
        "timeout": DEFAULT_TIMEOUT_SECONDS,
        "surface": "agent",
        "event_type": [],
    }
    allowed = spec.options
    i = 0
    while i < len(argv):
        arg = argv[i]
        entry = _OPTIONS.get(arg)
        if entry is None:
            print(f"openchatctl {spec.name}: 未登记的参数 '{arg}'", file=sys.stderr)
            return None
        key, shape = entry
        if key not in allowed:
            print(f"openchatctl {spec.name}: 本命令不接受参数 '{arg}'", file=sys.stderr)
            return None
        if shape == "switch":
            parsed[key] = True
            i += 1
            continue
        if i + 1 >= len(argv):
            print(f"openchatctl {spec.name}: 参数 {arg} 缺少取值", file=sys.stderr)
            return None
        value = argv[i + 1]
        if shape == "list":
            parsed[key].append(value)
        else:
            parsed[key] = value
        i += 2

    for key in spec.required:
        if not parsed.get(key):
            print(f"openchatctl {spec.name}: 缺少必填参数 --{key.removesuffix('_key')}"
                  f"（{_OPTION_TEXT.get(key, '')}）", file=sys.stderr)
            return None

    if not parsed["server"]:
        print(f"openchatctl {spec.name}: 缺少必填参数 --server <url>", file=sys.stderr)
        return None
    server = parsed["server"].rstrip("/")
    if not (server.startswith("http://") or server.startswith("https://")):
        print(f"openchatctl {spec.name}: --server 必须是 http(s) URL: {server}", file=sys.stderr)
        return None
    parsed["server"] = server

    if not parsed["token"]:
        print(f"openchatctl {spec.name}: 缺少必填参数 --token <bearer>", file=sys.stderr)
        return None

    surface = parsed["surface"]
    if surface not in ("app", "agent"):
        print(f"openchatctl {spec.name}: --surface 只接受 app / agent: {surface}", file=sys.stderr)
        return None
    if spec.surface == "agent" and surface != "agent":
        # allowlist auth: agent_credential——设备会话与入口不匹配服务端也返回 OCH-2001
        print(f"openchatctl {spec.name}: 该命令只接受 Agent 凭证入口（不允许 --surface {surface}）",
              file=sys.stderr)
        return None

    if not _positive_float(parsed["timeout"]):
        print(f"openchatctl {spec.name}: --timeout 需要一个正数（秒）", file=sys.stderr)
        return None
    parsed["timeout"] = float(parsed["timeout"])

    if parsed.get("limit") is not None:
        try:
            limit = int(parsed["limit"])
        except ValueError:
            limit = 0
        if limit < 1:
            print(f"openchatctl {spec.name}: --limit 需要一个正整数: {parsed['limit']}", file=sys.stderr)
            return None
        parsed["limit"] = str(limit)

    if parsed.get("seq") is not None:
        try:
            seq = int(parsed["seq"])
        except ValueError:
            seq = -1
        if seq < 0:
            print(f"openchatctl {spec.name}: --seq 需要一个非负整数: {parsed['seq']}", file=sys.stderr)
            return None
        parsed["seq"] = seq
    return parsed


_OPTION_TEXT = {
    "conversation": "--conversation <id>",
    "message": "--message <id>",
    "to": "--to <account_id>",
    "q": "--q <关键词>",
    "event": "--event <event_id>",
    "seq": "--seq <n>",
    "url": "--url <https-url>",
}


def _positive_float(raw: str) -> bool:
    try:
        return float(raw) > 0
    except ValueError:
        return False


def _base(parsed: dict) -> str:
    return f"/api/{parsed['surface']}/v1"


def _paging(parsed: dict) -> dict[str, str]:
    query: dict[str, str] = {}
    if parsed.get("cursor"):
        query["cursor"] = parsed["cursor"]
    if parsed.get("limit"):
        query["limit"] = parsed["limit"]
    return query


def _quote(value: str) -> str:
    return urllib.parse.quote(value, safe="")


# ---------------- 请求构造 ----------------


def _build_conversation_list(parsed: dict) -> Request:
    return Request(method="GET", path=f"{_base(parsed)}/conversations", query=_paging(parsed))


def _build_conversation_history(parsed: dict) -> Request:
    return Request(
        method="GET",
        path=f"{_base(parsed)}/conversations/{_quote(parsed['conversation'])}/messages",
        query=_paging(parsed),
    )


def _message_body(parsed: dict, *, with_recipient: bool) -> dict | None:
    """正文 / 媒体引用 / 转发三选一（message.schema.json anyOf），客户端先拦明显畸形。"""
    variants = [key for key in ("text", "media", "forward_from") if parsed.get(key)]
    if len(variants) != 1:
        print("openchatctl: 必须且只能给出 --text / --media / --forward-from 之一"
              "（契约 anyOf 三选一）", file=sys.stderr)
        return None
    body: dict = {}
    if with_recipient:
        body["to_account_id"] = parsed["to"]
    if parsed.get("text"):
        body["content"] = parsed["text"]
    if parsed.get("media"):
        body["media_id"] = parsed["media"]
    if parsed.get("forward_from"):
        body["forward_from_message_id"] = parsed["forward_from"]
    if parsed.get("quoted"):
        body["quoted_message_id"] = parsed["quoted"]
    return body


def _build_conversation_send(parsed: dict) -> Request | None:
    body = _message_body(parsed, with_recipient=False)
    if body is None:
        return None
    return Request(
        method="POST",
        path=f"{_base(parsed)}/conversations/{_quote(parsed['conversation'])}/messages",
        body=body,
        idempotent=True,
    )


def _build_conversation_read(parsed: dict) -> Request:
    return Request(
        method="PATCH",
        path=f"{_base(parsed)}/conversations/{_quote(parsed['conversation'])}/read_position",
        body={"last_read_seq": parsed["seq"]},
        idempotent=True,
    )


def _build_conversation_sync(parsed: dict) -> Request:
    return Request(method="GET", path=f"{_base(parsed)}/sync", query=_paging(parsed))


def _build_message_send(parsed: dict) -> Request | None:
    body = _message_body(parsed, with_recipient=True)
    if body is None:
        return None
    return Request(method="POST", path=f"{_base(parsed)}/messages", body=body, idempotent=True)


def _build_message_recall(parsed: dict) -> Request:
    return Request(
        method="DELETE",
        path=f"{_base(parsed)}/messages/{_quote(parsed['message'])}",
        idempotent=True,
    )


def _build_message_delete(parsed: dict) -> Request:
    return Request(
        method="DELETE",
        path=f"{_base(parsed)}/messages/{_quote(parsed['message'])}/self_view",
        idempotent=True,
    )


def _build_message_search(parsed: dict) -> Request:
    query = {"q": parsed["q"]}
    query.update(_paging(parsed))
    return Request(method="GET", path=f"{_base(parsed)}/messages/search", query=query)


def _build_event_subscribe(parsed: dict) -> Request:
    """带 `--url` 为创建订阅（写，POST），否则为本人订阅列表（读，GET）。"""
    if parsed.get("url"):
        body: dict = {"url": parsed["url"]}
        if parsed["event_type"]:
            body["event_types"] = parsed["event_type"]
        return Request(method="POST", path="/api/agent/v1/webhooks/subscriptions",
                       body=body, idempotent=True)
    return Request(method="GET", path="/api/agent/v1/webhooks/subscriptions")


def _build_event_deliveries(parsed: dict) -> Request:
    return Request(method="GET", path="/api/agent/v1/webhooks/deliveries",
                   query=_paging(parsed))


def _build_event_replay(parsed: dict) -> Request:
    return Request(
        method="POST",
        path=f"/api/agent/v1/webhooks/deliveries/{_quote(parsed['event'])}/replay",
        idempotent=True,
    )


def _build_usage_query(parsed: dict) -> Request:
    return Request(method="GET", path="/api/agent/v1/usage", query=_paging(parsed))


# ---------------- HTTP 调用 ----------------


def _send(parsed: dict, request: Request) -> tuple[int, dict | None, str | None]:
    url = parsed["server"] + request.path
    if request.query:
        url += "?" + urllib.parse.urlencode(request.query)
    headers = {
        "X-Openchat-Api-Version": API_VERSION,
        "Accept": "application/json",
        "Authorization": f"Bearer {parsed['token']}",
    }
    data = None
    if request.body is not None:
        data = json.dumps(request.body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if request.idempotent:
        headers[IDEMPOTENCY_HEADER] = parsed["idempotency_key"]
    http_request = urllib.request.Request(
        url, data=data, headers=headers, method=request.method)
    try:
        with urllib.request.urlopen(http_request, timeout=parsed["timeout"]) as response:
            raw = response.read().decode("utf-8")
    except urllib.error.HTTPError as exc:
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
    if "data" not in envelope or "meta" not in envelope:
        return EXIT_ENV, None, "响应缺少统一封装的 data / meta 段"
    return EXIT_OK, envelope, None


def _decode_envelope(raw: str) -> dict | None:
    try:
        value = json.loads(raw)
    except ValueError:
        return None
    return value if isinstance(value, dict) else None


def _flat(value: object) -> str:
    if isinstance(value, (dict, list)):
        return json.dumps(value, ensure_ascii=False, separators=(",", ":"))
    return str(value)


def _print_data(name: str, data: object, meta: dict) -> None:
    """人类可读输出：列表页逐条一行，其余逐字段一行（可省略字段省略而不填假值）。"""
    print(f"openchatctl {name}（来自服务器）")
    items = data.get("items") if isinstance(data, dict) else None
    if isinstance(items, list):
        print(f"  {'条数':<16} {len(items)}")
        for item in items:
            if isinstance(item, dict):
                pairs = [f"{key}={_flat(value)}" for key, value in item.items()
                         if value is not None]
                print("  - " + "  ".join(pairs))
            else:
                print(f"  - {_flat(item)}")
        for key, value in data.items():
            if key != "items" and value is not None:
                print(f"  {key:<16} {_flat(value)}")
    elif isinstance(data, dict):
        for key, value in data.items():
            if value is not None:
                print(f"  {key:<16} {_flat(value)}")
    else:
        print(f"  {_flat(data)}")
    if meta.get("request_id"):
        print(f"  request_id: {meta['request_id']}")


def _run(spec: Command, argv: list[str]) -> int:
    parsed = _parse(spec, argv)
    if parsed is None:
        return EXIT_USAGE
    request = spec.build(parsed)
    if request is None:
        print(f"openchatctl {spec.name}: 请求参数不成立，未发出请求", file=sys.stderr)
        return EXIT_USAGE
    if request.idempotent and not parsed.get("idempotency_key"):
        print(f"openchatctl {spec.name}: 写接口必须携带 --idempotency-key <key>（手册 2.7）",
              file=sys.stderr)
        return EXIT_USAGE
    code, envelope, message = _send(parsed, request)
    if code == EXIT_ENV:
        print(f"openchatctl {spec.name}: {message}", file=sys.stderr)
        return EXIT_ENV
    if code == EXIT_BUSINESS:
        if parsed["json"]:
            print_envelope(envelope)
        else:
            print_business_error(envelope)
        return EXIT_BUSINESS
    if parsed["json"]:
        print_envelope(envelope)
        return EXIT_OK
    meta = envelope.get("meta") if isinstance(envelope.get("meta"), dict) else {}
    _print_data(spec.name, envelope.get("data"), meta)
    return EXIT_OK


# ---------------- 命令表（与 routes.allowlist.yaml 的 cli 列逐字对应） ----------------


SPECS: dict[str, Command] = {
    "conversation list": Command(
        name="conversation list", surface="both",
        options=_COMMON | _DUAL_SURFACE | _PAGING,
        build=_build_conversation_list,
    ),
    "conversation history": Command(
        name="conversation history", surface="both",
        options=_COMMON | _DUAL_SURFACE | _PAGING | {"conversation"},
        build=_build_conversation_history,
        required=("conversation",),
    ),
    "conversation send": Command(
        name="conversation send", surface="both",
        options=_COMMON | _DUAL_SURFACE | {
            "conversation", "text", "media", "forward_from", "quoted", "idempotency_key",
        },
        build=_build_conversation_send,
        required=("conversation",),
    ),
    "conversation read": Command(
        name="conversation read", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"conversation", "seq", "idempotency_key"},
        build=_build_conversation_read,
        required=("conversation", "seq"),
    ),
    "conversation sync": Command(
        name="conversation sync", surface="both",
        options=_COMMON | _DUAL_SURFACE | _PAGING,
        build=_build_conversation_sync,
    ),
    "message send": Command(
        name="message send", surface="both",
        options=_COMMON | _DUAL_SURFACE | {
            "to", "text", "media", "forward_from", "quoted", "idempotency_key",
        },
        build=_build_message_send,
        required=("to",),
    ),
    "message recall": Command(
        name="message recall", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"message", "idempotency_key"},
        build=_build_message_recall,
        required=("message",),
    ),
    "message delete": Command(
        name="message delete", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"message", "idempotency_key"},
        build=_build_message_delete,
        required=("message",),
    ),
    "message search": Command(
        name="message search", surface="both",
        options=_COMMON | _DUAL_SURFACE | _PAGING | {"q"},
        build=_build_message_search,
        required=("q",),
    ),
    "event subscribe": Command(
        name="event subscribe", surface="agent",
        options=_COMMON | {"url", "event_type", "idempotency_key"},
        build=_build_event_subscribe,
    ),
    "event deliveries": Command(
        name="event deliveries", surface="agent",
        options=_COMMON | _PAGING,
        build=_build_event_deliveries,
    ),
    "event replay": Command(
        name="event replay", surface="agent",
        options=_COMMON | {"event", "idempotency_key"},
        build=_build_event_replay,
        required=("event",),
    ),
    "usage query": Command(
        name="usage query", surface="agent",
        options=_COMMON | _PAGING,
        build=_build_usage_query,
    ),
}


def runner(name: str) -> Callable[[list[str], Path], int]:
    """命令注册表用：返回绑定了命令定义的真实 runner（签名 `(argv, repo_root) -> int`）。"""
    spec = SPECS[name]
    return lambda argv, _root=None: _run(spec, argv)
