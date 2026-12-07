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
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path

from .servercmd import (
    API_VERSION,
    EXIT_BUSINESS,
    EXIT_ENV,
    EXIT_OK,
    EXIT_USAGE,
    print_business_error,
    print_envelope,
)

IDEMPOTENCY_HEADER = "X-Openchat-Idempotency-Key"

# 公共选项：全部业务命令共有
_COMMON = frozenset({"server", "token_env", "json", "timeout"})
_PAGING = frozenset({"cursor", "limit"})
_DUAL_SURFACE = frozenset({"surface"})

# 选项 → (解析键, 形态)。value 取下一个 token，switch 只置位，list 可重复累积。
_OPTIONS: dict[str, tuple[str, str]] = {
    "--server": ("server", "value"),
    # CFG-60（KI-018 / D-A-230）：**不提供** `--token` 明文参数，只接受环境变量名，
    # 凭证值不进 shell 历史与日志（规格附录 I CFG-60 / R19 / CK-08）。
    "--token-env": ("token_env", "value"),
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
    # ---- KI-014 其余命令族（auth / agent / account / relation / group / media / moment /
    # moderation / admin / relay）共用的取值选项 ----
    "--display-name": ("display_name", "value"),
    # KI-007 / CHG-034 资料读写（`account profile`）：全 11 项资料字段与乐观并发
    "--avatar-media-id": ("avatar_media_id", "value"),
    "--cover-media-id": ("cover_media_id", "value"),
    "--gender": ("gender", "value"),
    "--birthday": ("birthday", "value"),
    "--region": ("region", "value"),
    "--occupation": ("occupation", "value"),
    "--website": ("website", "value"),
    "--tags": ("tags", "value"),
    "--signature": ("signature", "value"),
    "--bio": ("bio", "value"),
    "--expected-row-version": ("expected_row_version", "value"),
    # KI-011 设备推送令牌登记（`account push-token`）：令牌本体只写不读
    "--push-token": ("push_token", "value"),
    "--platform": ("platform", "value"),
    "--provider": ("provider", "value"),
    "--token-id": ("token_id", "value"),
    "--revoke": ("revoke", "switch"),
    "--username": ("username", "value"),
    "--password": ("password", "value"),
    "--device-id": ("device_id", "value"),
    "--source-identifier": ("source_identifier", "value"),
    "--invite-code": ("invite_code", "value"),
    "--status": ("status", "value"),
    "--confirmation": ("confirmation", "switch"),
    "--start": ("start", "switch"),
    "--cancel": ("cancel", "switch"),
    "--confirmation-token": ("confirmation_token", "value"),
    "--request": ("request_id", "value"),
    "--note": ("note", "value"),
    "--name": ("name", "value"),
    "--member": ("member", "list"),
    "--role": ("role", "value"),
    "--account": ("account", "value"),
    "--recipient": ("recipient", "value"),
    "--include-inactive": ("include_inactive", "switch"),
    "--media-type": ("media_type", "value"),
    "--format": ("format", "value"),
    "--byte-size": ("byte_size", "value"),
    "--width": ("width", "value"),
    "--height": ("height", "value"),
    "--duration-ms": ("duration_ms", "value"),
    "--file": ("file", "value"),
    "--output": ("output", "value"),
    "--bytes": ("bytes", "switch"),
    "--content": ("content", "value"),
    "--media-id": ("media_id", "list"),
    "--audience": ("audience", "value"),
    "--audience-account": ("audience_account", "list"),
    "--moment": ("moment", "value"),
    "--save": ("save", "switch"),
    "--clear": ("clear", "switch"),
    "--comment-id": ("comment_id", "value"),
    "--resource-type": ("resource_type", "value"),
    "--resource-id": ("resource_id", "value"),
    "--reason-code": ("reason_code", "value"),
    "--reason-detail": ("reason_detail", "value"),
    "--reason": ("reason", "value"),
    "--action": ("action", "value"),
    "--decision": ("decision", "value"),
    "--report": ("report", "value"),
    "--admin": ("admin", "switch"),
    "--server-id": ("server_id", "value"),
    "--identity-public-key": ("identity_public_key", "value"),
    "--certificate-fingerprint": ("certificate_fingerprint", "value"),
    "--relay-type": ("relay_type", "value"),
    "--endpoint-hint": ("endpoint_hint", "value"),
    "--actor-type": ("actor_type", "value"),
    "--source": ("source", "value"),
    "--result": ("result", "value"),
    "--site-title": ("site_title", "value"),
    "--login-subtitle": ("login_subtitle", "value"),
    "--welcome-message": ("welcome_message", "value"),
    "--registration-notice": ("registration_notice", "value"),
    "--announcement-enabled": ("announcement_enabled", "value"),
    "--announcement-text": ("announcement_text", "value"),
    "--announcement-level": ("announcement_level", "value"),
    "--default-skin": ("default_skin", "value"),
    "--default-theme": ("default_theme", "value"),
    "--show-moments": ("show_moments", "value"),
    "--show-groups": ("show_groups", "value"),
    "--allow-image-upload": ("allow_image_upload", "value"),
    "--allow-voice-upload": ("allow_voice_upload", "value"),
    "--show-console-entry": ("show_console_entry", "value"),
    "--maintenance-mode": ("maintenance_mode", "value"),
    "--maintenance-message": ("maintenance_message", "value"),
    "--allow-registration": ("allow_registration", "value"),
    "--show-contacts": ("show_contacts", "value"),
    "--show-quick-replies": ("show_quick_replies", "value"),
    "--show-stickers": ("show_stickers", "value"),
    "--allow-message-export": ("allow_message_export", "value"),
    "--default-font-size": ("default_font_size", "value"),
    "--custom-footer-text": ("custom_footer_text", "value"),
    "--preset-quick-reply": ("preset_quick_reply", "list"),
    "--invite-id": ("invite_id", "value"),
    "--issue": ("issue", "switch"),
    "--max-uses": ("max_uses", "value"),
    "--ttl-seconds": ("ttl_seconds", "value"),
    "--credential-id": ("credential_id", "value"),
    "--permission": ("permission", "list"),
}


@dataclass(frozen=True)
class Request:
    """一次已登记路由调用（路径已含 surface 前缀与路径参数）。"""

    method: str
    path: str
    query: dict[str, str] = field(default_factory=dict)
    body: dict | None = None
    idempotent: bool = False
    # 媒体内容面（媒体上传第二步 / 内容读取）：字节不走 JSON，避免编码破坏请求体
    raw_body: bytes | None = None
    content_type: str | None = None
    accept_binary: bool = False
    # 两段式写：第一步成功后按第一步响应构造第二步请求（媒体上传「先声明、再传内容」）
    follow: Callable[[dict], "Request | None"] | None = None
    # 两段式写第二步派生独立幂等键后缀（D-A-529）：避免第二步复用第一步幂等键被服务端
    # WriteIdempotencyService 判跨端点参数冲突（OCH-4001），同时保持同键重试两步各自幂等。
    idempotency_key_suffix: str | None = None


