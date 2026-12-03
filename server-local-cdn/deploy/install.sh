#!/usr/bin/env bash
# install.sh — 一条命令把本地 CDN 装到 /srv/jmcdn
#
#   sudo bash deploy/install.sh
#   sudo bash deploy/install.sh --dir /srv/jmcdn --port 8091 --bind 0.0.0.0
#   sudo bash deploy/install.sh --data /mnt/bigdisk/jmcdn --secret 'xxx'
#   sudo bash deploy/install.sh --no-start        # 只装不动服务
#   sudo bash deploy/install.sh --no-venv         # 复用已有 venv（升级代码时更快）
#
# 幂等：重复执行只更新代码 + unit，不动已有的 config.json 和数据目录。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SRC_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

DEST="/srv/jmcdn"
RUN_USER="www-data"
PYTHON_BIN="python3"
PORT=""
BIND=""
DATA_ROOT=""
SECRET=""
DO_START=1
DO_VENV=1

while [ $# -gt 0 ]; do
  case "$1" in
    --dir)     DEST="$2"; shift 2 ;;
    --user)    RUN_USER="$2"; shift 2 ;;
    --python)  PYTHON_BIN="$2"; shift 2 ;;
    --port)    PORT="$2"; shift 2 ;;
    --bind)    BIND="$2"; shift 2 ;;
    --data)    DATA_ROOT="$2"; shift 2 ;;
    --secret)  SECRET="$2"; shift 2 ;;
    --no-start) DO_START=0; shift ;;
    --no-venv)  DO_VENV=0; shift ;;
    -h|--help) sed -n '2,14p' "$0"; exit 0 ;;
    *) echo "未知参数: $1" >&2; exit 2 ;;
  esac
done

APP_DIR="${DEST}/app"
VENV="${DEST}/venv"
CFG="${DEST}/config.json"
LOG_DIR="${DEST}/logs"

say()  { printf '\033[1;32m==>\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m!!\033[0m %s\n' "$*"; }
die()  { printf '\033[1;31mxx\033[0m %s\n' "$*" >&2; exit 1; }

[ "$(id -u)" -eq 0 ] || die "请用 root 运行（sudo bash deploy/install.sh）"
command -v "${PYTHON_BIN}" >/dev/null 2>&1 || die "找不到 ${PYTHON_BIN}"

PY_VER="$("${PYTHON_BIN}" -c 'import sys;print("%d.%d"%sys.version_info[:2])')"
say "Python: ${PYTHON_BIN} → ${PY_VER}"
case "${PY_VER}" in
  3.9|3.10|3.11|3.12|3.13) ;;
  *) warn "Python ${PY_VER} 未验证（目标 3.11+）；继续" ;;
esac

id "${RUN_USER}" >/dev/null 2>&1 || die "用户 ${RUN_USER} 不存在（--user 指定一个已存在的用户）"

# ---------------------------------------------------------------------------
# 1. 目录
# ---------------------------------------------------------------------------
say "目录: ${DEST}"
install -d -m 0755 "${DEST}" "${LOG_DIR}" "${APP_DIR}"

# ---------------------------------------------------------------------------
# 2. 代码
# ---------------------------------------------------------------------------
say "同步代码 → ${APP_DIR}"
if command -v rsync >/dev/null 2>&1; then
  rsync -a --delete \
    --exclude '__pycache__' --exclude '*.pyc' --exclude '.pytest_cache' \
    --exclude 'config.json' --exclude 'data' --exclude '*.part' \
    "${SRC_DIR}/" "${APP_DIR}/"
else
  ( cd "${SRC_DIR}" && tar \
      --exclude='__pycache__' --exclude='*.pyc' --exclude='.pytest_cache' \
      --exclude='./config.json' --exclude='./data' -cf - . ) \
    | ( cd "${APP_DIR}" && tar -xf - )
fi

# ---------------------------------------------------------------------------
# 3. venv
# ---------------------------------------------------------------------------
if [ "${DO_VENV}" -eq 1 ]; then
  if [ ! -x "${VENV}/bin/python" ]; then
    say "创建 venv: ${VENV}"
    "${PYTHON_BIN}" -m venv "${VENV}"
  fi
  say "安装依赖"
  "${VENV}/bin/pip" install --upgrade pip -q
  "${VENV}/bin/pip" install -q -r "${APP_DIR}/deploy/requirements.txt"
  # AES-256-GCM 首选 pycryptodome；装不上会退到 cryptography（requirements 里已列）
  "${VENV}/bin/pip" install -q 'pycryptodome>=3.20' \
    || warn "pycryptodome 未装，AES-GCM 走 cryptography 后端"
else
  [ -x "${VENV}/bin/python" ] || die "--no-venv 但 ${VENV} 不存在"
fi

# ---------------------------------------------------------------------------
# 4. 配置
# ---------------------------------------------------------------------------
if [ -f "${CFG}" ]; then
  say "保留已有配置: ${CFG}"
else
  say "生成配置: ${CFG}"
  install -m 0640 "${APP_DIR}/deploy/config.example.json" "${CFG}"
