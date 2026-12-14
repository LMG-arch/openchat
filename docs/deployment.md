# 部署指南：Windows / Linux / 容器三端部署、健康检查、升级与迁移（T-P7-01 / AC-23）

本文件是服务端（`server/jvm`，Ktor JVM）的部署手册。判据来自规格 10.16（统一数据目录）、
附录 I（配置字典 CFG-01—CFG-64）与计划书 T-P7-01；**AC-23** 要求「Windows / Linux / 容器
三端相同接口与迁移版本，三端数据根目录默认路径可查、可自定义」。

## 0. 一句话结论

三端跑**同一个** `openchat-server.jar`：接口面由 `contracts/` 决定，迁移版本由 jar 内
`migrations/MANIFEST.txt` 决定。部署之间唯一的差异是**环境变量**与**数据根目录位置**。
部署端从不编译源码——容器镜像里也没有构建指令，避免「三份各自构建恰好一致」这种不可验证的巧合
（`DeploymentMatrixTest` 以机械判据把这一点固定住）。

```bash
# 打包侧（构建机，一次）
gradle :server:jvm:jar            # 产物：server/jvm/build/libs/openchat-server.jar
```

三端部署物：

| 端 | 部署物 | 启动方式 |
|---|---|---|
| 容器 | `Dockerfile`、`.dockerignore`、`docker-compose.yml`、`deploy/container/healthcheck.sh` | `docker compose up -d` |
| Linux | `deploy/linux/openchat.service` | `systemctl enable --now openchat` |
| Windows | `deploy/windows/install-service.ps1` | `powershell -File install-service.ps1` |

## 1. 部署前准备（三端共同）

### 1.1 运行期依赖

- **JDK 21**（`eclipse-temurin:21-jre` 或同版本 JRE）。数据库为 SQLite，驱动随 jar 内置，
  无需额外安装数据库。
- 端口：监听端口取自 `OCH_SERVER_BASE_URL`（CFG-01）；`http://host:8080` → 监听 8080。
- 磁盘：数据根目录需可写；容量按 `OCH_LIMIT_STORAGE_BYTES_PER_ACCOUNT` × 账号数预留。

### 1.2 配置变量（唯一来源：`config/*.example`）

全部运行期配置使用 `OCH_` 前缀，变量名与含义见 `config/*.example`（附录 I 字典），
**没有第二个来源**。生成部署用 env 文件：

```bash
grep -h '^OCH_' config/*.example > openchat.env    # 再逐项填值
openchatctl config check openchat.env              # 变量名合法性（含 I.14 禁止项）
openchatctl docs check                             # 示例文件与字典逐项一致
```

填写要点（其余见示例文件逐项说明）：

| 变量 | 要求 |
|---|---|
| `OCH_SERVER_BASE_URL`（CFG-01） | 对外可访问的绝对 URL；同时决定监听端口。缺失即启动失败，不用回环兜底 |
| `OCH_DATA_DIR`（CFG-64） | **绝对路径**；相对路径按输入错误拒绝。缺失时按 10.16.2 平台默认路径初始化 |
| `OCH_SERVER_IDENTITY_KEY_PATH`（CFG-04） | 服务器身份私钥文件路径，**必须在数据根目录之外**（H23 / CK-08） |
| `OCH_BACKUP_DIR`（CFG-10） | 备份输出目录，默认与数据根目录同级；**不得**位于数据根目录内 |
| `OCH_PASSWORD_HASH_PARAMS`（CFG-06） | 形如 `210000/16/256`；低于算法下限即启动失败，不静默降级 |
| 其余 `OCH_*` | 缺失即启动失败并点名变量（`OchRuntimeConfig` fail closed） |

生成身份私钥（三端相同命令）：

```bash
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out identity-key.pem
```

> 密钥文件不要放进数据根目录，也不要入库（`.gitignore` 已覆盖 `*.pem` 与 `secrets/`）。

### 1.3 数据根目录（CFG-64 / 10.16）

一个服务器实例 = **一个**数据根目录，内部固定子目录：

