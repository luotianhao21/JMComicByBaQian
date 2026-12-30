# JMComic / JMComic3 接口说明（逆向自 2.0.19，2026-12 实测）

> 证据来源：`JMComic3.apk`（assets/public 下的 JS 与其 source map 可还原出完整 TS 源码）
> + 线上实测（curl、Token 头、AES-256-ECB 解密）。本文所有结论都可复现：`python3 scripts/fetch_cdn.py`

## 1. 配置服务器（Host 下发）

```
REACT_APP_HOST        : https://rup4a04-c02.tos-cn-hongkong.bytepluses.com/newsvr-2025.txt
REACT_APP_HOST_BACKUP : https://rup4a04-c01.tos-ap-southeast-1.bytepluses.com/newsvr-2025.txt
```

- 加密：AES-256-ECB，key = `md5("diosfjckwpqpdfjkvnqQjsik")` 的 **32 个 ASCII 字符**（即 hex 字符串本身作为 32 字节 key）。
- 响应体开头有 UTF-8 BOM（`\ufeff`），解码前必须 strip。

**2026-12-02 实测解密结果：**

```json
{"Setting":["www.cdnutc.club","www.cdnutc.cc","www.cdngwc.net","www.cdngwc.club"],
 "Server":["www.cdnutc.club","www.cdnutc.cc","www.cdngwc.net","www.cdngwc.club"],
 "jm3_Server":[["www.cdnutc.club","線路1"],["www.cdnutc.cc","線路2"],
               ["www.cdngwc.net","線路3"],["www.cdngwc.club","線路4"],
               ["www.cdnutc.me","線路5"]]}
```

对比旧版内置 fallback：`www.cdnhjk.net / www.cdngwc.cc / www.cdngwc.net / www.cdngwc.club / www.cdnutc.me`

- `www.cdngwc.cc` 已失效（返回非 JSON）。
- `www.cdnutc.me` 仍是旧快照（latest 首条 1494613 vs 其他 1494625）。
- 新主域名是 `cdnutc.club` / `cdnutc.cc`。

**官方选择逻辑（ApiEndpointUtil.ts）**：`getRandomItems(data.Server)` —— 从 Server 列表**随机**挑一个，不是固定第 0 个。
我们旧实现固定 `hosts[0]`，一旦该线路抽风就整页空白。

## 2. 请求签名与解密

```
Tokenparam: {unix_ts},{REACT_APP_VERSION}     # 2.0.19
Token:      md5(str(ts) + "185Hcomic3PAPP7R")
Authorization: Bearer {jwttoken}              # 登录后
Cookie: AVS={memberInfo.s}                    # 登录后
```

- 官方在前端**只在启动时算一次** ts/token（`let time = ...`），全生命周期复用；服务端接受该 ts。
- 响应 `{"code":200,"data":"<b64>"}`；`data` 用 `md5(ts + "185Hcomic3PAPP7R")` 作 key 的 AES-256-ECB 解密，PKCS7 去填充。
- 广告端点（`ad_content_all`、`advertise_all`）key 是 `md5("185Hcomic3PAPP7R")`（不含 ts）。
- 备用 token `18comicAPPContent`（JMComic2）也会被 `tryDecryption` 依次尝试。

**注意**：线上 4 个 host 都会对「HTTP/1.1 + 缺少部分头」的请求返回 **403**；实测 curl 带 `Token/Tokenparam/Accept` 即 200。OkHttp 默认行为与 curl 接近，但要在 403 时做 host 轮换。

## 3. 图片 CDN（封面/内容图来源）

封面与内容图 **不在 API host 上**，而由 `/setting` 的 `img_host` 字段下发（绝对值 URL，形如 `https://cdn-msp.jmdanjonproxy.vip`）：

```
GET /setting?app_img_shunt={1..4}&express=&t={ts}
→ { img_host, base_url, cn_base_url, app_shunts:[{title:"圖源1",key:1}...], ... }
```

**每次请求返回的 img_host 是随机的一条线路**（实测样本）：

```
https://cdn-msp.jmdanjonproxy.vip
https://cdn-msp.jmdanjonproxy.xyz
https://cdn-msp2.jmapiproxy1.cc
https://cdn-msp3.jmapiproxy3.cc
https://cdn-msp12.jmdanjonproxy.xyz
...
```

图片 URL 规则（ComicList.tsx / ComicCarousel.tsx / Desc.tsx）：

```
封面:  {img_host}/media/albums/{album_id}_3x4.jpg?v={update_at}
内容页:{img_host}/media/photos/{photo_id}/{page:05d}.webp      # page 从 1 开始
头像:  {img_host}/media/users/{photo}
```

