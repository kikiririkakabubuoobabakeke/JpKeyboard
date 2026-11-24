"""文全体の読みを「番号<TAB>読み」の行で書かせ、かな・記号など機械で決まる部分が写せているか（形）を検査する。

形は kanji_task.parts で作る：漢字のかたまりの部分だけ自由（ひらがな1字以上）、ほかは機械で埋めた字のまま。
形に合わない読み（字の抜け・重なり、英字の混入、ほかの文の付け足しなど）は外し、retry.jsonl に書いて読み直させる。
漢字のない文は聞かずに機械で埋める。

    python3 -I read_task.py gold-in [--per-file 100]   評価用の文を gold2/line/in-NN.jsonl に
    python3 -I read_task.py gold-merge <読み手>         gold2/<読み手>/out-*.txt を検査して gold2/<読み手>.jsonl と retry.jsonl に
"""
import collections
import json
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import llm_api  # noqa: E402
from gold_blind import G2, jl  # noqa: E402
from kanji_task import parts  # noqa: E402

LIN = G2 / "line"


def shape(text, ruby):
    """読みが合うべき形（正規表現）。漢字がなければ None と、機械で埋めた読み"""
    ps = parts(text, ruby)
    if not any(k == "ask" for k, _ in ps):
        return None, llm_api.clean("".join(v for _k, v in ps), text)
    pat = "".join(re.escape(llm_api.clean(v, text)) if k == "fix" else "[ぁ-ゖー]+" for k, v in ps)
    return re.compile(pat), None


def cmd_gold_in(per_file=100):
    LIN.mkdir(parents=True, exist_ok=True)
    for old in LIN.glob("in-*.jsonl"):
        old.unlink()
    todo = [r for r in jl(G2 / "sample-all.jsonl") if shape(r["text"], r.get("ruby"))[0] is not None]
    with open(LIN / "map.jsonl", "w", encoding="utf-8") as fm:
        for f in range(0, len(todo), per_file):
            with open(LIN / f"in-{f // per_file + 1:02d}.jsonl", "w", encoding="utf-8") as fh:
                for k, r in enumerate(todo[f:f + per_file], f + 1):
                    o = {"n": k, "text": r["text"]}
                    if r.get("left"):
                        o["left"] = r["left"]
                    if r.get("ruby"):
                        o["ruby"] = [{"at": s, "base": r["text"][s:e], "reading": rd} for s, e, rd, *_ in r["ruby"]]
                    fh.write(json.dumps(o, ensure_ascii=False) + "\n")
                    fm.write(json.dumps({"n": k, "id": r["id"]}, ensure_ascii=False) + "\n")
    print(f"聞く文 {len(todo)}（ファイル {(len(todo) + per_file - 1) // per_file}）")


def cmd_gold_merge(name):
    rows = {r["id"]: r for r in jl(G2 / "sample-all.jsonl")}
    nmap = {m["n"]: m["id"] for m in jl(LIN / "map.jsonl")}
    asked = {}
    for f in sorted(LIN.glob("in-*.jsonl")):
        for o in jl(f):
            asked[o["n"]] = o
    got, bad, why = {}, {}, collections.Counter()
    files = sorted((G2 / name).glob("out-*.txt"), key=lambda p: ("retry" in p.name, p.name))  # 読み直しは後で
    for f in files:
        for line in open(f, encoding="utf-8"):
            m = re.match(r"^(\d+)\t(.+)$", line.rstrip("\n"))
            if not m or int(m.group(1)) not in asked:
                if line.strip():
                    why["bad_line"] += 1
                continue
            n = int(m.group(1))
            if n in got:
                continue
            r = rows[nmap[n]]
            reading = llm_api.clean(m.group(2).strip(), r["text"])
            pat, _ = shape(r["text"], r.get("ruby"))
            if not pat.fullmatch(reading):
                if n not in bad:
                    why["shape"] += 1
                    bad[n] = reading
                continue
            if bad.pop(n, None) is not None:
                why["fixed_by_retry"] += 1
            got[n] = reading
    missing = [n for n in asked if n not in got and n not in bad]
    why["missing"] += len(missing)
    out = []
    for rid, r in rows.items():
        pat, mech = shape(r["text"], r.get("ruby"))
        if pat is None:
            out.append({"id": rid, "reading": mech, "unsure": [], "mech": True})
    for n, reading in got.items():
        out.append({"id": nmap[n], "reading": reading, "unsure": []})
    with open(G2 / f"{name}.jsonl", "w", encoding="utf-8") as fh:
        for o in out:
            fh.write(json.dumps(o, ensure_ascii=False) + "\n")
    retry = sorted(set(bad) | set(missing))
    with open(G2 / name / "retry.jsonl", "w", encoding="utf-8") as fh:
        for n in retry:
            fh.write(json.dumps(asked[n], ensure_ascii=False) + "\n")
    print(f"通った {len(got)}/{len(asked)}、読み直し {len(retry)}、{dict(why)}")
    for n in list(bad)[:10]:
        print(f"  形が崩れた: {asked[n]['text'][:30]} → {bad[n][:40]}")


if __name__ == "__main__":
    if sys.argv[1] == "gold-in":
        cmd_gold_in(int(sys.argv[3]) if len(sys.argv) > 3 else 100)
    elif sys.argv[1] == "gold-merge":
        cmd_gold_merge(sys.argv[2])
