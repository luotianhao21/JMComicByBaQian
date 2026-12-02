# -*- coding: utf-8 -*-
"""配置：默认值、环境变量覆盖、对外基地址与图片前缀。"""
import json
import os

import settings as settings_mod


def test_defaults_and_derived(settings):
    assert settings.public_base == "http://test.example"
    assert settings.img_prefix == "http://test.example/jm/img"
    assert settings.url_prefix == "/jm"
    assert settings.db_path == os.path.join(settings.data_dir, "jm.db")
    assert os.path.isdir(settings.data_dir)
    assert os.path.isdir(settings.covers_dir)


def test_public_base_trailing_slash_and_scheme(tmp_path):
    s = settings_mod.Settings({"server": {"public_base": "42.194.194.77/"}},
                              base_dir=str(tmp_path))
    assert s.public_base == "http://42.194.194.77"
    assert s.img_prefix == "http://42.194.194.77/jm/img"


def test_url_prefix_normalized(tmp_path):
    s = settings_mod.Settings({"server": {"url_prefix": "jm/"}}, base_dir=str(tmp_path))
    assert s.url_prefix == "/jm"


def test_env_overrides(tmp_path, monkeypatch):
    monkeypatch.setenv("JM_CDN_PUBLIC_BASE", "https://cdn.example.com/")
    monkeypatch.setenv("JM_CDN_PORT", "9999")
    monkeypatch.setenv("JM_USERNAME", "user1")
    monkeypatch.setenv("JM_PASSWORD", "pass1")
    monkeypatch.setenv("JM_CDN_EXPIRE_DAYS", "5")
    monkeypatch.setenv("JM_CDN_DISK_WATER_PCT", "90")
    monkeypatch.setenv("JM_API_HOSTS", "a.example,b.example")
    monkeypatch.setenv("JM_CDN_DATA_DIR", str(tmp_path / "d"))
    monkeypatch.setenv("JM_CDN_LOG_DIR", str(tmp_path / "l"))
    cfg = tmp_path / "config.json"
    cfg.write_text(json.dumps({"server": {"public_base": "http://ignored"}}),
                   encoding="utf-8")
    s = settings_mod.load_settings(str(cfg))
    assert s.public_base == "https://cdn.example.com"
    assert s.port == 9999
    assert s.jm_username == "user1"
    assert s.jm_password == "pass1"
    assert s.expire_days == 5
    assert s.water_pct == 90
    assert s.api_hosts == ["a.example", "b.example"]
    assert s.data_dir == str(tmp_path / "d")


def test_config_file_wins_over_defaults(tmp_path, monkeypatch):
    monkeypatch.setenv("JM_CDN_DATA_DIR", str(tmp_path / "d"))
    monkeypatch.setenv("JM_CDN_LOG_DIR", str(tmp_path / "l"))
    cfg = tmp_path / "config.json"
    cfg.write_text(json.dumps({"download": {"workers": 12},
                               "retention": {"expire_days": 7}}), encoding="utf-8")
    s = settings_mod.load_settings(str(cfg))
    assert s.workers == 12
    assert s.expire_days == 7
    # 未覆盖的仍是默认
    assert s.per_host_rps == 6


def test_bom_config_is_readable(tmp_path, monkeypatch):
    monkeypatch.setenv("JM_CDN_DATA_DIR", str(tmp_path / "d"))
    monkeypatch.setenv("JM_CDN_LOG_DIR", str(tmp_path / "l"))
    cfg = tmp_path / "config.json"
    cfg.write_text("\ufeff" + json.dumps({"retention": {"expire_days": 2}}),
                   encoding="utf-8")
    s = settings_mod.load_settings(str(cfg))
    assert s.expire_days == 2


def test_write_default_config(tmp_path):
    p = tmp_path / "sub" / "config.json"
    settings_mod.write_default_config(str(p))
    assert p.exists()
    data = json.loads(p.read_text(encoding="utf-8"))
    assert "server" in data and "jm" in data and "disk" in data
    # 二次调用不覆盖
    before = p.read_text(encoding="utf-8")
    settings_mod.write_default_config(str(p))
    assert p.read_text(encoding="utf-8") == before


def test_dump_masks_password(settings):
    settings.set("jm.password", "secret")
    assert settings.dump()["jm"]["password"] == "***"
