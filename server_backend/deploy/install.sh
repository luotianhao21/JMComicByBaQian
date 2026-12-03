#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# JMComicByBaQian 登录服 · 一键安装（Debian 12/13，root 运行）
#
#   sudo bash deploy/install.sh                  # 安装/升级并重启服务
#   sudo bash deploy/install.sh --with-nginx     # 同时安装 nginx 站点（IP 精确匹配）
#   sudo bash deploy/install.sh --no-restart     # 只同步代码，不重启
#
# 目录布局：
#   /srv/jmaccount/app.py            Flask 应用
#   /srv/jmaccount/static/           管理后台页面
#   /srv/jmaccount/venv/             虚拟环境
#   /srv/jmaccount/config.json       jwt_secret / admin_password / public_base_url
#   /srv/jmaccount/data/             jmcomic.db、sync/、releases/
#
# 幂等：重复执行只覆盖代码，不动 config.json 与 data/。
# ---------------------------------------------------------------------------
set -euo pipefail

APP_DIR="${APP_DIR:-/srv/jmaccount}"
SERVICE_NAME="jmcomic-account"
SERVICE_USER="www-data"
BIND="127.0.0.1:8090"
PY="${PY:-python3}"

WITH_NGINX=0
RESTART=1
for arg in "$@"; do
  case "$arg" in
    --with-nginx) WITH_NGINX=1 ;;
    --no-restart) RESTART=0 ;;
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    *) echo "[!] 未知参数：$arg" >&2; exit 2 ;;
  esac
done

SRC_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
log() { printf '\033[1;36m[install]\033[0m %s\n' "$*"; }
die() { printf '\033[1;31m[error]\033[0m %s\n' "$*" >&2; exit 1; }

[ "$(id -u)" = "0" ] || die "请用 root 运行（sudo bash deploy/install.sh）"
command -v "$PY" >/dev/null || die "找不到 $PY"
[ -f "$SRC_DIR/app.py" ] || die "源目录不对：$SRC_DIR 里没有 app.py"

# --------------------------- 1. 目录与代码 --------------------------------
log "安装目录：$APP_DIR"
mkdir -p "$APP_DIR/static" "$APP_DIR/data/sync" "$APP_DIR/data/releases"
install -m 0644 "$SRC_DIR/app.py"        "$APP_DIR/app.py"
install -m 0644 "$SRC_DIR/static/admin.html" "$APP_DIR/static/admin.html"
[ -f "$SRC_DIR/README.md" ] && install -m 0644 "$SRC_DIR/README.md" "$APP_DIR/README.md"

# --------------------------- 2. 配置 --------------------------------------
if [ ! -f "$APP_DIR/config.json" ]; then
  log "生成 config.json（随机 jwt_secret 与 admin_password）"
  "$PY" - "$APP_DIR/config.json" <<'PYEOF'
import json, secrets, sys
path = sys.argv[1]
cfg = {
    "jwt_secret": secrets.token_hex(32),
    "admin_password": secrets.token_urlsafe(12),
    "public_base_url": "http://124.221.150.117",
}
with open(path, "w", encoding="utf-8") as f:
    json.dump(cfg, f, indent=2, ensure_ascii=False)
PYEOF
  chmod 0640 "$APP_DIR/config.json"
  log "管理密码见：$APP_DIR/config.json（admin_password）"
else
  log "已存在 config.json，保留不动"
fi

# --------------------------- 3. venv + 依赖 --------------------------------
if [ ! -x "$APP_DIR/venv/bin/python" ]; then
  log "创建虚拟环境"
  "$PY" -m venv "$APP_DIR/venv"
fi
log "安装 Python 依赖"
"$APP_DIR/venv/bin/pip" install -q --upgrade pip wheel
if [ -f "$SRC_DIR/deploy/requirements.txt" ]; then
  "$APP_DIR/venv/bin/pip" install -q -r "$SRC_DIR/deploy/requirements.txt"
else
  "$APP_DIR/venv/bin/pip" install -q "Flask>=3.0,<4.0" "Werkzeug>=3.0,<4.0" \
      "PyJWT>=2.8,<3.0" "gunicorn>=21.2,<24.0"
fi

# --------------------------- 4. 权限 --------------------------------------
log "设置归属：$SERVICE_USER"
chown -R "$SERVICE_USER":"$SERVICE_USER" "$APP_DIR/data"
chown "$SERVICE_USER":"$SERVICE_USER" "$APP_DIR/config.json" "$APP_DIR/README.md" 2>/dev/null || true
chmod 0750 "$APP_DIR/data" "$APP_DIR/data/sync" "$APP_DIR/data/releases"

# --------------------------- 5. systemd -----------------------------------
log "安装 systemd 单元：$SERVICE_NAME.service"
install -m 0644 "$SRC_DIR/deploy/${SERVICE_NAME}.service" "/etc/systemd/system/${SERVICE_NAME}.service"
# 允许自定义目录（默认就是 /srv/jmaccount，替换仅在有差异时发生）
if [ "$APP_DIR" != "/srv/jmaccount" ]; then
  sed -i "s#/srv/jmaccount#$APP_DIR#g" "/etc/systemd/system/${SERVICE_NAME}.service"
fi
systemctl daemon-reload
systemctl enable "$SERVICE_NAME" >/dev/null 2>&1 || true

if [ "$RESTART" = "1" ]; then
  log "重启服务"
  systemctl restart "$SERVICE_NAME"
  sleep 2
  if systemctl is-active --quiet "$SERVICE_NAME"; then
    log "服务已启动：$(systemctl show -p MainPID --value "$SERVICE_NAME")"
  else
    echo "----- journalctl -u $SERVICE_NAME -n 50 -----" >&2
    journalctl -u "$SERVICE_NAME" -n 50 --no-pager >&2 || true
    die "服务启动失败"
  fi
else
  log "跳过重启（--no-restart）"
fi

# --------------------------- 6. nginx（可选）------------------------------
if [ "$WITH_NGINX" = "1" ]; then
  if ! command -v nginx >/dev/null; then
    log "[!] 未安装 nginx，跳过 nginx 配置"
  else
    log "安装 nginx 站点（server_name 124.221.150.117，非 default_server）"
    install -m 0644 "$SRC_DIR/deploy/nginx-ip.conf" /etc/nginx/sites-available/jmcomic-account.conf
    ln -sf /etc/nginx/sites-available/jmcomic-account.conf /etc/nginx/sites-enabled/jmcomic-account.conf
    nginx -t
    systemctl reload nginx
    log "nginx 已重载"
  fi
fi

# --------------------------- 7. 自检 --------------------------------------
log "健康检查 http://$BIND/health"
if command -v curl >/dev/null; then
  for i in 1 2 3 4 5; do
    if curl -fsS "http://$BIND/health" >/dev/null 2>&1; then
      log "健康检查通过"
      break
    fi
    [ "$i" = "5" ] && log "[!] 健康检查未通过，请查看 journalctl -u $SERVICE_NAME -n 80"
    sleep 1
  done
fi

log "完成。管理后台：http://124.221.150.117/admin"
