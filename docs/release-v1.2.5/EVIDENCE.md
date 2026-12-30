# v1.2.5 发布到登录服 · 证据清单

> 目标：把 `dist/JMComicByBaQian-v1.2.5.apk` 发布到 `124.221.150.117` 的 stable 通道。GitHub 本轮未动。

## A. 事实（✅可命令）

| # | 事实 | 取证 |
|---|---|---|
| A1 | 本地包 2,620,162 B / `31257782…` / 证书 `ba738e68…` / 25·1.2.5 | `Get-FileHash` + `apksigner` + `aapt` |
| A2 | 登录服 `jmcomic-account` 处于 active，`/health` 200 | `systemctl is-active` + `curl` |
| A3 | 发布前 stable 最新为 v1.2.4（id=14，2,595,154 B，`a5033d9c…`） | `/api/update/check?version_code=19` |
| A4 | `POST /api/admin/releases` 同渠道同 `version_code` 已存在会 409；文件名默认 `JMComicByBaQian-<version_name>.apk`，重名才加 `-<code>` | `server_backend/app.py:754-763` |
| A5 | 下载路由 `send_file(..., conditional=True)` → 原生支持 Range / 206 | `server_backend/app.py:656-663` |
| A6 | 发布后 release id=15，文件名 `JMComicByBaQian-1.2.5.apk`，服务端 sha256 与本地一致 | 上传响应 + `sha256sum` |
| A7 | stable 通道对 v24 与 v19 均返回 `has_update=true / code=25` | `/api/update/check` 两个视角 |
| A8 | 公网新包 Range 206/1024B；旧包 v1.2.4 仍 206/1024B | `curl -r 0-1023` |
| A9 | 变更日志 1084 B，无 `U+FFFD`，首行 `## v1.2.5（versionCode 25）` | 上传响应字段 |
| A10 | 远端临时文件已清空（`/tmp/jmdeploy` 空，changelog 与 del 列表已删） | 清理脚本回读 |
| A11 | 服务器磁盘余量 58G（发布前） | `df -h /srv` |

## B. 只能看图 / 只能真机（👁）

| # | 事项 | 说明 |
|---|---|---|
| B1 | App 内「发现新版本 v1.2.5」弹窗与更新流程 | 需设备实际打开 App，用旧版本触发检查 |
| B2 | 下载安装后新版详情页观感（封面与按钮紧贴） | 需真机 |

## C. 待探针（🤷）

无。发布前已探明 API 语义、通道现状、磁盘余量与工具链。

## D. 备注

- 旧版本记录（v1.1.7 / v1.1.8 / v1.2.3 / v1.2.4）与文件全部保留，回滚 = 删除 v25 记录并删文件。
- 密码只经进程环境变量传入，未落盘；服务器侧 admin 密码从 `/srv/jmaccount/config.json` 读取，未回显。
