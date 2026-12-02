# -*- coding: utf-8 -*-
"""过期删除与磁盘水位淘汰。"""
import os
import time

import pytest

import imgsvc
import store as store_mod
from conftest import write_file

GB = 1024 ** 3
DAY = 86400


class FakeUsage(object):
    def __init__(self, pct):
        self.total = 100 * GB
        self.used = int(self.total * pct / 100.0)
        self.free = self.total - self.used
        self.percent = pct


def _seed(settings, store, chapter_id, comic_id, page, mtime=None):
    rel = "photos/%d/%s/%05d.webp" % (int(chapter_id) // 1000, chapter_id, page)
    write_file(settings, rel, b"p" * 100)
    store.upsert_image(chapter_id, comic_id, page, rel, state="ok",
                       nbytes=100, expirable=1)
    return rel


# ---------------------------------------------------------------------------
# expire
# ---------------------------------------------------------------------------
def test_expire_removes_old_images_only(settings, store, svc):
    now = int(time.time())
    old = now - 10 * DAY
    store.upsert_comic("1494625", name="old", update_at=old)
    store.upsert_comic("1494761", name="new", update_at=now)
    rel_old = _seed(settings, store, "1494625", "1494625", 1)
    rel_new = _seed(settings, store, "1494761", "1494761", 1)

    res = svc.expire(days=3)
    assert res["removed"] == 1
    assert not os.path.exists(store_mod.safe_abs(settings.data_dir, rel_old))
    assert os.path.exists(store_mod.safe_abs(settings.data_dir, rel_new))
    assert store.get_image("1494625", 1) is None
    assert store.get_image("1494761", 1) is not None


def test_expire_keeps_favorites(settings, store, svc):
    now = int(time.time())
    old = now - 30 * DAY
    store.upsert_comic("222", name="fav", update_at=old, is_favorite=1)
    rel = _seed(settings, store, "222", "222", 1)
    # 收藏 → expirable=0
    store.execute("UPDATE images SET expirable=0 WHERE comic_id=?", ("222",))
    res = svc.expire(days=3)
    assert res["removed"] == 0
    assert os.path.exists(store_mod.safe_abs(settings.data_dir, rel))


def test_expire_never_touches_covers(settings, store, svc):
    now = int(time.time())
    store.upsert_comic("333", name="c", update_at=now - 30 * DAY)
    rel = "covers/333/333_3x4.jpg"
    write_file(settings, rel, b"j" * 50)
    store.upsert_cover(rel, comic_id="333", nbytes=50)
    svc.expire(days=3)
    assert os.path.exists(store_mod.safe_abs(settings.data_dir, rel))
    assert store.get_cover(rel) is not None


def test_expire_ignores_unknown_update_at(settings, store, svc):
    store.upsert_comic("444", name="no-ts", update_at=0)
    rel = _seed(settings, store, "444", "444", 1)
    assert svc.expire(days=3)["removed"] == 0
    assert os.path.exists(store_mod.safe_abs(settings.data_dir, rel))


# ---------------------------------------------------------------------------
# evict
# ---------------------------------------------------------------------------
def test_evict_skipped_when_disk_fine(settings, store, svc, monkeypatch):
    monkeypatch.setattr(imgsvc.shutil, "disk_usage", lambda p: FakeUsage(40))
    rel = _seed(settings, store, "1494625", "1494625", 1)
    res = svc.evict()
    assert res["skipped"] is True
    assert os.path.exists(store_mod.safe_abs(settings.data_dir, rel))


def test_evict_images_then_covers_keeps_favorites(settings, store, svc, monkeypatch):
    # 前三次探针都在水位之上（删完图片后仍在），第四次回落 → 停止
    seq = [FakeUsage(95), FakeUsage(95), FakeUsage(95), FakeUsage(50)]
    it = iter(seq)
    monkeypatch.setattr(imgsvc.shutil, "disk_usage",
                        lambda p: next(it, FakeUsage(50)))

    # 普通漫画图片（可淘汰）
    store.upsert_comic("500", name="plain", update_at=int(time.time()))
    rel_img = _seed(settings, store, "500", "500", 1)
    rel_img2 = _seed(settings, store, "500", "500", 2)
    # 封面（可淘汰）
    rel_cov = "covers/500/500_3x4.jpg"
    write_file(settings, rel_cov, b"c" * 40)
    store.upsert_cover(rel_cov, comic_id="500", nbytes=40, expirable=1)
    # 收藏（永不可淘汰）
    store.upsert_comic("600", name="fav", update_at=int(time.time()), is_favorite=1)
    rel_fav = _seed(settings, store, "600", "600", 1)
    store.execute("UPDATE images SET expirable=0 WHERE comic_id='600'")
    rel_fav_cov = "covers/600/600_3x4.jpg"
    write_file(settings, rel_fav_cov, b"f" * 40)
    store.upsert_cover(rel_fav_cov, comic_id="600", nbytes=40, expirable=0)

    res = svc.evict(target_pct=75)
    assert res["evicted_images"] == 2
    assert res["evicted_covers"] == 1
    assert not os.path.exists(store_mod.safe_abs(settings.data_dir, rel_img))
    assert not os.path.exists(store_mod.safe_abs(settings.data_dir, rel_img2))
    assert not os.path.exists(store_mod.safe_abs(settings.data_dir, rel_cov))
    # 收藏的图片与封面都还在
    assert os.path.exists(store_mod.safe_abs(settings.data_dir, rel_fav))
    assert os.path.exists(store_mod.safe_abs(settings.data_dir, rel_fav_cov))


def test_evict_stops_when_only_favorites_left(settings, store, svc, monkeypatch):
    monkeypatch.setattr(imgsvc.shutil, "disk_usage", lambda p: FakeUsage(95))
    store.upsert_comic("700", name="fav", update_at=int(time.time()), is_favorite=1)
    rel = _seed(settings, store, "700", "700", 1)
    store.execute("UPDATE images SET expirable=0 WHERE comic_id='700'")
    res = svc.evict(target_pct=10)
    assert res["evicted_images"] == 0
    assert os.path.exists(store_mod.safe_abs(settings.data_dir, rel))


def test_evict_missing_file_does_not_raise(settings, store, svc, monkeypatch):
    seq = [FakeUsage(95), FakeUsage(95), FakeUsage(50)]
    it = iter(seq)
    monkeypatch.setattr(imgsvc.shutil, "disk_usage",
                        lambda p: next(it, FakeUsage(50)))
    store.upsert_comic("800", name="x", update_at=int(time.time()))
    store.upsert_image("800", "800", 1, "photos/0/800/00001.webp", state="ok",
                       nbytes=10, expirable=1)  # 文件不存在
    res = svc.evict(target_pct=75)
    assert res["evicted_images"] == 1


# ---------------------------------------------------------------------------
# tmp 清理
# ---------------------------------------------------------------------------
def test_cleanup_tmp(settings, store, svc):
    p = os.path.join(settings.tmp_dir, "dead.part")
    with open(p, "wb") as f:
        f.write(b"x")
    old = time.time() - 7200
    os.utime(p, (old, old))
    assert svc.cleanup_tmp(3600) == 1
    assert not os.path.exists(p)