- `promote/latest/search` 列表项的 `image` 字段**现在基本都是空串**，必须自己用 `_3x4.jpg` 规则拼。
- 实测部分线路**返回 200 但 0 字节**（`cdn-msp2.jmapiproxy3.cc`）或 502（个别页）；所以图片必须**多线路重试 + 缓存**，不能只用一个 img_host。
- 旧的 `getAppSetting` 用 `mapOf("app_img_shunt" to "1")` 但没处理空值/失败 → imgHost 为空时封面 URL 直接是空串（旧实现 `buildCoverUrl` 返回 ""）。

## 4. 首页推荐（/promote）

`GET /promote` → `data` 是**数组**，每个元素：

```json
{"id":"26","title":"連載更新→右滑看更多→","slug":"...","type":"promote",
 "filter_val":"26","content":[{ "id":"1445491","author":"...","name":"...","image":"",
 "category":{"id":"5","title":"韓漫"},"update_at":1796171472,"liked":false,"is_favorite":false }]}
```

实测板块（8 个，各 30 条 / 书库 3 条 / 小说 6 条）：

| id | title | type | filter_val |
|----|-------|------|-----------|
| 26 | 連載更新→右滑看更多→ | promote | 26 |
| 29 | C108&推薦本本 | promote | 29 |
| 30 | 禁漫去碼&全彩化 | promote | 30 |
| 998 | 禁漫漢化組 | not_in_category_id | "" |
| 999 | 韓漫更新 | category_id | 5 |
| 1000 | 其他更新 | category_id | 4 |
| 1001 | 禁漫書庫 | library | "" |
| 1002 | 禁漫小說 | novels | "" |

- 「查看更多」= `GET /promote_list?id={板块id}&page={n}` → `{list:[...], total:N}`
- 分类页 = `GET /categories/filter?filter={filter_val}&page={n}&o={sort}`；分类列表 `GET /categories`
- 书库(1001) 与小说(1002) 是**不同 id 命名空间**（3500925、19），字段也不同（`image` 有值，路径 `/media/library/...`、`/media/novels/...`）。

## 5. 搜索（/search）

官方（Search.tsx + searchAction.ts）：

```
GET /search?search_query={q}&o={sortKey}&page={n}
sortKey ∈ {"", "mv", "mp", "tf"}      # ""=最新, mv=最多浏览, mp=最多图片, tf=最多爱心
```

- **官方不传 `t`**；也**没有 `mr`/`md` 这种值**。
- 每页 **80** 条：`pageLimit = Math.ceil(total / 80)`。
- 响应：`{content:[...], total:N, redirect_aid:"", search_query:"..."}`（`total` 会被服务端截断到 10000）。
- 搜索语法：空格=或，`+`=包含，`-`=排除。
- 旧 App 的 bug：`sort` 用了 `mr/mv/md`（无效值，服务端按默认最新处理），`totalPages = (total+19)/20`（应为 80/页）→ 页码与官方不一致，翻页错位/重复。
- 实测：`o=mr`、`t=a` 都被忽略，结果与默认一致；跨 host 结果一致（除旧快照域 cdnutc.me）。

## 6. 漫画详情 / 阅读

```
GET /album?id={albumId}
 → {id,name,images:[],addtime,description,total_views,total_photos,likes,
    series:[{id,name,sort,addtime}], series_id, scramble_id, author:[], tags:[],
    related_list:[...], is_favorite, liked, price, purchased, is_aids}
```
- 无 `series` 时：漫画自身即单章，章节 id = album id。
- `total_photos` 是可用的页数（未登录也能拿到）。

```
GET /comic_read?id={photoId}
 → {id, scramble_id, name, total_page, images:[{page:1, image:"https://cdn.../media/photos/{id}/00001.webp?v=..."}], addtime, series_id}
```
- **实测匿名请求 `total_page=0`、`images=[]`** → 阅读接口需要登录（Authorization: Bearer）才有内容。
- `images[].image` 是**绝对 URL**（官方直接 `<img src={d.image}>`）。
- 图片切片还原：`if (parseInt(aid) < parseInt(scramble_id)) 不还原`，否则按
  `md5(str(aid)+str(page))` 末位十六进制字符取模（268850≤aid≤421925 → %10；aid≥421926 → %8；否则原值），
  映射 0→2,1→4,...,9→20，默认 10 片，自下而上重排。

## 7. 登录 / 其它