@dataclass(frozen=True)
class Command:
    """命令行为定义：surface 约束、可接受选项、必填选项、请求构造。

    `surface` 取值（白名单硬门禁：不允许自由前缀）：

    - `agent`：只接受 Agent 凭证入口（event / usage / 单面 agent 路由）
    - `app`：只接受 App 设备会话入口
    - `both`：`--surface app|agent` 由调用方选择，缺省 agent
    - `admin`：管理员令牌入口（`/api/admin/v1`，D-A-119）
    - `relay`：中继票据入口（`/api/relay/v1`，D-A-131）
    - `none`：无认证路由（注册 / 登录 / 政策），不需要 `--token`
    """

    name: str
    surface: str
    options: frozenset[str]
    build: Callable[[dict], Request | None]
    required: tuple[str, ...] = ()
    # 无认证路由：不发送 Authorization，也不要求 --token（auth: none 的已有登记事实）
    anonymous: bool = False
    # 二进制响应（媒体内容）：不按统一封装解析，直接落文件 / stdout
    binary: bool = False
    # 一条命令名在 allowlist 里跨多个入口时的**额外**允许面（缺省只允许 surface 本身；
    # `both` 允许 app / agent 两面）。白名单硬门禁：没登记的面一律拒绝。
    extra_surfaces: frozenset[str] = frozenset()


# ---------------- 参数解析（未登记选项 / 缺失必填一律 exit 2） ----------------


def _parse(spec: Command, argv: list[str]) -> dict | None:
    parsed: dict = {
        "_name": spec.name,
        "server": None,
        "token": None,
        "json": False,
        # CFG-61（KI-018 / D-A-231）：超时必须显式提供（--timeout 或环境变量），没有内置默认值。
        "timeout": None,
        "surface": _default_surface(spec),
        "event_type": [],
        "member": [],
        "media_id": [],
        "audience_account": [],
        "preset_quick_reply": [],
    }
    allowed = spec.options
    i = 0
    while i < len(argv):
        arg = argv[i]
        if arg == "--token":
            print(f"openchatctl {spec.name}: 不允许 --token 明文凭证（会进 shell 历史与日志）；"
                  "请用 --token-env <环境变量名> 或设置 OCH_CLI_TOKEN_ENV", file=sys.stderr)
            return None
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
            flag = _FLAG_FOR.get(key) or "--" + key.replace("_", "-")
            print(f"openchatctl {spec.name}: 缺少必填参数 {flag}"
                  f"（{_OPTION_TEXT.get(key, '')}）", file=sys.stderr)
            return None

    # CFG-59 `OCH_CLI_DEFAULT_SERVER_URL`（KI-018 / D-A-229）：没带 `--server` 时取本变量；
    # 空值合法（仍须显式 `--server`），非法 URL 点名变量名报错，禁止回落到本机回环地址。
    server_source = "--server"
    if not parsed["server"]:
        default_server = os.environ.get("OCH_CLI_DEFAULT_SERVER_URL", "").strip()
        if default_server:
            parsed["server"] = default_server
            server_source = "OCH_CLI_DEFAULT_SERVER_URL"
    if not parsed["server"]:
        print(f"openchatctl {spec.name}: 缺少必填参数 --server <url>"
              f"（或设置 OCH_CLI_DEFAULT_SERVER_URL）", file=sys.stderr)
        return None
    server = parsed["server"].rstrip("/")
    if not (server.startswith("http://") or server.startswith("https://")):
        print(f"openchatctl {spec.name}: {server_source} 必须是 http(s) URL: {server}",
              file=sys.stderr)
        return None
    parsed["server"] = server

    # CFG-60：凭证只从环境变量读取（`--token-env <name>` 或 `OCH_CLI_TOKEN_ENV` 指定名字），
    # 命令行不出现明文；所指变量不存在时失败并点名，禁止空凭证继续发请求。
    if not spec.anonymous:
        token_env = parsed.get("token_env") or os.environ.get("OCH_CLI_TOKEN_ENV", "").strip()
        if not token_env:
            print(f"openchatctl {spec.name}: 缺少凭证来源：请用 --token-env <环境变量名> "
                  f"或设置 OCH_CLI_TOKEN_ENV（不接受明文 --token）", file=sys.stderr)
            return None
        token_value = os.environ.get(token_env)
        if not token_value:
            print(f"openchatctl {spec.name}: 环境变量 {token_env} 不存在或为空"
                  f"（由 --token-env / OCH_CLI_TOKEN_ENV 指定）", file=sys.stderr)
            return None
        parsed["token"] = token_value

    surface = parsed["surface"]
    if surface not in ("app", "agent", "admin", "relay"):
        print(f"openchatctl {spec.name}: --surface 只接受 app / agent / admin / relay: {surface}",
              file=sys.stderr)
        return None
    allowed = {"app", "agent"} if spec.surface == "both" else {spec.surface}
    allowed |= set(spec.extra_surfaces)
    if surface not in allowed:
        # allowlist 只登记了 {登录面}：凭证类别与入口不匹配服务端也返回 OCH-2001
        print(f"openchatctl {spec.name}: 该命令只接受 {' / '.join(sorted(allowed))} 入口"
              f"（不允许 --surface {surface}）", file=sys.stderr)
        return None
    if parsed.get("admin") and "admin" in allowed:
        # 管理面显式开关（D-A-196）：`--admin` 即管理员令牌入口，不再靠 --surface 猜
        parsed["surface"] = "admin"

    timeout_source = "--timeout"
    if parsed["timeout"] is None:
        timeout_source = "OCH_CLI_COMMAND_TIMEOUT_SECONDS"
        parsed["timeout"] = os.environ.get("OCH_CLI_COMMAND_TIMEOUT_SECONDS", "").strip() or None
    if parsed["timeout"] is None:
        print(f"openchatctl {spec.name}: 缺少超时：请用 --timeout <秒> 或设置 "
              f"OCH_CLI_COMMAND_TIMEOUT_SECONDS（禁止无限等待）", file=sys.stderr)
        return None
    if not _positive_float(parsed["timeout"]):
        print(f"openchatctl {spec.name}: {timeout_source} 需要一个正数（秒）: "
              f"{parsed['timeout']}", file=sys.stderr)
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
    "recipient": "--recipient <account_id>",
    "request_id": "--request <request_id>",
    "display_name": "--display-name <名称>",
    "username": "--username <用户名>",
    "password": "--password <口令>",
    "source_identifier": "--source-identifier <来源标识>",
    "invite_code": "--invite-code <邀请码>",
    "reason_code": "--reason-code <举报原因码>",
    "resource_type": "--resource-type <message|moment|account>",
    "resource_id": "--resource-id <资源 ID>",
    "account": "--account <account_id>",
    "name": "--name <群名称>",
    "role": "--role <owner|admin|member>",
    "media_type": "--media-type <image|voice|file>",
    "format": "--format <png|jpeg|...>",
    "media_id": "--media-id <media_id>",
    "moment": "--moment <moment_id>",
    "decision": "--decision <resolved|dismissed>",
    "action": "--action <warn|remove_content|mute|suspend|ban>",
    "report": "--report <report_id>",
    "reason": "--reason <理由>",
    "server_id": "--server-id <server_id>",
    "identity_public_key": "--identity-public-key <base64>",
    "certificate_fingerprint": "--certificate-fingerprint <sha256>",
    "relay_type": "--relay-type <自建|公共>",
}

