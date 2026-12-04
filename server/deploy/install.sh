#!/usr/bin/env bash
# install.sh — 把 JMComic CDN 服务端装到 /srv/jmcomic
#
#   sudo bash deploy/install.sh                 # 装代码 + venv + 配置 + systemd，并启动
#   sudo bash deploy/install.sh --no-start      # 只装不动服务
#   sudo bash deploy/install.sh --no-sync       # 不启用定时同步 unit
#   sudo bash deploy/install.sh --dir /srv/jmcomic --user www-data
#
# 幂等：重复执行只更新代码与 unit，不动已有的 config.json / data / logs。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SRC_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

DEST="/srv/jmcomic"
RUN_USER="www-data"
PYTHON_BIN="python3"
DO_START=1
DO_SYNC=1

while [ $# -gt 0 ]; do
  case "$1" in
    --dir)      DEST="$2"; shift 2 ;;
    --user)     RUN_USER="$2"; shift 2 ;;
    --python)   PYTHON_BIN="$2"; shift 2 ;;
    --no-start) DO_START=0; shift ;;
    --no-sync)  DO_SYNC=0; shift ;;
    -h|--help)  sed -n '2,16p' "$0"; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done

APP_DIR="${DEST}/server_cdn"
VENV="${DEST}/venv"
CFG="${DEST}/config.json"

say() { printf '\033[1;32m==>\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m!!\033[0m %s\n' "$*"; }

if [ "$(id -u)" -ne 0 ]; then
  echo "请用 root 运行（或 sudo）" >&2
  exit 1
fi

say "源目录: ${SRC_DIR}"
say "目标目录: ${DEST}   运行用户: ${RUN_USER}"

# --- 1. python 版本 ---------------------------------------------------------
PY_VER="$(${PYTHON_BIN} -c 'import sys;print("%d.%d"%sys.version_info[:2])' 2>/dev/null || echo "0.0")"
say "Python: ${PYTHON_BIN} → ${PY_VER}"
case "${PY_VER}" in
  3.9|3.10|3.11|3.12|3.13) ;;
  *) warn "Python ${PY_VER} 未验证（目标环境是 3.11）；继续但可能出问题" ;;
esac

# --- 2. 目录 ---------------------------------------------------------------
install -d -m 0755 "${DEST}" "${DEST}/logs" "${DEST}/data"
install -d -m 0755 "${DEST}/data/covers" "${DEST}/data/photos" "${DEST}/data/tmp"

# --- 3. 代码 ---------------------------------------------------------------
say "同步代码 → ${APP_DIR}"
mkdir -p "${APP_DIR}"
# 不覆盖 data/ logs/ config.json（它们在 DEST 层，不在 APP_DIR 内）
if command -v rsync >/dev/null 2>&1; then
  rsync -a --delete \
    --exclude '__pycache__' --exclude '*.pyc' \
    --exclude '.pytest_cache' --exclude 'data' --exclude 'logs' \
    "${SRC_DIR}/" "${APP_DIR}/"
else
  ( cd "${SRC_DIR}" && tar --exclude='__pycache__' --exclude='*.pyc' \
      --exclude='.pytest_cache' --exclude='./data' --exclude='./logs' -cf - . ) \
    | ( cd "${APP_DIR}" && tar -xf - )
fi

# --- 4. 虚拟环境 -----------------------------------------------------------
if [ ! -x "${VENV}/bin/python" ]; then
  say "创建 venv: ${VENV}"
  "${PYTHON_BIN}" -m venv "${VENV}"
fi
say "安装依赖"
"${VENV}/bin/pip" install --upgrade pip -q
"${VENV}/bin/pip" install -q -r "${APP_DIR}/deploy/requirements.txt"
# 可选：装了就用 pycryptodome（更快），装不上不影响（自动回退）
"${VENV}/bin/pip" install -q 'pycryptodome>=3.20' || warn "pycryptodome 未安装，AES 走 openssl/cryptography 回退"

# --- 5. 配置 ---------------------------------------------------------------
if [ -f "${CFG}" ]; then
  say "保留已有配置: ${CFG}"
