"""漢字のかたまりの読みだけを言語モデルに答えさせ、かな・記号などは機械で埋めて文全体の読みを組み立てる。

文全体の読みを書かせると、かなや句読点を写すうちに字が抜けたり重なったり、ほかの文が混ざったりする。
漢字が続く部分（convert.is_kanji の字の並び。ルビの付いた字は除く）だけを番号つきで聞き、答えの数と形を検査する。
かな（カタカナはひらがなに）・ルビ・全角の英数字（半角に）・記号・空白は機械で埋める。

    python3 -I kanji_task.py gold-in [--per-file 100]   評価用の文（gold2/sample-all.jsonl）を gold2/kanji/in-NN.jsonl に
    python3 -I kanji_task.py gold-merge <読み手>         gold2/<読み手>/out-NN.txt を検査して組み立て、gold2/<読み手>.jsonl に
    python3 -I kanji_task.py template                    正解の読みが「機械で埋める部分＋漢字の読み」の形で書けるかを数える

答えの形（out-NN.txt）：1行に1文、「番号<TAB>読み1|読み2|…」（聞いた漢字のかたまりの順。ひらがなだけ）
"""
import json
import re
import sys
import unicodedata
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import convert  # noqa: E402
import llm_api  # noqa: E402
from gold_blind import G2, jl  # noqa: E402

KIN = G2 / "kanji"


def to_hira(c):
    return chr(ord(c) - 0x60) if "ァ" <= c <= "ヶ" else c


def mech(c):
    """漢字以外の1字を、打つときの字にする"""
    if "０" <= c <= "９" or "Ａ" <= c <= "Ｚ" or "ａ" <= c <= "ｚ":
        return unicodedata.normalize("NFKC", c)
    return to_hira(c)


def parts(text, ruby):
    """文を [("fix", 読み) | ("ask", 漢字のかたまり)] に分ける"""
    t = convert.expand_kana_repeat(text)
    rmap = {}
    for r in ruby or []:
        s, e, rd = r[0], r[1], r[2]
        rmap[s] = (e, "".join(to_hira(c) for c in rd))
    out, i = [], 0
    while i < len(t):
        if i in rmap:
            e, rd = rmap[i]
            out.append(("fix", rd))
            i = e
            continue
        if convert.is_kanji(t[i]):
            j = i
            while j < len(t) and convert.is_kanji(t[j]) and (j == i or j not in rmap):
                j += 1
            out.append(("ask", t[i:j]))
            i = j
            continue
        out.append(("fix", mech(t[i])))
        i += 1
    return out


def assemble(ps, answers, text):
    it = iter(answers)
    return llm_api.clean("".join(v if k == "fix" else next(it) for k, v in ps), text)


ANS_OK = re.compile(r"^[ぁ-ゖー]+$")


def check_answer(asks, answers):
    """答えの数と形。だめなら理由を返す"""
    if len(answers) != len(asks):
        return "count"
    for a, k in zip(answers, asks):
        if not ANS_OK.match(a):
            return "chars"
        if len(a) > 4 * len(k) + 3:
            return "too_long"
    return None


def cmd_gold_in(per_file=100):
    KIN.mkdir(parents=True, exist_ok=True)
    rows = jl(G2 / "sample-all.jsonl")
    todo, mech_only = [], 0
    for r in rows:
        ps = parts(r["text"], r.get("ruby"))
        asks = [v for k, v in ps if k == "ask"]
        if not asks:
            mech_only += 1
            continue
        todo.append((r, asks))
    for old in KIN.glob("in-*.jsonl"):
        old.unlink()
    n = 0
    for f in range(0, len(todo), per_file):
        with open(KIN / f"in-{f // per_file + 1:02d}.jsonl", "w", encoding="utf-8") as fh:
            for r, asks in todo[f:f + per_file]:
                n += 1
                o = {"n": n, "text": r["text"], "ask": asks}
                if r.get("left"):
                    o["left"] = r["left"]
                fh.write(json.dumps(o, ensure_ascii=False) + "\n")
    with open(KIN / "map.jsonl", "w", encoding="utf-8") as fh:
        for i, (r, _a) in enumerate(todo, 1):
            fh.write(json.dumps({"n": i, "id": r["id"]}, ensure_ascii=False) + "\n")
    print(f"聞く文 {len(todo)}（ファイル {(len(todo) + per_file - 1) // per_file}）、機械だけで埋まる文 {mech_only}")


