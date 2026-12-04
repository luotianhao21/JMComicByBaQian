# -*- coding: utf-8 -*-
"""加密层：媒体落盘加密、索引路径加密、图片 URL token。

这一组用例覆盖三件事，任何一件退化成"明文"都算失败：
1. 磁盘上不能出现明文图片字节（魔数 JME1 + 原文不可搜）；
2. 索引库里不能出现明文路径（enc1: 前缀 + 原字符串不可搜）；
3. URL token 必须能往返、能过期、被改一个字节就拒。
"""
import os

import pytest

import crypto as crypto_mod
import imgsvc
import store as store_mod


SECRET = "unit-test-secret-0123456789"


# ---------------------------------------------------------------------------
# 1. 媒体落盘
# ---------------------------------------------------------------------------
def test_seal_open_roundtrip():
    c = crypto_mod.Crypto(SECRET)
    plain = b"\x89WEBP" + bytes(range(64))
    sealed = c.seal_media(plain)
    assert sealed[:4] == crypto_mod.MAGIC
    assert plain not in sealed                    # 原文不能出现在密文里
    assert c.open_media(sealed) == plain


def test_open_media_passes_through_legacy_plaintext():
    c = crypto_mod.Crypto(SECRET)
    legacy = b"RIFF-old-plain-jpeg-bytes"
    assert c.open_media(legacy) == legacy         # 升级前的缓存要能继续读


def test_seal_media_disabled_returns_plaintext():
    c = crypto_mod.Crypto(SECRET, encrypt_media=False)
    data = b"not-sealed"
    assert c.seal_media(data) == data


def test_wrong_secret_cannot_open():
    a = crypto_mod.Crypto(SECRET)
    b = crypto_mod.Crypto("another-secret")
    sealed = a.seal_media(b"payload")
    with pytest.raises(crypto_mod.CryptoError):
        b.open_media(sealed)


# ---------------------------------------------------------------------------
# 2. 索引路径加密（确定性）
# ---------------------------------------------------------------------------
def test_seal_index_is_deterministic_and_opaque():
    c = crypto_mod.Crypto(SECRET)
    rel = "photos/1494/1494625/00001.webp"
    a = c.seal_index(rel)
    b = c.seal_index(rel)
    assert a == b                                  # 确定性：等值查询才成立
    assert a.startswith(crypto_mod.INDEX_PREFIX)
    assert rel not in a                            # 库里看不到明文路径
    assert c.open_index(a) == rel
    assert c.open_index(c.seal_index(rel)) == rel  # 幂等（不会套娃）


def test_open_index_accepts_legacy_plaintext():
    c = crypto_mod.Crypto(SECRET)
    assert c.open_index("covers/1494/1494625_3x4.jpg") == "covers/1494/1494625_3x4.jpg"


def _db_bytes(db_path):
    """把 db 与 WAL 一起读出来（store 用 WAL，未 checkpoint 时数据在 -wal 里）。"""
    out = b""
    for suffix in ("", "-wal", "-shm"):
        p = db_path + suffix
        if os.path.exists(p):
            with open(p, "rb") as f:
                out += f.read()
    return out


def test_store_keeps_paths_encrypted(store, settings):
    store.upsert_comic("1494625", name="t")
    store.upsert_image("ch1", "1494625", 1, "photos/1494/ch1/00001.webp", state="ok", nbytes=10)
    store.upsert_cover("covers/1494/1494625_3x4.jpg", comic_id="1494625", nbytes=7)
    store.set_cover("1494625", "covers/1494/1494625_3x4.jpg", 7)

    blob = _db_bytes(settings.db_path)
    assert b"photos/1494/ch1/00001.webp" not in blob
    assert b"covers/1494/1494625_3x4.jpg" not in blob
    assert crypto_mod.INDEX_PREFIX.encode() in blob

    # 库里的值确实是密文（而不是恰好没 flush）
    row = store.query_one("SELECT rel FROM covers")
    assert row["rel"].startswith(crypto_mod.INDEX_PREFIX)

    # 仍然能按路径查到、能取回明文
    row = store.get_cover("covers/1494/1494625_3x4.jpg")
    assert row and row["rel"] == "covers/1494/1494625_3x4.jpg"
    img = store.get_image("ch1", 1)
    assert img["path"] == "photos/1494/ch1/00001.webp"


