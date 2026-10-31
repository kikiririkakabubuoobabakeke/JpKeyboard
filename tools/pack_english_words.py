#!/usr/bin/env python3
"""英単語の予測に使う単語の一覧を作る。

元データ：AOSP LatinIME の dictionaries/en_US_wordlist.combined.gz（Apache License 2.0）
https://android.googlesource.com/platform/packages/inputmethods/LatinIME/+/refs/heads/main/dictionaries/

usage: pack_english_words.py en_US_wordlist.combined.gz models/en-words.txt

出力は1行に「語<TAB>頻度（0〜255）」。小文字にした語の順に並べる（アプリは二分探索で前方一致を引く）。
不適切な語（possibly_offensive）・語でないもの（flags=nonword）・頻度 0 の語は入れない。
"""
import gzip
import sys


def main():
    src, dst = sys.argv[1], sys.argv[2]
    words = {}
    with gzip.open(src, "rt", encoding="utf-8") as f:
        for line in f:
            if not line.startswith(" word="):
                continue
            fields = dict(kv.split("=", 1) for kv in line.strip().split(",") if "=" in kv)
            word, freq = fields["word"], int(fields.get("f", "0"))
            if fields.get("possibly_offensive") == "true" or fields.get("flags") == "nonword" or freq <= 0:
                continue
            if any(c in word for c in "\t\n "):
                continue
            words[word] = max(freq, words.get(word, 0))
    with open(dst, "w", encoding="utf-8") as out:
        for word in sorted(words, key=lambda w: (w.lower(), w)):
            out.write(f"{word}\t{words[word]}\n")
    print(f"{len(words)} words -> {dst}")


if __name__ == "__main__":
    main()
