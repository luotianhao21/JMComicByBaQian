# -*- coding: utf-8 -*-
"""路径规则与穿越防护。"""
import os

import pytest

import store as store_mod
from store import PathError


# -- rest → 本地相对路径 -----------------------------------------------------
def test_cover_rel():
    assert store_mod.rel_from_rest("media/albums/1494761_3x4.jpg") == \
        "covers/1494/1494761_3x4.jpg"


def test_photo_rel():
    assert store_mod.rel_from_rest("media/photos/1494625/00001.webp") == \
        "photos/1494/1494625/00001.webp"
    assert store_mod.rel_from_rest("media/photos/999/00012.jpg") == \
        "photos/0/999/00012.jpg"


def test_library_and_novel_cover():
    assert store_mod.rel_from_rest("media/library/3500925.jpg") == \
        "covers/3500/library_3500925.jpg"
    assert store_mod.rel_from_rest("media/novels/19_3x4.jpg") == \
        "covers/0/novels_19_3x4.jpg"


def test_rel_is_stable_and_flat():
    a = store_mod.rel_from_rest("media/albums/2074272_3x4.jpg")
    b = store_mod.rel_from_rest("media/albums/2074272_3x4.jpg")
    assert a == b == "covers/2074/2074272_3x4.jpg"


def test_long_name_is_truncated_with_hash():
    rest = "media/albums/" + ("9" * 120) + "_3x4.jpg"
    rel = store_mod.rel_from_rest(rest)
    name = rel.split("/")[-1]
    assert len(name) <= 96
    assert rel.startswith("covers/")


# -- 穿越 / 白名单 -----------------------------------------------------------
@pytest.mark.parametrize("bad", [
    "../etc/passwd",
    "media/../etc/passwd",
    "media/albums/../../etc/passwd",
    "media/albums/x/../../../etc/passwd",
    "/etc/passwd",
    "/media/albums/1494761_3x4.jpg",          # 前导 / 会被 strip，剩下合法
    "media//albums/x.jpg",
    "media/albums/",
    "media/albums/x y.jpg",
    "media/albums/x.jpg\x00.png",
    "etc/passwd",
    "media/private/x.jpg",
    "media/users/../../x",
])
def test_traversal_and_whitelist_rejected(bad):
    if bad == "/media/albums/1494761_3x4.jpg":
        # 前导斜杠单独处理：应被规范化成合法路径
        assert store_mod.normalize_rest(bad) == "media/albums/1494761_3x4.jpg"
        return
    with pytest.raises(PathError):
        store_mod.normalize_rest(bad)


def test_normalize_accepts_absolute_url():
    assert store_mod.normalize_rest(
        "https://cdn-msp.jmdanjonproxy.vip/media/photos/1494625/00001.webp?v=3"
    ) == "media/photos/1494625/00001.webp"


def test_rest_from_abs_and_query():
    url = "https://cdn-msp.jmdanjonproxy.vip/media/photos/1494625/00001.webp?v=1796"
    assert store_mod.rest_from_abs(url) == "media/photos/1494625/00001.webp"
    assert store_mod.query_of_abs(url) == "v=1796"


def test_safe_abs_stays_inside_data_dir(tmp_path):
    root = str(tmp_path / "data")
    p = store_mod.safe_abs(root, "photos/1494/1494625/00001.webp")
    assert p.startswith(os.path.abspath(root) + os.sep)
    with pytest.raises(PathError):
        store_mod.safe_abs(root, "../outside.jpg")
    with pytest.raises(PathError):
        store_mod.safe_abs(root, "photos/../../x")


def test_cover_bucket_rule():
    # 1494761 // 1000 == 1494
    assert store_mod.rel_from_rest("media/albums/1494761_3x4.jpg").split("/")[1] == "1494"
    assert store_mod.rel_from_rest("media/photos/1494761/00003.webp").split("/")[1] == "1494"
