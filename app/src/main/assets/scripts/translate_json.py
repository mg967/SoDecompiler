# -*- coding: utf-8 -*-
"""
en_us.json -> zh_cn.json（MyMemory 免费接口 + 断点缓存）

注意：这份文件所有缩进都是 4 个空格。
如果被写成 1 个空格，Python 会直接报 IndentationError，
那就是「写入通道把行首缩进压平」的典型症状。
"""

import json
import os
import sys
import time
import urllib.parse
import urllib.request

W = "/storage/emulated/0/Android/data/com.sodecompiler.app/files/ai_workspace"
SRC = os.path.join(W, "en_us.json")
OUT = os.path.join(W, "zh_cn.json")
CACHE = os.path.join(W, ".tr_cache.json")

UA = ("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36")

# MyMemory 单次请求上限约 500 字符，留点余量
MAX_Q = 450
SLEEP = 0.35
RETRY = 4


def load_cache():
    if not os.path.exists(CACHE):
        return {}
    try:
        with open(CACHE, encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def save_cache(cache):
    # 先写临时文件再替换，避免中途被杀把缓存写坏
    tmp = CACHE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(cache, f, ensure_ascii=False)
    os.replace(tmp, CACHE)


def chunk(text, limit=MAX_Q):
    """按空格切成不超过 limit 的片段，不把单词砍断。"""
    if len(text) <= limit:
        return [text]
    out = []
    buf = ""
    for word in text.split(" "):
        if len(buf) + len(word) + 1 > limit:
            if buf:
                out.append(buf)
                buf = word
            else:
                out.append(word[:limit])
                buf = word[limit:]
        else:
            buf = (buf + " " + word).strip()
    if buf:
        out.append(buf)
    return out


def query(q):
    """发一次请求；成功返回译文，失败返回 None。"""
    url = ("https://api.mymemory.translated.net/get?"
           + urllib.parse.urlencode({"q": q, "langpair": "en|zh-CN"}))
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=25) as r:
        raw = r.read().decode("utf-8", "replace")
    j = json.loads(raw)
    t = (j.get("responseData") or {}).get("translatedText") or ""
    status = str(j.get("responseStatus"))
    if not t or status != "200" or "MYMEMORY WARNING" in t.upper():
        return None
    return t


def translate(text, cache):
    """整段翻译；长文本分段翻译后拼回去。失败返回 None。"""
    if text in cache:
        return cache[text]

    pieces = chunk(text)
    parts = []
    for p in pieces:
        got = None
        for attempt in range(RETRY):
            try:
                got = query(p)
            except Exception as e:
                sys.stderr.write("err %s: %s\n" % (p[:40], e))
            if got:
                break
            time.sleep(2 + attempt * 3)
        if got is None:
            return None
        parts.append(got)

    result = "".join(parts)
    cache[text] = result
    return result


def main():
    with open(SRC, encoding="utf-8") as f:
        data = json.load(f)

    cache = load_cache()
    keys = list(data.keys())
    total = len(keys)
    done = 0
    fail = []

    for k in keys:
        v = data[k]
        if not isinstance(v, str) or not v.strip():
            continue

        if translate(v, cache) is None:
            fail.append(k)

        done += 1
        if done % 25 == 0:
            save_cache(cache)
            print("progress %d/%d fail=%d" % (done, total, len(fail)), flush=True)
        time.sleep(SLEEP)

    save_cache(cache)

    out = {}
    for k, v in data.items():
        if isinstance(v, str) and v in cache:
            out[k] = cache[v]
        else:
            out[k] = v

    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)

    print("DONE total=%d translated=%d failed=%d" % (total, len(cache), len(fail)), flush=True)
    if fail:
        print("FAILED_KEYS:", json.dumps(fail[:50], ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
