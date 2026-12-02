#!/usr/bin/env bash
# 部署服务端到远端主机（rsync + systemd）。
#
# 用法：
#   HOST=user@1.2.3.4 ./scripts/deploy_server.sh
#   HOST=root@1.2.3.4 PORT=22 REMOTE_DIR=/srv/jmcomic ./scripts/deploy_server.sh
#
# 前置：远端已装 python3.8+、gunicorn、flask、requests；nginx（可选，用于 /jm/ 反代）。
# 完整的首次部署步骤见 docs/DEPLOY.md。
set -euo pipefail
cd "$(dirname "$0")/.."

: "${HOST:?请指定 HOST=user@ip}"
PORT="${PORT:-22}"
REMOTE_DIR="${REMOTE_DIR:-/srv/jmcomic}"
SSH_OPTS=(-p "$PORT" -o StrictHostKeyChecking=accept-new)

echo "[1/3] 同步代码到 ${HOST}:${REMOTE_DIR}/server_cdn"
ssh "${SSH_OPTS[@]}" "$HOST" "mkdir -p '${REMOTE_DIR}'/{data,logs,conf}"
rsync -az --delete -e "ssh ${SSH_OPTS[*]}" \
  --exclude '__pycache__' --exclude '*.pyc' --exclude 'data/' --exclude 'logs/' \
  server/ "$HOST:${REMOTE_DIR}/server_cdn/"

echo "[2/3] 首次部署时生成 config.json（已存在则保留）"
ssh "${SSH_OPTS[@]}" "$HOST" "test -f '${REMOTE_DIR}/config.json' || cp '${REMOTE_DIR}/server_cdn/deploy/config.example.json' '${REMOTE_DIR}/config.json'"

echo "[3/3] 重启服务"
ssh "${SSH_OPTS[@]}" "$HOST" "systemctl restart jmcomic-cdn jmcomic-cdn-sync 2>/dev/null || echo '[i] 还没有装 systemd unit，见 docs/DEPLOY.md 第 3 步'"
echo "[✓] 完成"
