# -*- coding: utf-8 -*-
"""标签接口：/api/tags/sync、/api/tags、/api/tags/stats"""

MACHINE = "JM1-TESTMACHINE0001"


def sync(client, items, machine=MACHINE):
    return client.post("/api/tags/sync", json={"machine": machine, "items": items})


def test_sync_replaces_and_counts(client):
    r = sync(client, [
        {"comic_id": "1494625", "tags": ["巨乳", "C108"]},
        {"comic_id": "1494626", "tags": ["巨乳", "全彩", "中文"]},
    ])
    assert r.status_code == 200
    j = r.get_json()
    assert j["code"] == 200
    assert j["updated"] == 5          # 2 + 3 条标签
    assert j["data"]["updated"] == 5

    got = client.get("/api/tags", query_string={"machine": MACHINE}).get_json()
    assert got["code"] == 200
    assert got["data"] == {
        "1494625": ["C108", "巨乳"],          # 按 tag 排序
        "1494626": ["中文", "全彩", "巨乳"],
    }


def test_sync_replaces_removed_tags(client):
    """第二次提交视为「该本的完整标签集合」，未提交的旧标签必须被删掉。

    追加语义会让用户删掉的标签永远留在筛选面板里（AUDIT-v1.1.1 P1-2）。
    """
    sync(client, [{"comic_id": "1", "tags": ["a", "b"]}])
    sync(client, [{"comic_id": "1", "tags": ["b", "c"]}])
    data = client.get("/api/tags", query_string={"machine": MACHINE}).get_json()["data"]
    assert data["1"] == ["b", "c"]


def test_sync_empty_list_clears_comic(client):
    """显式提交空数组 = 这本的标签被删光，服务端要清空；未提交的漫画不受影响。"""
    sync(client, [{"comic_id": "1", "tags": ["a"]}, {"comic_id": "2", "tags": ["b"]}])
    sync(client, [{"comic_id": "1", "tags": []}])
    data = client.get("/api/tags", query_string={"machine": MACHINE}).get_json()["data"]
    assert "1" not in data
    assert data["2"] == ["b"]


def test_sync_truncates_tag_count_and_length(client):
    many = ["t%02d" % i for i in range(40)]
    long_tag = "长" * 60
    r = sync(client, [{"comic_id": "9", "tags": many + [long_tag]}])
    assert r.status_code == 200
    # 32 个标签上限：前 32 个短标签占了名额，超长标签被挤掉
    assert r.get_json()["updated"] == 32

    data = client.get("/api/tags", query_string={"machine": MACHINE}).get_json()["data"]
    assert len(data["9"]) == 32

    # 单独提交超长标签 -> 截断到 40 字符
    sync(client, [{"comic_id": "10", "tags": [long_tag]}])
    data = client.get("/api/tags", query_string={"machine": MACHINE}).get_json()["data"]
    assert data["10"] == ["长" * 40]


def test_sync_dedupes_within_item(client):
    r = sync(client, [{"comic_id": "7", "tags": ["x", "x", " x ", "y"]}])
    assert r.get_json()["updated"] == 2
    data = client.get("/api/tags", query_string={"machine": MACHINE}).get_json()["data"]
    assert data["7"] == ["x", "y"]


def test_sync_skips_invalid_items(client):
    r = sync(client, [
        {"comic_id": "", "tags": ["a"]},
        {"comic_id": "bad id!", "tags": ["a"]},
        {"comic_id": "3", "tags": []},
        {"comic_id": "4", "tags": "not-a-list"},
        "not-a-dict",
        {"comic_id": "5", "tags": [None, "", "  ", "ok"]},
    ])
    assert r.status_code == 200
    assert r.get_json()["updated"] == 1
    data = client.get("/api/tags", query_string={"machine": MACHINE}).get_json()["data"]
    assert data == {"5": ["ok"]}


def test_sync_bad_request(client):
    assert client.post("/api/tags/sync", json={"items": []}).status_code == 400
    assert client.post("/api/tags/sync",
                       json={"machine": "bad machine!", "items": []}).status_code == 400
    assert client.post("/api/tags/sync",
                       json={"machine": MACHINE, "items": "x"}).status_code == 400
    # items 缺省按空数组处理
    r = client.post("/api/tags/sync", json={"machine": MACHINE})
    assert r.status_code == 200 and r.get_json()["updated"] == 0


def test_get_requires_machine_and_isolates(client):
    sync(client, [{"comic_id": "1", "tags": ["a"]}])
    assert client.get("/api/tags").status_code == 400
    assert client.get("/api/tags", query_string={"machine": "bad machine"}).status_code == 400

    other = client.get("/api/tags", query_string={"machine": "JM1-OTHER"}).get_json()
    assert other["data"] == {}


def test_stats_counts_distinct_comics_desc(client):
    sync(client, [
        {"comic_id": "1", "tags": ["巨乳", "C108"]},
        {"comic_id": "2", "tags": ["巨乳"]},
        {"comic_id": "3", "tags": ["巨乳", "NTR"]},
        {"comic_id": "4", "tags": ["C108"]},
    ])
    r = client.get("/api/tags/stats", query_string={"machine": MACHINE})
    assert r.status_code == 200
    data = r.get_json()["data"]
    # 巨乳=3, C108=2, NTR=1；同数量按 tag 升序
    assert data[0] == {"tag": "巨乳", "count": 3}
    assert {"tag": "C108", "count": 2} in data
    assert data[-1] == {"tag": "NTR", "count": 1}
    counts = [d["count"] for d in data]
    assert counts == sorted(counts, reverse=True)


def test_stats_isolated_per_machine(client):
    sync(client, [{"comic_id": "1", "tags": ["a"]}])
    data = client.get("/api/tags/stats",
                      query_string={"machine": "JM1-OTHER"}).get_json()["data"]
    assert data == []
    assert client.get("/api/tags/stats").status_code == 400


def test_tags_cors(client):
    r = client.get("/api/tags", query_string={"machine": MACHINE},
                   headers={"Origin": "http://debug.local"})
    assert r.headers["Access-Control-Allow-Origin"] == "*"
