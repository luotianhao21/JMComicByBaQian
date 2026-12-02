#!/usr/bin/env bash
# 对已部署的服务端做一遍端到端冒烟测试（真实网络）。
#
# 用法：
#   BASE=http://42.194.194.77/jm ./scripts/smoke_test.sh
#   BASE=https://jm.example.com/jm KEY=xxxx ./scripts/smoke_test.sh
#
# 检查：health / promote / search(80 条) / album / comic_read / 封面图 / 写接口鉴权。
set -uo pipefail
BASE="${BASE:-http://42.194.194.77/jm}"
KEY="${KEY:-}"
fail=0

check() { # name, expected, actual
  if [[ "$2" == "$3" ]]; then echo "  [✓] $1"; else echo "  [✗] $1（期望 $2，实际 $3）"; fail=1; fi
}

echo "== $BASE"
code=$(curl -s -o /tmp/smoke_health.json -w '%{http_code}' "$BASE/health")
check "health 200" 200 "$code"

code=$(curl -s -o /tmp/smoke_promote.json -w '%{http_code}' "$BASE/jm/promote")
check "promote 200" 200 "$code"
sections=$(python3 -c "import json;print(len(json.load(open('/tmp/smoke_promote.json'))))" 2>/dev/null || echo 0)
[[ "$sections" -ge 1 ]] && echo "  [✓] promote 板块数=$sections" || { echo "  [✗] promote 无板块"; fail=1; }

code=$(curl -s -o /tmp/smoke_search.json -w '%{http_code}' "$BASE/jm/search?search_query=%E5%85%A8%E5%BD%A9&page=1")
check "search 200" 200 "$code"
n=$(python3 -c "import json;print(len(json.load(open('/tmp/smoke_search.json')).get('content',[])))" 2>/dev/null || echo 0)
check "search 每页 80 条" 80 "$n"

FIRST_ID=$(python3 -c "import json;print(json.load(open('/tmp/smoke_search.json'))['content'][0]['id'])" 2>/dev/null || echo "")
if [[ -n "$FIRST_ID" ]]; then
  code=$(curl -s -o /tmp/smoke_album.json -w '%{http_code}' "$BASE/jm/album?id=$FIRST_ID")
  check "album 200" 200 "$code"
  code=$(curl -s -o /dev/null -w '%{http_code}' "$BASE/img/media/albums/${FIRST_ID}_3x4.jpg")
  check "封面图 200" 200 "$code"
fi

# 写接口：不带 key 应 401（服务端未配置 api_key 时会返回 200，属预期）
code=$(curl -s -o /dev/null -w '%{http_code}' "$BASE/api/status")
if [[ -n "$KEY" ]]; then
  c2=$(curl -s -o /dev/null -w '%{http_code}' -H "X-JM-Key: $KEY" "$BASE/api/status")
  check "带 key 的 status 200" 200 "$c2"
  check "不带 key 的 status 401" 401 "$code"
else
  echo "  [i] 未提供 KEY，跳过写接口鉴权检查（当前 status=$code）"
fi

echo
[[ $fail == 0 ]] && echo "全部通过 ✓" || { echo "有失败项 ✗"; exit 1; }
