#!/usr/bin/env bash
# openchat 电脑端一键启动脚本（Linux / macOS 本地后台运行 openchat-server.jar 并自动拉起 Web 控制台）。
# 与 deploy/windows/start-local.ps1 能力对等：自动定位 JDK 21 与 server/jvm/build/libs/openchat-server.jar，
# 在仓外隔离目录初始化 data / secrets / openchat.env 与 EC P-256 身份私钥，后台启动服务并完成健康探活、
# 可选的首次管理员账号初始化，最后在默认浏览器打开统一 Web 控制台。
set -euo pipefail

PORT=18080
RUN_DIR=""
ADMIN_ACCOUNT="admin"
ADMIN_PASSWORD=""
CONSOLE_ONLY=false
NO_BROWSER=false
NO_TUNNEL=false
SKIP_ADMIN_INIT=false
NO_PAUSE=false

usage() {
    cat <<'EOF'
用法: start-local.sh [选项]
  --port <number>        服务监听端口（默认 18080，可被 openchat.env 中 OCH_SERVER_BASE_URL 覆盖）
  --run-dir <path>       隔离运行目录（默认 <repo>/../openchat-local-run）
  --admin-account <name> 首次初始化管理员账号名（默认 admin）
  --admin-password <pwd> 首次初始化管理员口令（缺省时交互输入，非交互环境跳过）
  --console-only         仅打开 Web 管理控制台 /console/，不打开桌面聊天窗口
  --no-browser           不自动打开浏览器
  --no-tunnel            不尝试拉起公网隧道（本地脚本默认不启用隧道，保留参数以对齐 Windows）
  --skip-admin-init      跳过首次管理员账号初始化
  --no-pause             结束时不停顿（适用于 CI / 无人值守）
  -h, --help             显示本帮助
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --port) PORT="$2"; shift 2 ;;
        --run-dir) RUN_DIR="$2"; shift 2 ;;
        --admin-account) ADMIN_ACCOUNT="$2"; shift 2 ;;
        --admin-password) ADMIN_PASSWORD="$2"; shift 2 ;;
        --console-only) CONSOLE_ONLY=true; shift ;;
        --no-browser) NO_BROWSER=true; shift ;;
        --no-tunnel) NO_TUNNEL=true; shift ;;
        --skip-admin-init) SKIP_ADMIN_INIT=true; shift ;;
        --no-pause) NO_PAUSE=true; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "[openchat] 未知参数: $1" >&2; usage; exit 2 ;;
    esac
done

log() { echo "[openchat] $*"; }
warn() { echo "[openchat] $*" >&2; }

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
if [[ -z "$RUN_DIR" ]]; then
    RUN_DIR="$(cd "$REPO_ROOT/.." && pwd)/openchat-local-run"
fi
JAR_PATH="$REPO_ROOT/server/jvm/build/libs/openchat-server.jar"
if [[ ! -f "$JAR_PATH" ]]; then
    warn "未找到服务端构建产物: $JAR_PATH (请先在仓库目录执行 gradle :server:jvm:jar)"
    exit 1
fi

