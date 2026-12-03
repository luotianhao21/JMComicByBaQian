# -*- coding: utf-8 -*-
"""配置层：默认值、config.json 覆盖、环境变量优先级、脱敏。"""
import json
import os

import settings as settings_mod


def test_defaults(monkeypatch):
    monkeypatch.delenv("JMCDN_CONFIG", raising=False)
    s = settings_mod.Settings(config_path="/nonexistent/config.json")
    assert s.port == 8091
    assert s.concurrency == 8
    assert s.water_pct == 88.0
    assert s.target_pct == 78.0
    assert s.secret.startswith("jmbq-local-cdn-")
    assert s.upstream_hosts and all(h.startswith("https://") for h in s.upstream_hosts)
    assert s.root.endswith("data")


def test_config_file_overrides(tmp_path):
    cfg = tmp_path / "config.json"
    cfg.write_text(json.dumps({
        "server": {"port": 9000, "concurrency": 3},
        "paths": {"root": str(tmp_path / "disk")},
        "cdn": {"secret": "abc", "key": "k"},
        "upstream": {"hosts": ["cdn1.example"], "per_host_rps": 2},
        "cache": {"water_pct": 95},
    }), encoding="utf-8")
    s = settings_mod.Settings(config_path=str(cfg))
    assert s.port == 9000
    assert s.concurrency == 3
    assert s.root == str(tmp_path / "disk")
    assert s.secret == "abc"
    assert s.cdn_key == "k"
    assert s.upstream_hosts == ["https://cdn1.example"]
    assert s.per_host_rps == 2.0
    assert s.water_pct == 95.0
    assert s.target_pct == 78.0        # 没写的键沿用默认


def test_env_wins(tmp_path, monkeypatch):
    cfg = tmp_path / "config.json"
    cfg.write_text(json.dumps({"server": {"port": 9000},
                               "cdn": {"secret": "from-file"}}), encoding="utf-8")
    monkeypatch.setenv("JMCDN_CONFIG", str(cfg))
    monkeypatch.setenv("JMCDN_PORT", "7000")
    monkeypatch.setenv("JMCDN_SECRET", "from-env")
    monkeypatch.setenv("JMCDN_ROOT", str(tmp_path / "envroot"))
    s = settings_mod.load_settings()
    assert s.port == 7000
    assert s.secret == "from-env"
    assert s.root == str(tmp_path / "envroot")


def test_bad_env_int_ignored(tmp_path, monkeypatch):
    monkeypatch.setenv("JMCDN_PORT", "not-a-number")
    s = settings_mod.Settings(config_path=str(tmp_path / "none.json"))
    assert s.port == 8091


def test_ensure_dirs(tmp_path):
    s = settings_mod.Settings({"paths": {"root": str(tmp_path / "r")}},
                              config_path=str(tmp_path / "n.json"))
    s.ensure_dirs()
    assert os.path.isdir(s.blobs_dir)
    assert os.path.isdir(s.tmp_dir)
    assert s.db_path.endswith("index.db")


def test_public_dict_hides_secrets(tmp_path):
    s = settings_mod.Settings({"cdn": {"secret": "top-secret", "key": "k"}},
                              config_path=str(tmp_path / "n.json"))
    pub = s.public_dict()
    assert "secret" not in pub["cdn"]
    assert pub["cdn"]["key"] == "***"
    assert "top-secret" not in json.dumps(pub)


def test_write_example_config(tmp_path):
    path = settings_mod.write_example_config(str(tmp_path / "cfg" / "config.json"))
    data = json.loads(open(path, encoding="utf-8").read())
    assert data["server"]["port"] == 8091
    assert "secret" in data["cdn"]
    # 已存在时不覆盖
    assert settings_mod.write_example_config(path) == path