# 解析键 → CLI 参数名（下划线键在命令行上是连字符；`request_id` 的选项名是 `--request`）
_FLAG_FOR = {
    key: "--" + key.replace("_", "-") for key in _OPTION_TEXT
}
_FLAG_FOR["request_id"] = "--request"


def _default_surface(spec: "Command") -> str:
    """缺省入口由命令的登记面决定（`both` 缺省 agent，与 KI-005 既有口径一致）。"""
    return "agent" if spec.surface == "both" else spec.surface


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


# ---------------- KI-014：其余 11 族命令的请求构造 ----------------
#
# 一条命令名在 allowlist 里可能对应多条路由（GET 读 / PATCH 写；四段注销流程；
# 草稿三动词；评论两动词）。这里统一用**显式开关**区分，不靠位置或猜测（D-A-196）。


def _json_body(parsed: dict, *pairs: str | tuple[str, str]) -> dict:
    """按契约字段名取值；缺省字段不出现在请求体（可省略字段不填假值）。

    每项可写作 `"wire_name"`（解析键与契约字段同名）或 `("parsed_key", "wire_name")`
    （CLI 选项名与契约字段名不同时显式映射，避免靠猜测拼字段名）。
    """
    body: dict = {}
    for item in pairs:
        key, wire = item if isinstance(item, tuple) else (item, item)
        value = parsed.get(key)
        if value is None or value == [] or value == "":
            continue
        body[wire] = value
    return body


def _one(parsed: dict, key: str, flag: str) -> str | None:
    """单选场景：列表型选项必须恰好给一次（重复给出属调用方错误，不静默取首个）。"""
    values = parsed.get(key) or []
    if len(values) != 1:
        print(f"openchatctl {parsed['_name']}: {flag} 必须恰好给出一次（当前 {len(values)} 次）",
              file=sys.stderr)
        return None
    return values[0]


# ---- auth 族：真人注册 / 登录（auth: none，不需要 --token） ----

def _build_auth_register(parsed: dict) -> Request:
    return Request(
        method="POST",
        path="/api/app/v1/auth/registrations",
        body=_json_body(parsed, "display_name", "username", "password", "device_id"),
        idempotent=True,
    )


def _build_auth_login(parsed: dict) -> Request:
    return Request(
        method="POST",
        path="/api/app/v1/auth/sessions",
        body=_json_body(parsed, "username", "password", "device_id"),
        idempotent=True,
    )


# ---- agent 族：Agent 自助注册 / 注册政策（auth: none） ----

def _build_agent_register(parsed: dict) -> Request:
    return Request(
        method="POST",
        path="/api/agent/v1/self-registration/registrations",
        body=_json_body(parsed, "source_identifier", "invite_code", "display_name"),
        idempotent=True,
    )


def _build_agent_policy(parsed: dict) -> Request:
    return Request(method="GET", path="/api/agent/v1/self-registration/policy")


# ---- account 族：状态（GET / PATCH）与注销四段流程 ----

def _build_account_status(parsed: dict) -> Request:
    path = f"{_base(parsed)}/accounts/status"
    if parsed.get("status"):
        return Request(method="PATCH", path=path, body={"status": parsed["status"]},
                       idempotent=True)
    return Request(method="GET", path=path)


_PROFILE_CLEARABLE_FIELDS = (
    "avatar_media_id",
    "cover_media_id",
    "birthday",
    "region",
    "occupation",
    "website",
    "signature",
    "bio",
)


def _build_account_profile(parsed: dict) -> Request:
    """资料读写（CHG-034）：无参数即 GET；给任一资料字段或 --expected-row-version 即 PATCH。

    - 支持全部 11 项资料字段（含封面背景/性别/生日/所在地/职业/外链/标签）；
    - 对可空字段显式传入空串 ``""`` 将发送 JSON ``null`` 以一键清空，``--tags ""`` 发送 ``[]``。
    """
    path = f"{_base(parsed)}/accounts/me/profile"
    body: dict[str, object] = {}
    if parsed.get("display_name") is not None:
        body["display_name"] = parsed["display_name"]
    if parsed.get("gender") is not None:
        body["gender"] = parsed["gender"]
    for key in _PROFILE_CLEARABLE_FIELDS:
        val = parsed.get(key)
        if val is not None:
            body[key] = None if str(val).strip() == "" else val
    if parsed.get("tags") is not None:
        raw_tags = str(parsed["tags"]).strip()
        if raw_tags == "":
            body["tags"] = []
        else:
            seen_tags: list[str] = []
            for part in raw_tags.replace("，", ",").split(","):
                clean = part.strip()
                if clean and clean not in seen_tags:
                    seen_tags.append(clean)
            body["tags"] = seen_tags
    if parsed.get("expected_row_version") is not None:
        body["expected_row_version"] = int(parsed["expected_row_version"])
    if body:
        return Request(method="PATCH", path=path, body=body, idempotent=True)
    return Request(method="GET", path=path)


def _build_account_push_token(parsed: dict) -> Request | None:
    """设备推送令牌登记（KI-011）：显式开关口径（D-A-196 同型），路由由动作决定。

    - `--revoke --token-id <id>`：撤销（DELETE /accounts/me/push_tokens/{token_id}）
    - 带 `--push-token`：登记（POST /accounts/me/push_tokens，需 --platform / --provider）
    - 都不给：列出自身令牌（GET /accounts/me/push_tokens）
    """
    base = f"{_base(parsed)}/accounts/me/push_tokens"
    if parsed.get("revoke"):
        if not parsed.get("token_id"):
            print("openchatctl account push-token: --revoke 需要 --token-id <token_id>"
                  "（可由不带参数的列表取得）", file=sys.stderr)
            return None
        return Request(method="DELETE", path=f"{base}/{_quote(parsed['token_id'])}", idempotent=True)
    if parsed.get("push_token"):
        missing = [name for name in ("platform", "provider")
                   if not parsed.get(name)]
        if missing:
            print("openchatctl account push-token: 登记令牌需要 "
                  + " / ".join("--" + name.replace("_", "-") for name in missing), file=sys.stderr)
            return None
        return Request(
            method="POST",
            path=base,
            body=_json_body(parsed, ("push_token", "token"), ("platform", "platform"),
                            ("provider", "provider"), ("device_id", "device_id")),
            idempotent=True,
        )
    return Request(method="GET", path=base)


def _build_credential_list(parsed: dict) -> Request | None:
    return Request(method="GET", path="/api/app/v1/accounts/me/agent_credentials")


def _build_credential_issue(parsed: dict) -> Request | None:
    raw_ttl = parsed.get("ttl_seconds")
    if raw_ttl is None or not str(raw_ttl).isdigit() or int(raw_ttl) < 60:
        print(f"openchatctl credential issue: --ttl-seconds 必须为 >= 60 的整数: {raw_ttl}", file=sys.stderr)
        return None
    body: dict = {"ttl_seconds": int(raw_ttl)}
    perms = parsed.get("permission")
    if perms:
        body["permission_set"] = list(perms)
    return Request(
        method="POST",
        path="/api/app/v1/accounts/me/agent_credentials",
        body=body,
        idempotent=True,
    )


def _build_credential_revoke(parsed: dict) -> Request | None:
    cid = parsed.get("credential_id")
    if not cid:
        print("openchatctl credential revoke: 需要 --credential-id <credential_id>", file=sys.stderr)
        return None
    return Request(
        method="DELETE",
        path=f"/api/app/v1/accounts/me/agent_credentials/{_quote(cid)}",
        idempotent=True,
    )


