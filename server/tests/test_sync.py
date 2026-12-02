# -*- coding: utf-8 -*-
"""同步流程：收藏优先 → 近三天；need_login 状态；payload 形状。"""
import logging
import os
import time

import pytest

import imgsvc
import jmapi
import store as store_mod
import sync as sync_mod
from conftest import FakeResponse, StubClient

DAY = 86400
NOW = int(time.time())


def _logger(sink=None):
    log = logging.getLogger("test.sync")
    log.handlers = [logging.NullHandler()]
    log.propagate = False
    log.setLevel(logging.DEBUG)
    if sink is not None:
        class _Collect(logging.Handler):
            def emit(self, record):
                sink.append(record.getMessage())

        log.addHandler(_Collect())
    return log


def _album(params):
    cid = str(params.get("id"))
    return {
        "id": cid, "name": "名字-%s" % cid,
        "author": [{"name": "作者A"}, {"name": "作者B"}],
        "tags": ["tag1", "tag2"],
        "update_at": NOW,
        "series": [{"id": cid, "name": "单章", "sort": 0}],
        "total_photos": 2,
    }


def _read(params):
    cid = str(params.get("id"))
    return {
        "id": cid, "total_page": 2, "name": "单章",
        "images": [
            {"page": 1, "image": "https://cdn-msp.x/media/photos/%s/00001.webp?v=1" % cid},
            {"page": 2, "image": "https://cdn-msp.y/media/photos/%s/00002.webp" % cid},
        ],
    }


def _client(answers=None, logged_in=False, fail=None):
    base = {
        "album": _album,
        "comic_read": _read,
        "favorite": {"list": [{"id": "1494625", "name": "Fav", "update_at": NOW}]},
        "latest": [{"id": "1494625", "name": "Fav", "update_at": NOW}],
    }
    base.update(answers or {})
    stub = StubClient(base, fail=fail)
    stub.open_image_impl = lambda rest, host=None, timeout=None, stream=True: \
        FakeResponse(body=b"IMG" * 10, ctype="image/webp")
    if logged_in:
        stub.session.jwt = "jwt-test"
    return stub


def _worker(settings, store, stub, sink=None):
    svc = imgsvc.ImageService(settings, store, stub)
    return sync_mod.SyncWorker(settings, store, svc.client, svc, _logger(sink))


# ---------------------------------------------------------------------------
# payload 工具
# ---------------------------------------------------------------------------
def test_items_of_variants():
    assert sync_mod.items_of([1, 2]) == [1, 2]
    assert sync_mod.items_of({"list": [3]}) == [3]
    assert sync_mod.items_of({"content": [4]}) == [4]
    assert sync_mod.items_of({"total": 0}) == []
    assert sync_mod.items_of(None) == []


def test_join_names_and_tags():
    assert sync_mod._join_names([{"name": "A"}, {"name": "B"}]) == "A,B"
    assert sync_mod._join_names("C") == "C"
    assert sync_mod._join_tags(["x", "y"]) == "x,y"
    assert sync_mod._join_tags(None) == ""


def test_next_target_rolls_to_tomorrow(settings):
    from datetime import datetime

    tz = sync_mod.tzinfo(settings)
    now = datetime(2026, 12, 2, 22, 0, tzinfo=tz)
    tgt = sync_mod.next_target(now, "21:00")
    assert tgt.day == 3 and tgt.hour == 21
    now2 = datetime(2026, 12, 2, 10, 0, tzinfo=tz)
    assert sync_mod.next_target(now2, "21:00").day == 2