def test_store_migrates_legacy_plaintext_rows(settings):
    """老库（明文路径 + 未打标记）在 init() 时自动改写为密文。"""
    import sqlite3
    con = sqlite3.connect(settings.db_path)
    con.executescript(store_mod.SCHEMA)
    con.execute("INSERT INTO covers(rel,comic_id,bytes,state,fetched_at,last_access,expirable)"
                " VALUES('covers/1494/legacy_3x4.jpg','1494',5,'ok',1,1,1)")
    con.execute("INSERT INTO images(id,comic_id,chapter_id,page,path,bytes,state,expirable)"
                " VALUES('ch9/1','1494','ch9',1,'photos/1494/ch9/00001.webp',9,'ok',1)")
    con.commit()
    con.close()

    st = store_mod.Store(settings)
    st.init()                                     # 触发迁移

    blob = _db_bytes(settings.db_path)
    assert b"covers/1494/legacy_3x4.jpg" not in blob
    assert b"photos/1494/ch9/00001.webp" not in blob
    assert st.get_cover("covers/1494/legacy_3x4.jpg")["rel"] == "covers/1494/legacy_3x4.jpg"
    assert st.query_one("SELECT v FROM kv WHERE k='idx_enc_v1'")["v"] == "1"
    # 幂等：再 init 一次不会报错、不会套娃
    st2 = store_mod.Store(settings)
    st2.init()
    assert st2.get_cover("covers/1494/legacy_3x4.jpg")["rel"] == "covers/1494/legacy_3x4.jpg"


def test_imgsvc_writes_ciphertext_to_disk(settings, store):
    class _Svc(imgsvc.ImageService):
        def _download(self, rest, url_query=""):
            tmp = os.path.join(settings.tmp_dir, "stub.part")
            os.makedirs(settings.tmp_dir, exist_ok=True)
            with open(tmp, "wb") as f:
                f.write(b"PLAIN-IMAGE-BYTES-" * 8)
            return tmp, 20 * 8, "image/webp"

    svc = _Svc(settings, store, client=None)
    path = svc.cache("media/photos/1494625/00001.webp")

    with open(path, "rb") as f:
        on_disk = f.read()
    assert on_disk[:4] == crypto_mod.MAGIC
    assert b"PLAIN-IMAGE-BYTES-" not in on_disk
    assert svc.read_media(path) == b"PLAIN-IMAGE-BYTES-" * 8


# ---------------------------------------------------------------------------
# 3. URL token
# ---------------------------------------------------------------------------
def test_token_roundtrip_and_path_is_hidden():
    c = crypto_mod.Crypto(SECRET)
    path = "media/photos/1494625/00001.webp"
    token = c.encode_token(path)
    assert "media/photos" not in token             # 路径对客户端不可见
    payload = c.decode_token(token)
    assert payload["p"] == path


def test_token_expiry():
    c = crypto_mod.Crypto(SECRET, token_ttl=60, token_skew=0)
    token = c.encode_token("media/photos/1/1.webp", exp=1000)
    assert c.decode_token(token, now=999)["p"] == "media/photos/1/1.webp"
    with pytest.raises(crypto_mod.ExpiredToken):
        c.decode_token(token, now=1200)


def test_token_tamper_rejected():
    c = crypto_mod.Crypto(SECRET)
    token = c.encode_token("media/photos/1/1.webp")
    bad = token[:-2] + ("AA" if token[-2:] != "AA" else "BB")
    with pytest.raises(crypto_mod.CryptoError):
        c.decode_token(bad)


def test_empty_secret_refuses():
    with pytest.raises(crypto_mod.CryptoError):
        crypto_mod.Crypto("")


def test_rewrite_url_emits_token_when_enabled(settings):
    import app as app_mod
    settings.raw.setdefault("server", {})["img_token"] = "required"
    url = app_mod.rewrite_url(
        "https://img1.example/media/photos/1494625/00001.webp?scramble=7&dv=2",
        settings)
    head, _, query = url.partition("?")
    assert query == "scramble=7&dv=2"                     # 反混淆参数必须保留
    assert "media/photos" not in head                      # 路径被加密
    assert head.startswith(settings.img_prefix + "/")
    token = head[len(settings.img_prefix) + 1:].rsplit(".", 1)[0]
    assert settings.crypto().decode_token(token)["p"] == "media/photos/1494625/00001.webp"


def test_rewrite_url_off_keeps_plain_path(settings):
    import app as app_mod
    settings.raw.setdefault("server", {})["img_token"] = "off"
    url = app_mod.rewrite_url("https://img1.example/media/photos/1494625/00001.webp", settings)
    assert url.endswith("/img/media/photos/1494625/00001.webp")