def _build_account_deletion(parsed: dict) -> Request | None:
    path = f"{_base(parsed)}/accounts/deletion"
    if parsed.get("confirmation"):
        return Request(method="POST", path=f"{path}/confirmation", idempotent=True)
    if parsed.get("start"):
        if not parsed.get("confirmation_token"):
            print("openchatctl account deletion: --start 需要 --confirmation-token <token>"
                  "（先执行 --confirmation 取得）", file=sys.stderr)
            return None
        return Request(method="POST", path=path,
                       body={"confirmation_token": parsed["confirmation_token"]},
                       idempotent=True)
    if parsed.get("cancel"):
        return Request(method="DELETE", path=path, idempotent=True)
    return Request(method="GET", path=path)


# ---- relation 族：申请 / 接受 / 列表 ----

def _build_relation_request(parsed: dict) -> Request:
    return Request(
        method="POST",
        path=f"{_base(parsed)}/relations/requests",
        body=_json_body(parsed, ("recipient", "recipient_account_id"), ("note", "message")),
        idempotent=True,
    )


def _build_relation_accept(parsed: dict) -> Request:
    return Request(
        method="POST",
        path=f"{_base(parsed)}/relations/requests/{_quote(parsed['request_id'])}/acceptance",
        idempotent=True,
    )


def _build_relation_list(parsed: dict) -> Request:
    return Request(method="GET", path=f"{_base(parsed)}/relations")


def _build_relation_requests(parsed: dict) -> Request:
    return Request(method="GET", path=f"{_base(parsed)}/relations/requests")


# ---- group 族：11 条（建 / 列 / 详情 / 改名 / 解散 / 成员 / 角色 / 移除 / 邀请 / 接受 / 退出） ----

def _group_path(parsed: dict, suffix: str = "") -> str:
    return f"{_base(parsed)}/groups/{_quote(parsed['conversation'])}{suffix}"


def _build_group_create(parsed: dict) -> Request:
    body: dict = {"name": parsed["name"]}
    if parsed["member"]:
        body["member_account_ids"] = parsed["member"]
    return Request(method="POST", path=f"{_base(parsed)}/groups", body=body, idempotent=True)


def _build_group_list(parsed: dict) -> Request:
    return Request(method="GET", path=f"{_base(parsed)}/groups")


def _build_group_get(parsed: dict) -> Request:
    return Request(method="GET", path=_group_path(parsed))


def _build_group_rename(parsed: dict) -> Request:
    return Request(method="PATCH", path=_group_path(parsed), body={"name": parsed["name"]},
                   idempotent=True)


def _build_group_dissolve(parsed: dict) -> Request:
    return Request(method="DELETE", path=_group_path(parsed), idempotent=True)


def _build_group_members(parsed: dict) -> Request:
    query = {"include_inactive": "true"} if parsed.get("include_inactive") else {}
    return Request(method="GET", path=_group_path(parsed, "/members"), query=query)


def _build_group_role(parsed: dict) -> Request:
    member = f"/members/{_quote(parsed['account'])}"
    return Request(method="PATCH", path=_group_path(parsed, f"{member}/role"),
                   body={"role": parsed["role"]}, idempotent=True)


def _build_group_remove(parsed: dict) -> Request:
    return Request(method="DELETE", path=_group_path(parsed, f"/members/{_quote(parsed['account'])}"),
                   idempotent=True)


def _build_group_invite(parsed: dict) -> Request:
    return Request(method="POST", path=_group_path(parsed, "/invites"),
                   body={"account_id": parsed["account"]}, idempotent=True)


def _build_group_accept(parsed: dict) -> Request:
    return Request(method="POST", path=_group_path(parsed, "/invites/accept"),
                   body={"account_id": parsed["account"]}, idempotent=True)


def _build_group_leave(parsed: dict) -> Request:
    return Request(method="POST", path=_group_path(parsed, "/leave"), idempotent=True)


# ---- media 族：上传（两段式）/ 读取（元数据或内容）/ 撤销 ----

def _media_id(parsed: dict) -> str | None:
    return _one(parsed, "media_id", "--media-id")


def _build_media_upload(parsed: dict) -> Request | None:
    """无 `--file` 只做第一步（声明上传）；带 `--file` 两步都做（声明 → 传内容）。"""
    file_path = parsed.get("file")
    raw: bytes | None = None
    if file_path is not None:
        try:
            raw = Path(file_path).read_bytes()
        except OSError as exc:
            print(f"openchatctl media upload: 无法读取 --file {file_path}: {exc}", file=sys.stderr)
            return None
        if not raw:
            print(f"openchatctl media upload: --file {file_path} 是空文件", file=sys.stderr)
            return None
    declared = parsed.get("byte_size")
    if raw is not None:
        if declared is not None and int(declared) != len(raw):
            print("openchatctl media upload: --byte-size 与 --file 实际字节数不一致"
                  f"（声明 {declared} / 实测 {len(raw)}）", file=sys.stderr)
            return None
        declared = str(len(raw))
    if declared is None:
        print("openchatctl media upload: 需要 --byte-size <n>（或给出 --file 以实测字节数）",
              file=sys.stderr)
        return None
    body = {
        "media_type": parsed["media_type"],
        "format": parsed["format"],
        "byte_size": int(declared),
    }
    for key, wire in (("width", "width"), ("height", "height"), ("duration_ms", "duration_ms")):
        if parsed.get(key) is not None:
            body[wire] = int(parsed[key])

    follow = None
    if raw is not None:
        def follow(data: dict, raw=raw) -> "Request | None":
            media_id = data.get("media_id") if isinstance(data, dict) else None
            if not media_id:
                print("openchatctl media upload: 声明响应缺少 media_id，未发出内容请求",
                      file=sys.stderr)
                return None
            return Request(
                method="POST",
                path=f"{_base(parsed)}/media/uploads/{_quote(str(media_id))}/content",
                raw_body=raw,
                content_type="application/octet-stream",
                idempotent=True,
                idempotency_key_suffix=":content",
            )
    return Request(method="POST", path=f"{_base(parsed)}/media/uploads", body=body,
                   idempotent=True, follow=follow)


def _build_media_get(parsed: dict) -> Request | None:
    """`--bytes` 取内容（二进制直出），缺省取元数据（JSON 统一封装）。"""
    media_id = _media_id(parsed)
    if media_id is None:
        return None
    if parsed.get("bytes"):
        return Request(method="GET",
                       path=f"{_base(parsed)}/media/{_quote(media_id)}/content",
                       accept_binary=True)
    return Request(method="GET", path=f"{_base(parsed)}/media/{_quote(media_id)}")


def _build_media_delete(parsed: dict) -> Request | None:
    media_id = _media_id(parsed)
    if media_id is None:
        return None
    return Request(method="DELETE", path=f"{_base(parsed)}/media/{_quote(media_id)}",
                   idempotent=True)


# ---- moment 族：发布 / 流 / 详情 / 受众 / 删除 / 草稿 / 点赞 / 取消 / 评论 / 个人空间 ----