# ---------------------------------------------------------------------------
# 收藏优先
# ---------------------------------------------------------------------------
def test_favorites_download_cover_then_pages(settings, store):
    stub = _client(logged_in=True)
    worker = _worker(settings, store, stub)
    seen = worker.sync_favorites()

    assert seen == {"1494625"}
    comic = store.get_comic("1494625")
    assert comic["is_favorite"] == 1
    assert comic["name"] == "名字-1494625"
    assert comic["author"] == "作者A,作者B"
    assert comic["state"] == "ok"
    # 封面已落盘并登记
    assert os.path.isfile(store_mod.safe_abs(settings.data_dir, comic["cover_path"]))
    # 页图 expirable=0（收藏永不过期）
    rows = store.query("SELECT * FROM images WHERE comic_id='1494625' ORDER BY page")
    assert [r["page"] for r in rows] == [1, 2]
    assert all(r["expirable"] == 0 and r["state"] == "ok" for r in rows)
    assert worker.stats["pages_ok"] == 2


def test_cover_downloaded_before_pages(settings, store):
    """封面必须排在任何页图前面（标题图秒开）。"""
    order = []
    stub = _client(logged_in=True)
    inner = stub.open_image_impl

    def spy(rest, host=None, timeout=None, stream=True):
        order.append(rest)
        return inner(rest, host, timeout, stream)

    stub.open_image_impl = spy
    worker = _worker(settings, store, stub)
    worker.sync_favorites()
    assert order[0].startswith("media/albums/")
    assert all(r.startswith("media/photos/") for r in order[1:])


# ---------------------------------------------------------------------------
# 需要登录
# ---------------------------------------------------------------------------
def test_anonymous_read_succeeds_without_token(settings, store):
    """没有登录但 comic_read 有内容 → 正常下页图，state=ok。

    实测匿名 comic_read 对大量本子可用（旧实现「未登录就跳过页图」会白白丢掉缓存能力）。
    """
    stub = _client(logged_in=False)
    worker = _worker(settings, store, stub)
    worker.sync_favorites()

    comic = store.get_comic("1494625")
    assert comic["state"] == "ok"
    assert any(e == "comic_read" for e, _ in stub.calls)
    assert store.query("SELECT * FROM images") != []


def test_need_login_state_when_all_hosts_empty(settings, store):
    """匿名 + 所有线路都返回空页 → need_login，但封面照旧要下。"""
    stub = _client({"comic_read": {"images": [], "total_page": 0}}, logged_in=False)
    worker = _worker(settings, store, stub)
    worker.sync_favorites()

    comic = store.get_comic("1494625")
    assert comic["state"] == "need_login"
    assert worker.stats["need_login"] == 1
    assert os.path.isfile(store_mod.safe_abs(settings.data_dir, comic["cover_path"]))
    assert store.query("SELECT * FROM images") == []


def test_need_login_retry_is_bounded(settings, store):
    """空页本子每轮只做有限次 comic_read（sync.comic_read_attempts），不会无限重试。"""
    stub = _client({"comic_read": {"images": [], "total_page": 0}}, logged_in=False)
    worker = _worker(settings, store, stub)
    worker.sync_favorites()
    first = sum(1 for e, _ in stub.calls if e == "comic_read")
    worker.sync_favorites()
    second = sum(1 for e, _ in stub.calls if e == "comic_read") - first
    assert first > 0
    assert second == first          # 每轮同样的有限次数
    assert first <= settings.comic_read_attempts * 2   # 客户端+worker 两层重试的上限
    assert store.get_comic("1494625")["state"] == "need_login"


# ---------------------------------------------------------------------------
# 近三天
# ---------------------------------------------------------------------------
def test_latest_stops_when_older_than_three_days(settings, store):
    old = NOW - 10 * DAY
    answers = {
        "latest": [
            {"id": "900", "name": "new", "update_at": NOW},
            {"id": "901", "name": "old", "update_at": old},
        ],
    }
    stub = _client(answers, logged_in=True)
    worker = _worker(settings, store, stub)
    seen = worker.sync_latest()
    assert "900" in seen
    assert "901" not in seen           # 超出保留窗口直接跳过
    assert store.get_comic("900") is not None
    # 非收藏 → 图片 expirable=1
    rows = store.query("SELECT expirable FROM images WHERE comic_id='900'")
    assert rows and all(r["expirable"] == 1 for r in rows)


