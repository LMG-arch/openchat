# 中继部署文档：官方公共中继接入、自部署中继与滥用控制

适用范围：`relay/server`（中继服务端）与 `relay/client`（服务器侧隧道客户端），
条文来源：规格 10.10「内置公网隧道与中继协议」（759—784 行）、附录 I.11（CFG-47—CFG-53）、
AC-26 / AC-27 / **AC-32**；计划书 7.8 T-P7-04 / T-P7-05。

> 一句话定性：中继是**可替换传输组件**，不是账号、消息、动态或服务器身份的权威来源。
> 中继只搬运**端到端 TLS 密文**，不终止 TLS、不持有任何服务器私钥，因此读不到业务明文。

## 1. AC-32 判据与本文对照

| 判据（规格 1154 行） | 本文落点 | 机械证据 |
|---|---|---|
| 官方公共中继可接入 | §2 官方公共中继接入 | `RelayAbuseControlTest`「official public and self hosted relays both work on the same registry」 |
| 自部署中继可接入 | §3 自部署中继 | 同上 + `RelayEndpointConfigTest`「self hosted relay needs no public quota and no credential」 |
| **停用官方中继不影响同机、局域网及核心业务** | §4 停用与降级 | `OfficialRelayOptionalTest`：主服务端三个模块源码与构建脚本**零** relay 引用（结构性事实，不是「碰巧没触发」） |

## 2. 官方公共中继接入（可选）

官方公共中继是**可选**能力：不接它，同机与局域网一切照常。接入由四个 `OCH_RELAY_*` 变量驱动
（配置字典附录 I.11，**封闭清单，不得新增**）：

| 变量 | CFG | 必填 | 说明 |
|---|---|---|---|
| `OCH_RELAY_TYPE` | CFG-47 | 否 | `official_public` / `self_hosted` / `third_party_compatible`；**空值为合法降级** |
| `OCH_RELAY_URL` | CFG-48 | 启用时必填 | 中继地址。**它只是可达别名，不是身份**（AC-27） |
| `OCH_RELAY_CREDENTIAL_ENV` | CFG-49 | 公共中继必填 | **只存变量名**，凭证值放在该变量里 |
| `OCH_RELAY_PUBLIC_QUOTA_BYTES` | CFG-50 | 仅官方公共必填 | 计费周期内流量额度（字节），周期由运营方文档写明 |
| `OCH_RELAY_PUBLIC_MAX_CONNECTIONS` | CFG-51 | 仅官方公共必填 | 同时挂载的隧道连接数上限 |
| `OCH_RELAY_PUBLIC_RATE_LIMIT` | CFG-52 | 仅官方公共必填 | 转发速率上限（次 / 时间窗，窗由运营方写明） |

配置校验的三条硬规则（`RelayEndpointConfigParser`，启动期静态失败，**禁止静默降级成直连**）：

1. `OCH_RELAY_TYPE` 空 → **合法降级**（`Disabled`）：进程正常启动，仅同机 / 局域网可用；
   其余 `OCH_RELAY_*` 只作「被忽略的键」提示，不构成错误。
2. 未登记类型 → 启动失败并列出可用值；**任何「明文转发」类取值一律拒绝**
   （规格 1954「禁止把明文转发当作合法类型」）。
3. 启用官方公共中继而 CFG-50 / 51 / 52 有任一项缺失、为 `0`、为负数或非数字 → 启动失败并点名
   缺的是哪一项（规格 1978「缺失时接入失败并说明；**禁止设成无限额度**」）。
   自部署 / 第三方兼容中继**不受此约束**（规格 1977「自部署中继不受本项约束」）。

示例（环境变量，值不写进仓库）：

```
OCH_RELAY_TYPE=official_public
OCH_RELAY_URL=https://relay.openchat.example
OCH_RELAY_CREDENTIAL_ENV=OPENCHAT_RELAY_TICKET
OCH_RELAY_PUBLIC_QUOTA_BYTES=10737418240
OCH_RELAY_PUBLIC_MAX_CONNECTIONS=4
OCH_RELAY_PUBLIC_RATE_LIMIT=600
```

## 3. 自部署中继

自部署中继与官方公共中继走**同一套协议与同一份代码**（`relay/server`），差别只在运营参数：