def _moment_path(parsed: dict, suffix: str = "") -> str:
    return f"{_base(parsed)}/moments/{_quote(parsed['moment'])}{suffix}"


def _audience(parsed: dict) -> dict | None:
    scope = parsed.get("audience")
    if not scope:
        return None
    spec: dict = {"scope": scope}
    if parsed["audience_account"]:
        spec["target_account_ids"] = parsed["audience_account"]
    return spec


def _build_moment_publish(parsed: dict) -> Request:
    body: dict = {}
    if parsed.get("content"):
        body["content"] = parsed["content"]
    if parsed["media_id"]:
        body["media_ids"] = parsed["media_id"]
    audience = _audience(parsed)
    if audience is not None:
        body["audience"] = audience
    return Request(method="POST", path=f"{_base(parsed)}/moments", body=body, idempotent=True)


def _build_moment_list(parsed: dict) -> Request | None:
    query = _paging(parsed)
    if parsed.get("account"):
        if parsed["surface"] == "agent":
            # Agent 面个人空间的 cli 名是 `moment space`（allowlist 逐字），
            # `moment list --account` 在 agent 面没有登记行 → 用法错误，不猜路径。
            print("openchatctl moment list: Agent 面个人空间请用 `moment space --account <id>`",
                  file=sys.stderr)
            return None
        return Request(method="GET",
                       path=f"{_base(parsed)}/accounts/{_quote(parsed['account'])}/moments",
                       query=query)
    return Request(method="GET", path=f"{_base(parsed)}/moments", query=query)


def _build_moment_space(parsed: dict) -> Request:
    """Agent 面个人空间（`GET /api/agent/v1/accounts/{id}/moments`，allowlist cli `moment space`）。"""
    return Request(method="GET",
                   path=f"{_base(parsed)}/accounts/{_quote(parsed['account'])}/moments",
                   query=_paging(parsed))


def _build_moment_get(parsed: dict) -> Request:
    return Request(method="GET", path=_moment_path(parsed))


def _build_moment_audience(parsed: dict) -> Request | None:
    audience = _audience(parsed)
    if audience is None:
        print("openchatctl moment audience: 需要 --audience <all_contacts|specified|self_only>",
              file=sys.stderr)
        return None
    return Request(method="PATCH", path=_moment_path(parsed, "/audience"), body=audience,
                   idempotent=True)


def _build_moment_delete(parsed: dict) -> Request:
    return Request(method="DELETE", path=_moment_path(parsed), idempotent=True)


def _build_moment_draft(parsed: dict) -> Request | None:
    path = f"{_base(parsed)}/moment_drafts"
    if parsed.get("save"):
        return Request(method="POST", path=path,
                       body=_json_body(parsed, "content", ("media_id", "media_ids")),
                       idempotent=True)
    if parsed.get("clear"):
        return Request(method="DELETE", path=path, idempotent=True)
    return Request(method="GET", path=path)


def _build_moment_like(parsed: dict) -> Request:
    return Request(method="POST", path=f"{_base(parsed)}/interactions/likes",
                   body={"moment_id": parsed["moment"]}, idempotent=True)


def _build_moment_unlike(parsed: dict) -> Request:
    return Request(method="DELETE",
                   path=f"{_base(parsed)}/interactions/likes/{_quote(parsed['moment'])}",
                   idempotent=True)


def _build_moment_comment(parsed: dict) -> Request:
    if parsed.get("comment_id"):
        return Request(method="DELETE",
                       path=f"{_base(parsed)}/interactions/comments/{_quote(parsed['comment_id'])}",
                       idempotent=True)
    return Request(method="POST", path=f"{_base(parsed)}/interactions/comments",
                   body=_json_body(parsed, ("moment", "moment_id"), "content"), idempotent=True)


# ---- moderation 族：举报 / 列表 / 撤回 / 屏蔽 / 解除 / 管理面处置态 ----

def _build_moderation_report(parsed: dict) -> Request:
    body = _json_body(parsed, "resource_type", "resource_id", "reason_code", "reason_detail")
    if parsed.get("conversation"):
        body["conversation_id"] = parsed["conversation"]
    return Request(method="POST", path=f"{_base(parsed)}/reports", body=body, idempotent=True)


def _admin_base() -> str:
    return "/api/admin/v1"


def _build_moderation_list(parsed: dict) -> Request:
    """`--admin` 走管理面举报队列（管理员令牌）；否则是「我提交的举报」。"""
    query = _paging(parsed)
    if parsed.get("status"):
        query["status"] = parsed["status"]
    if parsed.get("admin"):
        return Request(method="GET", path=f"{_admin_base()}/moderation/reports", query=query)
    return Request(method="GET", path=f"{_base(parsed)}/reports", query=query)


def _build_moderation_withdraw(parsed: dict) -> Request:
    return Request(method="DELETE",
                   path=f"{_base(parsed)}/reports/{_quote(parsed['report'])}", idempotent=True)


def _build_moderation_block(parsed: dict) -> Request:
    return Request(method="POST", path=f"{_base(parsed)}/interactions/blocks",
                   body={"account_id": parsed["account"]}, idempotent=True)


def _build_moderation_blocks(parsed: dict) -> Request:
    return Request(method="GET", path=f"{_base(parsed)}/interactions/blocks", query=_paging(parsed))


def _build_moderation_unblock(parsed: dict) -> Request:
    return Request(method="DELETE",
                   path=f"{_base(parsed)}/interactions/blocks/{_quote(parsed['account'])}",
                   idempotent=True)


def _build_moderation_resolve(parsed: dict) -> Request:
    body = _json_body(parsed, "decision", "action", "reason")
    return Request(
        method="POST",
        path=f"{_admin_base()}/moderation/reports/{_quote(parsed['report'])}/resolution",
        body=body,
        idempotent=True,
    )


def _build_moderation_ban(parsed: dict) -> Request:
    return Request(method="POST",
                   path=f"{_admin_base()}/moderation/accounts/{_quote(parsed['account'])}/ban",
                   body=_json_body(parsed, ("report", "report_id"), "reason"), idempotent=True)


def _build_moderation_unban(parsed: dict) -> Request:
    return Request(method="DELETE",
                   path=f"{_admin_base()}/moderation/accounts/{_quote(parsed['account'])}/ban",
                   body=_json_body(parsed, "reason"), idempotent=True)


# ---- admin 族：管理员登录（签发令牌；登录本身不需要令牌） ----

def _build_admin_login(parsed: dict) -> Request:
    return Request(method="POST", path=f"{_admin_base()}/sessions",
                   body=_json_body(parsed, "username", "password"), idempotent=True)


def _parse_bool_flag(name: str, raw: str) -> bool | None:
    lowered = raw.strip().lower()
    if lowered in ("true", "1", "yes", "on"):
        return True
    if lowered in ("false", "0", "no", "off"):
        return False
    print(f"openchatctl admin client-config: {name} 仅接受 true/false: {raw}", file=sys.stderr)
    return None


def _build_admin_dashboard(_parsed: dict) -> Request:
    return Request(method="GET", path=f"{_admin_base()}/server/dashboard")


