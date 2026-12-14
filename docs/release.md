# 发布、版本与签名（T-P8-05）

本文定义 openchat 的发布物清单、版本号规则、签名与校验和流程。**仓库内不存放任何真实密钥**；
所有密钥只存在于构建机环境变量或运维者的密钥库中。

## 1. 版本号

当前发布线：**0.1.0**。版本号在以下四处必须一致（`tests/unit/test_release_metadata.py` 机械校验）：

| 位置 | 字段 |
|---|---|
| `server/jvm/src/main/kotlin/openchat/server/ServerVersions.kt` | `SERVER_VERSION` |
| `contracts/asyncapi/openchat.events.v1.yaml` | `info.version` |
| `contracts/compat.baseline.json` | `contract_version` |
| `app/android/build.gradle.kts` | `versionName` |

规则（与 `CHANGELOG.md`、契约版本、兼容性基线对齐）：

- **MAJOR**：契约破坏性变更；
- **MINOR**：向后兼容的新登记能力（additive 路由 / 字段 / 事件）；
- **PATCH**：修复与文档；
- Git tag 采用 `vMAJOR.MINOR.PATCH`（CK-14 校验，禁止预发布后缀进入正式 tag）。

发布步骤：先把 `[Unreleased]` 段落固化为 `## [x.y.z] - YYYY-MM-DD`，同步四处版本号，
`openchatctl dev check` 全绿后再打 tag 并合并到 `main`。

## 2. 发布物清单

| 产物 | 来源 | 说明 |
|---|---|---|
| `openchat-server.jar` | `gradle :server:jvm:jar` | fat jar，`Main-Class=openchat.server.MainKt`，三端部署共用同一产物 |
| `SHA256SUMS` | `tools/release/checksums.py` | 发布物的 SHA-256 校验和，随发布页公布 |
| 容器镜像 | `Dockerfile`（只 COPY 上述 jar） | 建议同时公布镜像 digest |
| 源码归档 | Git tag `vX.Y.Z` | Apache-2.0，含 `LICENSE` / `NOTICE` |
| Android APK / AAB | `:app:android`（打包模块，聚合 `:client:android` 与 `:server:android`） | 按第 4 节签名 |

## 3. 校验和

```bash
python tools/release/checksums.py \
  server/jvm/build/libs/openchat-server.jar \
  --output SHA256SUMS
```

- 默认输出格式为 `sha256␠␠相对路径`，按路径排序，可直接用于发布页与运维核对。
- 校验已有产物：

```bash
python tools/release/checksums.py --verify SHA256SUMS
```

- 工具只依赖 Python 标准库；不写入任何密钥，不访问网络。

## 4. 签名流程（密钥不进仓库）

### 4.1 服务端 jar

1. 在构建机本地生成或使用组织既有 GPG 密钥（私钥只在构建机密钥环）；
2. 对 `openchat-server.jar` 与 `SHA256SUMS` 生成分离签名文件（如 `.asc`）；
3. 私钥、口令、签名缓存目录不得位于仓库工作树内。

### 4.2 Android APK / AAB（B-002 解除后）

签名材料只通过构建机环境变量提供，变量名固定如下（文档与 CI 配置只出现变量名）：

| 变量名 | 用途 |
|---|---|
| `OPENCHAT_KEYSTORE_PATH` | 密钥库文件路径（位于仓库之外） |
| `OPENCHAT_KEYSTORE_PASSWORD` | 密钥库口令 |
| `OPENCHAT_KEY_ALIAS` | 签名密钥别名 |
| `OPENCHAT_KEY_PASSWORD` | 签名密钥口令 |

纪律：

- 密钥库（`*.jks` / `*.keystore` / `*.p12`）已在 `.gitignore` 中，**不得提交**；
- 构建日志不得打印上述变量的值；
- 发布前用 `apksigner verify --print-certs` 核对证书指纹，并与上一次发布比对；
- 签名密钥丢失等同无法覆盖升级，必须离线备份并由运维者保管。

## 5. 发布检查单

- [ ] `openchatctl dev check` 全绿（CK-01—CK-14，退出码 0）
- [ ] 四处版本号一致；`CHANGELOG.md` 已固化版本段
- [ ] `contracts/CHANGELOG.md` 与本版本契约变更对齐；兼容性基线已更新
- [ ] `SHA256SUMS` 已生成并复核
- [ ] 发布包内无 `secrets/`、无私钥、无真实密钥值（CK-13 + 人工抽查）
- [ ] 部署文档与升级 / 备份 / 恢复指南与当前版本一致
- [ ] 安全披露渠道可用（`SECURITY_CONTACT` 由运营者在发布环境提供）
- [ ] Git tag `vX.Y.Z` 已打并指向已合并的发布提交

## 6. 当前状态（如实登记）

- 服务端 jar 可构建并已用于三端部署（`docs/deployment.md`）；**本机未执行签名**，
  发布页应公布校验和并说明签名状态。
- Android APK 打包链路已打通（**B-002** 已于 2026-11-21 解除）：可由 `:app:android:assembleDebug` 构建单一包并经 `apksigner verify` 验签；正式发布版签名仍须按上表提供构建机签名环境变量，**本机未执行正式发布签名**，不伪造正式签名包。
- 仓库扫描：零跟踪的 `*.jks` / `*.keystore` / `*.p12` / `*.pem` 文件，零私钥明文。

## 7. 相关文档

- `CONTRIBUTING.md`（分支 / 提交 / 密钥纪律）
- `SECURITY.md`（安全披露政策）
- `docs/deployment.md`（三端部署 / 健康检查 / 升级与迁移）
- `docs/backup-restore.md`（备份 / 恢复 / 迁移向导）
- `docs/version-migration.md`（契约版本协商与兼容性）
