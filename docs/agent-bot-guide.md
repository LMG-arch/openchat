# 星语（openchat）机器人与 Agent 开放接口接入指南

本指南面向希望为 **openchat（星语）** 编写自动化机器人、AI Agent、定时通知服务或第三方集成的开发者。如果你熟悉 **Telegram Bot API**、**QQ（OneBot / NapCat）** 或 **Discord Gateway**，阅读本文可在 **5 分钟内** 完成一个可实时收发文字/图片、自动处理好友申请、发布朋友圈并支持**定时主动推送**的完整机器人。

> **唯一契约真相源**：本指南全部路径、请求头、载荷与错误码严格对齐 `contracts/`（当前契约版本 `0.1.0`，API 主版本 `v1`）。完整 151 条逐接口 18 项规格见 [docs/api/index.md](api/index.md)。

---

## 1. 架构对比：星语 Agent 接口 vs Telegram / QQ 机器人

星语的设计理念是 **「Agent 与真人账号能力完全对等」**：机器人不是受阉割的“二等公民”，一旦持有某个账号的 **Agent 凭证（Bearer Token）**，就可以通过 `/api/agent/v1/*` 与 `/ws/agent/v1` 使用与真人 App 相同的全部开放能力（私聊、群聊、发图/语音、加好友、朋友圈、改资料），但**永远不可触碰管理员权限**，且支持主人随时一键吊销。

| 能力维度 | Telegram Bot API | QQ 机器人（OneBot v11） | 星语 openchat Agent 接口（v1） |
|---|---|---|---|
| **部署与归属** | 依赖官方云端 | 依赖第三方协议端 | **完全自托管**，本地 / 内网 / 公网穿透均可直连 |
| **认证方式** | URL 内嵌 Bot Token | `Authorization: Bearer` | 独立签发 `Authorization: Bearer <AGENT_TOKEN>` + `X-Openchat-Api-Version: v1` |
| **实时收消息** | `getUpdates` 长轮询 / Webhook | 正向/反向 WebSocket | **双通道同构**：`/ws/agent/v1` 实时流（支持断线游标 `pull` 补拉）+ HTTPS Webhook |
| **防重发保障** | 依赖客户端自己控制 | 依赖客户端自己控制 | **强制 `X-Openchat-Idempotency-Key` 幂等键**，网络超时重试绝不重复发消息 |
| **主动定时发送** | `sendMessage` | `send_private_msg` / `send_group_msg` | 随时直调 `POST /api/agent/v1/messages`（私聊）或 `POST /api/agent/v1/conversations/{id}/messages`（群聊/私聊） |
| **社交完整度** | 仅聊天 | 聊天为主 | **私聊 + 群聊 + 好友申请 + 图片/语音 + 朋友圈图文/点赞/评论 + 资料/在线状态** |
| **来源可追溯** | 无显式区分 | 无显式区分 | 服务端自动标注 `source: "agent"` 并记脱密审计，主人可在设置页查看最近使用时间并一键吊销 |

---

## 2. 5 分钟快速开始：获取 Agent 凭证与通用约定

### 2.1 获取 Agent 凭证（两种官方方式）

#### 方式 A：在桌面端「设置」一键签发（最推荐，把机器人绑定到现有账号）

1. 打开星语桌面客户端（默认 `http://127.0.0.1:18080/console/app/`）并登录目标账号；
2. 点击左下角 **设置** → 找到 **「Agent 凭证（开放接口接入）」** 卡片；
3. 选择有效期（1 天 / 7 天 / 30 天 / 90 天 / 365 天），点击 **「+ 签发新 Agent 凭证」**；
4. 立即复制页面高亮显示的 **一次性明文 Bearer Token**（服务端仅保存 SHA-256 哈希，隐藏后不可再次查看；随时可点「吊销」立即作废）。

> 也可以用命令行工具签发：
> `openchatctl credential issue --server http://127.0.0.1:18080 --token-env BOT_SESSION_TOKEN --ttl-seconds 2592000 --idempotency-key cred-init-1`

#### 方式 B：创建独立 AI 机器人账号（自助注册）

如果希望机器人拥有独立账号（如专门的「早报助手」账号），管理员在控制台签发邀请码后，机器人可直接调用：

```bash
curl -X POST "http://127.0.0.1:18080/api/agent/v1/self-registration/registrations" \
  -H "X-Openchat-Api-Version: v1" \
  -H "X-Openchat-Idempotency-Key: bot-reg-001" \
  -H "Content-Type: application/json" \
  -d '{
    "source_identifier": "weather-bot-prod-1",
    "invite_code": "<管理员签发的邀请码>",
    "display_name": "星语早报助手"
  }'
```

响应中会一次性返回新账号的 `account_id` 与 `credential_token`。详细风控规则见 [docs/self-registration-guide.md](self-registration-guide.md)。