def cmd_gold_merge(name):
    rows = {r["id"]: r for r in jl(G2 / "sample-all.jsonl")}
    nmap = {m["n"]: m["id"] for m in jl(KIN / "map.jsonl")}
    asked = {}
    for f in sorted(KIN.glob("in-*.jsonl")):
        for o in jl(f):
            asked[o["n"]] = o
    got, bad = {}, {}
    import collections
    why = collections.Counter()
    for f in sorted((G2 / name).glob("out-*.txt")):
        for line in open(f, encoding="utf-8"):
            line = line.strip()
            if not line:
                continue
            m = re.match(r"^(\d+)\t(.*)$", line)
            if not m or int(m.group(1)) not in asked:
                why["bad_line"] += 1
                continue
            n = int(m.group(1))
            if n in got:
                why["dup"] += 1
                continue
            ans = [a.strip() for a in m.group(2).split("|")]
            err = check_answer(asked[n]["ask"], ans)
            if err:
                if n not in bad:
                    why[err] += 1
                    bad[n] = (err, m.group(2))
                continue
            if bad.pop(n, None):  # 読み直し（out-retry*.txt）で通った
                why["fixed_by_retry"] += 1
            got[n] = ans
    missing = [n for n in asked if n not in got and n not in bad]
    why["missing"] += len(missing)
    out = []
    for rid, r in rows.items():
        ps = parts(r["text"], r.get("ruby"))
        if not any(k == "ask" for k, _ in ps):
            out.append({"id": rid, "reading": assemble(ps, [], r["text"]), "unsure": [], "mech": True})
    for n, ans in got.items():
        r = rows[nmap[n]]
        out.append({"id": r["id"], "reading": assemble(parts(r["text"], r.get("ruby")), ans, r["text"]), "unsure": []})
    with open(G2 / f"{name}.jsonl", "w", encoding="utf-8") as fh:
        for o in out:
            fh.write(json.dumps(o, ensure_ascii=False) + "\n")
    with open(G2 / name / "retry.jsonl", "w", encoding="utf-8") as fh:
        for n in sorted(set(bad) | set(missing)):
            fh.write(json.dumps(asked[n], ensure_ascii=False) + "\n")
    print(f"通った {len(got)}/{len(asked)}、外れた {dict(why)}")
    for n, (err, raw) in list(bad.items())[:12]:
        print(f"  {err}: {asked[n]['ask']} → {raw[:80]}")


def cmd_template():
    """正解の読みが、機械で埋めた部分をそのまま含む形かどうか（この形で正解を書けない文の数）"""
    gold = {g["id"]: g["reading"] for g in jl(G2 / "gold.jsonl")}
    ok = ng = 0
    for r in jl(G2 / "sample-all.jsonl"):
        ps = parts(r["text"], r.get("ruby"))
        pat = "".join(re.escape(llm_api.clean(v, r["text"])) if k == "fix" else "([ぁ-ゖー]+)" for k, v in ps)
        if re.fullmatch(pat, gold[r["id"]]):
            ok += 1
        else:
            ng += 1
            if ng <= 15:
                print("  書けない:", r["text"][:40], "|", gold[r["id"]][:40])
    print(f"書ける {ok}、書けない {ng}")


if __name__ == "__main__":
    cmd = sys.argv[1]
    if cmd == "gold-in":
        cmd_gold_in(int(sys.argv[3]) if len(sys.argv) > 3 else 100)
    elif cmd == "gold-merge":
        cmd_gold_merge(sys.argv[2])
    elif cmd == "template":
        cmd_template()
