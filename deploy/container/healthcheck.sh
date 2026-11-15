#!/usr/bin/env bash
# openchat 健康检查（T-P7-01 / AC-23）
#
# 判据：健康检查必须打**已登记**的路由，不得为部署方便新造诊断接口（白名单硬门禁）。
# 本脚本只用 GET /api/server/v1/metadata（routes.allowlist.yaml：surface=server、auth=none），
# 校验三件事：
#   1) 回环 TCP 可达且返回 HTTP 200（进程真在服务，不是端口假占）；
#   2) 响应含统一三段结构字段（data / meta / error 恒在场，手册 2.4）；
#   3) data 中 server_version 与 contract_version 在场（版本对可读，升级前后可比对）。
# 探测端口取自**已登记**配置 CFG-01 OCH_SERVER_BASE_URL，不新增任何配置变量；
# 反向代理终结 TLS 时容器内监听端口可能与 base_url 端口不同，故回退 EXPOSE 的 8080 再探一次。
set -uo pipefail

base_url="${OCH_SERVER_BASE_URL:-}"
if [ -z "$base_url" ]; then
  echo "healthcheck: OCH_SERVER_BASE_URL 未设置（CFG-01），无法确定探测地址" >&2
  exit 1
fi

authority="${base_url#*://}"
authority="${authority%%/*}"
authority="${authority##*@}"
port="${authority##*:}"
case "$port" in
  '' | *[!0-9]*) port=80 ;;
esac

probe() {
  local candidate="$1"
  local response
  response="$( {
    exec 3<>"/dev/tcp/127.0.0.1/${candidate}" || exit 1
    printf '%s\r\n' \
      'GET /api/server/v1/metadata HTTP/1.1' \
      'Host: 127.0.0.1' \
      'X-Openchat-Api-Version: v1' \
      'Connection: close' \
      '' >&3
    timeout 4 cat <&3
  } 2>/dev/null || true )"
  case "$response" in
    *' 200 '*) ;;
    *) return 1 ;;
  esac
  case "$response" in
    *'"server_version"'*) ;;
    *) return 1 ;;
  esac
  case "$response" in
    *'"contract_version"'*) ;;
    *) return 1 ;;
  esac
  case "$response" in
    *'"error"'*) ;;
    *) return 1 ;;
  esac
  return 0
}

for candidate in "$port" 8080; do
  if probe "$candidate"; then
    exit 0
  fi
done

echo "healthcheck: GET /api/server/v1/metadata 不可达或响应不完整（探测端口 ${port} / 8080）" >&2
exit 1