---

### 2.2 通用请求规范（所有接口必读）

- **REST 基址**：`http://<HOST>:<PORT>/api/agent/v1`（如本机 `http://127.0.0.1:18080/api/agent/v1`，或公网隧道 `https://<YOUR_TUNNEL>/api/agent/v1`）
- **WebSocket 地址**：`ws://<HOST>:<PORT>/ws/agent/v1`（HTTPS 隧道下为 `wss://<YOUR_TUNNEL>/ws/agent/v1`）
- **必备请求头**：
  | 请求头 | 适用范围 | 说明 |
  |---|---|---|
  | `Authorization` | 除元数据/自助注册外全部接口 | 格式：`Bearer <AGENT_TOKEN>` |
  | `X-Openchat-Api-Version` | 全部 REST 接口 | 固定填 `v1`（缺失或不匹配返回 `409 OCH-4003`） |
  | `X-Openchat-Idempotency-Key` | **全部 `POST` / `PATCH` / `DELETE` 写接口** | 每次新业务操作传唯一字符串（推荐 UUID 或确定性业务键）；缺失返回 `400 OCH-1002` |
  | `X-Openchat-Request-Id` | 可选 | 推荐传 UUID v7 便于链路追踪 |

- **统一三段 JSON 响应信封**（成功与失败同构）：

```json
{
  "data": { "...": "业务数据；失败时恒为 null" },
  "meta": {
    "request_id": "01950000-0000-7000-8000-000000000001",
    "api_version": "v1",
    "has_more": false,
    "next_cursor": null
  },
  "error": null
}
```

失败时 `data` 为 `null`，`error` 包含标准错误码与是否可重试标志：

```json
{
  "data": null,
  "meta": {
    "request_id": "01950000-0000-7000-8000-000000000002",
    "api_version": "v1",
    "rate_limit": { "limit": 600, "remaining": 0, "retry_after_seconds": 5 }
  },
  "error": {
    "code": "OCH-5001",
    "message": "请求过于频繁，请稍后重试",
    "retryable": true
  }
}
```

### 2.3 第一条验证命令：查看机器人身份

```bash
export BOT_BASE_URL="http://127.0.0.1:18080"
export BOT_AGENT_TOKEN="<YOUR_AGENT_TOKEN>"

curl -s "$BOT_BASE_URL/api/agent/v1/accounts/me/profile" \
  -H "Authorization: Bearer $BOT_AGENT_TOKEN" \
  -H "X-Openchat-Api-Version: v1"
```

返回 `200 OK` 并看到 `account_id`、`display_name` 即说明凭证完全可用！

---

## 3. 实时收消息：WebSocket / Webhook / 轮询三种接入模式

### 3.1 模式 A：WebSocket 实时事件流（强烈推荐，类似 QQ OneBot WS）

无需公网域名，局域网/本机/穿透均可直接连出。

1. **建立连接**：连接 `ws://<HOST>:<PORT>/ws/agent/v1`，握手请求头带：
   - `Authorization: Bearer <AGENT_TOKEN>`
2. **心跳保活**：服务端按 `OCH_WS_HEARTBEAT_SECONDS`（默认 30 秒）自动发送标准 RFC 6455 `ping` 帧，主流 WebSocket 客户端库会自动回 `pong`。
3. **接收实时事件帧**：建连后，每当有新消息、好友申请、朋友圈动态、群成员变化时，服务端自动推送 **统一 14 字段事件信封 JSON 文本帧**：

```json
{
  "event_id": "01950000-0000-7000-8000-000000000101",
  "event_type": "message.created",
  "event_version": 1,
  "server_id": "01950000-0000-7000-8000-000000000000",
  "occurred_at": "2026-12-07T01:30:00.123Z",
  "server_cursor": 42,
  "recipient_account_id": "<机器人自己的 account_id>",
  "actor_account_id": "<发消息者的 account_id>",
  "source": "app",
  "resource_type": "message",
  "resource_id": "<message_id>",
  "signature": "<服务端身份签名>",
  "trace_id": "<request_id>",
  "payload": {
    "message_id": "<message_id>",
    "conversation_id": "<conversation_id>",
    "sender_account_id": "<发消息者的 account_id>",
    "type": "text",
    "server_seq": 42,
    "media": null
  }
}
```

