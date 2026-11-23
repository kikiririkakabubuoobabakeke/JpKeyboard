"""Claude（サブエージェント）が gold2/<読み手>/out-NN.jsonl に書いた読みを検査してまとめ、評価用の正解（gold2）と比べる。
入力（gold2/sonnet/in-NN.jsonl）は読み手で共通。読み手は sonnet・haiku など（出力のフォルダ名）

    python3 -I gold_claude.py merge <読み手>   out-NN.jsonl を検査して gold2/<読み手>.jsonl にまとめる
    python3 -I gold_claude.py eval <読み手>    読み手ごとの正解率と、絞り方ごとの残る割合・正解率
"""
import collections
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import llm_api  # noqa: E402
from gold_blind import G2, jl, votes_of, work_sentences  # noqa: E402
from llm import has_kanji  # noqa: E402

IN = G2 / "sonnet"  # 入力は読み手で共通
NAME = sys.argv[2] if len(sys.argv) > 2 else "sonnet"
R = NAME.capitalize()


def merge():
    merged, problems = {}, collections.Counter()
    for inp in sorted(IN.glob("in-*.jsonl")):
        out = G2 / NAME / inp.name.replace("in-", "out-")
        ins = jl(inp)
        if not out.exists():
            problems["missing_file"] += 1
            print("no output:", out.name)
            continue
        want = {r["id"]: r for r in ins}
        got, order = {}, []
        for l in open(out, encoding="utf-8"):
            l = l.strip()
            if not l:
                continue
            try:
                d = json.loads(l)
            except json.JSONDecodeError:
                problems["bad_json"] += 1
                continue
            if d.get("id") not in want:
                problems["unknown_id"] += 1
                continue
            if d["id"] in got:
                problems["dup_id"] += 1
                continue
            r = d.get("reading")
            if not isinstance(r, str) or not r:
                problems["no_reading"] += 1
                continue
            r = llm_api.clean(r, want[d["id"]]["text"])
            if has_kanji(r):
                problems["kanji_left"] += 1
                continue
            u = d.get("unsure") if isinstance(d.get("unsure"), list) else []
            got[d["id"]] = {"id": d["id"], "reading": r, "unsure": u}
            order.append(d["id"])
        miss = [i for i in want if i not in got]
        problems["missing_id"] += len(miss)
        if order != [i for i in want if i in got]:
            problems["order_changed_files"] += 1
        print(f"{out.name}: {len(got)}/{len(want)}" + (f" missing {len(miss)}" if miss else ""))
        merged.update(got)
    with open(G2 / f"{NAME}.jsonl", "w", encoding="utf-8") as f:
        for r in merged.values():
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    print("merged", len(merged), dict(problems))


def say(*a):
    print(*(str(x).replace("Sonnet", R) for x in a))


def pct(a, b):
    return f"{100 * a / b:.1f}%" if b else "-"