```bash
# 中继侧（有公网 IP 的机器）
RELAY_CREDENTIAL=<运营者签发的共享票据> \
RELAY_MAX_CONNECTIONS_PER_SERVER=8 \
RELAY_MAX_BYTES_PER_SERVER=268435456 \
RELAY_MAX_BYTES_PER_SECOND_PER_SERVER=4194304 \
RELAY_BANNED_SERVER_IDS= \
RELAY_AUTH_FAILURE_BAN_THRESHOLD=5 \
RELAY_OPERATOR_CONTACT=ops@example.net \
RELAY_CONTROL_PORT=8088 RELAY_TUNNEL_PORT=9000 RELAY_PUBLIC_PORT=9001 \
java -jar relay-server.jar
```

| 变量 | 必填 | 默认 | 语义（对应规格 10.10「可靠性与滥用控制」） |
|---|---|---|---|
| `RELAY_CREDENTIAL` | 是 | — | 注册 / 邀请机制：运营者签发、逐身份一票、恒定时间比较；空值拒绝启动 |
| `RELAY_MAX_CONNECTIONS_PER_SERVER` | 否 | 4 | 连接数上限（CFG-51 语义）：达上限**拒新连接，不踢既有隧道** |
| `RELAY_MAX_BYTES_PER_SERVER` | 否 | 64 MiB | 累计流量额度（CFG-50 语义）：达额度同样只拒新 |
| `RELAY_MAX_BYTES_PER_SECOND_PER_SERVER` | 否 | 不限 | **速率上限（CFG-52 语义）**：超限**显式关闭该逻辑流**并留审计，不静默丢字节 |
| `RELAY_BANNED_SERVER_IDS` | 否 | 空 | 运营者封禁清单（逗号分隔的稳定服务器 ID） |
| `RELAY_AUTH_FAILURE_BAN_THRESHOLD` | 否 | 5 | 连续认证失败达此次数自动封禁；`0` = 关闭自动封禁 |
| `RELAY_OPERATOR_CONTACT` | 公共中继建议 | 空 | 运营者联系方式（规格 782 四项义务之一，启动日志打印） |
| `RELAY_LEASE_SECONDS` | 否 | 90 | 注册租约；超期明确判 `expired`（不静默假装在线） |
| `RELAY_CONTROL_PORT` / `RELAY_TUNNEL_PORT` / `RELAY_PUBLIC_PORT` | 否 | 8088 / 随机 / 随机 | 控制面与数据面监听口 |

服务器侧隧道客户端（`relay/client`）在自部署下只需：

```
OCH_RELAY_TYPE=self_hosted
OCH_RELAY_URL=tcp://relay.lan:9000
RELAY_SERVER_ID=<稳定服务器 ID，UUID v7>
RELAY_TUNNEL_TOKEN=<注册响应里的 tunnel_token>
RELAY_DATA_HOST=<注册响应的 data_endpoint 主机>
RELAY_DATA_PORT=<注册响应的 data_endpoint 端口>
LOCAL_HOST=127.0.0.1
LOCAL_PORT=8080
```

`OCH_RELAY_TYPE` 为空且未提供直连参数时，隧道客户端**正常退出**（打印「未启用中继，
同机 / 局域网直连不受影响」），不制造「假在线」。

## 4. 停用与降级（AC-32 后半）

| 场景 | 行为 | 依据 |
|---|---|---|
| 从未启用中继（`OCH_RELAY_TYPE` 空） | 同机 / 局域网全部核心业务照常；隧道客户端打印合法降级后退出 | CFG-47「空值是合法降级」 |
| 停用官方公共中继（把 `OCH_RELAY_TYPE` 改回空值并重启） | 服务器身份、账号、消息、动态**零变化**；远程可达性消失，局域网照常 | 规格 765「核心功能在停用中继后仍可用于同机或局域网」 |
| 中继进程宕机 | 远端请求显示**远端不可达**并进入可恢复队列；已建立的局域网连接不受影响 | 规格 780 |
| 隧道断开 | **不代表业务操作成功或失败**，最终结果以业务幂等 ID 与服务器状态为准 | 规格 784 |

结构性保证：主服务端进程**不装配中继**，`server/core` / `server/jvm` /
`server/persistence-sqlite` 的源码与构建脚本中**零** `openchat.relay` 引用
（`OfficialRelayOptionalTest` 逐目录断言）。因此「中继挂了会不会影响核心业务」不是靠运维纪律
维持，而是编译期就可能的依赖不存在。