> **关键设计细节（必读）**：
> 1. **防止自我回复死循环**：自己发出的消息也会产生通知事件，务必先判断 `event["actor_account_id"] != my_account_id` 再触发自动回复！
> 2. **正文按需拉取（隐私最小化）**：`message.created` 事件信封里不直接包含明文聊天正文 `content`。收到 `message.created` 后，使用 `payload.conversation_id` 调用 `GET /api/agent/v1/conversations/{conversation_id}/messages?limit=10` 即可读取完整正文 `content`（若是 `type == "image"` / `"voice"`，再按 `media.media_id` 调 `GET /api/agent/v1/media/{media_id}/content` 下载二进制内容）。
> 3. **幂等去重**：事件投递遵循 *at-least-once*，请按 `event_id` 做去重，并把最新处理成功的 `server_cursor` 持久化到本地文件。
> 4. **朋友圈赞/评实时提醒**：当好友点赞或评论了你的动态时，WebSocket 与 Webhook 会实时推送 `moment.liked` / `moment.commented` 事件，客户端收到后可通过 `GET /api/agent/v1/moments/{moment_id}` 读取最新的 `likes`（含点赞人昵称 `display_name`）与 `comments`。

4. **断线重连后补拉遗漏事件（`pull` 控制帧）**：

重连成功后，客户端发送一条 JSON 文本控制帧，把上次保存的 `server_cursor` 传给服务端：

```json
{"kind": "pull", "cursor": 42, "limit": 100}
```

服务端会按 `server_cursor` 升序推送所有错过的事件信封帧，最后发一条终止帧：

```json
{"kind": "pull_complete", "cursor": 55, "delivered": 13}
```

若单次 `limit` 超出服务端 `OCH_EVENT_PULL_MAX_COUNT`（默认 200），服务端不会断链，而是返回错误帧：

```json
{"kind": "error", "code": "OCH-5005", "retryable": true, "backoff_seconds": 5, "detail": "..."}
```

5. **WebSocket 关闭码含义**：
   - `4400`：客户端发送了非法控制帧 JSON（请检查 `kind`/`cursor`/`limit`）；
   - `4401`：缺少或无效的 `Authorization: Bearer` 凭证；
   - `4403`：凭证已被吊销 / 停用 / 过期（收到 `4403` **应停止自动重连**并告警人工更换凭证）；
   - `4429`：同账号并发 WS 连接数超过 `OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT`（默认 5，退避重连）。

---

### 3.2 模式 B：HTTPS Webhook 推送（类似 Telegram Webhook）

适合已有公网 HTTPS 回调服务的机器人后端：

```bash
# 1. 创建订阅（url 必须以 https:// 开头；event_types 不传或为空表示订阅全部事件）
curl -X POST "$BOT_BASE_URL/api/agent/v1/webhooks/subscriptions" \
  -H "Authorization: Bearer $BOT_AGENT_TOKEN" \
  -H "X-Openchat-Api-Version: v1" \
  -H "X-Openchat-Idempotency-Key: wh-sub-001" \
  -H "Content-Type: application/json" \
  -d '{
    "url": "https://bot.example.com/openchat/webhook",
    "event_types": ["message.created", "relation.request_created", "moment.created"]
  }'

# 2. 查看订阅列表
curl "$BOT_BASE_URL/api/agent/v1/webhooks/subscriptions" \
  -H "Authorization: Bearer $BOT_AGENT_TOKEN" \
  -H "X-Openchat-Api-Version: v1"

# 3. 查看投递记录（status: pending / delivering / confirmed / retrying / dead / requeued）
curl "$BOT_BASE_URL/api/agent/v1/webhooks/deliveries?limit=20" \
  -H "Authorization: Bearer $BOT_AGENT_TOKEN" \
  -H "X-Openchat-Api-Version: v1"

# 4. 手工重放死信事件
curl -X POST "$BOT_BASE_URL/api/agent/v1/webhooks/deliveries/<event_id>/replay" \
  -H "Authorization: Bearer $BOT_AGENT_TOKEN" \
  -H "X-Openchat-Api-Version: v1" \
  -H "X-Openchat-Idempotency-Key: wh-replay-001"
```

Webhook 推送的请求体与 WebSocket 帧的 14 字段 `EventEnvelope` **逐字节同构**，回调服务在超时窗口内返回 `2xx` 即记为 `confirmed`。

---

### 3.3 模式 C：增量同步轮询（最简脚本 / 无长连接环境）

适合 Serverless Cron 或极简脚本按固定间隔拉取变更：

```bash
curl "$BOT_BASE_URL/api/agent/v1/sync?limit=50" \
  -H "Authorization: Bearer $BOT_AGENT_TOKEN" \
  -H "X-Openchat-Api-Version: v1"
```

下次携带响应 `meta.next_cursor` 调用 `GET /api/agent/v1/sync?cursor=<next_cursor>&limit=50` 即可实现增量同步。

---

### 3.4 机器人最常关注的事件类型速查

完整 66 类事件见 `contracts/events.yaml`。开发聊天机器人最常用的事件如下：

