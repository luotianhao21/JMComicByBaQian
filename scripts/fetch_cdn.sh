#!/usr/bin/env bash
# 一行命令获取最新 CDN：./scripts/fetch_cdn.sh
# 等价于 `python3 scripts/fetch_cdn.py`，只是省去记参数。加 --json 可给脚本消费。
set -euo pipefail
cd "$(dirname "$0")/.."
exec python3 scripts/fetch_cdn.py "$@"