def test_latest_pages_limited(settings, store):
    settings.set("sync.latest_pages", 2)
    stub = _client(logged_in=True)
    worker = _worker(settings, store, stub)
    worker.sync_latest()
    pages = [p.get("page") for e, p in stub.calls if e == "latest"]
    assert pages == [1, 2]


def test_favorite_pagination(settings, store):
    settings.set("sync.favorite_pages", 3)
    pages_payload = {
        1: {"list": [{"id": "11", "name": "a", "update_at": NOW}]},
        2: {"list": [{"id": "12", "name": "b", "update_at": NOW}]},
        3: {"list": []},
    }
    stub = _client({"favorite": lambda p: pages_payload.get(int(p.get("page", 1)), {"list": []})},
                   logged_in=True)
    worker = _worker(settings, store, stub)
    seen = worker.sync_favorites()
    assert seen == {"11", "12"}
    assert [p.get("page") for e, p in stub.calls if e == "favorite"] == [1, 2, 3]


# ---------------------------------------------------------------------------
# 容错
# ---------------------------------------------------------------------------
def test_single_comic_failure_does_not_break_run(settings, store):
    def album(params):
        if str(params.get("id")) == "12":
            raise RuntimeError("boom")
        return _album(params)

    answers = {
        "favorite": {"list": [{"id": "11", "name": "a", "update_at": NOW},
                             {"id": "12", "name": "b", "update_at": NOW}]},
        "album": album,
    }
    stub = _client(answers, logged_in=True)
    worker = _worker(settings, store, stub)
    worker.sync_favorites()
    assert worker.stats["comics_failed"] == 1
    assert worker.stats["comics_ok"] == 1
    assert store.get_comic("11") is not None


def test_unfavorited_comics_get_expirable_again(settings, store):
    store.upsert_comic("1494625", name="x", update_at=NOW, is_favorite=1)
    store.upsert_image("1494625", "1494625", 1, "photos/1494/1494625/00001.webp",
                       state="ok", nbytes=1, expirable=0)
    stub = _client({"favorite": {"list": []}}, logged_in=True)   # 收藏已空
    worker = _worker(settings, store, stub)
    worker.sync_favorites()
    row = store.get_image("1494625", 1)
    assert row["expirable"] == 1
    assert store.get_comic("1494625")["is_favorite"] == 0


def test_housekeeping_after_run(settings, store, monkeypatch):
    stub = _client(logged_in=True)
    worker = _worker(settings, store, stub)
    stats = worker.run(phases=("latest",))
    assert "expired" in stats and "evicted" in stats
    assert stats["elapsed"] >= 0


# ---------------------------------------------------------------------------
# P0-1：comic_read 空页先换 host 重试，仍空才 need_login
# ---------------------------------------------------------------------------
EMPTY_PAGE = {"id": "1494625", "name": "单章", "images": [], "total_page": 0}


def test_comic_read_empty_retried_then_cached(settings, store):
    """第一次空页 → 重试拿到真实页；不标 need_login。"""
    calls = {"n": 0}

    def read(params):
        calls["n"] += 1
        return dict(EMPTY_PAGE) if calls["n"] == 1 else _read(params)

    stub = _client({"comic_read": read}, logged_in=True)
    worker = _worker(settings, store, stub)
    worker.sync_favorites()

    comic = store.get_comic("1494625")
    assert comic["state"] == "ok"
    assert worker.stats["need_login"] == 0
    assert sum(1 for e, _ in stub.calls if e == "comic_read") == 2
    rows = store.query("SELECT * FROM images WHERE state='ok' ORDER BY page")
    assert [r["page"] for r in rows] == [1, 2]