def _build_admin_client_config(parsed: dict) -> Request | None:
    str_keys = (
        "site_title", "login_subtitle", "welcome_message", "registration_notice",
        "announcement_text", "announcement_level", "default_skin", "default_theme",
        "maintenance_message", "default_font_size", "custom_footer_text",
    )
    bool_keys = (
        "announcement_enabled", "show_moments", "show_groups",
        "allow_image_upload", "allow_voice_upload", "show_console_entry",
        "maintenance_mode", "allow_registration", "show_contacts",
        "show_quick_replies", "show_stickers", "allow_message_export",
    )
    patch: dict = {}
    for key in str_keys:
        if parsed.get(key) is not None:
            patch[key] = parsed[key]
    for key in bool_keys:
        if parsed.get(key) is not None:
            val = _parse_bool_flag("--" + key.replace("_", "-"), parsed[key])
            if val is None:
                return None
            patch[key] = val
    if parsed.get("preset_quick_reply"):
        patch["preset_quick_replies"] = parsed["preset_quick_reply"]
    if patch:
        return Request(method="PATCH", path=f"{_admin_base()}/server/client-config",
                       body=patch, idempotent=True)
    return Request(method="GET", path=f"{_admin_base()}/server/client-config")


def _build_admin_accounts(parsed: dict) -> Request:
    query = _paging(parsed)
    for key in ("q", "actor_type", "status"):
        if parsed.get(key):
            query[key] = parsed[key]
    return Request(method="GET", path=f"{_admin_base()}/accounts", query=query)


def _build_admin_audit_logs(parsed: dict) -> Request:
    query = _paging(parsed)
    for key in ("source", "result"):
        if parsed.get(key):
            query[key] = parsed[key]
    return Request(method="GET", path=f"{_admin_base()}/audit/logs", query=query)


def _build_admin_groups(parsed: dict) -> Request:
    query = _paging(parsed)
    for key in ("q", "status"):
        if parsed.get(key):
            query[key] = parsed[key]
    return Request(method="GET", path=f"{_admin_base()}/groups", query=query)


def _build_admin_account_sessions(parsed: dict) -> Request:
    return Request(method="GET", path=f"{_admin_base()}/accounts/{parsed['account']}/sessions")


def _build_admin_account_revoke_all(parsed: dict) -> Request:
    return Request(
        method="POST",
        path=f"{_admin_base()}/accounts/{parsed['account']}/revoke-all",
        idempotent=True,
    )


def _build_admin_invites(parsed: dict) -> Request | None:
    if parsed.get("revoke"):
        if not parsed.get("invite_id"):
            print("openchatctl admin invites: --revoke 必须配合 --invite-id <id>", file=sys.stderr)
            return None
        return Request(
            method="DELETE",
            path=f"{_admin_base()}/registration/invites/{parsed['invite_id']}",
            idempotent=True,
        )
    if parsed.get("issue"):
        body: dict = {}
        if parsed.get("max_uses") is not None:
            raw_max = parsed["max_uses"]
            if not str(raw_max).isdigit() or int(raw_max) < 1:
                print(f"openchatctl admin invites: --max-uses 必须为正整数: {raw_max}", file=sys.stderr)
                return None
            body["max_uses"] = int(raw_max)
        if parsed.get("ttl_seconds") is not None:
            raw_ttl = parsed["ttl_seconds"]
            if not str(raw_ttl).isdigit() or int(raw_ttl) < 1:
                print(f"openchatctl admin invites: --ttl-seconds 必须为正整数: {raw_ttl}", file=sys.stderr)
                return None
            body["ttl_seconds"] = int(raw_ttl)
        return Request(
            method="POST",
            path=f"{_admin_base()}/registration/invites",
            body=body,
            idempotent=True,
        )
    query = _paging(parsed)
    if parsed.get("status"):
        query["status"] = parsed["status"]
    return Request(method="GET", path=f"{_admin_base()}/registration/invites", query=query)


# ---- relay 族：注册 / 心跳 / 端点 / 注销（`relay_credential` 票据入口） ----

def _build_relay_register(parsed: dict) -> Request:
    body = _json_body(parsed, "server_id", "identity_public_key", "certificate_fingerprint",
                      "relay_type", "endpoint_hint")
    return Request(method="POST", path="/api/relay/v1/registrations", body=body, idempotent=True)


def _build_relay_heartbeat(parsed: dict) -> Request:
    return Request(method="POST", path="/api/relay/v1/heartbeats",
                   body={"server_id": parsed["server_id"]}, idempotent=True)


def _build_relay_endpoint(parsed: dict) -> Request:
    return Request(method="GET", path="/api/relay/v1/endpoints/current")


def _build_relay_deregister(parsed: dict) -> Request:
    return Request(method="DELETE", path="/api/relay/v1/registrations/current", idempotent=True)


# ---------------- HTTP 调用 ----------------


def _send(parsed: dict, request: Request) -> tuple[int, dict | None, str | None]:
    code, envelope, message, _raw = _send_raw(parsed, request)
    return code, envelope, message


