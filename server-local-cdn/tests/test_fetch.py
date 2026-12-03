# -*- coding: utf-8 -*-
"""回源层：多线路 failover、0 字节 / 502 / 非图片 / 超大 → 换线；全失败的状态码。"""
import pytest
import requests

import cdn
from conftest import StubResponse, StubSession, build_settings

PATH = "media/photos/1494625/00002.webp"
H1 = "https://img1.example"
H2 = "https://img2.example"


def make_fetcher(tmp_path, plan):
    settings = build_settings(tmp_path)
    session = StubSession(plan)
    return cdn.ImageFetcher(settings, session=session), session


def test_falls_over_on_502(tmp_path):
    fetcher, session = make_fetcher(tmp_path, {
        H1: StubResponse(status=502, body=b"bad", ctype="text/html"),
        H2: StubResponse(status=200, body=b"img", ctype="image/webp"),
    })
    data, ctype = fetcher.fetch(PATH)
    assert data == b"img"
    assert ctype == "image/webp"
    assert len(session.urls) == 2
    assert session.urls[0].startswith(H1)
    assert fetcher.pool.is_cooling(H1) is True


def test_falls_over_on_connect_error(tmp_path):
    fetcher, session = make_fetcher(tmp_path, {
        H1: requests.ConnectionError("boom"),
        H2: StubResponse(status=200, body=b"ok", ctype="image/jpeg"),
    })
    data, ctype = fetcher.fetch(PATH)
    assert data == b"ok"
    assert ctype == "image/jpeg"


def test_zero_bytes_is_failure(tmp_path):
    fetcher, session = make_fetcher(tmp_path, {
        H1: StubResponse(status=200, body=b"", ctype="image/webp"),
        H2: StubResponse(status=200, body=b"real", ctype="image/webp"),
    })
    data, _ = fetcher.fetch(PATH)
    assert data == b"real"
    assert fetcher.pool.is_cooling(H1) is True


def test_all_zero_bytes_raises_502(tmp_path):
    fetcher, _ = make_fetcher(tmp_path, {
        H1: StubResponse(status=200, body=b"", ctype="image/webp"),
        H2: StubResponse(status=200, body=b"", ctype="image/webp"),
    })
    with pytest.raises(cdn.FetchError) as e:
        fetcher.fetch(PATH)
    assert e.value.status == 502


def test_non_image_content_type_fails(tmp_path):
    fetcher, _ = make_fetcher(tmp_path, {
        H1: StubResponse(status=200, body=b"<html>", ctype="text/html"),
        H2: StubResponse(status=200, body=b"<html>", ctype="text/html"),
    })
    with pytest.raises(cdn.FetchError) as e:
        fetcher.fetch(PATH)
    assert e.value.status == 502
    assert "content-type" in e.value.msg


def test_all_404_is_404(tmp_path):
    fetcher, _ = make_fetcher(tmp_path, {
        H1: StubResponse(status=404, body=b"", ctype="text/html"),
        H2: StubResponse(status=404, body=b"", ctype="text/html"),
    })
    with pytest.raises(cdn.FetchError) as e:
        fetcher.fetch(PATH)
    assert e.value.status == 404


def test_mixed_failure_is_502(tmp_path):
    fetcher, _ = make_fetcher(tmp_path, {
        H1: StubResponse(status=404, body=b"", ctype="text/html"),
        H2: StubResponse(status=502, body=b"", ctype="text/html"),
    })
    with pytest.raises(cdn.FetchError) as e:
        fetcher.fetch(PATH)
    assert e.value.status == 502


def test_too_big_by_content_length(tmp_path):
    fetcher, _ = make_fetcher(tmp_path, {
        H1: StubResponse(status=200, body=b"x" * 8,
                         headers={"Content-Length": str(99 * 1024 * 1024)}),
        H2: StubResponse(status=200, body=b"fine", ctype="image/webp"),
    })
    data, _ = fetcher.fetch(PATH)
    assert data == b"fine"


def test_too_big_by_body(tmp_path):
    settings = build_settings(tmp_path, upstream={"max_bytes": 4})
    session = StubSession({
        H1: StubResponse(status=200, body=b"123456789", ctype="image/webp"),
        H2: StubResponse(status=200, body=b"1234", ctype="image/webp"),
    })
    fetcher = cdn.ImageFetcher(settings, session=session)
    data, _ = fetcher.fetch(PATH)
    assert data == b"1234"


def test_no_hosts_configured(tmp_path):
    settings = build_settings(tmp_path, upstream={"hosts": []})
    fetcher = cdn.ImageFetcher(settings, session=StubSession({}))
    with pytest.raises(cdn.FetchError) as e:
        fetcher.fetch(PATH)
    assert e.value.status == 502


def test_cooled_host_goes_last(tmp_path):
    fetcher, session = make_fetcher(tmp_path, {
        H1: StubResponse(status=200, body=b"1", ctype="image/webp"),
        H2: StubResponse(status=200, body=b"2", ctype="image/webp"),
    })
    fetcher.pool.fail(H1)
    fetcher.fetch(PATH)
    assert session.urls[0].startswith(H2)


def test_rate_limiter_spaces_requests():
    clock = [100.0]
    slept = []

    def fake_sleep(sec):
        slept.append(sec)
        clock[0] += sec

    limiter = cdn.RateLimiter(rps=8, clock=lambda: clock[0], sleep=fake_sleep)
    limiter.acquire("h")
    limiter.acquire("h")
    limiter.acquire("h")
    assert len(slept) == 2
    assert all(abs(s - 0.125) < 1e-6 for s in slept)
    assert limiter.acquire("other") == 0.0     # 另一个 host 不排队


def test_rate_limiter_disabled_at_zero():
    limiter = cdn.RateLimiter(rps=0)
    assert limiter.acquire("h") == 0.0


def test_host_pool_snapshot_and_round_robin(tmp_path):
    pool = cdn.HostPool([H1, H2])
    assert pool.candidates()[0] == H1
    assert pool.candidates()[0] == H2
    pool.fail(H2)
    snap = pool.snapshot()
    assert H2 in snap["cooling"]
    assert set(snap["hosts"]) == {H1, H2}
