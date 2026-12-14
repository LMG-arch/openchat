#!/usr/bin/env bash
# openchat 电脑端一键停止脚本（Linux / macOS）。
# 与 deploy/linux/start-local.sh 配对：优先按 PID 文件停止本脚本启动的服务进程，
# 若 PID 文件缺失则回退扫描监听端口；只停止 openchat-server.jar 进程，不触碰其它服务。
set -euo pipefail

RUN_DIR=""
PORT=18080

usage() {
    cat <<'EOF'
用法: stop-local.sh [选项]
  --run-dir <path>  隔离运行目录（默认 <repo>/../openchat-local-run）
  --port <number>   回退扫描用的服务端口（默认 18080）
  -h, --help        显示本帮助
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --run-dir) RUN_DIR="$2"; shift 2 ;;
        --port) PORT="$2"; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        *) echo "[openchat] 未知参数: $1" >&2; usage; exit 2 ;;
    esac
done

log() { echo "[openchat] $*"; }

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
if [[ -z "$RUN_DIR" ]]; then
    RUN_DIR="$(cd "$REPO_ROOT/.." && pwd)/openchat-local-run"
fi
PID_FILE="$RUN_DIR/openchat.pid"

# 读进程命令行。Darwin 没有 /proc，必须回退到 ps，否则 cmdline 恒空，
# PID 文件会被误判为「不是 openchat 进程」而跳过停止。
process_cmdline() {
    local pid="$1"
    if [[ -r "/proc/$pid/cmdline" ]]; then
        tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null || true
    elif command -v ps >/dev/null 2>&1; then
        ps -p "$pid" -o command= 2>/dev/null || true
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

stopped=false

if [[ -f "$PID_FILE" ]]; then
    pid="$(head -n1 "$PID_FILE" 2>/dev/null || true)"
    if [[ "$pid" =~ ^[0-9]+$ ]] && kill -0 "$pid" 2>/dev/null; then
        cmd="$(process_cmdline "$pid")"
        if [[ "$cmd" == *openchat-server.jar* ]]; then
            log "正在停止 openchat 服务进程 (PID=$pid)..."
            stop_pid "$pid"
            stopped=true
        else
            log "PID 文件指向的进程不是 openchat-server.jar，已忽略。"
        fi
    else
        log "PID 文件中的进程已不存在。"
    fi
    rm -f "$PID_FILE"
fi

if [[ "$stopped" != true ]]; then
    pid="$(port_pid "$PORT")"
    if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
        cmd="$(process_cmdline "$pid")"
        if [[ "$cmd" == *openchat-server.jar* ]]; then
            log "回退扫描: 正在停止端口 $PORT 上的 openchat 服务进程 (PID=$pid)..."
            stop_pid "$pid"
            stopped=true
        fi
    fi
fi

if [[ "$stopped" == true ]]; then
    log "openchat 服务已停止。"
else
    log "未发现运行中的 openchat 服务。"
fi

exit 0
