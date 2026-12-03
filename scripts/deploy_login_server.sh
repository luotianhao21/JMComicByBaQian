#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# 登录服发布脚本：把 server_backend/ 同步到 124.221.150.117 并重启服务
#
#   用法（在本机仓库根目录）：
#     scripts/deploy_login_server.sh                 # 同步 + 重启 + 健康检查
#     scripts/deploy_login_server.sh --with-nginx    # 顺便装/更新 nginx 站点
#     scripts/deploy_login_server.sh --no-restart    # 只传代码
#
#   可用环境变量覆盖：
#     REMOTE=root@124.221.150.117   REMOTE_DIR=/srv/jmaccount/src   SSH_PORT=22
#     HEALTH_URL=http://124.221.150.117/health
#     DRY=1                          # 只打印，不真跑
#
# 说明：
#   - 代码同步到 $REMOTE_DIR（默认 /srv/jmaccount/src），运行时目录是 /srv/jmaccount；
#     远端的 deploy/install.sh 负责 venv、systemd、权限，并把代码装到运行时目录。
#   - 同步时排除 data/ config.json __pycache__ .venv —— 远端数据与密钥绝不覆盖。
# ---------------------------------------------------------------------------
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SRC_DIR="$REPO_ROOT/server_backend"

REMOTE="${REMOTE:-root@124.221.150.117}"
REMOTE_DIR="${REMOTE_DIR:-/srv/jmaccount/src}"
SSH_PORT="${SSH_PORT:-22}"
HEALTH_URL="${HEALTH_URL:-http://124.221.150.117/health}"
DRY="${DRY:-0}"

log() { printf '\033[1;36m[deploy]\033[0m %s\n' "$*"; }
die() { printf '\033[1;31m[error]\033[0m %s\n' "$*" >&2; exit 1; }

[ -f "$SRC_DIR/app.py" ] || die "找不到 $SRC_DIR/app.py"
command -v rsync >/dev/null || die "本机缺少 rsync"
command -v ssh   >/dev/null || die "本机缺少 ssh"

# 远端参数原样透传给 install.sh（--with-nginx / --no-restart 等）
REMOTE_ARGS="$*"
ssh_cmd=(ssh -p "$SSH_PORT" -o ConnectTimeout=10 "$REMOTE")
if [ "$DRY" = "1" ]; then
  ssh_cmd=(echo "[dry] ssh" "$REMOTE")
fi

log "目标：$REMOTE:$REMOTE_DIR（端口 $SSH_PORT）"
log "源：  $SRC_DIR"

# --------------------------- 0. 连通性 ------------------------------------
log "检查远端连通性"
"${ssh_cmd[@]}" "hostname && python3 -V" || die "SSH 连不上 $REMOTE"

# --------------------------- 1. 建目录 ------------------------------------
log "准备远端目录"
"${ssh_cmd[@]}" "mkdir -p '$REMOTE_DIR'"

# --------------------------- 2. 同步代码 ----------------------------------
RSYNC_EXCLUDES=(
  --exclude 'data/' --exclude 'config.json' --exclude '__pycache__/'
  --exclude '.venv/' --exclude '.pytest_cache/' --exclude '*.pyc'
  --exclude 'tests/'
)
log "rsync 代码"
rsync -az --delete "${RSYNC_EXCLUDES[@]}" \
      -e "ssh -p $SSH_PORT -o ConnectTimeout=10" \
      "$SRC_DIR/" "$REMOTE:$REMOTE_DIR/"
log "代码同步完成"

# --------------------------- 3. 安装/重启 ---------------------------------
log "远端执行 deploy/install.sh ${REMOTE_ARGS:-（无参数）}"
"${ssh_cmd[@]}" "bash '$REMOTE_DIR/deploy/install.sh' $REMOTE_ARGS"

# --------------------------- 4. 健康检查 ----------------------------------
if [ "$DRY" = "1" ]; then
  log "[dry] 跳过健康检查"
  exit 0
fi

log "健康检查：$HEALTH_URL"
ok=0
for i in 1 2 3 4 5; do
  if curl -fsS --max-time 5 "$HEALTH_URL" >/dev/null 2>&1; then ok=1; break; fi
  sleep 2
done
if [ "$ok" = "1" ]; then
  log "远端健康检查通过"
  curl -fsS --max-time 5 "$HEALTH_URL"; echo
else
  log "[!] 公网健康检查未通过，回落到远端本机检查"
  "${ssh_cmd[@]}" "curl -fsS --max-time 5 http://127.0.0.1:8090/health" \
    || die "服务未起来：ssh $REMOTE 'journalctl -u jmcomic-account -n 80'"
fi

log "完成。管理后台：http://124.221.150.117/admin"