# ---------------------------------------------------------------------------
# 4. /img 路由（token / 明文 / 304 / 不泄露路径）
# ---------------------------------------------------------------------------
def _client(settings, store, mode):
    """建一个 test client；mode = required / optional / off。"""
    import app as app_mod
    from conftest import StubClient
    settings.set("server.img_token", mode)
    stub = StubClient({})
    application = app_mod.create_app(settings=settings, store=store, client=stub)
    application.config["TESTING"] = True
    return application.test_client(), application


def test_img_route_serves_token_url_and_hides_path(settings, store):
    from conftest import write_file
    write_file(settings, store_mod.rel_from_rest("media/photos/1494625/00001.webp"),
               b"ENCRYPTED-ON-DISK" * 4)
    c, _ = _client(settings, store, "required")

    token = settings.crypto().encode_token("media/photos/1494625/00001.webp")
    r = c.get("/jm/img/%s.webp" % token)
    assert r.status_code == 200
    assert r.headers["Content-Type"].startswith("image/webp")
    assert "X-Path" not in r.headers              # 路径不再从响应里漏出去
    assert r.headers["X-Token"] == "ok"
    # 304
    r2 = c.get("/jm/img/%s.webp" % token, headers={"If-None-Match": r.headers["ETag"]})
    assert r2.status_code == 304


def test_img_route_required_rejects_plain_path_and_garbage(settings, store):
    from conftest import write_file
    write_file(settings, store_mod.rel_from_rest("media/albums/1_3x4.jpg"), b"x" * 8)
    c, _ = _client(settings, store, "required")
    assert c.get("/jm/img/media/albums/1_3x4.jpg").status_code == 400
    assert c.get("/jm/img/not-a-real-token.webp").status_code == 400


def test_img_route_optional_still_accepts_plain_path(settings, store):
    from conftest import write_file
    write_file(settings, store_mod.rel_from_rest("media/albums/1_3x4.jpg"), b"x" * 8)
    c, _ = _client(settings, store, "optional")
    r = c.get("/jm/img/media/albums/1_3x4.jpg")
    assert r.status_code == 200
    assert r.headers["X-Token"] == "bad"           # 明文被识别为"没带 token"，但仍然放行


def test_img_route_expired_token_is_410(settings, store):
    from conftest import write_file
    write_file(settings, store_mod.rel_from_rest("media/photos/1/00001.webp"), b"x" * 8)
    c, _ = _client(settings, store, "required")
    token = settings.crypto().encode_token("media/photos/1/00001.webp", exp=1)
    assert c.get("/jm/img/%s.webp" % token).status_code == 410


def test_img_route_decrypts_disk_ciphertext(settings, store):
    """落盘是密文时，路由吐出来的必须还是原来的图片字节。"""
    from conftest import write_file
    plain = b"REAL-IMAGE-PAYLOAD" * 3
    path = write_file(settings, store_mod.rel_from_rest("media/photos/1/00002.webp"), b"")
    with open(path, "wb") as f:
        f.write(settings.crypto().seal_media(plain))
    c, _ = _client(settings, store, "required")
    token = settings.crypto().encode_token("media/photos/1/00002.webp")
    r = c.get("/jm/img/%s.webp" % token)
    assert r.data == plain
# ---------------------------------------------------------------------------
# 5. /jm/api/imgtok（服务端签 token，App 不持密钥）
# ---------------------------------------------------------------------------
def test_imgtok_signs_batch_in_required_mode(settings, store):
    c, _ = _client(settings, store, "required")
    r = c.post("/jm/api/imgtok", json={"paths": [
        "media/photos/1494625/00001.webp",
        "/media/albums/1_3x4.jpg",
        "../etc/passwd",
    ]})
    assert r.status_code == 200
    body = r.get_json()
    assert body["ok"] and body["mode"] == "required"
    tokens = body["tokens"]
    assert set(tokens) == {"media/photos/1494625/00001.webp", "media/albums/1_3x4.jpg"}
    payload = settings.crypto().decode_token(tokens["media/photos/1494625/00001.webp"])
    assert payload["p"] == "media/photos/1494625/00001.webp"   # rest 形态，/img/<token> 直接可用


def test_imgtok_off_mode_returns_no_tokens(settings, store):
    c, _ = _client(settings, store, "off")
    body = c.post("/jm/api/imgtok", json={"paths": ["media/albums/1_3x4.jpg"]}).get_json()
    assert body["mode"] == "off" and body["tokens"] == {}


def test_imgtok_requires_paths_and_respects_api_key(settings, store):
    c, _ = _client(settings, store, "required")
    assert c.post("/jm/api/imgtok", json={}).status_code == 400
    settings.set("server.api_key", "k1")
    r = c.post("/jm/api/imgtok", json={"paths": ["media/albums/1_3x4.jpg"]})
    assert r.status_code == 401