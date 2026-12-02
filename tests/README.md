# 测试

三层，都不需要真机。

| 层 | 位置 | 命令 | 覆盖 |
|---|---|---|---|
| App 纯逻辑单元测试（JVM） | `app/src/test/` | `./gradlew testReleaseUnitTest` | 服务端地址归一、接口/健康检查/图片地址拼装、封面规则（曾经出过 `/jm/jm/jm/xxx` 线上事故） |
| CDN 抓取脚本测试 | `tests/` | `python3 -m pytest tests -q` 或 `python3 tests/test_fetch_cdn.py` | 配置文本解密（BOM/AES key 形式）、多源回退、`/setting` 采样与错误收集 |
| 服务端测试 | `server/tests/` | `cd server && python3 -m pytest -q` | 加解密、路径穿越防护、过期淘汰、代理改写、鉴权、同步（含「收藏列表失败不得清空收藏」「空页不得当成功」等回归） |

一次跑完：

```bash
./gradlew testReleaseUnitTest
python3 -m pytest tests -q
(cd server && python3 -m pytest -q)
```

端到端冒烟（需要已部署的服务端）：

```bash
BASE=http://42.194.194.77/jm KEY=<api_key> ./scripts/smoke_test.sh
```

## 为什么是这几类测试

- **URL 规则**：2026-12 修过一个真 bug —— 用户把服务端填成 `http://host/jm` 时，
  接口被拼成 `/jm/jm/jm/promote`，全站 404 且静默降级直连。这类纯字符串规则最适合单测。
- **CDN 抓取脚本**：官方配置是 AES-256-ECB + BOM，密钥是 md5 十六进制串的 **32 个 ASCII 字符**
  （不是 16 字节摘要）。写错时能解出「看起来像 JSON 的乱码」，比直接报错更危险，所以钉住。
- **服务端**：涉及删文件（过期/淘汰）与同步计数，错误会直接毁用户收藏缓存，
  因此 `server/tests` 里对「列表拉取失败不得 reconcile」「空页不得当成功」都有独立用例。