```
<OCH_DATA_DIR>/db/          SQLite 主库、WAL、迁移版本记录（schema_migrations）
             /media/        图片、语音、头像、动态配图原文件
             /media/thumbs/ 可重建缩略图
             /events/       未投递事件、死信、补拉游标、幂等结果索引
             /audit/        只追加审计日志
             /logs/         运行日志与用量统计
             /cache/        本地缓存、临时缩略图
             /tmp/          上传分片（启动时清空）
             /settings/     设置、主题、服务器配置快照
             /manifests/    备份清单、格式版本、迁移版本、校验值
```

- 根目录内**不得**出现 `secrets/` 与 `backups/`（启动期显式检查，违反即 OCH-1007 拒绝启动）；
- 备份输出目录（CFG-10）必须在根目录**之外**，默认 `<OCH_DATA_DIR>/../openchat-backups`；
- 数据目录内**不含密钥**：身份私钥、推送 / 中继 / 备份口令都只以环境变量名或独立路径形式存在。

三端默认路径（未配置 `OCH_DATA_DIR` 时）：

| 端 | 默认数据根目录 |
|---|---|
| Windows | `%LOCALAPPDATA%\openchat\data\` |
| Linux | `$XDG_DATA_HOME/openchat/data/`，未设置时为 `~/.local/share/openchat/data/` |
| 容器 | 镜像内 `OCH_DATA_DIR=/var/lib/openchat/data`（宿主机位置由 compose 卷决定） |

**查看实际路径**：启动日志首行打印 `data=<绝对路径>`；运行期可用
`openchatctl server info --server <base_url>` 读取元信息核对版本对。

## 2. Linux（systemd）

```bash
# 1) 用户与目录
sudo useradd --system --home /var/lib/openchat --shell /usr/sbin/nologin openchat
sudo mkdir -p /opt/openchat /etc/openchat /var/lib/openchat/data /var/lib/openchat-backups
sudo chown -R openchat:openchat /var/lib/openchat /var/lib/openchat-backups