resolve_java21() {
    local candidates=()
    if [[ -n "${JAVA_HOME:-}" ]]; then
        candidates+=("$JAVA_HOME/bin/java")
    fi
    if [[ -n "${OPENCHATCTL_JAVA_HOME:-}" ]]; then
        candidates+=("$OPENCHATCTL_JAVA_HOME/bin/java")
    fi
    if [[ -d "/d/tools/jdk21" ]]; then
        while IFS= read -r d; do
            candidates+=("$d/bin/java")
        done < <(find /d/tools/jdk21 -maxdepth 1 -type d -name 'jdk-21*' 2>/dev/null || true)
    fi
    if [[ -d "/Library/Java/JavaVirtualMachines" ]]; then
        while IFS= read -r d; do
            candidates+=("$d/Contents/Home/bin/java")
        done < <(find /Library/Java/JavaVirtualMachines -maxdepth 1 -type d -name '*21*' 2>/dev/null || true)
    fi
    if command -v java >/dev/null 2>&1; then
        candidates+=("$(command -v java)")
    fi

    local exe ver major
    for exe in "${candidates[@]}"; do
        [[ -x "$exe" ]] || continue
        ver="$("$exe" -version 2>&1 || true)"
        if [[ "$ver" =~ version\ \"([0-9]+) ]]; then
            major="${BASH_REMATCH[1]}"
            if [[ "$major" -ge 21 ]]; then
                echo "$exe"
                return 0
            fi
        fi
    done
    warn "未找到 JDK 21+ (请安装 Temurin JDK 21 或设置 JAVA_HOME 后重试)。"
    exit 1
}

JAVA_EXE="$(resolve_java21)"

DATA_DIR="$RUN_DIR/data"
SECRETS_DIR="$RUN_DIR/secrets"
LOGS_DIR="$RUN_DIR/logs"
TMP_DIR="$RUN_DIR/tmp"
KEY_PATH="$SECRETS_DIR/identity-key.pem"
ENV_FILE="$RUN_DIR/openchat.env"
PID_FILE="$RUN_DIR/openchat.pid"
ADMIN_FLAG_FILE="$RUN_DIR/.admin-initialized"
OUT_LOG="$LOGS_DIR/server.out.log"
ERR_LOG="$LOGS_DIR/server.err.log"

mkdir -p "$RUN_DIR" "$DATA_DIR" "$SECRETS_DIR" "$LOGS_DIR" "$TMP_DIR"

ensure_ec_private_key() {
    [[ -f "$KEY_PATH" ]] && return 0
    if command -v openssl >/dev/null 2>&1; then
        # 不能在这里写裸语句：set -e 下 if 体内的失败命令会直接杀掉整个脚本，
        # $? 永远读不到非 0，下面的 Java 兜底生成器变成死代码，
        # 用户看到的是脚本静默退出而不是「私钥生成失败」。
        local openssl_rc=0
        openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$KEY_PATH" >/dev/null 2>&1 || openssl_rc=$?
        if [[ $openssl_rc -eq 0 && -f "$KEY_PATH" ]]; then
            chmod 600 "$KEY_PATH" 2>/dev/null || true
            return 0
        fi
        # openssl 可能留下半截文件，清掉以免被后续 [[ -f ]] 误判为已就绪。
        rm -f "$KEY_PATH" 2>/dev/null || true
    fi
    local java_file="$TMP_DIR/GenEcKeyLocal.java"
    local hyphens="-----"
    local begin_tag="${hyphens}BEGIN PRIVATE KEY${hyphens}"
    local end_tag="${hyphens}END PRIVATE KEY${hyphens}"
    cat > "$java_file" <<EOF
import java.nio.file.*;
import java.security.*;
import java.security.spec.*;
import java.util.*;
public class GenEcKeyLocal {
  public static void main(String[] args) throws Exception {
    KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
    kpg.initialize(new ECGenParameterSpec("secp256r1"));
    KeyPair kp = kpg.generateKeyPair();
    String b64 = Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(kp.getPrivate().getEncoded());
    String pem = "$begin_tag\n" + b64 + "\n$end_tag\n";
    Files.writeString(Path.of(args[0]), pem);
  }
}
EOF
    "$JAVA_EXE" "$java_file" "$KEY_PATH"
    local rc=$?
    rm -f "$java_file"
    if [[ $rc -ne 0 || ! -f "$KEY_PATH" ]]; then
        warn "EC P-256 身份私钥生成失败，退出码: $rc"
        exit 1
    fi
    chmod 600 "$KEY_PATH" 2>/dev/null || true
}

get_default_env_entries() {
    cat <<EOF
OCH_DATA_DIR=$DATA_DIR
OCH_SERVER_BASE_URL=http://127.0.0.1:$PORT
OCH_SERVER_DISPLAY_NAME=openchat-local
OCH_SERVER_IDENTITY_KEY_PATH=$KEY_PATH
OCH_MEDIA_MAX_FILE_BYTES=20971520
OCH_MEDIA_MAX_VOICE_SECONDS=60
OCH_LIMIT_STORAGE_BYTES_PER_ACCOUNT=1073741824
OCH_CONTENT_MAX_MOMENT_CHARS=2000
OCH_CONTENT_MAX_MOMENT_IMAGES=9
OCH_REG_SELF_ENABLED=false
OCH_REG_DAILY_QUOTA_PER_SOURCE=100
OCH_REG_RATE_LIMIT_PER_SOURCE=30/60
OCH_LIMIT_RETRY_AFTER_SECONDS=5
OCH_LIMIT_REQUESTS_PER_MINUTE=600
OCH_AUDIT_SOURCE_TAG_ENABLED=true
OCH_IDEMPOTENCY_RESULT_TTL_SECONDS=86400
OCH_PAGINATION_DEFAULT_LIMIT=30
OCH_PAGINATION_MAX_LIMIT=200
OCH_MESSAGE_RECALL_WINDOW_SECONDS=120
OCH_WEBHOOK_DELIVERY_TIMEOUT_MS=5000
OCH_WS_HEARTBEAT_SECONDS=30
OCH_ACCOUNT_DELETION_COOLDOWN_SECONDS=86400
OCH_EVENT_PULL_MAX_COUNT=200
OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT=5
OCH_GROUP_MAX_MEMBERS=100
OCH_GROUP_MAX_PER_ACCOUNT=50
OCH_LOG_LEVEL=info
OCH_API_REQUEST_TIMEOUT_MS=15000
OCH_EVENT_RETENTION_DAYS=7
OCH_EVENT_RETENTION_MAX_PER_ACCOUNT=10000
OCH_LOG_PRIVACY_RETENTION_DAYS=30
OCH_FEDERATION_DISABLED_NOTICE_ENABLED=true
OCH_PASSWORD_HASH_PARAMS=210000/16/256
OCH_SESSION_EXPIRES_SECONDS=2592000
OCH_CREDENTIAL_MAX_PER_ACCOUNT=10
OCH_ADMIN_INITIAL_ACCOUNT=$ADMIN_ACCOUNT
EOF
}

read_env_map() {
    local path="$1"
    if [[ ! -f "$path" ]]; then
        return 0
    fi
    # 去掉 BOM 与注释/空行，仅输出 KEY=VALUE。
    # 不用 sed 's/^\xEF\xBB\xBF//'：BSD/macOS sed 不解析 \x，BOM 会原样留下，
    # 导致 grep 把第一行整条丢弃（旧 openchat.env 的 OCH_DATA_DIR 等静默丢失）。
    local content bom=$'\xef\xbb\xbf'
    content="$(cat "$path")"
    content="${content#"$bom"}"
    printf '%s\n' "$content" | grep -E '^[A-Za-z_][A-Za-z0-9_]*=' || true
}

sync_env_defaults() {
    local defaults
    defaults="$(get_default_env_entries)"
    if [[ ! -f "$ENV_FILE" ]]; then
        {
            echo "# openchat local desktop quickstart configuration (auto-generated)"
            echo "$defaults"
        } > "$ENV_FILE"
        return 0
    fi

    local existing added=()
    existing="$(read_env_map "$ENV_FILE")"
    local line key
    while IFS= read -r line; do
        key="${line%%=*}"
        if ! grep -q "^${key}=" <<<"$existing" 2>/dev/null; then
            added+=("$line")
        fi
    done <<<"$defaults"

    if [[ ${#added[@]} -gt 0 ]]; then
        {
            echo ""
            echo "# auto-backfilled required defaults on upgrade"
            printf '%s\n' "${added[@]}"
        } >> "$ENV_FILE"
        log "检测到旧版 openchat.env 缺少必填配置，已自动补齐: ${added[*]}"
    fi
}

ensure_ec_private_key
sync_env_defaults

EFFECTIVE_PORT="$PORT"
EFFECTIVE_ADMIN="$ADMIN_ACCOUNT"
EFFECTIVE_DATA="$DATA_DIR"
EFFECTIVE_KEY="$KEY_PATH"

while IFS= read -r line; do
    key="${line%%=*}"
    val="${line#*=}"
    case "$key" in
        OCH_SERVER_BASE_URL)
            if [[ "$val" =~ ^https?://[^/]+:([0-9]+) ]]; then
                EFFECTIVE_PORT="${BASH_REMATCH[1]}"
            fi
            ;;
        OCH_ADMIN_INITIAL_ACCOUNT)
            [[ -n "$val" ]] && EFFECTIVE_ADMIN="$val"
            ;;
        OCH_DATA_DIR)
            [[ -n "$val" ]] && EFFECTIVE_DATA="$val"
            ;;
        OCH_SERVER_IDENTITY_KEY_PATH)
            [[ -n "$val" ]] && EFFECTIVE_KEY="$val"
            ;;
    esac
done < <(read_env_map "$ENV_FILE")

http_ok() {
    local url="$1"
    if command -v curl >/dev/null 2>&1; then
        curl -fsS --max-time 2 -H "X-Openchat-Api-Version: v1" "$url" >/dev/null 2>&1
    elif command -v wget >/dev/null 2>&1; then
        wget -q -T 2 --header="X-Openchat-Api-Version: v1" -O /dev/null "$url" >/dev/null 2>&1
    else
        return 1
    fi
}

test_server_alive() {
    http_ok "http://127.0.0.1:$1/api/server/v1/metadata"
}

test_desktop_app_ready() {
    if command -v curl >/dev/null 2>&1; then
        curl -fsS --max-time 2 "http://127.0.0.1:$1/console/app/" >/dev/null 2>&1
    elif command -v wget >/dev/null 2>&1; then
        wget -q -T 2 -O /dev/null "http://127.0.0.1:$1/console/app/" >/dev/null 2>&1
    else
        return 1
    fi
}

# 读进程命令行。Darwin 没有 /proc，必须回退到 ps，否则 cmdline 恒空，
# PID 文件会被误判为「不是 openchat 进程」而删除，导致同一端口重复启动。
process_cmdline() {
    local pid="$1"
    if [[ -r "/proc/$pid/cmdline" ]]; then
        tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null || true
    elif command -v ps >/dev/null 2>&1; then
        ps -p "$pid" -o command= 2>/dev/null || true
    fi
}

# 读进程启动时间（epoch 秒）。Darwin 无 /proc，退化返回 0：
# 调用方按 proc_start 小于 JAR_MTIME 处理，最多多一次安全重启，不会出现重复启动。
process_start_time() {
    local pid="$1"
    if [[ -r "/proc/$pid" ]]; then
        stat -c %Y "/proc/$pid" 2>/dev/null || stat -f %m "/proc/$pid" 2>/dev/null || echo 0
    else
        echo 0
    fi
}

port_pid() {
    local port="$1"
    if command -v ss >/dev/null 2>&1; then
        ss -ltnp 2>/dev/null | awk -v p=":$port" '$4 ~ p {print $0}' | grep -oE 'pid=[0-9]+' | head -n1 | cut -d= -f2 || true
    elif command -v lsof >/dev/null 2>&1; then
        lsof -ti tcp:"$port" -sTCP:LISTEN 2>/dev/null | head -n1 || true
    fi
}

stop_pid() {
    local pid="$1"
    kill "$pid" 2>/dev/null || true
    for _ in $(seq 1 20); do
        if ! kill -0 "$pid" 2>/dev/null; then
            return 0
        fi
        sleep 0.5
    done
    kill -9 "$pid" 2>/dev/null || true
}

JAR_MTIME="$(stat -c %Y "$JAR_PATH" 2>/dev/null || stat -f %m "$JAR_PATH" 2>/dev/null || echo 0)"

maybe_stop_stale() {
    local pid="$1" reason="$2"
    if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
        log "检测到 $reason，正在停止旧进程 (PID=$pid)..."
        stop_pid "$pid"
    fi
    rm -f "$PID_FILE"
}

if [[ -f "$PID_FILE" ]]; then
    existing_pid="$(head -n1 "$PID_FILE" 2>/dev/null || true)"
    if [[ "$existing_pid" =~ ^[0-9]+$ ]] && kill -0 "$existing_pid" 2>/dev/null; then
        cmd="$(process_cmdline "$existing_pid")"
        if [[ "$cmd" == *openchat-server.jar* ]]; then
            proc_start="$(process_start_time "$existing_pid")"
            app_missing=false
            if [[ "$CONSOLE_ONLY" == false ]] && ! test_desktop_app_ready "$EFFECTIVE_PORT"; then
                app_missing=true
            fi
            if [[ "$proc_start" -lt "$JAR_MTIME" || "$app_missing" == true ]]; then
                maybe_stop_stale "$existing_pid" "新版服务端构建产物或桌面界面未就绪"
            else
                log "检测到服务已在运行 (PID=$existing_pid)，跳过重复启动。"
                exit 0
            fi
        else
            rm -f "$PID_FILE"
        fi
    else
        rm -f "$PID_FILE"
    fi
fi

if test_server_alive "$EFFECTIVE_PORT"; then
    port_owner="$(port_pid "$EFFECTIVE_PORT")"
    if [[ -n "$port_owner" ]]; then
        cmd="$(process_cmdline "$port_owner")"
        if [[ "$cmd" == *openchat-server.jar* ]]; then
            proc_start="$(process_start_time "$port_owner")"
            app_missing=false
            if [[ "$CONSOLE_ONLY" == false ]] && ! test_desktop_app_ready "$EFFECTIVE_PORT"; then
                app_missing=true
            fi
            if [[ "$proc_start" -lt "$JAR_MTIME" || "$app_missing" == true ]]; then
                log "检测到端口 $EFFECTIVE_PORT 上的旧版 openchat 服务，正在自动重启 (PID=$port_owner)..."
                stop_pid "$port_owner"
            else
                log "检测到端口 $EFFECTIVE_PORT 已存在存活的 openchat 服务，跳过重复启动。"
                exit 0
            fi
        else
            warn "错误: 端口 $EFFECTIVE_PORT 已被其他进程占用且 /console/app/ 不可用，请释放端口或改用 --port 参数。"
            exit 1
        fi
    fi
fi

# 将配置加载至当前进程环境，子进程 java 自动继承，不污染系统环境变量
while IFS= read -r line; do
    export "${line%%=*}=${line#*=}"
done < <(read_env_map "$ENV_FILE")
export TEMP="$TMP_DIR"
export TMP="$TMP_DIR"
export TMPDIR="$TMP_DIR"

log "正在启动本地服务端 ($JAVA_EXE)..."
nohup "$JAVA_EXE" \
    -Dfile.encoding=UTF-8 \
    -Dsun.stdout.encoding=UTF-8 \
    -Dsun.stderr.encoding=UTF-8 \
    -jar "$JAR_PATH" \
    > "$OUT_LOG" 2> "$ERR_LOG" &
SERVER_PID=$!
echo "$SERVER_PID" > "$PID_FILE"

alive=false
for i in $(seq 1 25); do
    if ! kill -0 "$SERVER_PID" 2>/dev/null; then
        rm -f "$PID_FILE"
        warn "服务端进程意外退出。错误日志如下:"
        [[ -f "$ERR_LOG" ]] && tail -n 40 "$ERR_LOG" || true
        [[ -f "$OUT_LOG" ]] && tail -n 20 "$OUT_LOG" || true
        exit 1
    fi
    if test_server_alive "$EFFECTIVE_PORT"; then
        alive=true
        break
    fi
    sleep 1
done

if [[ "$alive" != true ]]; then
    warn "25 秒内未能探活 http://127.0.0.1:$EFFECTIVE_PORT/api/server/v1/metadata，请检查日志: $OUT_LOG"
    [[ -f "$ERR_LOG" ]] && tail -n 30 "$ERR_LOG" || true
    [[ -f "$OUT_LOG" ]] && tail -n 30 "$OUT_LOG" || true
    exit 1
fi

if [[ "$SKIP_ADMIN_INIT" == false && ! -f "$ADMIN_FLAG_FILE" ]]; then
    plain_pass="$ADMIN_PASSWORD"
    if [[ -z "$plain_pass" && "$NO_PAUSE" == false && -t 0 ]]; then
        echo ""
        read -r -p "[首次初始化] 请为管理员账号 '$EFFECTIVE_ADMIN' 设置登录口令（至少 8 位；直接回车跳过，稍后自行注册）: " plain_pass || true
    fi
    if [[ -n "$plain_pass" ]]; then
        body=$(cat <<EOF
{"display_name":"Local Admin","username":"$EFFECTIVE_ADMIN","password":"$plain_pass","device_id":"pc-quickstart"}
EOF
)
        idem="quickstart-admin-$(cat /proc/sys/kernel/random/uuid 2>/dev/null || uuidgen 2>/dev/null || date +%s%N)"
        status="$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 \
            -H "X-Openchat-Api-Version: v1" \
            -H "X-Openchat-Idempotency-Key: $idem" \
            -H "Content-Type: application/json; charset=utf-8" \
            -X POST -d "$body" \
            "http://127.0.0.1:$EFFECTIVE_PORT/api/app/v1/auth/registrations" || echo 000)"
        if [[ "$status" == "200" || "$status" == "201" ]]; then
            echo "initialized:$EFFECTIVE_ADMIN" > "$ADMIN_FLAG_FILE"
            log "管理员账号 '$EFFECTIVE_ADMIN' 初始化完成，可用于登录 Web 控制台。"
        elif [[ "$status" == "409" ]]; then
            echo "already-exists:$EFFECTIVE_ADMIN" > "$ADMIN_FLAG_FILE"
            log "管理员账号 '$EFFECTIVE_ADMIN' 已存在于库中，保留既有口令。"
        else
            warn "警告: 初始化管理员账号未完成 (HTTP $status)。"
        fi
    fi
fi

DESKTOP_APP_URL="http://127.0.0.1:$EFFECTIVE_PORT/console/app/"
CONSOLE_URL="http://127.0.0.1:$EFFECTIVE_PORT/console/"
META_URL="http://127.0.0.1:$EFFECTIVE_PORT/api/server/v1/metadata"
TARGET_URL="$DESKTOP_APP_URL"
[[ "$CONSOLE_ONLY" == true ]] && TARGET_URL="$CONSOLE_URL"

echo ""
echo "=========================================================="
echo "  openchat 电脑端服务与桌面客户端已就绪"
echo "=========================================================="
echo "  桌面聊天窗口   : $DESKTOP_APP_URL"
echo "  Web 管理控制台 : $CONSOLE_URL"
echo "  服务端元数据   : $META_URL"

lan_ips=()
if command -v ip >/dev/null 2>&1; then
    while IFS= read -r ip; do
        [[ -n "$ip" ]] && lan_ips+=("$ip")
    done < <(ip -o -4 addr show 2>/dev/null | awk '{print $4}' | cut -d/ -f1 | grep -v '^127\.' | grep -v '^169\.254\.' || true)
elif command -v ifconfig >/dev/null 2>&1; then
    while IFS= read -r ip; do
        [[ -n "$ip" ]] && lan_ips+=("$ip")
    done < <(ifconfig 2>/dev/null | grep -oE 'inet (addr:)?[0-9.]+' | awk '{print $2}' | sed 's/addr://' | grep -v '^127\.' | grep -v '^169\.254\.' || true)
fi
for ip in "${lan_ips[@]:-}"; do
    [[ -n "$ip" ]] && echo "  局域网/手机接入: http://${ip}:$EFFECTIVE_PORT"
done

echo "  管理员账号名   : $EFFECTIVE_ADMIN"
echo "  运行目录       : $RUN_DIR"
echo "  数据目录       : $EFFECTIVE_DATA"
echo "  身份私钥       : $EFFECTIVE_KEY"
echo "  运行日志       : $OUT_LOG"
echo "  一键停止       : 运行 deploy/linux/stop-local.sh"
echo "=========================================================="

if [[ "$NO_BROWSER" == false ]]; then
    if command -v xdg-open >/dev/null 2>&1; then
        xdg-open "$TARGET_URL" >/dev/null 2>&1 || true
    elif command -v open >/dev/null 2>&1; then
        open "$TARGET_URL" >/dev/null 2>&1 || true
    fi
fi

if [[ "$NO_PAUSE" == false && -t 0 ]]; then
    echo ""
    read -r -p "按 Enter 键关闭此引导窗口（服务将继续运行）" || true
fi

exit 0