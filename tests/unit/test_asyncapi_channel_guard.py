"""AsyncAPI 的事件通道地址必须登记在 allowlist 前缀里，通道消息必须解析到已声明消息（D-A-292）。

背景：`contracts/asyncapi/openchat.events.v1.yaml` 是事件面的唯一契约源——`channels.*.address`
声明第三方「往哪里订阅 / 往哪里回调」，`channels.*.messages` 引用 `components.messages`。
Agent 实时事件流的地址 `/ws/agent/v1` 在实现侧只出现一次
（`server/jvm/.../AgentWebSocketRoutes.kt` 的 `webSocket("/ws/agent/v1")`），其正确性完全依赖
契约与实现两侧**人工保持**一致。

实测取证（先测后施工）：把 `agentWebSocket` 通道的 `address: /ws/agent/v1` 改成
`/ws/agent/v999` →
`test_contract_event_reference_guard` / `test_route_doc_event_guard` /
`test_docs_config_name_guard` 共 **19 项全 OK**，`contract validate: OK (CK-01)`、
`contract diff: OK`。**没有任何一层核 AsyncAPI 的通道地址**。

后果：第三方照 AsyncAPI 连 `/ws/agent/v999` 会一直被拒（实现侧只有 `/ws/agent/v1`），
同时 `routes.allowlist.yaml` 的 `/ws/agent/v1` 前缀下**没有任何路由**被登记为「有人订阅」，
两侧各自自洽、整体不通；排障方向会先怀疑 WebSocket 握手 / 鉴权，而不是契约笔误。

判据：

1. 通道的 `address` 若是**绝对路径**（以 `/` 开头，即不依赖部署者填值的模板地址），
   必须命中 `routes.allowlist.yaml` 的 `prefixes` 之一；
2. 通道 `messages` 的每个键必须解析到同文件 `components.messages` 里已声明的消息；
3. 扫描面非平凡 + 活体（≥2 个通道 / ≥2 处消息引用 / 活体通道 `agentWebSocket` 的地址
   必须是 `/ws/agent/v1`，且模板地址 `{agent_webhook_url}` 必须被正确跳过）；
4. 纯函数负向自证（未登记路径判红 / 已登记放行 / 模板地址跳过 / 悬空消息判红 /
   空文档不误报 / 空前缀表时任何绝对地址都判红）。

口径取舍（宁窄不宽，同 D-A-272 … 291）：

- **只判绝对路径地址**，不判 `{agent_webhook_url}` 这类模板地址——它由部署者填值，
  本机无法验证其最终形态，强行校验会造假阳性；
- 不判通道地址与「实现里是否存在该路由」——WebSocket 不登记在 `routes.allowlist.yaml` 的
  `routes` 列表里（只有前缀），实现侧对应关系由 `AgentWebSocketRoutesTest` 守着；
- 不判 `operations`（本仓 AsyncAPI 未使用该段，实测不存在），不判 `servers.host`
  （部署者提供，规格 10.16 已明确）。
"""

from __future__ import annotations

import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ASYNCAPI = REPO_ROOT / "contracts" / "asyncapi" / "openchat.events.v1.yaml"
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

MIN_CHANNELS = 2
MIN_MESSAGE_REFS = 2
LIVE_CHANNEL = "agentWebSocket"
LIVE_ADDRESS = "/ws/agent/v1"
TEMPLATE_ADDRESS = "{agent_webhook_url}"


def load_asyncapi(path: Path = ASYNCAPI) -> dict:
    return yaml.safe_load(path.read_text(encoding="utf-8")) or {}


def load_prefixes(path: Path = ALLOWLIST) -> list[str]:
    data = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    prefixes = data.get("prefixes") or {}
    if isinstance(prefixes, dict):
        return [str(name).strip() for name in prefixes]
    return [str(name).strip() for name in prefixes]


def is_absolute_path(address: str) -> bool:
    return address.startswith("/")


def declared_messages(document: dict) -> set[str]:
    return {str(name).strip() for name in ((document.get("components") or {}).get("messages") or {})}


def channel_address_problems(document: dict, prefixes: list[str]) -> list[str]:
    """绝对路径的通道地址必须命中已登记前缀；纯函数便于自证。"""
    problems: list[str] = []
    registered = {prefix.rstrip("/") for prefix in prefixes}
    for name, channel in (document.get("channels") or {}).items():
        if not isinstance(channel, dict):
            continue
        address = str(channel.get("address", "")).strip()
        if not address or not is_absolute_path(address):
            continue
        if address.rstrip("/") not in registered:
            problems.append(
                f"channels.{name}.address = `{address}` 不在 routes.allowlist.yaml 的 prefixes 里"
                f"（已登记前缀 {sorted(registered) or '[]'}）；"
                f"第三方会按此地址订阅一个未登记的通道"
            )
    return problems


def iter_channel_messages(channel: dict):
    """通道内的消息条目：AsyncAPI 3.0 是 {局部名: {消息}}，2.x 是 [{消息}] 列表。"""
    messages = channel.get("messages") or {}
    if isinstance(messages, dict):
        for key, value in messages.items():
            yield str(key).strip(), value
    elif isinstance(messages, list):
        for index, value in enumerate(messages):
            yield f"[{index}]", value