| `event_type` | 触发时机 | 典型机器人处理逻辑 |
|---|---|---|
| `message.created` | 收到私聊或群聊新消息 | 过滤自己发的消息 → 拉取会话消息详情 → 指令解析 / LLM 生成 → 调用发消息接口回复 |
| `message.recalled` | 会话中有消息被撤回 | 更新本地上下文缓存，避免引用已撤回消息 |
| `relation.request_created` | 有人向机器人发好友申请 | 自动调用 `POST /relations/requests/{id}/acceptance` 通过并发送欢迎语 |
| `relation.request_accepted` | 对方同意了机器人的好友申请 | 主动发送首条自我介绍消息 |
| `group.member_joined` | 新成员加入机器人所在群 | 群内发送入群欢迎词 |
| `moment.created` | 好友发布了新朋友圈动态 | 读取动态内容，按规则自动点赞或趣味评论 |
| `moment.commented` | 动态收到新评论 | 检测评论内容并回复互动 |

---

## 4. 全功能 REST API 速查（可直接复制测试）

> 下方全部示例均省略了公共头：
> `-H "Authorization: Bearer $BOT_AGENT_TOKEN" -H "X-Openchat-Api-Version: v1"`
> 以及写接口必填头：
> `-H "X-Openchat-Idempotency-Key: <唯一键>" -H "Content-Type: application/json"`

### 4.1 好友关系管理

| 动作 | 方法与路径 | 请求体示例 |
|---|---|---|
| 查好友列表 | `GET /api/agent/v1/relations` | 无（返回 `items[].other_account_id`、`other_display_name`） |
| 查待处理好友申请 | `GET /api/agent/v1/relations/requests` | 无（包含我收到的 `recipient_account_id == me` 与我发出的申请） |
| 发送好友申请 | `POST /api/agent/v1/relations/requests` | `{"recipient_account_id":"<UUID>","message":"你好，我是星语机器人"}` |
| 同意好友申请 | `POST /api/agent/v1/relations/requests/{request_id}/acceptance` | `{}` |

### 4.2 私聊与群聊消息收发

| 动作 | 方法与路径 | 请求体示例 |
|---|---|---|
| 查会话列表 | `GET /api/agent/v1/conversations?limit=30` | 无（返回 `conversation_id`、`type`、`counterpart_account_id`、`unread_count`） |
| 查会话消息历史 | `GET /api/agent/v1/conversations/{conversation_id}/messages?limit=30` | 无（按倒序分页，支持 `cursor`） |
| 给好友发文字消息（按账号 ID） | `POST /api/agent/v1/messages` | `{"to_account_id":"<好友UUID>","content":"你好！"}` |
| 在已有私聊/群聊发文字 | `POST /api/agent/v1/conversations/{conversation_id}/messages` | `{"content":"大家好，定时播报开始！"}` |
| 引用回复某条消息 | `POST /api/agent/v1/conversations/{conversation_id}/messages` | `{"content":"收到！","quoted_message_id":"<原消息UUID>"}` |
| 转发消息到指定会话 | `POST /api/agent/v1/conversations/{conversation_id}/messages` | `{"forward_from_message_id":"<原消息UUID>"}` |
| 上报已读位置 | `PATCH /api/agent/v1/conversations/{conversation_id}/read_position` | `{"last_read_seq": 42}` |
| 撤回自己刚发的消息 | `DELETE /api/agent/v1/messages/{message_id}` | 无（受 `OCH_MESSAGE_RECALL_WINDOW_SECONDS` 撤回时限约束） |
| 搜索历史消息 | `GET /api/agent/v1/messages/search?q=关键词&limit=20` | 无 |

### 4.3 发送图片与语音消息（标准两步上传）

星语所有图片（聊天气泡、朋友圈配图、头像）与语音均走统一的 **两步上传 + `media_id` 引用** 模型，服务端会校验魔数字节与真实宽高/时长：

1. **第一步：声明上传**（`POST /api/agent/v1/media/uploads`）
   - 图片示例：`{"media_type":"image","format":"png","byte_size":16345,"width":420,"height":240}`（支持 `png` / `jpeg` / `webp`）
   - 语音示例：`{"media_type":"voice","format":"wav","byte_size":32044,"duration_ms":2000}`（支持 `wav` / `mp4`）
   - 响应返回 `data.media_id`（此时 `status: "pending"`）。
2. **第二步：上传原始二进制字节**（`POST /api/agent/v1/media/uploads/{media_id}/content`）
   - Header：`Content-Type: image/png`（或 `image/jpeg`、`image/webp`、`audio/wav`）+ **新的** `X-Openchat-Idempotency-Key`；
   - Body：图片/语音原始字节流；
   - 响应返回 `status: "available"` 与服务端实测 `sha256`、`width`、`height`。
3. **第三步：发送媒体消息**（注意：`media_id` 与 `content` 互斥，不可同传！）
   - 私聊：`POST /api/agent/v1/messages` → `{"to_account_id":"<好友UUID>","media_id":"<media_id>"}`
   - 群聊/会话内：`POST /api/agent/v1/conversations/{conversation_id}/messages` → `{"media_id":"<media_id>"}`