- 登录：`POST /login`，**multipart/form-data**（官方 `FormData`），字段 `username`、`password`；响应含 `jwttoken` 与 `s`（AVS cookie）。
- 收藏：`GET /favorite?page=n`；收藏夹 `GET /favorite_folder`；标签收藏 `GET /tags_favorite`。
- 观看历史：`GET /watch_list?page=n`。
- 最新：`GET /latest?page=n` → **裸数组** 80 条/页。
- 分类：`GET /categories`，`GET /categories/filter?filter=&page=&o=`。

## 8. 对旧 App 问题的解释

| 旧问题 | 根因（证据） |
|---|---|
| 图片常加载不出来 / 封面空白 | ① img_host 每次随机且部分线路 200/0 字节；② 旧实现固定 hosts[0] 且 fallback 是失效域；③ 封面 URL 未带 `?v=`、imgHost 为空时置空 |
| 搜索结果与官方不一致 | sort 值错误（mr/md）、每页按 20 算导致页码错位、`t` 参数无用、host 可能命中旧快照域 |
| 打开一片空白 | 单次请求失败即视为空列表；无重试、无 host 轮换、无骨架占位 |
| 详情页反复重载才出 | 同上；`getComicDetail` 失败直接 null |
| 阅读页出「返回」按钮 | `comic_read` 失败/空 → error 态直接给“返回”，未重试也未区分“需登录” |
| 封面偶发不显示 | Coil 缓存键用 comic.id 但 URL 为 ""，失败后无重试线路 |

## 9. 新服务端可用的稳定事实

1. API host 4 条（cdnutc.club/.cc、cdngwc.net/.club），全部可用，内容一致。
2. 图片 CDN 域可枚举且**内容相同**（同一对象），任意一条即可取到数据 → 服务端可固定 2~3 条做 failover。
3. 图片对象**公开可读**（无需登录），`comic_read` 的页列表需登录。
4. 单页 webp 约 100~500KB；封面 `_3x4.jpg` 约 40~120KB。

## 10. 我们自己的服务端公开接口（非官方，v1.2.7）

> 上面 1–9 节都是**官方** JM3 的接口。这一节是 `server_backend`（`http://124.221.150.117`）
> 给我们客户端用的接口，用来把第 3 节那批「每次随机、可能 0 字节」的 `img_host`
> 变成一份**实测可用**的线路池。部署与巡检设计见 `docs/JM3-CDN-AUTOSYNC.md`。

### 10.1 `GET /api/jm3/cdn-pool`（公开、免鉴权、只读）

```json
{"code":200,"data":{
  "schema":1,
  "revision":7,
  "updated_at":"2026-12-31T03:12:44+08:00",
  "hosts":["https://cdn-msp.jmdanjonproxy.vip","https://cdn-msp2.jmapiproxy1.cc"],
  "official_version":"2.1.17"}}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `schema` | int | 契约版本，当前 `1`；加字段不升版本 |
| `revision` | int | 线路集合版本，集合变化才 +1；客户端据此判断要不要替换本地池 |
| `updated_at` | string | 本轮写入时间（ISO 8601 带时区偏移） |
| `hosts` | string[] | 实测可用的图片 origin（`https://host`，无路径，可拼第 3 节的 `media/...` 规则） |
| `official_version` | string | 本轮认到的官方 APK 版本，未认到为 `""` |

- 响应头：`ETag: "jm3cdn-<revision>"`、`Cache-Control: no-cache`；
  请求带匹配的 `If-None-Match` → **304** 空体。
- 空库 / 从未巡检：`revision:0`、`hosts:[]`、`official_version:""`。
  **客户端必须能容忍空池**，回退自身内置线路，不得因空池阻塞首屏。
- 该清单只增不减，最长 80 条；服务端不会代理图片流量，图片仍由客户端直连 `hosts[]`。

### 10.2 `GET /api/admin/jm3/status`（管理员）

`Authorization: Bearer <admin token>`（`POST /api/admin/login` 签发，12h）；普通用户 token → 403。

```json
{"code":200,"data":{
  "state":{"schema":1,"revision":7,"hosts":["https://…"],"meta":{…},"updated_at":"…"},
  "runs":[{"id":12,"started_at":"…","finished_at":"…","trigger":"timer","ok":true,
           "apk_version":"2.1.17","hot_version":"…","apk_sha256":"…","apk_size":30146162,
           "hosts_found":12,"hosts_valid":9,"hosts_added":3,"revision":7,"error":null}]}}
```

- `meta` 是内部元数据（`api_hosts`、`host_details`、包 hash、`last_success_at` 等），
  **只在管理端可见**，公开接口绝不下发。
- `runs` 最多 20 条，按 `id` 倒序；`ok` 已转 bool，失败原因在 `error`。
- 巡检连续性判断：`meta.last_success_at` 长时间不前进 = 多轮失败（清单会冻在旧版本）。
