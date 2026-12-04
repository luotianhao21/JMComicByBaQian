# 服务端部署（自建 CDN / API 代理）

服务端代码在 [`../server`](../server)，完整参数说明见 [`../server/README.md`](../server/README.md)。
这里给的是「从零装一台机器」的最短路径（Debian 11/12、Ubuntu 22.04 实测）。

## 0. 它做什么

```
App ──/jm/jm/*──> 服务端 ──轮换+解密──> JM 官方线路（4 条）
   ──/jm/img/*─> 本地磁盘缓存命中？命中直接给，否则回源多线路抓取后落盘
                          └─ 每天 21:00：收藏全量 → 近三天，封面优先
```

- 上游 401/403 如实透传，App 才能区分「需要登录」和「服务挂了」。
- 图片多线路 failover（官方 CDN 域名会随机下发，且部分线路返回 200 + 0 字节）。
- 过期只删页图、封面保留；磁盘 >85% 才从旧到新淘汰，收藏永不删。

## 1. 依赖

```bash
apt-get update
apt-get install -y python3 python3-venv python3-pip nginx openssl
```

`python3 -V` 需要 3.8+（Debian 11 自带 3.9 即可）。

## 2. 安装

```bash
# 把仓库放到机器上后，在仓库根目录执行：
sudo bash server/deploy/install.sh
```

脚本会做：拷贝到 `/srv/jmcomic`、建 venv、装 `flask/requests/gunicorn`、
生成 `/srv/jmcomic/config.json`、写两个 systemd unit 并启动。
重复执行只更新代码，不动已有 config/data/logs。

检查：

```bash
systemctl status jmcomic-cdn --no-pager
curl -s localhost:8091/health | python3 -m json.tool | head -20
```

## 3. nginx 反代

在**已有的** vhost（按域名或 `server_name <IP>`）里加一段，注意**不要**动原来 `/` 的 location：

```nginx
# /etc/nginx/snippets/jmcomic.conf
location /jm/ {
    proxy_pass http://127.0.0.1:8091/;   # 结尾的 / 会把 /jm/ 前缀剥掉
    proxy_http_version 1.1;
    proxy_set_header Host              $host;
    proxy_set_header X-Real-IP         $remote_addr;
    proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_connect_timeout 10s;
    proxy_read_timeout    60s;
    client_max_body_size  8m;
}
```

```bash
nginx -t && systemctl reload nginx
curl -s http://<你的域名或IP>/jm/health
```

想按 IP 限速（防止被当成公开代理刷流量）：

```nginx
# http{} 里
limit_req_zone $binary_remote_addr zone=jmreq:10m rate=30r/s;
# location /jm/ 里
limit_req zone=jmreq burst=60 nodelay;
```

## 4. 配置 `/srv/jmcomic/config.json`

关键项（其余见 `server/deploy/config.example.json`）：

| 键 | 说明 |
|---|---|
| `server.public_base` | **必须是外网可访问的地址**，服务端用它改写图片 URL，填错 App 就加载不到图 |
| `server.api_key` | 写接口（token/status/favorites/sync）的共享密钥；留空则不校验（不推荐公网留空） |
| `jm.api_hosts` | 官方线路，用 `python3 scripts/fetch_cdn.py` 拿最新列表 |
| `jm.img_hosts` | 图片 CDN 起点列表，同上（运行时还会自动收 `/setting` 下发的线路） |
| `jm.username/password` | 可选。填了才能同步「受限本子」；不填则匿名同步公开本子 |
| `sync.at` | 每天几点跑（默认 21:00，时区 Asia/Shanghai） |
| `retention.expire_days` | 非收藏本子保留天数（默认 3） |
| `disk.water_pct` | 磁盘水位，超过就从旧到新淘汰（默认 85） |

改完 `systemctl restart jmcomic-cdn jmcomic-cdn-sync`。

> `api_key` 必须和 App 里 `api/ApiConstants.kt` 的 `SERVER_API_KEY` 一致，
> 否则「登录态推送」会 401（不影响浏览，只是同步拿不到受限内容）。

## 5. 同步

```bash
# 手动跑一轮（只看近三天）
cd /srv/jmcomic/server_cdn && /srv/jmcomic/venv/bin/python -m sync --once

# 只看状态
/srv/jmcomic/venv/bin/python -m sync --status

# 常驻（systemd 已经在跑，通常不用手动）
/srv/jmcomic/venv/bin/python -m sync --daemon
```

日志：`/srv/jmcomic/logs/sync.log`（5MB × 3 轮转）。

## 6. 更新

```bash
# 本地改了代码后
HOST=root@<ip> ./scripts/deploy_server.sh
```

## 7. 排障

| 现象 | 检查 |
|---|---|
| `/jm/health` 200 但 `upstream.ok=false` | 官方线路挂了或本机出网被拦，`curl -I https://www.cdnutc.club` |
| App 提示服务端不可用但网页能开 | `server.public_base` 与 App 里填的地址不一致，或 nginx 前缀写成了 `/jm/jm/` |
| 图片 404 | 看 `/srv/jmcomic/logs/error.log`；确认 `img_hosts` 里至少有一条可用 |
| 同步一直 `need_login` | 该本子需要登录：在 `config.json` 填 JM 账号，或在 App 里登录后自动推 token |
| 磁盘涨满 | 调小 `sync.latest_pages` / 调低 `disk.water_pct`，或扩大磁盘 |

## 加密相关（server-cdn）

- crypto.secret：install.sh 首次安装随机生成；更换会让已发出的图片 token 立刻失效（App 重新签一批即可）。
- server.img_token：optional（默认，新旧客户端都可用）/ equired（只认 token）/ off。
- disk.encrypt：默认 	rue；关掉仅供排障，关掉后新图明文落盘。
- 验证：curl -s http://127.0.0.1:8091/jm/health | python3 -m json.tool 里看 img_token / disk_encrypt / crypto.backend。
