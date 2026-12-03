#!/usr/bin/env bash
# deploy_local_cdn.sh — 把 server-local-cdn/ 推到局域网大硬盘机器并装好
#
#   ./scripts/deploy_local_cdn.sh 192.168.3.2
#   ./scripts/deploy_local_cdn.sh root@192.168.3.2 --port 8091 --data /mnt/bigdisk/jmcdn
#   ./scripts/deploy_local_cdn.sh 192.168.3.2 --secret 'jmbq-local-cdn-2026-1203-9f3c1a7b'
#   ./scripts/deploy_local_cdn.sh --local            # 就在本机装（相当于 sudo bash .../install.sh）
#   ./scripts/deploy_local_cdn.sh 192.168.3.2 --dry-run
#
# 做的事：
#   1. 本地打包 server-local-cdn/ （排除 __pycache__/.pytest_cache/config.json/data）
#   2. 传到目标机 /tmp/jmcdn-src（先清空，避免旧文件残留）
#   3. 在目标机执行 deploy/install.sh（venv + config + systemd + 自检）
#   4. 回到本机 curl 一次 /health 确认局域网可达
#
# 目标机要求：Linux + python3(>=3.9) + systemd + 能 sudo；端口默认 8091。
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SRC_DIR="${REPO_ROOT}/server-local-cdn"

HOST="${JMCDN_HOST:-}"
PORT="${JMCDN_PORT:-8091}"
BIND="${JMCDN_BIND:-0.0.0.0}"
DATA="${JMCDN_DATA:-}"
SECRET="${JMCDN_SECRET:-}"
DEST="${JMCDN_DEST:-/srv/jmcdn}"
RUN_USER="${JMCDN_USER:-www-data}"
DRY_RUN=0
NO_START=0
LOCAL=0

say()  { printf '\033[1;32m==>\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m!!\033[0m %s\n' "$*"; }
die()  { printf '\033[1;31mxx\033[0m %s\n' "$*" >&2; exit 1; }

usage() { sed -n '2,16p' "${BASH_SOURCE[0]}"; }

while [ $# -gt 0 ]; do
  case "$1" in
    --port)   PORT="$2"; shift 2 ;;
    --bind)   BIND="$2"; shift 2 ;;
    --data)   DATA="$2"; shift 2 ;;
    --secret) SECRET="$2"; shift 2 ;;
    --dir)    DEST="$2"; shift 2 ;;
    --user)   RUN_USER="$2"; shift 2 ;;
    --dry-run) DRY_RUN=1; shift ;;
    --no-start) NO_START=1; shift ;;
    --local)  LOCAL=1; shift ;;
    -h|--help) usage; exit 0 ;;
    -*) echo "未知参数: $1" >&2; usage; exit 2 ;;
    *) HOST="$1"; shift ;;
  esac
done

[ -d "${SRC_DIR}" ] || die "找不到 ${SRC_DIR}"
[ -f "${SRC_DIR}/app.py" ] || die "${SRC_DIR} 不像 server-local-cdn（缺 app.py）"

# 目标机 install.sh 的参数
INSTALL_ARGS=(--port "${PORT}" --bind "${BIND}" --dir "${DEST}" --user "${RUN_USER}")
[ -n "${DATA}" ] && INSTALL_ARGS+=(--data "${DATA}")
[ -n "${SECRET}" ] && INSTALL_ARGS+=(--secret "${SECRET}")
[ "${NO_START}" -eq 1 ] && INSTALL_ARGS+=(--no-start)

# ---------------------------------------------------------------------------
# 本机安装
# ---------------------------------------------------------------------------
if [ "${LOCAL}" -eq 1 ] || [ -z "${HOST}" ]; then
  say "本机安装 → ${DEST}（bind ${BIND}:${PORT}）"
  if [ "${DRY_RUN}" -eq 1 ]; then
    echo "  sudo bash ${SRC_DIR}/deploy/install.sh ${INSTALL_ARGS[*]}"
    exit 0
  fi
  [ "$(id -u)" -eq 0 ] || command -v sudo >/dev/null || die "需要 root 或 sudo"
  if [ "$(id -u)" -eq 0 ]; then
    bash "${SRC_DIR}/deploy/install.sh" "${INSTALL_ARGS[@]}"
  else
    sudo bash "${SRC_DIR}/deploy/install.sh" "${INSTALL_ARGS[@]}"
  fi
  exit 0