def channel_message_problems(document: dict) -> list[str]:
    """通道消息必须解析到 components.messages；纯函数便于自证。

    通道内的键是**该通道的局部名**（实测 `eventEnvelope`），真正的解析目标是 `$ref`
    指向的 `#/components/messages/EventEnvelope`；故判据核的是引用目标而不是局部名。
    """
    problems: list[str] = []
    declared = declared_messages(document)
    for name, channel in (document.get("channels") or {}).items():
        if not isinstance(channel, dict):
            continue
        for key, value in iter_channel_messages(channel):
            ref = value.get("$ref") if isinstance(value, dict) else None
            if not isinstance(ref, str):
                # 内联消息（无 $ref）：本仓未使用，按最保守口径不判
                continue
            if not ref.startswith("#/components/messages/"):
                problems.append(
                    f"channels.{name}.messages.{key} 的 $ref `{ref}` 不是 "
                    f"`#/components/messages/<名>` 形态，无法解析到同文件已声明的消息"
                )
                continue
            target = ref[len("#/components/messages/"):].strip()
            if target not in declared:
                problems.append(
                    f"channels.{name}.messages.{key} 的 $ref 指向未声明的消息 `{target}`；"
                    f"components.messages 只有 {sorted(declared) or '[]'}"
                )
    return problems


class AsyncApiChannelGuardTest(unittest.TestCase):
    def test_absolute_channel_addresses_are_registered_prefixes(self):
        problems = channel_address_problems(load_asyncapi(), load_prefixes())
        self.assertEqual(
            problems, [],
            "AsyncAPI 通道的绝对路径地址必须在 allowlist 前缀里登记；"
            "否则第三方照契约订阅的通道实现侧根本不存在",
        )

    def test_channel_messages_resolve_to_declared_messages(self):
        problems = channel_message_problems(load_asyncapi())
        self.assertEqual(
            problems, [],
            "通道 messages 的每个键必须解析到 components.messages 已声明的消息",
        )

    def test_scan_surface_is_nontrivial_and_live(self):
        document = load_asyncapi()
        channels = document.get("channels") or {}
        self.assertGreaterEqual(len(channels), MIN_CHANNELS,
                                f"只读到 {len(channels)} 个通道，疑似解析失效")

        message_refs = sum(len((c.get("messages") or {})) for c in channels.values() if isinstance(c, dict))
        self.assertGreaterEqual(message_refs, MIN_MESSAGE_REFS,
                                f"只读到 {message_refs} 处通道消息引用，疑似解析失效")

        self.assertIn(LIVE_CHANNEL, channels, f"活体通道 {LIVE_CHANNEL} 不在契约里，判据可能空转")
        address = str(channels[LIVE_CHANNEL].get("address", "")).strip()
        self.assertEqual(address, LIVE_ADDRESS,
                         f"活体通道 {LIVE_CHANNEL} 的地址应为 {LIVE_ADDRESS}，实测 {address}")

        # 模板地址必须被正确跳过（否则判据会因部署者填值而误报）
        template_channels = [
            name for name, channel in channels.items()
            if isinstance(channel, dict) and str(channel.get("address", "")).strip() == TEMPLATE_ADDRESS
        ]
        self.assertTrue(template_channels, f"模板地址 {TEMPLATE_ADDRESS} 不在契约里，跳过逻辑未被覆盖")

        prefixes = load_prefixes()
        self.assertGreaterEqual(len(prefixes), 5, f"只读到 {len(prefixes)} 个前缀，疑似解析失效")
        self.assertIn(LIVE_ADDRESS, prefixes, f"活体前缀 {LIVE_ADDRESS} 未登记，判据可能空转")

    def test_pure_function_negative_selfcheck(self):
        def document(address: str, messages: dict | None = None,
                     declared: list[str] | None = None) -> dict:
            return {
                "channels": {"probeChannel": {
                    "address": address,
                    "messages": messages if messages is not None else {"EventEnvelope": {}},
                }},
                "components": {"messages": {name: {} for name in (declared or ["EventEnvelope"])}},
            }

        prefixes = ["/api/app/v1", "/ws/agent/v1"]

        # 已登记 → 放行
        self.assertEqual(channel_address_problems(document("/ws/agent/v1"), prefixes), [])
        # 未登记 → 判红并点名地址
        problems = channel_address_problems(document("/ws/agent/v999"), prefixes)
        self.assertEqual(len(problems), 1)
        self.assertIn("/ws/agent/v999", problems[0])
        self.assertIn("probeChannel", problems[0])
        # 模板地址 → 跳过（部署者填值，不参与判定）
        self.assertEqual(channel_address_problems(document("{agent_webhook_url}"), prefixes), [])
        # 空前缀表 → 任何绝对地址都判红
        self.assertEqual(len(channel_address_problems(document("/ws/agent/v1"), [])), 1)
        # 空文档不误报
        self.assertEqual(channel_address_problems({}, prefixes), [])
        self.assertEqual(channel_address_problems({"channels": {}}, prefixes), [])

        # --- 消息引用 ---
        ok_messages = {"eventEnvelope": {"$ref": "#/components/messages/EventEnvelope"}}
        self.assertEqual(channel_message_problems(
            document("/ws/agent/v1", messages=ok_messages, declared=["EventEnvelope"])), [])

        # 悬空引用 → 判红并点名目标与通道
        ghost = {"eventEnvelope": {"$ref": "#/components/messages/GhostMessage"}}
        problems = channel_message_problems(
            document("/ws/agent/v1", messages=ghost, declared=["EventEnvelope"]))
        self.assertEqual(len(problems), 1)
        self.assertIn("GhostMessage", problems[0])
        self.assertIn("probeChannel", problems[0])

        # 非 components.messages 形态的 $ref → 判红（不给模糊匹配留绕过面）
        wrong_shape = {"eventEnvelope": {"$ref": "#/components/schemas/EventEnvelope"}}
        self.assertEqual(len(channel_message_problems(
            document("/ws/agent/v1", messages=wrong_shape, declared=["EventEnvelope"]))), 1)

        self.assertEqual(channel_message_problems({}), [])


if __name__ == "__main__":
    unittest.main()