def _send_raw(parsed: dict, request: Request) -> tuple[int, dict | None, str | None, bytes]:
    """发一次请求；返回（退出码, 统一封装, 错误描述, 原始响应字节）。

    原始字节只给二进制面（媒体内容）用：JSON 面由信封承载，不重复解析。
    """
    url = parsed["server"] + request.path
    if request.query:
        url += "?" + urllib.parse.urlencode(request.query)
    headers = {"X-Openchat-Api-Version": API_VERSION}
    if request.accept_binary:
        headers["Accept"] = "application/octet-stream"
    else:
        headers["Accept"] = "application/json"
    token = parsed.get("token")
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = None
    if request.raw_body is not None:
        data = request.raw_body
        headers["Content-Type"] = request.content_type or "application/octet-stream"
    elif request.body is not None:
        data = json.dumps(request.body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if request.idempotent:
        base_key = parsed["idempotency_key"]
        headers[IDEMPOTENCY_HEADER] = (
            f"{base_key}{request.idempotency_key_suffix}"
            if request.idempotency_key_suffix
            else base_key
        )
    http_request = urllib.request.Request(
        url, data=data, headers=headers, method=request.method)
    try:
        with urllib.request.urlopen(http_request, timeout=parsed["timeout"]) as response:
            raw_bytes = response.read()
    except urllib.error.HTTPError as exc:
        raw_bytes = exc.read()
        raw = raw_bytes.decode("utf-8", errors="replace")
        envelope = _decode_envelope(raw)
        if envelope is None:
            return EXIT_ENV, None, f"服务器返回 HTTP {exc.code}，响应体不是合法 JSON", raw_bytes
        if not isinstance(envelope.get("error"), dict):
            return EXIT_ENV, None, f"服务器返回 HTTP {exc.code}，响应缺少 error 段", raw_bytes
        return EXIT_BUSINESS, envelope, None, raw_bytes
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        return EXIT_ENV, None, f"服务器不可达: {exc}", b""
    if request.accept_binary:
        return EXIT_OK, None, None, raw_bytes
    raw = raw_bytes.decode("utf-8", errors="replace")
    envelope = _decode_envelope(raw)
    if envelope is None:
        return EXIT_ENV, None, "响应不是合法 JSON（契约统一封装 data/meta/error）", raw_bytes
    if "data" not in envelope or "meta" not in envelope:
        return EXIT_ENV, None, "响应缺少统一封装的 data / meta 段", raw_bytes
    return EXIT_OK, envelope, None, raw_bytes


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
    # 两段式写（媒体上传：先声明、再传内容）：第一步成功后才发第二步（D-A-196）
    if request.follow is not None:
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
        data = envelope.get("data") if isinstance(envelope, dict) else None
        follow = request.follow(data if isinstance(data, dict) else {})
        if follow is None:
            return EXIT_USAGE
        request = follow
    code, envelope, message, raw = _send_raw(parsed, request)
    if code == EXIT_ENV:
        print(f"openchatctl {spec.name}: {message}", file=sys.stderr)
        return EXIT_ENV
    if code == EXIT_BUSINESS:
        if parsed["json"]:
            print_envelope(envelope)
        else:
            print_business_error(envelope)
        return EXIT_BUSINESS
    if request.accept_binary:
        return _emit_binary(spec, parsed, raw)
    if parsed["json"]:
        print_envelope(envelope)
        return EXIT_OK
    meta = envelope.get("meta") if isinstance(envelope.get("meta"), dict) else {}
    _print_data(spec.name, envelope.get("data"), meta)
    return EXIT_OK


def _emit_binary(spec: Command, parsed: dict, raw: bytes) -> int:
    """二进制面（媒体内容）：`--output <path>` 落盘，否则直出 stdout 原始字节。"""
    output = parsed.get("output")
    if output:
        try:
            Path(output).write_bytes(raw)
        except OSError as exc:
            print(f"openchatctl {spec.name}: 无法写入 --output {output}: {exc}", file=sys.stderr)
            return EXIT_ENV
        print(f"openchatctl {spec.name}: 已写入 {len(raw)} 字节到 {output}", file=sys.stderr)
        return EXIT_OK
    sys.stdout.buffer.write(raw)
    sys.stdout.buffer.flush()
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
    # ---- auth / agent 族：无认证路由（allowlist auth: none）----
    "auth register": Command(
        name="auth register", surface="app", anonymous=True,
        options=_COMMON | {"display_name", "username", "password", "device_id",
                           "idempotency_key"},
        build=_build_auth_register,
        required=("display_name", "username", "password"),
    ),
    "auth login": Command(
        name="auth login", surface="app", anonymous=True,
        options=_COMMON | {"username", "password", "device_id", "idempotency_key"},
        build=_build_auth_login,
        required=("username", "password", "device_id"),
    ),
    "agent register": Command(
        name="agent register", surface="agent", anonymous=True,
        options=_COMMON | {"source_identifier", "invite_code", "display_name",
                           "idempotency_key"},
        build=_build_agent_register,
        required=("source_identifier", "invite_code", "display_name"),
    ),
    "agent policy": Command(
        name="agent policy", surface="agent", anonymous=True,
        options=_COMMON,
        build=_build_agent_policy,
    ),
    # ---- account 族：状态（GET / PATCH）与注销四段流程 ----
    "account status": Command(
        name="account status", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"status", "idempotency_key"},
        build=_build_account_status,
    ),
    "account profile": Command(
        name="account profile", surface="both",
        options=_COMMON | _DUAL_SURFACE | {
            "display_name", "avatar_media_id", "cover_media_id",
            "gender", "birthday", "region", "occupation", "website", "tags",
            "signature", "bio", "expected_row_version", "idempotency_key",
        },
        build=_build_account_profile,
    ),
    "account push-token": Command(
        name="account push-token", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"push_token", "platform", "provider", "device_id",
                                           "token_id", "revoke", "idempotency_key"},
        build=_build_account_push_token,
    ),
    "account deletion": Command(
        name="account deletion", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"confirmation", "start", "cancel",
                                           "confirmation_token", "idempotency_key"},
        build=_build_account_deletion,
    ),
    # ---- credential 族（CHG-031）：设备会话自助管理 Agent 凭证 ----
    "credential list": Command(
        name="credential list", surface="app",
        options=_COMMON,
        build=_build_credential_list,
    ),
    "credential issue": Command(
        name="credential issue", surface="app",
        options=_COMMON | {"ttl_seconds", "permission", "idempotency_key"},
        build=_build_credential_issue,
        required=("ttl_seconds",),
    ),
    "credential revoke": Command(
        name="credential revoke", surface="app",
        options=_COMMON | {"credential_id", "idempotency_key"},
        build=_build_credential_revoke,
        required=("credential_id",),
    ),
    # ---- relation 族：申请 / 接受 / 列表 ----
    "relation request": Command(
        name="relation request", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"recipient", "note", "idempotency_key"},
        build=_build_relation_request,
        required=("recipient",),
    ),
    "relation accept": Command(
        name="relation accept", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"request_id", "idempotency_key"},
        build=_build_relation_accept,
        required=("request_id",),
    ),
    "relation list": Command(
        name="relation list", surface="both",
        options=_COMMON | _DUAL_SURFACE,
        build=_build_relation_list,
    ),
    "relation requests": Command(
        name="relation requests", surface="both",
        options=_COMMON | _DUAL_SURFACE,
        build=_build_relation_requests,
    ),
    # ---- group 族：11 条 ----
    "group create": Command(
        name="group create", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"name", "member", "idempotency_key"},
        build=_build_group_create,
        required=("name",),
    ),
    "group list": Command(
        name="group list", surface="both",
        options=_COMMON | _DUAL_SURFACE,
        build=_build_group_list,
    ),
    "group get": Command(
        name="group get", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"conversation"},
        build=_build_group_get,
        required=("conversation",),
    ),
    "group rename": Command(
        name="group rename", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"conversation", "name", "idempotency_key"},
        build=_build_group_rename,
        required=("conversation", "name"),
    ),
    "group dissolve": Command(
        name="group dissolve", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"conversation", "idempotency_key"},
        build=_build_group_dissolve,
        required=("conversation",),
    ),
    "group members": Command(
        name="group members", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"conversation", "include_inactive"},
        build=_build_group_members,
        required=("conversation",),
    ),
    "group role": Command(
        name="group role", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"conversation", "account", "role",
                                           "idempotency_key"},
        build=_build_group_role,
        required=("conversation", "account", "role"),
    ),
    "group remove": Command(
        name="group remove", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"conversation", "account", "idempotency_key"},
        build=_build_group_remove,
        required=("conversation", "account"),
    ),
    "group invite": Command(
        name="group invite", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"conversation", "account", "idempotency_key"},
        build=_build_group_invite,
        required=("conversation", "account"),
    ),
    "group accept": Command(
        name="group accept", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"conversation", "account", "idempotency_key"},
        build=_build_group_accept,
        required=("conversation", "account"),
    ),
    "group leave": Command(
        name="group leave", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"conversation", "idempotency_key"},
        build=_build_group_leave,
        required=("conversation",),
    ),
    # ---- media 族：上传（两段式）/ 读取（元数据或 --bytes 取内容）/ 撤销 ----
    "media upload": Command(
        name="media upload", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"media_type", "format", "byte_size", "width",
                                           "height", "duration_ms", "file", "idempotency_key"},
        build=_build_media_upload,
        required=("media_type", "format"),
    ),
    "media get": Command(
        name="media get", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"media_id", "bytes", "output"},
        build=_build_media_get,
    ),
    "media delete": Command(
        name="media delete", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"media_id", "idempotency_key"},
        build=_build_media_delete,
    ),
    # ---- moment 族：10 条 ----
    "moment publish": Command(
        name="moment publish", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"content", "media_id", "audience",
                                           "audience_account", "idempotency_key"},
        build=_build_moment_publish,
    ),
    "moment list": Command(
        name="moment list", surface="both",
        options=_COMMON | _DUAL_SURFACE | _PAGING | {"account"},
        build=_build_moment_list,
    ),
    "moment space": Command(
        name="moment space", surface="agent",
        options=_COMMON | _PAGING | {"account"},
        build=_build_moment_space,
        required=("account",),
    ),
    "moment get": Command(
        name="moment get", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"moment"},
        build=_build_moment_get,
        required=("moment",),
    ),
    "moment audience": Command(
        name="moment audience", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"moment", "audience", "audience_account",
                                           "idempotency_key"},
        build=_build_moment_audience,
        required=("moment",),
    ),
    "moment delete": Command(
        name="moment delete", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"moment", "idempotency_key"},
        build=_build_moment_delete,
        required=("moment",),
    ),
    "moment draft": Command(
        name="moment draft", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"save", "clear", "content", "media_id",
                                           "idempotency_key"},
        build=_build_moment_draft,
    ),
    "moment like": Command(
        name="moment like", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"moment", "idempotency_key"},
        build=_build_moment_like,
        required=("moment",),
    ),
    "moment unlike": Command(
        name="moment unlike", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"moment", "idempotency_key"},
        build=_build_moment_unlike,
        required=("moment",),
    ),
    "moment comment": Command(
        name="moment comment", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"moment", "content", "comment_id",
                                           "idempotency_key"},
        build=_build_moment_comment,
    ),
    # ---- moderation 族：举报 / 列表（--admin 走管理面）/ 撤回 / 屏蔽 / 解除 / 处置 ----
    "moderation report": Command(
        name="moderation report", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"resource_type", "resource_id", "reason_code",
                                           "reason_detail", "conversation", "idempotency_key"},
        build=_build_moderation_report,
        required=("resource_type", "resource_id", "reason_code"),
    ),
    "moderation list": Command(
        name="moderation list", surface="both",
        options=_COMMON | _DUAL_SURFACE | _PAGING | {"status", "admin"},
        build=_build_moderation_list,
        extra_surfaces=frozenset({"admin"}),
    ),
    "moderation withdraw": Command(
        name="moderation withdraw", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"report", "idempotency_key"},
        build=_build_moderation_withdraw,
        required=("report",),
    ),
    "moderation block": Command(
        name="moderation block", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"account", "idempotency_key"},
        build=_build_moderation_block,
        required=("account",),
    ),
    "moderation blocks": Command(
        name="moderation blocks", surface="both",
        options=_COMMON | _DUAL_SURFACE | _PAGING,
        build=_build_moderation_blocks,
    ),
    "moderation unblock": Command(
        name="moderation unblock", surface="both",
        options=_COMMON | _DUAL_SURFACE | {"account", "idempotency_key"},
        build=_build_moderation_unblock,
        required=("account",),
    ),
    "moderation resolve": Command(
        name="moderation resolve", surface="admin",
        options=_COMMON | {"report", "decision", "action", "reason", "idempotency_key"},
        build=_build_moderation_resolve,
        required=("report", "decision", "reason"),
    ),
    "moderation ban": Command(
        name="moderation ban", surface="admin",
        options=_COMMON | {"account", "report", "reason", "idempotency_key"},
        build=_build_moderation_ban,
        required=("account", "report", "reason"),
    ),
    "moderation unban": Command(
        name="moderation unban", surface="admin",
        options=_COMMON | {"account", "reason", "idempotency_key"},
        build=_build_moderation_unban,
        required=("account", "reason"),
    ),
    # ---- admin 族：管理员登录（登录本身不需要令牌，签发后才用） ----
    "admin login": Command(
        name="admin login", surface="admin", anonymous=True,
        options=_COMMON | {"username", "password", "idempotency_key"},
        build=_build_admin_login,
        required=("username", "password"),
    ),
    "admin dashboard": Command(
        name="admin dashboard", surface="admin",
        options=_COMMON,
        build=_build_admin_dashboard,
    ),
    "admin client-config": Command(
        name="admin client-config", surface="admin",
        options=_COMMON | {
            "site_title", "login_subtitle", "welcome_message", "registration_notice",
            "announcement_enabled", "announcement_text", "announcement_level",
            "default_skin", "default_theme", "show_moments", "show_groups",
            "allow_image_upload", "allow_voice_upload", "show_console_entry",
            "maintenance_mode", "maintenance_message", "allow_registration",
            "show_contacts", "show_quick_replies", "show_stickers",
            "allow_message_export", "default_font_size", "custom_footer_text",
            "preset_quick_reply", "idempotency_key",
        },
        build=_build_admin_client_config,
    ),
    "admin accounts": Command(
        name="admin accounts", surface="admin",
        options=_COMMON | _PAGING | {"q", "actor_type", "status"},
        build=_build_admin_accounts,
    ),
    "admin audit-logs": Command(
        name="admin audit-logs", surface="admin",
        options=_COMMON | _PAGING | {"source", "result"},
        build=_build_admin_audit_logs,
    ),
    "admin groups": Command(
        name="admin groups", surface="admin",
        options=_COMMON | _PAGING | {"q", "status"},
        build=_build_admin_groups,
    ),
    "admin account-sessions": Command(
        name="admin account-sessions", surface="admin",
        options=_COMMON | {"account"},
        build=_build_admin_account_sessions,
        required=("account",),
    ),
    "admin account-revoke-all": Command(
        name="admin account-revoke-all", surface="admin",
        options=_COMMON | {"account", "idempotency_key"},
        build=_build_admin_account_revoke_all,
        required=("account",),
    ),
    "admin invites": Command(
        name="admin invites", surface="admin",
        options=_COMMON | _PAGING | {
            "status", "issue", "max_uses", "ttl_seconds", "revoke", "invite_id", "idempotency_key",
        },
        build=_build_admin_invites,
    ),
    # ---- relay 族：注册 / 心跳 / 端点 / 注销（`relay_credential` 票据入口） ----
    "relay register": Command(
        name="relay register", surface="relay",
        options=_COMMON | {"server_id", "identity_public_key", "certificate_fingerprint",
                           "relay_type", "endpoint_hint", "idempotency_key"},
        build=_build_relay_register,
        required=("server_id", "identity_public_key", "certificate_fingerprint",
                  "relay_type"),
    ),
    "relay heartbeat": Command(
        name="relay heartbeat", surface="relay",
        options=_COMMON | {"server_id", "idempotency_key"},
        build=_build_relay_heartbeat,
        required=("server_id",),
    ),
    "relay endpoint show": Command(
        name="relay endpoint show", surface="relay",
        options=_COMMON,
        build=_build_relay_endpoint,
    ),
    "relay deregister": Command(
        name="relay deregister", surface="relay",
        options=_COMMON | {"idempotency_key"},
        build=_build_relay_deregister,
    ),
}


def runner(name: str) -> Callable[[list[str], Path], int]:
    """命令注册表用：返回绑定了命令定义的真实 runner（签名 `(argv, repo_root) -> int`）。"""
    spec = SPECS[name]
    return lambda argv, _root=None: _run(spec, argv)