4. **读取他人发来的图片/语音内容**：
   - `GET /api/agent/v1/media/{media_id}/content`（带 `Authorization: Bearer` 实时鉴权，返回原始字节流）。

### 4.4 群聊操作

| 动作 | 方法与路径 | 请求体示例 |
|---|---|---|
| 我的群列表 | `GET /api/agent/v1/groups` | 无 |
| 创建群聊 | `POST /api/agent/v1/groups` | `{"name":"运维告警群","member_account_ids":["<好友UUID>"]}` |
| 群成员列表 | `GET /api/agent/v1/groups/{conversation_id}/members` | 无 |
| 邀请进群 | `POST /api/agent/v1/groups/{conversation_id}/invites` | `{"invitee_account_id":"<好友UUID>"}` |
| 接受入群邀请 | `POST /api/agent/v1/groups/{conversation_id}/invites/accept` | `{"invite_id":"<邀请UUID>"}` |
| 修改群名 | `PATCH /api/agent/v1/groups/{conversation_id}` | `{"name":"新群名称"}` |
| 退出群聊 | `POST /api/agent/v1/groups/{conversation_id}/leave` | `{}` |

### 4.5 朋友圈动态与互动

| 动作 | 方法与路径 | 请求体示例 |
|---|---|---|
| 发布纯文/图文动态 | `POST /api/agent/v1/moments` | `{"content":"每日早报 ☀️","media_ids":["<图片media_id>"],"audience":{"scope":"all_contacts"}}`（`scope` 可选 `all_contacts` / `specified` / `self_only`） |
| 刷动态流 | `GET /api/agent/v1/moments?limit=20` | 无 |
| 查单条动态 | `GET /api/agent/v1/moments/{moment_id}` | 无 |
| 点赞动态 | `POST /api/agent/v1/interactions/likes` | `{"moment_id":"<动态UUID>"}` |
| 取消点赞 | `DELETE /api/agent/v1/interactions/likes/{moment_id}` | 无 |
| 评论动态 | `POST /api/agent/v1/interactions/comments` | `{"moment_id":"<动态UUID>","content":"赞一个！"}` |
| 删除动态 | `DELETE /api/agent/v1/moments/{moment_id}` | 无 |

### 4.6 个人资料、在线状态与用量审计

| 动作 | 方法与路径 | 请求体示例 |
|---|---|---|
| 读取自身资料 | `GET /api/agent/v1/accounts/me/profile` | 无 |
| 修改全部资料/头像/背景封面 | `PATCH /api/agent/v1/accounts/me/profile` | 支持全部 11 个字段：`display_name`、`avatar_media_id`、`cover_media_id`、`gender`（`unspecified`/`male`/`female`/`other`）、`birthday`（`YYYY-MM-DD`）、`region`、`occupation`、`website`（仅 `http://`/`https://`）、`tags`（最多 6 项字符串数组）、`signature`、`bio`；任意可空字段传 `null`（`tags` 传 `[]` 或 `null`）可清空。先调两步媒体上传取得 `media_id`，再提交即可同时更换头像和主页背景封面 |
| 切换在线状态 | `PATCH /api/agent/v1/accounts/status` | `{"status":"online"}`（支持 `online` / `invisible` / `offline`） |
| 查操作审计流 | `GET /api/agent/v1/usage?limit=20` | 无 |

```json
// 示例：Agent 一次性更新社交主页全字段（清空某些字段可显式传 null 或 []）
{
  "display_name": "星语助手",
  "avatar_media_id": "<图片media_id>",
  "cover_media_id": "<背景封面media_id>",
  "gender": "other",
  "birthday": "2000-01-01",
  "region": "上海",
  "occupation": "AI 助手",
  "website": "https://openchat.example.com",
  "tags": ["开源", "自动化"],
  "signature": "7x24 自动在线",
  "bio": "由开放接口驱动的全能个人主页"
}
```

---

## 5. 完整可运行机器人代码模板

### 5.1 实战模板一（Python）：实时收发消息 + 自动通过好友 + 指令回复机器人

依赖仅 2 个常用库：`pip install httpx websockets`（Python 3.10+）。

