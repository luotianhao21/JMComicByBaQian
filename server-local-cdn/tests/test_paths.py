# -*- coding: utf-8 -*-
"""路径校验：白名单前缀、穿越、非法段、MIME 推断。"""
import pytest

import cdn


@pytest.mark.parametrize("bad", [
    "",
    None,
    "   ",
    "../etc/passwd",
    "media/../../etc/passwd",
    "media/photos/../secret.webp",
    "media//photos/x.webp",
    "/../media/photos/x.webp",
    "media/photos/1494625/../../../etc/passwd",
    "covers/abc.webp",
    "photos/1494625/1.webp",
    "http://evil.example/media/photos/x.webp",
    "media/photos/1494625/00 02.webp",
    "media/photos/1494625/00002.webp\x00",
    "media/photos/1494625/" + "a" * 200 + ".webp",
    "media/photos/1494625/00002.webp/" + "b" * 400,
])
def test_rejects_bad_paths(bad):
    with pytest.raises(cdn.PathError):
        cdn.normalize_path(bad)


@pytest.mark.parametrize("ok,expect", [
    ("media/photos/1494625/00002.webp", "media/photos/1494625/00002.webp"),
    ("/media/albums/1494761_3x4.jpg", "media/albums/1494761_3x4.jpg"),
    ("media/library/x/y.webp", "media/library/x/y.webp"),
    ("media\\photos\\1494625\\00001.webp", "media/photos/1494625/00001.webp"),
])
def test_accepts_good_paths(ok, expect):
    assert cdn.normalize_path(ok) == expect


def test_mime_by_extension():
    assert cdn.mime_for("media/photos/1/1.webp") == "image/webp"
    assert cdn.mime_for("media/albums/1_3x4.jpg") == "image/jpeg"
    assert cdn.mime_for("media/photos/1/1.JPEG") == "image/jpeg"
    assert cdn.mime_for("media/photos/1/1.png") == "image/png"
    assert cdn.mime_for("media/photos/1/1.unknownext") == "application/octet-stream"


def test_decode_token_rejects_traversal_payload():
    """payload 里塞穿越路径：GCM 认证通过，但路径校验必须 400。"""
    token = cdn.encode_payload({"p": "media/../../etc/passwd", "e": 9999999999,
                                "pin": 0}, "s3cret")
    with pytest.raises(cdn.PathError):
        cdn.decode_token(token, "s3cret")


def test_bare_media_prefix_is_rejected():
    with pytest.raises(cdn.PathError):
        cdn.normalize_path("media")
    with pytest.raises(cdn.PathError):
        cdn.normalize_path("media/")