# 2) 产物与配置（三端同一个 jar）
sudo cp server/jvm/build/libs/openchat-server.jar /opt/openchat/
sudo cp config/*.example /etc/openchat/            # 参照填写为 /etc/openchat/openchat.env
#    本手册示例统一使用 /var/lib/openchat/data，请在 openchat.env 中显式填写：
#        OCH_DATA_DIR=/var/lib/openchat/data
#        OCH_BACKUP_DIR=/var/lib/openchat-backups
#    不填写时服务端按 10.16.2 用 openchat 用户家目录下的
#    ~/.local/share/openchat/data（单元已把 /var/lib/openchat 授权为可写）；
#    两种方式都合法，显式填写才与上面创建的目录一致。
sudo cp identity-key.pem /etc/openchat/identity-key.pem
sudo chown root:openchat /etc/openchat/openchat.env /etc/openchat/identity-key.pem
sudo chmod 0640 /etc/openchat/openchat.env /etc/openchat/identity-key.pem

# 3) 服务单元
sudo cp deploy/linux/openchat.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now openchat
sudo systemctl status openchat --no-pager
```

单元语义要点：

- `EnvironmentFile=/etc/openchat/openchat.env` —— 配置全部来自环境变量，单元内不硬编码阈值；
- `Restart=on-failure` —— 只拉起异常退出的进程；配置缺失 / 迁移失败属于启动失败，
  会持续失败并在日志中点名变量，不会被「重启掩盖」；
- `ProtectSystem=strict` + `ReadWritePaths=/var/lib/openchat /var/lib/openchat-backups`
  —— 仅数据根与备份目录可写；`ReadOnlyPaths=/etc/openchat` 让私钥只读。

本机测试或无 root 环境可直接运行 `deploy/linux/start-local.sh`（支持 `--port`、`--run-dir`、`--console-only`、`--no-browser`）在仓外隔离目录初始化 `data`、`secrets`、`openchat.env` 与 EC P-256 身份私钥并后台拉起服务，停止使用 `deploy/linux/stop-local.sh`。

## 3. Windows（服务）

```powershell
# 1) 目录（安装目录与数据根目录必须分开）
New-Item -ItemType Directory -Force C:\openchat, D:\openchat\data, D:\openchat-backups

# 2) 产物与配置（与容器、Linux 同一份 jar）
Copy-Item server\jvm\build\libs\openchat-server.jar C:\openchat\
Copy-Item identity-key.pem C:\openchat\identity-key.pem
# 由 config\*.example 生成 C:\openchat\openchat.env，并显式填写 OCH_DATA_DIR=D:\openchat\data

# 3) 注册并启动（管理员 PowerShell）
powershell -ExecutionPolicy Bypass -File deploy\windows\install-service.ps1
```

脚本行为：

- 逐行读 `openchat.env` 写成**机器级**环境变量（Windows 服务只能读机器 / 服务级变量，
  这是平台约束，不是新增配置项）；
- 校验 `OCH_DATA_DIR` 必须是绝对路径且不等于安装目录（数据与程序分离，10.16.1）；
- 服务已存在时先停再改 `binPath`，避免半新半旧；`sc failure` 设为异常退出自动重启；
- 卸载：`install-service.ps1 -Uninstall`（数据目录与环境变量保留，删除前先确认备份）。

## 4. 容器（Docker / Compose）

```bash
# 1) 打包侧一次性构建（容器内不编译）
gradle :server:jvm:jar

# 2) 配置与私钥
grep -h '^OCH_' config/*.example > openchat.env     # 逐项填值
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out deploy/container/identity-key.pem
mkdir -p deploy/container/data

# 3) 构建并启动
docker compose up -d --build
docker compose ps                     # 健康状态应为 healthy
docker compose logs --tail 50 server
```

要点：

- 镜像只 `COPY` 预构建 jar，`Dockerfile` 内**没有**任何构建指令；
- 数据根目录挂载 `./deploy/container/data:/var/lib/openchat/data`（自定义位置改宿主机一侧即可）；
- 身份私钥以只读卷挂到 `/etc/openchat/identity-key.pem`，位于数据根目录之外；
- `stop_grace_period: 30s` 给停机留出空间，避免中途被杀留下半写状态。

## 5. 健康检查（复用已登记路由，不新造诊断接口）

判据：健康检查与运维探活**必须**打已登记路由。本项目使用
`GET /api/server/v1/metadata`（`routes.allowlist.yaml`：`surface: server`、`auth: none`、
`ct: CT-01`），它同时返回稳定服务器 ID、证书指纹、`server_version` 与 `contract_version`。

| 场景 | 命令 | 判定 |
|---|---|---|
| 三端通用 | `openchatctl server health --server <base_url>` | 退出码 0 = 可达且身份 / 版本对 / 联邦声明齐备 |
| 容器（Docker HEALTHCHECK） | `deploy/container/healthcheck.sh` | HTTP 200 且含 `server_version`、`contract_version`、`error` 字段 |
| Linux | `systemctl is-active openchat` + `openchatctl server health ...` | 单元 active 且健康检查 0 |
| Windows | `Get-Service openchat` + `openchatctl server health ...` | Running 且健康检查 0 |

健康检查脚本的端口取自 `OCH_SERVER_BASE_URL`（CFG-01），未新增任何配置变量；
反向代理终结 TLS 时回退探测镜像 EXPOSE 的 8080。

失败排查顺序：进程是否在跑 → 日志首行 `data=` 路径 → `OCH_*` 是否缺失（日志会点名变量）
→ 迁移版本是否被降级（`禁止降级运行` 报错即此处）→ 反向代理 / 防火墙。

## 5A. 公网中继（可选，规格 10.10 / AC-26 / AC-27）

中继是**独立可替换组件**，不是业务服务端的一部分：核心功能（同机、局域网、全部消息与动态）
不依赖它。中继只转发**端到端 TLS 密文**，不终止 TLS、不持有服务器私钥，因此读不到业务明文。

### 5A.1 两个进程

| 进程 | 模块 | 部署位置 | 作用 |
|---|---|---|---|
| 中继服务端 | `relay/server`（`relay.jar`） | 有公网 IP 的机器 | 控制面 `/api/relay/v1` + 数据面 TCP 透传口 |
| 隧道客户端 | `relay/client`（`client.jar`） | 与 openchat 服务端同机 | 把中继公网口接回本机 `127.0.0.1:8080` |

两个进程配置**不复用** `OCH_*` 字典（中继是独立组件，C37；D-A-132）：

| 变量 | 进程 | 必填 | 说明 |
|---|---|---|---|
| `RELAY_CREDENTIAL` | relay/server | 是 | 中继票据；空值拒绝启动 |
| `RELAY_MAX_CONNECTIONS_PER_SERVER` | relay/server | 否（4） | 单身份并发隧道上限（CFG-51 语义） |
| `RELAY_MAX_BYTES_PER_SERVER` | relay/server | 否（64 MiB） | 单身份累计字节上限（CFG-50 语义） |
| `RELAY_LEASE_SECONDS` | relay/server | 否（90） | 注册租约；超期明确判 `expired` |
| `RELAY_CONTROL_PORT` / `RELAY_TUNNEL_PORT` / `RELAY_PUBLIC_PORT` | relay/server | 否 | 三个监听口 |
| `RELAY_SERVER_ID` | relay/client | 是 | 稳定服务器 ID（UUID v7），**不随地址变化** |
| `RELAY_TUNNEL_TOKEN` | relay/client | 是 | 注册响应里的 `tunnel_token` |
| `RELAY_DATA_HOST` / `RELAY_DATA_PORT` | relay/client | 是 | 注册响应的 `data_endpoint` |
| `LOCAL_HOST` / `LOCAL_PORT` | relay/client | 否（127.0.0.1:8080） | 本机服务端 |

### 5A.2 接入步骤

1. 中继侧：`RELAY_CREDENTIAL=<票据> java -jar relay-server.jar`
   （启动日志打印三个端口与限额生效值，**不打印票据**）。
2. 服务器侧向中继注册（控制面，`relay_credential` 认证）：
   `POST /api/relay/v1/registrations`，body 含 `server_id` / `identity_public_key` /
   `certificate_fingerprint` / `relay_type`（`official_public` / `self_hosted` /
   `third_party_compatible`）。响应给出 `tunnel_token` 与 `data_endpoint`。
3. 启动隧道客户端：
   `RELAY_SERVER_ID=... RELAY_TUNNEL_TOKEN=... RELAY_DATA_HOST=... RELAY_DATA_PORT=... java -jar relay-client.jar`
4. 心跳：间隔取注册响应的 `heartbeat_interval_seconds`（租约的 1/3），续租失败即进入
   `retrying` 并打印尝试次数与退避毫秒数。

### 5A.3 判据与故障语义

| 判据 | 落地方式 |
|---|---|
| 中继不可读明文（AC-26） | 中继无 `SSLContext` / 私钥加载路径（`RelayTunnelTest` 源码级反证）；数据帧承载的是端到端密文，中继只按字节搬运与计数 |
| 地址变化不改身份（AC-27） | `server_id` 是注册表唯一键，`endpoint_hint` 只是别名；换地址 = 更新同一行，不产生新身份 |
| 中继不可用局域网仍可用（AC-27） | 主服务端进程根本不引用中继模块，中继挂掉只影响远程可达性 |
| 心跳超时 | 明确回 `state=expired`，**不静默假装在线**；客户端打印 `retrying` 原因 |
| 限流 | 连接数 / 流量超限拒新连接（OCH-5003），**不踢既有隧道**（同 WS 先例 D-A-026） |
| 中继不可达 | OCH-6002（503，可重试，退避 CFG-35）；本地功能不受影响 |

排障：`GET /api/relay/v1/endpoints/current` 看 `state` 与 `bytes_in` / `bytes_out`；
`unregistered` = 从未注册或已注销（与 `expired` 区分开）。

**官方公共中继可选接入、自部署中继配置、额度与滥用控制**（AC-32 / T-P7-05）见
[`docs/relay-deployment.md`](relay-deployment.md)：CFG-47—52 的解析规则与启动失败语义、
中继运营者四项义务（注册机制 / 滥用封禁 / 流量限额 / 联系方式）、速率闸与封禁的错误码、
以及「停用官方中继不影响同机 / 局域网 / 核心业务」的机械判据。

## 5B. 推送通知（可选，CFG-45 / CFG-46 / AC-22 / T-P8-01）

推送是可选系统通知通道，三态（已配置 / 未配置 / 失败）均不得影响核心消息入库与同步：

- 启用：`OCH_PUSH_ADAPTER=simulated` + `OCH_PUSH_CREDENTIAL_ENV=<凭证变量名>`，并确保该变量存在；
- 停用：两项留空（**合法降级**，核心聊天照常，仅无系统通知）；
- 配错：未登记标识 / 凭证变量缺失 → 启动失败并点名（不会带病启用、不会静默降级）。

失败隔离与验收口径见 `docs/push-three-state.md`（三态表、隔离机制、可复跑用例、明确边界）。

## 6. 升级与迁移验证

升级 = **换 jar**，不换数据目录。迁移随启动自动执行（`SqliteDatabase.open` →
`MigrationRegistry.embedded()`；清单 `migrations/MANIFEST.txt` 逐个 sha256 校验）。

1. **升级前**：确认备份（`OCH_BACKUP_DIR` 在数据根目录之外），记录当前版本对：
   `openchatctl server info --server <base_url> --json` → `server_version` / `contract_version`。
2. **停服务**：`systemctl stop openchat` / `docker compose down` / `Stop-Service openchat`。
3. **换包**：用新的 `openchat-server.jar` 覆盖旧文件（三端同一份）。
4. **启动**：迁移在启动事务内逐个应用；失败整体回滚并拒绝启动（OCH-7002），**不会**留下半迁移状态。
5. **升级后**：再次 `openchatctl server health`，确认
   - `schema_migrations` 最大版本等于新 jar 的 `MigrationRegistry.latestVersion`；
   - 版本单调前进（不降级）；
   - 既有数据（账号、消息、媒体、事件游标、审计）完整。

**版本语义**（R30 / R81）：

- 迁移只允许**追加**；已发布迁移文件的 sha256 改动 = 篡改，启动即拒绝；
- 库版本高于程序版本 = 降级运行，启动即拒绝（`禁止降级运行`）；
- 迁移版本必须从 M001 连续无缺口。

**数据目录搬迁**（10.16.4）：停服务 → 整目录复制并校验 → 更新 `OCH_DATA_DIR` → 重启校验
→ 用户确认后才删旧目录。搬迁后同一稳定服务器 ID 双实例冲突检测（AC-29）仍生效。

**备份**：日常备份直接用平台备份命令（一致性快照），不要直接拷运行中的 SQLite 文件；
备份输出目录不得设为数据根目录或其子目录（否则备份命令报错，CFG-10）。

## 7. AC-23 判据与验证方式

| 判据 | 验证 |
|---|---|
| 三端相同接口 | 三端跑同一份 jar；容器镜像内无构建指令；路由集合来自同一 `contracts/routes.allowlist.yaml` |
| 三端相同迁移版本 | 同一 `MigrationRegistry.embedded()`；三端数据根初始化后 `schemaVersion()` 均等于注册表最新版本，`appliedMigrations()` 逐端相同 |
| 三端核心测试通过 | `gradle :server:jvm:test`（含 `DeploymentMatrixTest` 集成矩阵） |
| 数据根默认路径可查 | `DataRoot.fromEnvironment` 按 10.16.2 三端默认路径解析；启动日志打印 `data=<绝对路径>` |
| 可自定义 | 显式 `OCH_DATA_DIR` 生效；相对路径拒绝并点名变量；`resolvedFrom` 记录解析来源 |

机械判据见 `server/jvm/src/test/kotlin/openchat/server/DeploymentMatrixTest.kt`
（同一 jar 不重建 / 同迁移版本与升级单调 / 数据根默认可查可自定义 / 健康检查只打已登记路由）。

Android 执行端（前台服务、单 APK 三模式）属 T-P7-02 / T-P7-03，当前阻塞项为 B-002
（无 Android SDK，用户裁决推迟安装、保持跳过），与上表平台无关判据无依赖。

## 8. 常见启动失败

| 症状 | 原因与处置 |
|---|---|
| 启动即退出并点名 `OCH_xxx` | 该变量缺失 / 非正整数 / 非布尔（附录 I）；补齐即可，不存在静默默认 |
| `OCH_DATA_DIR 必须是绝对路径` | 配置了相对路径（CFG-64 三端一致） |
| `数据根目录内不允许存在 'secrets/'` | 把私钥或备份目录挪到根目录之外（H23 / CFG-10） |
| `禁止降级运行` | 用旧 jar 打开了新库：换回与库匹配（或更高）的 jar，或从备份恢复 |
| `已应用迁移被修改` | 迁移文件被改动：恢复原文件（迁移不可变 R30） |
| 端口占用 / 监听不符预期 | 检查 `OCH_SERVER_BASE_URL` 的端口成分（CFG-01 决定监听端口） |
| 容器 unhealthy 但服务在跑 | 反代终结 TLS 时端口不一致：确认容器内监听端口或调整 healthcheck 探测端口 |
