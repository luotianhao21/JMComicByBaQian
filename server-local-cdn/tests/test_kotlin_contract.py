# -*- coding: utf-8 -*-
"""跨语言一致性：把 app/.../LocalCdn.kt 的明文模板读出来，和 python 端逐字节比对。

两端 token 一致的全部前提都在这几行里，任何一侧「顺手改成 Gson / 加个空格 / 换键序」
都会让服务端 GCM 解出一串别的字节（表现为 400 authentication failed）。这个测试离线、
不需要 gradle，只读源码文本。

app/ 目录不存在时（单独部署服务端）自动 skip。
"""
from __future__ import annotations

import os
import re

import pytest

import cdn
from conftest import PATH

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
KOTLIN = os.path.join(HERE, "..", "app", "src", "main", "java", "com", "baqian",
                      "jmcomic", "api", "LocalCdn.kt")
INTERCEPTOR = os.path.join(HERE, "..", "app", "src", "main", "java", "com", "baqian",
                           "jmcomic", "api", "LocalCdnInterceptor.kt")


def _read(path):
    if not os.path.isfile(path):
        pytest.skip("App 源码不在旁边：%s" % os.path.normpath(path))
    with open(path, encoding="utf-8") as f:
        return f.read()


def _unescape_kotlin(literal):
    """把 Kotlin 字符串字面量的内容还原成真实字符（只处理本项目会用到的转义）。"""
    out = []
    i = 0
    while i < len(literal):
        ch = literal[i]
        if ch == "\\" and i + 1 < len(literal):
            nxt = literal[i + 1]
            out.append({"n": "\n", "r": "\r", "t": "\t", '"': '"',
                        "\\": "\\", "$": "$"}.get(nxt, nxt))
            i += 2
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def test_payload_template_matches_python():
    src = _read(KOTLIN)
    m = re.search(r'val plain = "(.*)"\s*\n', src)
    assert m, "LocalCdn.kt 里找不到 `val plain = \"...\"` 模板"
    template = _unescape_kotlin(m.group(1))

    # 模板本身钉死：键序 e<p<pin（= python sort_keys），紧凑分隔符，无空格
    assert template == '{"e":$exp,"p":"${jsonEscape(p)}","pin":${if (pin) 1 else 0}}'
    assert template.index('"e"') < template.index('"p"') < template.index('"pin"')
    assert ": " not in template and ", " not in template

    exp = 1700000000
    rendered = (template
                .replace("$exp", str(exp))
                .replace("${jsonEscape(p)}", PATH)
                .replace("${if (pin) 1 else 0}", "0"))
    assert rendered == cdn.payload_bytes({"p": PATH, "e": exp, "pin": 0}).decode("utf-8")

    rendered_pin = rendered.replace('"pin":0', '"pin":1')
    assert rendered_pin == cdn.payload_bytes({"p": PATH, "e": exp, "pin": 1}).decode("utf-8")


def test_crypto_parameters_match():
    src = _read(KOTLIN)
    assert "IV_LEN = 12" in src
    assert "TAG_LEN = 16" in src
    assert 'MessageDigest.getInstance("SHA-256")' in src
    assert "GCMParameterSpec(GCM_TAG_BITS, iv)" in src
    assert "AES/GCM/NoPadding" in src
    assert "Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING" in src


def test_path_rules_match():
    src = _read(KOTLIN)
    assert 'PATH_PREFIX = "media/"' in src
    assert 'SEGMENT_RE = Regex("^[A-Za-z0-9._-]{1,160}$")' in src
    assert 'contains("..")' in src


def test_fallback_policy_declared():
    """回落策略的两个数字（连续 2 次失败 / 60 秒冷却）必须与服务端文档一致。

    注意 v1.1.1 审计后语义调整为：只有**连接层失败/空 body** 计入「本地不可用」，
    HTTP 4xx/5xx 只影响当次请求 —— 否则上游两条坏图就会让本地 CDN 整体冷却 60s。
    """
    src = _read(INTERCEPTOR)
    assert "MAX_FAILS = 2" in src
    assert "COOLDOWN_MS = 60_000L" in src
    # 5xx 不应再出现在「计失败」分支里
    assert "local.code >= 500" not in src
    assert "不影响本地可用状态" in src
