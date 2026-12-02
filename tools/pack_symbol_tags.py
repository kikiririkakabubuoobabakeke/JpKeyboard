#!/usr/bin/env python3
"""絵文字・記号のタグ（app/src/main/assets/symbol_tags.tsv）を Mozc のデータから作る。

使い方: python3 tools/pack_symbol_tags.py <emoji_data.tsv> <symbol.tsv> > app/src/main/assets/symbol_tags.tsv
（Mozc の src/data/emoji/emoji_data.tsv と src/data/symbol/symbol.tsv。BSD 3-Clause License）

1行に「文字<TAB>タグ（空白区切り）」。タグは読みと説明のうち、かな・漢字を含むものだけ
（英語の名前はアプリが Unicode の名前から付ける）。異体字セレクタ（U+FE0F）は外して1つにまとめる。
"""
import re
import sys
from collections import OrderedDict

JP = re.compile(r"[぀-ヿ㐀-鿿]")
tags: "OrderedDict[str, list[str]]" = OrderedDict()


def add(ch: str, words):
    key = ch.replace("️", "")
    if not key.strip():
        return
    lst = tags.setdefault(key, [])
    for w in words:
        w = w.strip()
        if w and JP.search(w) and "\t" not in w and w not in lst and w != key:
            lst.append(w)


with open(sys.argv[1], encoding="utf-8") as f:
    for line in f:
        if line.startswith("#"):
            continue
        c = line.rstrip("\n").split("\t")
        if len(c) < 6:
            continue
        add(c[1], c[2].split(" ") + c[5].split(" "))

with open(sys.argv[2], encoding="utf-8") as f:
    for i, line in enumerate(f):
        if i == 0 or line.startswith("#"):
            continue
        c = line.rstrip("\n").split("\t")
        if len(c) < 3:
            continue
        add(c[1], c[2].split(" ") + c[3:5])

print("# 絵文字・記号のタグ。Mozc（https://github.com/google/mozc）の src/data/emoji/emoji_data.tsv と")
print("# src/data/symbol/symbol.tsv から tools/pack_symbol_tags.py で作った。Copyright 2010-2018, Google Inc. BSD 3-Clause License。")
print("# 1行に「文字<TAB>タグ（空白区切り）」")
for k, v in tags.items():
    if v:
        print(k + "\t" + " ".join(w.replace(" ", "") for w in v[:12]))
