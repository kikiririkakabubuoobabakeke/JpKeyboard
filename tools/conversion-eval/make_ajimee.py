"""AJIMEE-Bench（JWTD_v2/v1/evaluation_items.json）を jpconv_testset / jpconv_clause_rank の TSV にする。

    python3 make_ajimee.py <evaluation_items.json> <出力フォルダ>

出力（列は「読み<TAB>正解（/ 区切り）<TAB>左文脈<TAB>メモ（問題番号）<TAB>入力欄の後ろの文字」）:
- ajimee.tsv          左文脈あり（データのとおり。半分の問題にある）、右文脈なし
- ajimee_noctx.tsv    左文脈も右文脈もなし
- ajimee_right.tsv    左文脈あり、右文脈あり（元の文のうち、正解より後ろの部分。途中に戻って打つ場合）
- ajimee_noright.tsv  ajimee.tsv と同じ中身で、5列目を空にしたもの（jpconv_clause_rank で右文脈なしを測る用）
"""
import json
import sys

src, out_dir = sys.argv[1], sys.argv[2]
items = json.load(open(src, encoding="utf-8"))


def hira(s):
    # 読みはカタカナで入っている。アプリと同じくひらがなにして渡す（変換の中核がカタカナにする）
    return "".join(chr(ord(c) - 0x60) if "ァ" <= c <= "ヶ" else c for c in s)


def clean(s):
    return s.replace("\t", " ").replace("\n", "")


files = {name: open(f"{out_dir}/{name}.tsv", "w", encoding="utf-8")
         for name in ("ajimee", "ajimee_noctx", "ajimee_right", "ajimee_noright")}
with_right = 0
for it in items:
    reading = hira(it["input"])
    answer = it["expected_output"][0]
    exp = "/".join(clean(e) for e in it["expected_output"])
    left = clean(it.get("context_text") or "")
    orig = it.get("original_text") or ""
    # 右文脈：元の文の中で「左文脈＋正解」の後ろに続く部分
    start = orig.find(left + answer) if left else orig.find(answer)
    right = clean(orig[start + len(left) + len(answer):]) if start >= 0 else ""
    with_right += bool(right)
    note = str(it["index"])
    files["ajimee"].write(f"{reading}\t{exp}\t{left}\t{note}\n")
    files["ajimee_noctx"].write(f"{reading}\t{exp}\t\t{note}\n")
    files["ajimee_right"].write(f"{reading}\t{exp}\t{left}\t{note}\t{right}\n")
    files["ajimee_noright"].write(f"{reading}\t{exp}\t{left}\t{note}\t\n")
for f in files.values():
    f.close()
print("items", len(items), "with right context", with_right)