def evaluate():
    items = jl(G2 / "items.jsonl")
    gold = {g["id"]: g["reading"] for g in jl(G2 / "gold.jsonl")}
    strict = {g["id"]: g["reading"] for g in jl(G2 / "strict" / "gold.jsonl")}
    ds = {r["id"]: r["reading"] for r in jl(G2 / "llm.jsonl")}
    fl = {r["id"]: r for r in jl(G2 / "unsure.jsonl")}
    so = {r["id"]: r for r in jl(G2 / f"{NAME}.jsonl")}
    cur, votes = {}, {}
    for wid in {it["id"].split(":")[0] for it in items}:
        v = votes_of(wid)
        for sid, x, _l in work_sentences(wid):
            cur[sid] = x
            votes[sid] = v.get((x["p"], x["s"]))
    rows = []
    for it in items:
        sid = it["id"]
        x = cur.get(sid)
        if x is None or x["text"] != it["text"] or not x["ok"] or not votes.get(sid):
            continue
        v = votes[sid]
        bad = [n for n in ("kytea", "openjtalk") if not v.get(n)]
        d = ds.get(sid)
        f = fl.get(sid)
        s = so.get(sid, {"reading": None, "unsure": []})  # 返ってこなかった文は、一致しなかったものとして数える
        rows.append({
            "id": sid, "kind": it["kind"], "text": it["text"], "sud": x["reading"],
            "local": "agree" if not bad else "+".join(bad),
            "ds": None if d is None else llm_api.clean(d, it["text"]),
            "fl_r": None if f is None else llm_api.clean(f["reading"], it["text"]), "fl_u": None if f is None else f["unsure"],
            "so_r": s["reading"], "so_u": s["unsure"], "gold": gold[sid], "strict": strict.get(sid, gold[sid]),
        })
    say(f"比べられた文: {len(rows)}")

    say("\n## 読み手ごとの正解率（文全体が正解と同じ割合）")
    for name, key in [("Sudachi", "sud"), ("DeepSeek", "ds"), ("DeepSeek 2回目", "fl_r"), ("Sonnet low", "so_r")]:
        rs = [r for r in rows if r[key] is not None]
        ok = sum(r[key] == r["gold"] for r in rs)
        oks = sum(r[key] == r["strict"] for r in rs)
        say(f"  {name:14s} {len(rs)}文  甘め {pct(ok, len(rs))}  厳しめ {pct(oks, len(rs))}")

    def table(title, rs, rules):
        say(f"\n## {title}（{len(rs)}文）")
        base = len(rs)
        for name, rule in rules:
            kept = [r for r in rs if rule(r)]
            ok = sum(r["sud"] == r["gold"] for r in kept)
            oks = sum(r["sud"] == r["strict"] for r in kept)
            say(f"  {name:34s} 残る {len(kept):5d}（{pct(len(kept), base):>6s}）  甘め {pct(ok, len(kept)):>6s}（誤り {len(kept) - ok}）"
                  f"  厳しめ {pct(oks, len(kept)):>6s}")

    ds_ok = lambda r: r["ds"] == r["sud"]  # noqa: E731
    fl_ok = lambda r: r["fl_u"] is not None and not r["fl_u"] and r["fl_r"] == r["sud"]  # noqa: E731
    so_ok = lambda r: r["so_r"] == r["sud"]  # noqa: E731
    so_ok2 = lambda r: r["so_r"] == r["sud"] and not r["so_u"]  # noqa: E731

    new_b = [r for r in rows if r["kind"] == "new" and r["local"] == "agree"]
    table("新しい文（B：KyTea・OpenJTalk と一致）", new_b, [
        ("B（そのまま）", lambda r: True),
        ("＋DeepSeek（A）", ds_ok),
        ("＋DeepSeek＋申告の段（今の A）", lambda r: ds_ok(r) and fl_ok(r)),
        ("＋Sonnet", so_ok),
        ("＋Sonnet（迷いなし）", so_ok2),
        ("＋DeepSeek＋Sonnet", lambda r: ds_ok(r) and so_ok(r)),
        ("＋DeepSeek＋Sonnet（迷いなし）", lambda r: ds_ok(r) and so_ok2(r)),
        ("＋DeepSeek＋申告の段＋Sonnet（迷いなし）", lambda r: ds_ok(r) and fl_ok(r) and so_ok2(r)),
    ])
    table("DeepSeek と食い違った文（llm-disagree に当たる。新旧とも、手元の解析器とは一致）",
          [r for r in rows if r["local"] == "agree" and r["ds"] is not None and not ds_ok(r)], [
              ("そのまま", lambda r: True),
              ("Sonnet は Sudachi と一致", so_ok),
              ("Sonnet は Sudachi と一致（迷いなし）", so_ok2),
          ])
    for loc in ["kytea", "openjtalk", "kytea+openjtalk"]:
        table(f"手元の解析器と食い違った文：local-{loc}（前の460文から。数が少ない）",
              [r for r in rows if r["local"] == loc], [
                  ("そのまま", lambda r: True),
                  ("＋DeepSeek", ds_ok),
                  ("＋Sonnet", so_ok),
                  ("＋Sonnet（迷いなし）", so_ok2),
                  ("＋DeepSeek＋Sonnet", lambda r: ds_ok(r) and so_ok(r)),
                  ("＋DeepSeek＋Sonnet（迷いなし）", lambda r: ds_ok(r) and so_ok2(r)),
              ])

    say("\n## 今の A に残る誤りを Sonnet が拾えたか（甘め）")
    for r in new_b:
        if ds_ok(r) and fl_ok(r) and r["sud"] != r["gold"]:
            say(f"  {'拾えた' if not so_ok2(r) else '拾えず'}  {r['text'][:30]} | 今: {r['sud'][:30]} | 正: {r['gold'][:30]}"
                  f" | Sonnet: {r['so_r'][:30]} {r['so_u'] if r['so_u'] else ''}")
    say("\n## 「＋DeepSeek＋Sonnet（迷いなし）」でも残る誤り（新しい文・甘め）")
    for r in new_b:
        if ds_ok(r) and so_ok2(r) and r["sud"] != r["gold"]:
            say(f"  {r['text'][:40]} | 今: {r['sud'][:40]} | 正: {r['gold'][:40]}")
    un = sum(1 for r in rows if r["so_u"])
    say(f"\nSonnet が迷った語を挙げた文: {un}/{len(rows)}（{pct(un, len(rows))}）")


if __name__ == "__main__":
    {"merge": merge, "eval": evaluate}[sys.argv[1]]()
