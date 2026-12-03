# -*- coding: utf-8 -*-
"""wsgi.py — gunicorn 入口（带后台水位淘汰线程）

    gunicorn --workers 2 --threads 8 --bind 0.0.0.0:8091 "wsgi:application"

注意：每个 worker 都会起一条维护线程（tmp 清理 + LRU 淘汰）。淘汰是幂等的
（按 atime 删未 pin 的条目），多 worker 同时跑最多是「多删一点」，不会删错。
真要只跑一份，把 workers 设为 1 或把 cache.evict_interval 调大。
"""
from __future__ import annotations

import app as app_mod
from settings import load_settings

settings = load_settings()
application = app_mod.create_app(settings, maintenance=True)
