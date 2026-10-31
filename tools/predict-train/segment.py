"""変換結果を Sudachi で語に区切り、読み（カタカナ）の上での語の切れ目を求める。
読みを Sudachi の読みでつないだものが、データの読みと一致した文だけを使う。

単位：Sudachi の B 単位を基本に、動詞・形容詞に続く助動詞と接続助詞「て/で」、接尾辞は前の語にくっつける
（「送っ｜て」→「送って」、「料理｜人」→ B 単位でまとまっていればそのまま）。助詞は独立させる（「背景｜に」）。
"""
import json, sys
from sudachipy import dictionary, tokenizer

tk = dictionary.Dictionary(dict="core").create()
MODE = tokenizer.Tokenizer.SplitMode.B


def hira2kata(s):
    return "".join(chr(ord(c) + 0x60) if "ぁ" <= c <= "ゖ" else c for c in s)


def units(text):
    """[(読み, 表記, 先頭の語の品詞)] の単位の並び。読みが取れなければ None"""
    out = []
    prev_pos = None
    for m in tk.tokenize(text, MODE):
        pos = m.part_of_speech()
        surf = m.surface()
        rd = m.reading_form()
        if pos[0] == "補助記号" or pos[0] == "空白":
            rd = surf  # 記号は読みでも同じ文字のまま
        if not rd:
            return None
        rd = hira2kata(rd)
        # 動詞・形容詞の活用（来た・送って・食べたい）と接尾辞はくっつける。名詞などの後ろの「です・だ」は別の語にする
        # （「楽しみ｜です」。単語だけ打ったときに「です」まで付け足す癖を付けないため）
        head = out[-1][2] if out else None
        attach = (
            pos[0] == "接尾辞"
            or (pos[0] == "助動詞" and head in ("動詞", "形容詞"))
            or (pos[0] == "助詞" and pos[1] == "接続助詞" and surf in ("て", "で") and head in ("動詞", "形容詞"))
        )
        if attach and out:
            r, s, p = out[-1]
            out[-1] = (r + rd, s + surf, p)
        else:
            out.append((rd, surf, pos[0]))
        prev_pos = pos[0]
    return out


def main():
    src, dst, limit = sys.argv[1], sys.argv[2], int(sys.argv[3])
    n = ok = 0
    with open(src, encoding="utf-8") as f, open(dst, "w", encoding="utf-8") as out:
        for line in f:
            if n >= limit:
                break
            r = json.loads(line)
            n += 1
            u = units(r["output"])
            if not u or "".join(x for x, _, _ in u) != r["input"]:
                continue
            ok += 1
            out.write(json.dumps({"left": r.get("left_context") or "", "units": u}, ensure_ascii=False) + "\n")
    print(f"{ok}/{n} 一致", file=sys.stderr)


if __name__ == "__main__":
    main()