def test_comic_read_all_empty_marks_need_login(settings, store):
    """重试后仍空 → 才标 need_login（重试次数受 sync.comic_read_attempts 约束）。"""
    stub = _client({"comic_read": dict(EMPTY_PAGE)}, logged_in=True)
    worker = _worker(settings, store, stub)
    worker.sync_favorites()

    comic = store.get_comic("1494625")
    assert comic["state"] == "need_login"
    assert worker.stats["need_login"] == 1
    n = sum(1 for e, _ in stub.calls if e == "comic_read")
    assert n == settings.comic_read_attempts
    assert store.query("SELECT * FROM images") == []


def test_comic_read_network_failure_is_not_need_login(settings, store):
    """上游请求失败（网络/HTTP）不是「需要登录」：不标 need_login，也不写脏数据。"""
    stub = _client(fail={"comic_read"}, logged_in=True)
    worker = _worker(settings, store, stub)
    worker.sync_favorites()

    assert store.get_comic("1494625")["state"] == "ok"
    assert worker.stats["need_login"] == 0
    assert store.query("SELECT * FROM images") == []


# ---------------------------------------------------------------------------
# P0-2：收藏列表没拉全 → 绝不做「取消收藏清理」
# ---------------------------------------------------------------------------
def test_favorites_list_failure_keeps_favorites(settings, store):
    for cid in ("111", "222"):
        store.upsert_comic(cid, name="fav", is_favorite=1, fav_rank=1)
    store.upsert_image("111", "111", 1, "photos/0/111/00001.webp",
                       state="ok", nbytes=1, expirable=0)

    msgs = []
    stub = _client(fail={"favorite"}, logged_in=True)
    worker = _worker(settings, store, stub, sink=msgs)
    seen = worker.sync_favorites()

    assert seen == set()
    assert worker.stats["favorites_complete"] is False
    # 收藏与 expirable 必须原样保留
    assert [r["id"] for r in store.favorite_comics()] == ["111", "222"]
    assert store.get_image("111", 1)["expirable"] == 0
    assert any("favorites reconcile skipped (list fetch failed)" in m for m in msgs)


def test_favorite_limit_truncation_skips_reconcile(settings, store):
    """sync.limit 截断只看到子集 → 不能据此判定取消收藏。"""
    settings.set("sync.limit", 1)
    store.upsert_comic("999", name="old", is_favorite=1)
    stub = _client({"favorite": {"list": [
        {"id": "111", "name": "a", "update_at": NOW},
        {"id": "222", "name": "b", "update_at": NOW},
    ]}}, logged_in=True)
    worker = _worker(settings, store, stub)
    worker.sync_favorites()

    assert worker.stats["favorites_complete"] is False
    assert store.get_comic("999")["is_favorite"] == 1


def test_favorite_page_limit_exhausted_skips_reconcile(settings, store):
    """favorite_pages 扫到上限还没见到空页 → 视为不完整，不清理。"""
    settings.set("sync.favorite_pages", 1)
    store.upsert_comic("999", name="old", is_favorite=1)
    stub = _client({"favorite": {"list": [
        {"id": "111", "name": "a", "update_at": NOW}]}}, logged_in=True)
    worker = _worker(settings, store, stub)
    worker.sync_favorites()

    assert worker.stats["favorites_complete"] is False
    assert store.get_comic("999")["is_favorite"] == 1


def test_favorites_complete_allows_reconcile(settings, store):
    """完整拉取（扫到空页）→ 照旧执行取消收藏清理。"""
    store.upsert_comic("999", name="old", is_favorite=1)
    pages = {1: {"list": [{"id": "1494625", "name": "Fav", "update_at": NOW}]},
             2: {"list": []}}
    stub = _client({"favorite": lambda p: pages.get(int(p.get("page", 1)), {"list": []})},
                   logged_in=True)
    worker = _worker(settings, store, stub)
    worker.sync_favorites()

    assert worker.stats["favorites_complete"] is True
    assert store.get_comic("999")["is_favorite"] == 0