## 5. 额度与滥用控制（公共中继运营者义务）

规格 782 要求公共中继具备四项，本实现的落点：

| 规格义务 | 落地形态 | 机械证据 |
|---|---|---|
| 注册或邀请机制 | 运营者签发的中继票据 `RELAY_CREDENTIAL`（恒定时间比较，逐身份一票）；官方公共中继接入侧还要求 `OCH_RELAY_CREDENTIAL_ENV` 指向的变量存在 | `RelayAbuseControlTest` + `RelayEndpointConfigTest` |
| 滥用封禁 | ① 运营者封禁清单 `RELAY_BANNED_SERVER_IDS`；② 连续认证失败达阈值自动封禁；封禁后**注册 / 心跳 / 端点读 / 注销 / 数据面接入一律拒绝**，错误码复用既有 `OCH-3005`（403） | `RelayAbuseControlTest`「banned server id is rejected on every control and data plane entry」 |
| 流量限制 | 三道闸：累计额度（CFG-50）、连接数（CFG-51）、每秒速率（CFG-52）。超限**明确拒绝**：额度 / 连接数 `OCH-5003`（429，拒新不踢旧），速率超限**显式关闭该逻辑流**并留审计 | 「rate limit throttles explicitly and never silently drops bytes」 |
| 运营者联系方式 | `RELAY_OPERATOR_CONTACT` 在启动日志打印；本文即运营方公告位 | `RelayMain` 启动日志 |

封禁与限速全部留**进程内审计流水**（`RelayAbuseEvent`：`BANNED` / `AUTO_BANNED` / `UNBANNED` /
`REJECTED_WHILE_BANNED` / `AUTH_FAILURE` / `RATE_LIMITED`）。流水只含连接元数据
（时间、服务器 ID、计数），**零载荷内容**——中继本来也读不到。

## 6. 中继不得被当代理用（规格 781）

- 数据面只 `accept` 自己监听的端口，**不存在「按调用方给出的目标地址建连」的代码路径**
  （`OfficialRelayOptionalTest` 以「中继侧不得出现出向 Socket / `connect(`」逐文件反证）。
- 隧道帧只有 `[streamId][type][len][payload]`，**没有目标地址字段**——即使想代理也无从指定目标。
- 未认证调用方在控制面一律 `OCH-2006`（401），在数据面直接关闭连接且不解释原因
  （错误码只走控制面，避免被用于探测）。

## 7. 排障速查

| 现象 | 首查项 |
|---|---|
| 隧道客户端启动即退出，日志「未启用中继」 | `OCH_RELAY_TYPE` 为空 = 合法降级；要接中继就填类型 + 地址 |
| 启动失败「`OCH_RELAY_URL` 缺失 / 不是完整的 URL」 | 地址必须是 `scheme://host...` 形态（CFG-48） |
| 启动失败「`OCH_RELAY_CREDENTIAL_ENV` 指向的环境变量不存在」 | 本项只存**变量名**；凭证值要放在该名字的变量里 |
| 启动失败「`OCH_RELAY_PUBLIC_QUOTA_BYTES` 必须为正整数」 | 官方公共中继禁止无限额度；三项额度都要正数 |
| 控制面 401 `OCH-2006` | 中继票据不匹配；检查 `RELAY_CREDENTIAL` 与注册时出示的票据 |
| 控制面 403 `OCH-3005` | 该服务器 ID 已被封禁（清单或连续认证失败触发）；运营者解封后失败计数清零 |
| 数据面连接被立刻关闭 | 租约过期（先心跳续租）、连接数 / 额度已达上限（`OCH-5003`）、或该流触发速率闸 |
| 端点视图 `expired` | 租约已过且未续租。**这是明确状态，不是「假装在线」**，按 `heartbeat_interval_seconds` 续租 |

## 8. 与备份的关系

中继注册表在**内存**中，不落库、不进备份——中继不是权威来源，重启后服务器侧重新注册即可
（D-A-131）。`OCH_RELAY_TYPE` / `OCH_RELAY_URL` 等类型与地址属于配置，进备份；中继凭证值
**不进备份**（CFG-49「变量名进备份、凭证值不进备份」）。