fi

# ---------------------------------------------------------------------------
# 远程安装
# ---------------------------------------------------------------------------
SSH_OPTS=(-o ConnectTimeout=8 -o StrictHostKeyChecking=accept-new)
SSH=(ssh "${SSH_OPTS[@]}" "${HOST}")

say "目标: ${HOST}   端口: ${PORT}   绑定: ${BIND}   目录: ${DEST}   数据: ${DATA:-<跟随 config>}"

if [ "${DRY_RUN}" -eq 0 ]; then
  say "测试 SSH 连通性"
  "${SSH[@]}" "true" || die "ssh ${HOST} 不通（检查密钥/网络）"
fi

# 1) 打包上传
REMOTE_STAGE="/tmp/jmcdn-src"
TARBALL="$(mktemp -t jmcdn-src.XXXXXX.tar.gz)"
trap 'rm -f "${TARBALL}"' EXIT

say "打包 server-local-cdn/"
tar czf "${TARBALL}" -C "${SRC_DIR}" \
  --exclude='__pycache__' --exclude='*.pyc' --exclude='.pytest_cache' \
  --exclude='./config.json' --exclude='./data' --exclude='./*.part' .

say "上传 → ${HOST}:${REMOTE_STAGE}"
if [ "${DRY_RUN}" -eq 1 ]; then
  warn "dry-run：跳过上传与安装"
  echo "  会执行： ssh ${HOST} 'rm -rf ${REMOTE_STAGE} && mkdir -p ${REMOTE_STAGE} && tar xzf - -C ${REMOTE_STAGE}'"
  echo "  会执行： ssh ${HOST} 'sudo bash ${REMOTE_STAGE}/deploy/install.sh ${INSTALL_ARGS[*]}'"
  exit 0
fi

"${SSH[@]}" "rm -rf '${REMOTE_STAGE}' && mkdir -p '${REMOTE_STAGE}'" \
  || die "无法创建 ${REMOTE_STAGE}"
cat "${TARBALL}" | "${SSH[@]}" "tar xzf - -C '${REMOTE_STAGE}'" \
  || die "上传失败"

# 2) 远程安装
say "远程安装（venv + config + systemd）"
"${SSH[@]}" "sudo bash '${REMOTE_STAGE}/deploy/install.sh' $(printf '%q ' "${INSTALL_ARGS[@]}")" \
  || die "远程 install.sh 失败（去目标机看 journalctl -u jmcdn -n 50）"

# 3) 回来自检
PROBE_HOST="${HOST#*@}"
PROBE_HOST="${PROBE_HOST%%:*}"
say "自检: http://${PROBE_HOST}:${PORT}/health"
if command -v curl >/dev/null 2>&1; then
  if curl -fsS -m 8 "http://${PROBE_HOST}:${PORT}/health"; then
    echo
  else
    warn "从本机 curl 不通：可能是防火墙/不在同一网段，或服务还没起"
    warn "到目标机上执行： curl http://127.0.0.1:${PORT}/health ; journalctl -u jmcdn -n 50"
  fi
else
  warn "本机没有 curl，跳过自检"
fi

cat <<EOF

────────────────────────────────────────────────────────────
App 端：设置 → 本地 CDN → 地址填 http://${PROBE_HOST}:${PORT} → 测试连接
密钥：服务端 config.json 的 cdn.secret 必须等于 App 的 ApiConstants.LOCAL_CDN_SECRET
（本次${SECRET:+已设置为参数值}${SECRET:-沿用目标机已有配置}）
────────────────────────────────────────────────────────────
EOF