else
  say "生成配置: ${CFG}"
  install -m 0640 "${APP_DIR}/deploy/config.example.json" "${CFG}"
  warn "记得改 ${CFG} 里的 public_base / jm.username / jm.password"
fi

# 6-1. 加密密钥：为空就现生成一个（磁盘加密 + 图片 token 都用它派生）
# 不生成的话会退回用 jm.secret 派生（公开常量），只能是"防路人"级别。
if "${VENV}/bin/python" - "${CFG}" <<'PY'
import json, secrets, sys
path = sys.argv[1]
with open(path, encoding="utf-8") as f:
    cfg = json.load(f)
sec = ((cfg.get("crypto") or {}).get("secret") or "").strip()
if sec:
    print("crypto.secret 已存在，保持不变")
    raise SystemExit(0)
cfg.setdefault("crypto", {})["secret"] = secrets.token_hex(32)
with open(path, "w", encoding="utf-8") as f:
    json.dump(cfg, f, indent=2, ensure_ascii=False)
    f.write("\n")
print("crypto.secret 已生成（32 字节随机 hex）")
PY
then
  say "加密密钥就绪"
else
  warn "crypto.secret 生成失败；服务会退回用 jm.secret 派生密钥（安全性下降）"
fi

# --- 6. 权限 ---------------------------------------------------------------
chown -R "${RUN_USER}:${RUN_USER}" "${DEST}/data" "${DEST}/logs" "${DEST}/server_cdn" 2>/dev/null || true
chown "${RUN_USER}:${RUN_USER}" "${CFG}" 2>/dev/null || true
chmod 0640 "${CFG}" 2>/dev/null || true

# --- 7. systemd ------------------------------------------------------------
install_unit() {
  local name="$1" src="${APP_DIR}/deploy/$1" dst="/etc/systemd/system/$1"
  sed -e "s#^User=www-data#User=${RUN_USER}#" \
      -e "s#^Group=www-data#Group=${RUN_USER}#" \
      -e "s#/srv/jmcomic#${DEST}#g" \
      "${src}" > "${dst}"
  chmod 0644 "${dst}"
  say "安装 unit: ${dst}"
}

install_unit jmcomic-cdn.service
if [ "${DO_SYNC}" -eq 1 ]; then
  install_unit jmcomic-cdn-sync.service
fi

systemctl daemon-reload
systemctl enable jmcomic-cdn.service >/dev/null 2>&1 || true
if [ "${DO_SYNC}" -eq 1 ]; then
  systemctl enable jmcomic-cdn-sync.service >/dev/null 2>&1 || true
fi

if [ "${DO_START}" -eq 1 ]; then
  systemctl restart jmcomic-cdn.service
  if [ "${DO_SYNC}" -eq 1 ]; then
    systemctl restart jmcomic-cdn-sync.service
  fi
  sleep 2
  systemctl --no-pager --lines=5 status jmcomic-cdn.service || true
fi

# --- 8. 自检 ---------------------------------------------------------------
say "自检: http://127.0.0.1:8091/jm/health"
if command -v curl >/dev/null 2>&1; then
  curl -s -m 8 http://127.0.0.1:8091/jm/health || warn "health 没通（看 journalctl -u jmcomic-cdn -n 50）"
  echo
fi

cat <<EOF

────────────────────────────────────────────────────────────
接下来（手动，只做一次）：在 nginx 的 IP vhost 里加 /jm/ 反代
────────────────────────────────────────────────────────────
  sudo cp ${APP_DIR}/deploy/nginx-jmcomic-snippet.conf /etc/nginx/snippets/jmcomic-cdn.conf
  # 编辑 /etc/nginx/sites-enabled/jmcomic，在 server { } 内加：
  #     include snippets/jmcomic-cdn.conf;
  # （不要动 / 那条 8090 的旧反代）
  sudo nginx -t && sudo systemctl reload nginx
  然后： curl http://<公网IP>/jm/health

生产提示：反代失效时 App 会自动降级直连 JM；同步只写本地盘，不影响在线接口。
EOF