fi

# 命令行参数写回 config.json（只改指定项）
"${VENV}/bin/python" - "$CFG" "$PORT" "$BIND" "$DATA_ROOT" "$SECRET" <<'PY'
import json
import sys

cfg_path, port, bind, data_root, secret = sys.argv[1:6]
with open(cfg_path, encoding="utf-8") as f:
    cfg = json.load(f)

if port:
    cfg.setdefault("server", {})["port"] = int(port)
if bind:
    cfg.setdefault("server", {})["host"] = bind
if data_root:
    cfg.setdefault("paths", {})["root"] = data_root
if secret:
    cfg.setdefault("cdn", {})["secret"] = secret

with open(cfg_path, "w", encoding="utf-8") as f:
    json.dump(cfg, f, ensure_ascii=False, indent=2)
    f.write("\n")
PY

read -r ROOT ROOT_BIND ROOT_PORT GWORKERS GTHREADS < <(
  "${VENV}/bin/python" -c '
import json,sys
c=json.load(open(sys.argv[1],encoding="utf-8"))
s=c.get("server",{})
print(c["paths"]["root"], s.get("host","0.0.0.0"), s.get("port",8091),
      s.get("gunicorn_workers",2), s.get("gunicorn_threads",8))' "${CFG}"
)

# ---------------------------------------------------------------------------
# 5. 数据目录
# ---------------------------------------------------------------------------
say "数据目录: ${ROOT} (blobs/ tmp/ index.db)"
install -d -m 0755 "${ROOT}" "${ROOT}/blobs" "${ROOT}/tmp"

chown -R "${RUN_USER}:${RUN_USER}" "${ROOT}" "${LOG_DIR}" 2>/dev/null || true
chown -R "${RUN_USER}:${RUN_USER}" "${APP_DIR}" 2>/dev/null || true
chown "${RUN_USER}:${RUN_USER}" "${CFG}" 2>/dev/null || true
chmod 0640 "${CFG}" 2>/dev/null || true

# ---------------------------------------------------------------------------
# 6. systemd
# ---------------------------------------------------------------------------
UNIT_SRC="${APP_DIR}/deploy/jmcdn.service"
UNIT_DST="/etc/systemd/system/jmcdn.service"
say "安装 unit: ${UNIT_DST}  (bind ${ROOT_BIND}:${ROOT_PORT}, workers ${GWORKERS}/${GTHREADS})"

sed -e "s#^User=www-data#User=${RUN_USER}#" \
    -e "s#^Group=www-data#Group=${RUN_USER}#" \
    -e "s#/srv/jmcdn#${DEST}#g" \
    -e "s#--bind 0.0.0.0:8091#--bind ${ROOT_BIND}:${ROOT_PORT}#" \
    -e "s#--workers 2#--workers ${GWORKERS}#" \
    -e "s#--threads 8#--threads ${GTHREADS}#" \
    "${UNIT_SRC}" > "${UNIT_DST}"
chmod 0644 "${UNIT_DST}"

systemctl daemon-reload
systemctl enable jmcdn.service >/dev/null 2>&1 || true

if [ "${DO_START}" -eq 1 ]; then
  systemctl restart jmcdn.service
  sleep 2
  systemctl --no-pager --lines=8 status jmcdn.service || true
fi

# ---------------------------------------------------------------------------
# 7. 自检
# ---------------------------------------------------------------------------
PROBE_HOST="${ROOT_BIND}"
[ "${PROBE_HOST}" = "0.0.0.0" ] && PROBE_HOST="127.0.0.1"
say "自检: http://${PROBE_HOST}:${ROOT_PORT}/health"
if command -v curl >/dev/null 2>&1; then
  curl -fsS -m 8 "http://${PROBE_HOST}:${ROOT_PORT}/health" || \
    warn "health 没通（journalctl -u jmcdn -n 50）"
  echo
else
  warn "没有 curl，跳过自检"
fi

cat <<EOF

────────────────────────────────────────────────────────────
本地 CDN 已就绪
────────────────────────────────────────────────────────────
  监听     : ${ROOT_BIND}:${ROOT_PORT}
  代码     : ${APP_DIR}
  配置     : ${CFG}
  数据     : ${ROOT}   （blobs/ 内容寻址 + tmp/ 下载中间文件 + index.db）
  服务     : systemctl status/restart jmcdn

App 端设置（设置 → 本地 CDN）：
  地址填 http://<本机局域网 IP>:${ROOT_PORT}
  cdn.secret 必须与 App 的 ApiConstants.LOCAL_CDN_SECRET 完全一致（当前值 ${CFG} 里已有）

常用排查：
  curl http://${PROBE_HOST}:${ROOT_PORT}/stats            # 条数 / 占用 / 磁盘水位
  journalctl -u jmcdn -f                                  # 日志
  ${VENV}/bin/python -m pytest -q                         # 服务端测试（在 ${APP_DIR}）

可选：只想给 nginx 反代就 --bind 127.0.0.1，然后 include deploy/nginx-jmcdn-snippet.conf
EOF