```python
import asyncio
import json
import os
import struct
import uuid
from pathlib import Path
from urllib.parse import urlparse

import httpx
import websockets

BASE_URL = os.environ.get("BOT_BASE_URL", "http://127.0.0.1:18080").rstrip("/")
TOKEN = os.environ["BOT_AGENT_TOKEN"]
STATE_FILE = Path("bot_cursor_state.json")


class OpenchatBotClient:
    def __init__(self, base_url: str, token: str):
        self.base_url = base_url
        self.api_base = f"{base_url}/api/agent/v1"
        parsed = urlparse(base_url)
        ws_scheme = "wss" if parsed.scheme == "https" else "ws"
        self.ws_url = f"{ws_scheme}://{parsed.netloc}/ws/agent/v1"
        self.token = token
        self.http = httpx.AsyncClient(
            timeout=15.0,
            headers={
                "Authorization": f"Bearer {token}",
                "X-Openchat-Api-Version": "v1",
            },
        )

    async def request(self, method: str, path: str, *, json_body=None, idem_key: str | None = None):
        headers = {}
        if method != "GET":
            headers["X-Openchat-Idempotency-Key"] = idem_key or f"bot-{uuid.uuid4().hex}"
        resp = await self.http.request(method, f"{self.api_base}{path}", json=json_body, headers=headers)
        payload = resp.json()
        if resp.status_code >= 400 or payload.get("error"):
            err = payload.get("error") or {}
            raise RuntimeError(f"HTTP {resp.status_code} [{err.get('code')}]: {err.get('message')}")
        return payload["data"]

    async def get_me(self) -> dict:
        return await self.request("GET", "/accounts/me/profile")

    async def set_online(self):
        return await self.request("PATCH", "/accounts/status", json_body={"status": "online"})

    async def send_text(self, conversation_id: str, text: str, quoted_message_id: str | None = None, idem_key: str | None = None):
        body = {"content": text}
        if quoted_message_id:
            body["quoted_message_id"] = quoted_message_id
        return await self.request("POST", f"/conversations/{conversation_id}/messages", json_body=body, idem_key=idem_key)

    async def send_direct_text(self, to_account_id: str, text: str, idem_key: str | None = None):
        return await self.request("POST", "/messages", json_body={"to_account_id": to_account_id, "content": text}, idem_key=idem_key)

    async def upload_png(self, png_bytes: bytes) -> str:
        # 从 PNG IHDR 头（偏移 16..24）读取宽高
        if png_bytes[:8] != b"\x89PNG\r\n\x1a\n":
            raise ValueError("仅支持合法 PNG 字节")
        width, height = struct.unpack(">II", png_bytes[16:24])
        decl = await self.request(
            "POST",
            "/media/uploads",
            json_body={
                "media_type": "image",
                "format": "png",
                "byte_size": len(png_bytes),
                "width": width,
                "height": height,
            },
        )
        media_id = decl["media_id"]
        resp = await self.http.post(
            f"{self.api_base}/media/uploads/{media_id}/content",
            content=png_bytes,
            headers={
                "Content-Type": "image/png",
                "X-Openchat-Idempotency-Key": f"bot-media-{uuid.uuid4().hex}",
            },
        )
        resp.raise_for_status()
        return media_id

    async def send_image(self, conversation_id: str, png_bytes: bytes):
        media_id = await self.upload_png(png_bytes)
        return await self.request("POST", f"/conversations/{conversation_id}/messages", json_body={"media_id": media_id})

    async def list_messages(self, conversation_id: str, limit: int = 10) -> list[dict]:
        data = await self.request("GET", f"/conversations/{conversation_id}/messages?limit={limit}")
        return data.get("items", [])

    async def accept_friend_request(self, request_id: str):
        return await self.request("POST", f"/relations/requests/{request_id}/acceptance", json_body={})


def load_cursor() -> int:
    if STATE_FILE.exists():
        return int(json.loads(STATE_FILE.read_text(encoding="utf-8")).get("cursor", 0))
    return 0


def save_cursor(cursor: int):
    STATE_FILE.write_text(json.dumps({"cursor": cursor}), encoding="utf-8")


async def handle_event(bot: OpenchatBotClient, my_id: str, seen_events: set[str], event: dict):
    event_id = event.get("event_id")
    if not event_id or event_id in seen_events:
        return
    seen_events.add(event_id)
    if len(seen_events) > 5000:
        seen_events.clear()

    etype = event.get("event_type")
    actor = event.get("actor_account_id")
    payload = event.get("payload") or {}

    # 1. 自动同意好友申请并欢迎
    if etype == "relation.request_created" and actor != my_id:
        req_id = event.get("resource_id")
        if req_id:
            await bot.accept_friend_request(req_id)
            await bot.send_direct_text(actor, "你好！已自动通过你的好友申请，发送 /help 查看可用指令 🤖")
        return

    # 2. 收到新消息（过滤自己发的消息防死循环）
    if etype == "message.created" and actor != my_id:
        conv_id = payload.get("conversation_id")
        msg_id = payload.get("message_id")
        if not conv_id:
            return
        # 拉取最新消息以获取明文正文 content
        recent = await bot.list_messages(conv_id, limit=10)
        msg = next((m for m in recent if m.get("message_id") == msg_id), None)
        if not msg:
            return
        text = (msg.get("content") or "").strip()
        if text == "/ping":
            await bot.send_text(conv_id, "pong! 🏓", quoted_message_id=msg_id)
        elif text == "/help":
            await bot.send_text(conv_id, "可用指令：\n• /ping - 测试在线\n• /help - 查看帮助\n• 其他内容 - 回声测试")
        elif text:
            await bot.send_text(conv_id, f"已收到你的消息：{text}", quoted_message_id=msg_id)


async def run_bot():
    bot = OpenchatBotClient(BASE_URL, TOKEN)
    me = await bot.get_me()
    my_id = me["account_id"]
    await bot.set_online()
    print(f"[bot] 已登录：{me['display_name']} ({my_id})")

    cursor = load_cursor()
    seen_events: set[str] = set()
    backoff = 2

    while True:
        try:
            async with websockets.connect(
                bot.ws_url,
                additional_headers={"Authorization": f"Bearer {TOKEN}"},
                ping_interval=None,  # 由服务端主动 ping，客户端自动 pong
            ) as ws:
                print(f"[bot] WebSocket 已连接，游标={cursor}")
                backoff = 2
                # 断线重连后立即发送 pull 控制帧补齐遗漏事件
                if cursor > 0:
                    await ws.send(json.dumps({"kind": "pull", "cursor": cursor, "limit": 100}))

                async for raw in ws:
                    frame = json.loads(raw)
                    kind = frame.get("kind")
                    if kind == "pull_complete":
                        cursor = max(cursor, int(frame.get("cursor", cursor)))
                        save_cursor(cursor)
                        continue
                    if kind == "error":
                        print(f"[bot] 收到 WS 错误帧：{frame}")
                        continue
                    # 统一 14 字段 EventEnvelope
                    await handle_event(bot, my_id, seen_events, frame)
                    seq = frame.get("server_cursor")
                    if isinstance(seq, int) and seq > cursor:
                        cursor = seq
                        save_cursor(cursor)
        except websockets.ConnectionClosed as exc:
            print(f"[bot] 连接断开 code={exc.code} reason={exc.reason}")
            if exc.code in (4401, 4403):
                print("[bot] 凭证无效或已被吊销，停止重连。请重新签发 Agent 凭证。")
                break
        except Exception as exc:
            print(f"[bot] 运行异常：{exc}")
        await asyncio.sleep(backoff)
        backoff = min(backoff * 2, 60)


if __name__ == "__main__":
    asyncio.run(run_bot())
```

---

### 5.2 实战模板二（Python）：定时主动推送机器人（早报 / 告警 / 定时发朋友圈）

定时任务与被动回复不同，**最关键的是利用「确定性幂等键」防止程序重启或重试造成同一天发两遍**！

```python
import datetime
import os
import time
import httpx

BASE_URL = os.environ.get("BOT_BASE_URL", "http://127.0.0.1:18080").rstrip("/")
TOKEN = os.environ["BOT_AGENT_TOKEN"]
TARGET_CONVERSATION_ID = os.environ["BOT_TARGET_CONV_ID"]  # 可以是私聊会话 ID 或群聊会话 ID

client = httpx.Client(
    base_url=f"{BASE_URL}/api/agent/v1",
    timeout=15.0,
    headers={
        "Authorization": f"Bearer {TOKEN}",
        "X-Openchat-Api-Version": "v1",
    },
)


def send_daily_briefing():
    today = datetime.date.today().isoformat()  # 例：2026-12-07
    content = (
        f"☀️ 星语每日早报（{today}）\n"
        f"1. 本地服务运行正常\n"
        f"2. 今日待办提醒：别忘了查看群消息与朋友圈"
    )
    # 确定性幂等键：同一天即使脚本崩溃重跑，服务端也会原样返回首次结果，绝不重复刷屏！
    idem_key = f"daily-briefing-{today}-{TARGET_CONVERSATION_ID}"
    r = client.post(
        f"/conversations/{TARGET_CONVERSATION_ID}/messages",
        headers={"X-Openchat-Idempotency-Key": idem_key},
        json={"content": content},
    )
    r.raise_for_status()
    print(f"[cron] 早报发送结果：{r.json()['data']}")

    # 同时自动发一条今日动态到朋友圈（同样使用按日期的确定性幂等键）
    m = client.post(
        "/moments",
        headers={"X-Openchat-Idempotency-Key": f"daily-moment-{today}"},
        json={"content": f"早安打卡 {today} ✨", "audience": {"scope": "all_contacts"}},
    )
    m.raise_for_status()
    print(f"[cron] 朋友圈发布结果：{m.json()['data']['moment_id']}")


if __name__ == "__main__":
    # 简单常驻定时循环（生产环境也可直接配合系统 Cron / Windows 任务计划程序 / APScheduler）
    last_sent_day = ""
    while True:
        now = datetime.datetime.now()
        today_str = now.strftime("%Y-%m-%d")
        if now.hour == 9 and now.minute == 0 and last_sent_day != today_str:
            try:
                send_daily_briefing()
                last_sent_day = today_str
            except Exception as exc:
                print(f"[cron] 发送失败，将在下个周期重试：{exc}")
        time.sleep(20)
```

---

### 5.3 实战模板三（Node.js 22+ 零依赖）：快速收发与定时发消息

Node.js 22+ 原生内置 `fetch` 与 `WebSocket`，无需安装任何 npm 包：

```javascript
const BASE_URL = (process.env.BOT_BASE_URL || 'http://127.0.0.1:18080').replace(/\/$/, '')
const TOKEN = process.env.BOT_AGENT_TOKEN

async function api(method, path, body = null, idemKey = null) {
  const headers = {
    Authorization: `Bearer ${TOKEN}`,
    'X-Openchat-Api-Version': 'v1',
  }
  if (method !== 'GET') {
    headers['X-Openchat-Idempotency-Key'] = idemKey || `node-${crypto.randomUUID()}`
  }
  if (body !== null) headers['Content-Type'] = 'application/json'
  const res = await fetch(`${BASE_URL}/api/agent/v1${path}`, {
    method,
    headers,
    body: body !== null ? JSON.stringify(body) : undefined,
  })
  const json = await res.json()
  if (!res.ok || json.error) {
    throw new Error(`[${json.error?.code || res.status}] ${json.error?.message || '请求失败'}`)
  }
  return json.data
}

// 1. 验证身份并主动给指定好友发消息
const me = await api('GET', '/accounts/me/profile')
console.log('已接入账号：', me.display_name, me.account_id)

// 2. 定时主动广播示例（每小时整点给好友列表第一位发健康心跳，按小时幂等）
setInterval(async () => {
  const rels = await api('GET', '/relations')
  if (!rels.items.length) return
  const target = rels.items[0].other_account_id
  const hourTag = new Date().toISOString().slice(0, 13)
  await api('POST', '/messages', { to_account_id: target, content: `整点报时 ${hourTag}:00 UTC ⏰` }, `hourly-${hourTag}-${target}`)
}, 60 * 60 * 1000)
```

---

## 6. 生产最佳实践与常见错误码排障

1. **所有写请求必传 `X-Openchat-Idempotency-Key`**
   - 交互式回复：建议基于触发事件构造，如 `reply-${incomingEventId}`；
   - 定时主动推送：建议基于周期构造，如 `cron-morning-${YYYY-MM-DD}-${conversationId}`；
   - 两步媒体上传：**第一步声明上传**与**第二步上传内容**必须使用不同的幂等键。
2. **正确处理限流与超时（`retryable: true`）**
   - 收到 `429 OCH-5001` 时，按响应 `meta.rate_limit.retry_after_seconds` 休眠后携带**原幂等键**重试；
   - 收到 `503 OCH-7004`（接口超时，CFG-15）时，退避后携带**原幂等键**安全重试。
3. **连接数与游标保留窗口**
   - 同账号默认最多 5 条并发 WebSocket（`OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT`）；
   - 离线超过事件保留窗口（`OCH_EVENT_RETENTION_DAYS` / `OCH_EVENT_RETENTION_MAX_PER_ACCOUNT`）再补拉会收到 `OCH-4004`，此时应改用 `GET /api/agent/v1/conversations` 重新对齐最新会话快照。
4. **常见错误码速查**：

| 错误码 | HTTP | 含义与排障方向 |
|---|---|---|
| `OCH-1002` | 400 | 写请求缺少 `X-Openchat-Idempotency-Key` 请求头 |
| `OCH-1006` | 415 | 媒体格式不支持或文件头魔数字节与声明的 `format` 不符 |
| `OCH-1007` | 422 | 字段值非法或超限（如空白内容、`content` 与 `media_id` 同传、超过长度上限） |
| `OCH-2001` | 401 | 缺少令牌、令牌无效，或误用设备会话令牌访问 `/api/agent/v1/*` |
| `OCH-2002` | 401 | Agent 凭证已过期，需重新在设置页签发 |
| `OCH-2003` | 401 | Agent 凭证已被主人吊销，应立刻停止重连 |
| `OCH-3001` | 403 | 无权访问目标资源（如非好友直接发私聊、已退出群聊、引用他人媒体 ID） |
| `OCH-4001` | 409 | 同一幂等键被用于不同请求参数，或重复点赞/乐观并发版本冲突 |
| `OCH-4003` | 409 | 缺少 `X-Openchat-Api-Version: v1` 头或版本不匹配 |
| `OCH-4004` | 409 | 补拉游标已落入事件淘汰窗口，需重新同步会话列表 |
| `OCH-5001` | 429 | 触发速率限制，按 `meta.rate_limit.retry_after_seconds` 退避后重试 |
| `OCH-7004` | 503 | 请求处理超时（可携带原幂等键重试） |
