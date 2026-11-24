"""評価用の文を、どの読み手の読みも見せずに Opus が一から読む形で作り直す（gold2/）。

前回の評価用の文（gold/gold.jsonl）は、DeepSeek（思考あり）と Sudachi が一致した文を、その読みを見せて Opus に
確かめさせていた。DeepSeek と Sudachi が同じように間違える文を見逃しやすく、DeepSeek を使う今の方式の正解率を
高く見積もるおそれがある。ここでは：
  1. 新しい文（KyTea・OpenJTalk が Sudachi と一致した文＝ DeepSeek に送る文から、作品を問わず一様に選ぶ）と
     前回の 460 文を混ぜ、読みを見せずに Opus に一から読ませる（blind-NN.jsonl → annot-NN.jsonl）
  2. Opus の読みと、基準の読み（新しい文は Sudachi、前回の文は前回の正解）が食い違った文を、どちらがどちらか
     伏せて別の Opus に裁定させる（judge-in-NN.jsonl → judge-NN.jsonl）
  3. 一致した文と裁定した文を合わせて gold2/gold.jsonl にする。前回の正解の誤りの数も出す

    python gold_blind.py sample [--n 1540] [--per-file 100] [--seed 7]
    python gold_blind.py merge [--per-file 50]
    python gold_blind.py finalize
    python gold_blind.py llm [--jobs 16]        DeepSeek（思考なし）の読みを gold2/llm.jsonl に（作ってあれば本番の読みを使う）

評価：python vote.py gold --gold-dir ../../data/aozora/gold2 --readers ipadic,kytea,openjtalk --llm ../../data/aozora/gold2/llm.jsonl
"""
import argparse
import glob
import json
import random
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import llm_api  # noqa: E402
from common import BATCHES, DATA, OUT, batch_ids  # noqa: E402

OLD = DATA / "gold"
G2 = DATA / "gold2"


def jl(path):
    return [json.loads(l) for l in open(path, encoding="utf-8")]


def write_jl(path, rows):
    tmp = path.with_suffix(path.suffix + ".tmp")
    with open(tmp, "w", encoding="utf-8") as f:
        for r in rows:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    tmp.replace(path)


def work_sentences(wid):
    """作品の文を (ID, 記録, 直前の文) で返す"""
    path = OUT / f"{wid}.jsonl"
    if not path.exists():
        return []
    out, prev = [], {}
    for l in open(path, encoding="utf-8"):
        x = json.loads(l)
        left = prev.get(x["p"], "")
        prev[x["p"]] = x["text"]
        out.append((f"{wid}:{x['p']}:{x['s']}", x, left[-40:]))
    return out


def votes_of(wid):
    path = OUT / f"{wid}.vote.jsonl"
    if not path.exists():
        return {}
    return {(d["p"], d["s"]): d["votes"] for d in jl(path)}


def item(sid, x, left):
    rec = {"id": sid, "left": left, "text": x["text"]}
    if x.get("ruby"):
        rec["ruby"] = [list(r) for r in x["ruby"]]  # [始め, 終わり, 読み, ほかの箇所から持ってきたか]
    return rec


def cmd_sample(a):
    G2.mkdir(parents=True, exist_ok=True)
    old_gold = {g["id"]: g for g in jl(OLD / "gold.jsonl")}
    old_sample = {s["id"]: s for s in jl(OLD / "sample-all.jsonl")}
    wids = [w for bf in sorted(BATCHES.glob("batch-*.txt")) for w in batch_ids(bf)]
    pool, cur = [], {}
    old_works = {sid.split(":")[0] for sid in old_gold}
    for wid in wids:
        v = votes_of(wid)
        for sid, x, left in work_sentences(wid):
            if wid in old_works and sid in old_gold:
                cur[sid] = (x, left)
            if sid in old_gold or not x["ok"]:
                continue
            vv = v.get((x["p"], x["s"]))
            if vv and vv.get("kytea") and vv.get("openjtalk"):
                pool.append((sid, x, left))
    print(f"pool (KyTea・OpenJTalk と一致した文): {len(pool)}")
    rnd = random.Random(a.seed)
    items = []
    for sid, x, left in rnd.sample(pool, a.n):
        items.append({**item(sid, x, left), "kind": "new", "ref": x["reading"]})
    changed = 0
    for sid, g in old_gold.items():
        x, left = cur.get(sid, (None, None))
        if x is not None and x["text"] == g["text"]:
            rec = item(sid, x, left)
        else:
            # 作り直しで文が変わった：前回の本文とルビをそのまま使う
            changed += 1
            s = old_sample.get(sid, {})
            rec = {"id": sid, "left": g.get("left", ""), "text": g["text"]}
            if s.get("ruby"):
                rec["ruby"] = [list(r) + [False] for r in s["ruby"]]
        items.append({**rec, "kind": "old", "ref": g["reading"], "old_source": g.get("source")})
    print(f"new {a.n}, old {len(old_gold)} (本文が変わっていた {changed})")
    rnd.shuffle(items)
    write_jl(G2 / "items.jsonl", items)
    # vote.py gold 用（ルビは、ほかの箇所から持ってきたかの印つき）
    write_jl(G2 / "sample-all.jsonl", [{k: it[k] for k in ("id", "left", "text", "ruby") if k in it} for it in items])
    # 読ませる側：作者がその箇所に付けたルビだけ見せる。今の読みは入れない
    for f in glob.glob(str(G2 / "blind-*.jsonl")):
        Path(f).unlink()
    for n, i in enumerate(range(0, len(items), a.per_file), 1):
        rows = []
        for it in items[i:i + a.per_file]:
            rec = {"id": it["id"], "left": it["left"], "text": it["text"]}
            rb = [r[:3] for r in it.get("ruby", []) if not (len(r) > 3 and r[3])]
            if rb:
                rec["ruby"] = rb
            rows.append(rec)
        write_jl(G2 / f"blind-{n:02d}.jsonl", rows)
    print(f"blind files: {n}")


def load_annot():
    annot = {}
    for f in sorted(glob.glob(str(G2 / "annot-*.jsonl"))):
        for r in jl(f):
            annot[r["id"]] = r["reading"]
    return annot


def cmd_merge(a):
    items = jl(G2 / "items.jsonl")
    annot = load_annot()
    missing = [it["id"] for it in items if it["id"] not in annot]
    if missing:
        print(f"読みがまだない文: {len(missing)}（annot-*.jsonl がそろってから）")
        return 1
    rnd = random.Random(11)
    dis, agree = [], 0
    for it in items:
        x = llm_api.clean(annot[it["id"]], it["text"])
        if x == it["ref"]:
            agree += 1
            continue
        # どちらが Opus の読みかを伏せる
        swap = rnd.random() < 0.5
        a_, b_ = (it["ref"], x) if swap else (x, it["ref"])
        rec = {"id": it["id"], "left": it["left"], "text": it["text"], "a": a_, "b": b_}
        rb = [r[:3] for r in it.get("ruby", []) if not (len(r) > 3 and r[3])]
        if rb:
            rec["ruby"] = rb
        dis.append((rec, "ref" if swap else "opus"))
    for f in glob.glob(str(G2 / "judge-in-*.jsonl")):
        Path(f).unlink()
    for n, i in enumerate(range(0, len(dis), a.per_file), 1):
        write_jl(G2 / f"judge-in-{n:02d}.jsonl", [r for r, _ in dis[i:i + a.per_file]])
    write_jl(G2 / "judge-map.jsonl", [{"id": r["id"], "a": who, "opus": llm_api.clean(annot[r["id"]], r["text"])}
                                       for r, who in dis])
    print(f"agree {agree}, disagree {len(dis)} -> judge-in files: {(len(dis) + a.per_file - 1) // a.per_file}")


def cmd_finalize(_):
    items = jl(G2 / "items.jsonl")
    annot = load_annot()
    judge = {}
    for f in sorted(glob.glob(str(G2 / "judge-[0-9]*.jsonl"))):
        for r in jl(f):
            judge[r["id"]] = r
    mp = {m["id"]: m for m in jl(G2 / "judge-map.jsonl")}
    carried_judge, cmap = {}, {}
    if (G2 / "carried-map.jsonl").exists():
        cmap = {m["id"]: m for m in jl(G2 / "carried-map.jsonl")}
        for f in sorted(glob.glob(str(G2 / "carried-judge*.jsonl"))):
            for r in jl(f):
                carried_judge[r["id"]] = r
    gold, stats = [], {}

    def count(kind, key):
        stats.setdefault(kind, {}).setdefault(key, 0)
        stats[kind][key] += 1

    for it in items:
        sid, kind = it["id"], it["kind"]
        x = llm_api.clean(annot[sid], it["text"])
        if sid not in mp:
            reading, source = x, "agree"
        elif sid not in judge:
            count(kind, "not_judged")
            continue
        else:
            j = judge[sid]
            reading = llm_api.clean(j.get("reading", ""), it["text"])
            pick = j.get("pick")
            # a・b のどちらが基準の読みだったかに直す
            if pick in ("a", "b"):
                source = "ref" if (pick == "a") == (mp[sid]["a"] == "ref") else "opus"
            elif pick == "both":
                # どちらの読みも文脈上自然：基準の読みを誤りとは数えない
                reading, source = it["ref"], "both"
            else:
                source = pick or "none"
        cj = carried_judge.get(sid)
        if cj is not None:
            # 持ち越しのルビ（同じ作品のほかの箇所で作者が付けたルビ）を見せて裁定し直した結果を使う
            cpick = cj.get("pick")
            if cpick in ("a", "b"):
                who = cmap[sid]["a"] if cpick == "a" else ("prev" if cmap[sid]["a"] == "ref" else "ref")
                reading, source = (it["ref"], "carried_ref") if who == "ref" else (cmap[sid]["prev"], "carried_prev")
            elif cpick == "both":
                reading, source = it["ref"], "carried_both"
                x = cmap[sid]["prev"]
            elif cpick == "new":
                reading, source = llm_api.clean(cj.get("reading", ""), it["text"]), "carried_new"
            else:
                reading, source = "", "carried_none"
        count(kind, source)
        if reading:
            gold.append({"id": sid, "left": it["left"], "text": it["text"], "reading": reading, "kind": kind,
                         "source": source, **({"old_source": it["old_source"]} if kind == "old" else {}),
                         # 厳しめに測るとき：どちらも自然とされた文は、基準でないほう（Opus の読み）を正解にする
                         **({"strict": x} if source in ("both", "carried_both") else {})})
    write_jl(G2 / "gold.jsonl", gold)
    # 厳しめの評価用（vote.py gold --gold-dir gold2/strict）
    (G2 / "strict").mkdir(exist_ok=True)
    write_jl(G2 / "strict" / "gold.jsonl", [{**g, "reading": g.get("strict", g["reading"])} for g in gold])
    (G2 / "strict" / "sample-all.jsonl").write_text((G2 / "sample-all.jsonl").read_text(encoding="utf-8"),
                                                    encoding="utf-8")
    print("gold", len(gold))
    for kind, st in stats.items():
        print(kind, dict(sorted(st.items())))
    # 前回の正解が、今回の正解と食い違った数
    old = [g for g in gold if g["kind"] == "old"]
    refs = {it["id"]: it["ref"] for it in items}
    bad = [g for g in old if g["reading"] != refs[g["id"]]]
    print(f"前回の正解のうち今回の正解と違うもの: {len(bad)}/{len(old)}")
    by = {}
    for g in bad:
        by[g["old_source"]] = by.get(g["old_source"], 0) + 1
    print("  前回の決め方ごと:", by)


def cmd_carried(_):
    """持ち越しのルビがある文で、今の正解が基準の読み（Sudachi）と違うものを、ルビの出どころを見せて裁定し直す
    （読ませた Opus にも裁定した Opus にも、持ち越しのルビは見せていなかったため）"""
    items = jl(G2 / "items.jsonl")
    gold = {g["id"]: g for g in jl(G2 / "gold.jsonl")}
    rnd = random.Random(13)
    rows, mp = [], []
    for it in items:
        car = [r for r in it.get("ruby", []) if len(r) > 3 and r[3]]
        g = gold.get(it["id"])
        if not car or not g or g["reading"] == it["ref"]:
            continue
        swap = rnd.random() < 0.5
        a_, b_ = (it["ref"], g["reading"]) if swap else (g["reading"], it["ref"])
        rec = {"id": it["id"], "left": it["left"], "text": it["text"], "a": a_, "b": b_,
               "carried": [{"表記": it["text"][s_:e_], "読み": r_} for s_, e_, r_, _c in car]}
        rb = [r[:3] for r in it.get("ruby", []) if not (len(r) > 3 and r[3])]
        if rb:
            rec["ruby"] = rb
        rows.append(rec)
        mp.append({"id": it["id"], "a": "ref" if swap else "prev", "prev": g["reading"]})
    write_jl(G2 / "carried-in.jsonl", rows)
    write_jl(G2 / "carried-map.jsonl", mp)
    print(f"carried-in: {len(rows)}")


def cmd_refresh(_):
    """作り直した作品（convert.py の VERSION が上がった）に合わせて、評価に使うルビ（sample-all.jsonl）を今の結果にそろえる。
    ルビが変わった文の DeepSeek の読み（llm.jsonl）は捨てる（llm で読み直す）。正解（gold.jsonl）は変えない"""
    rows = jl(G2 / "sample-all.jsonl")
    cur = {}
    for wid in {r["id"].split(":")[0] for r in rows}:
        for sid, x, _left in work_sentences(wid):
            cur[sid] = x
    changed = set()
    for r in rows:
        x = cur.get(r["id"])
        if x is None or x["text"] != r["text"]:
            continue
        new_ruby = [list(v) for v in x.get("ruby", [])]
        if new_ruby != r.get("ruby", []):
            changed.add(r["id"])
            if new_ruby:
                r["ruby"] = new_ruby
            else:
                r.pop("ruby", None)
    write_jl(G2 / "sample-all.jsonl", rows)
    if (G2 / "strict").exists():
        write_jl(G2 / "strict" / "sample-all.jsonl", rows)
    if (G2 / "llm.jsonl").exists():
        write_jl(G2 / "llm.jsonl", [r for r in jl(G2 / "llm.jsonl") if r["id"] not in changed])
    print(f"ruby changed: {len(changed)}")


def cmd_flags(_):
    """申告の段（flag_pass.py --gold → gold2/unsure.jsonl）で A を絞る条件ごとに、残る割合と正解率を出す。
    A は、今の out/ の読み（Sudachi）が KyTea・OpenJTalk・DeepSeek（gold2/llm.jsonl）と一致した文（新しい文だけ）"""
    items = jl(G2 / "items.jsonl")
    gold = {g["id"]: g for g in jl(G2 / "gold.jsonl")}
    strict = {g["id"]: g for g in jl(G2 / "strict" / "gold.jsonl")}
    llm = {r["id"]: r["reading"] for r in jl(G2 / "llm.jsonl")}
    uns = {r["id"]: r for r in jl(G2 / "unsure.jsonl")}
    cur = {}
    for wid in {it["id"].split(":")[0] for it in items}:
        for sid, x, _l in work_sentences(wid):
            cur[sid] = x
    rules = {"A（今）": lambda u, r: True, "申告なし": lambda u, r: not u["unsure"],
             "2回目の読みも一致": lambda u, r: u["reading"] == r,
             "両方": lambda u, r: not u["unsure"] and u["reading"] == r}
    rows = []
    for it in items:
        sid = it["id"]
        x = cur.get(sid)
        if it["kind"] != "new" or sid not in gold or sid not in uns or x is None or x["text"] != it["text"]:
            continue
        r = x["reading"]
        d = llm.get(sid)
        if d is None or llm_api.clean(d, it["text"]) != r:
            continue
        rows.append((sid, r, uns[sid]))
    print(f"A の文（申告の段まで読んだもの）: {len(rows)}")
    for name, rule in rules.items():
        kept = [(sid, r) for sid, r, u in rows if rule(u, r)]
        ok = sum(r == gold[sid]["reading"] for sid, r in kept)
        oks = sum(r == strict[sid]["reading"] for sid, r in kept)
        print(f"  {name:12s} 残る {len(kept)}（{100 * len(kept) / max(len(rows), 1):.0f}%）"
              f"  甘め {100 * ok / max(len(kept), 1):.2f}%（誤り {len(kept) - ok}）  厳しめ {100 * oks / max(len(kept), 1):.2f}%")
    print("「両方」でも残る誤り（甘め）:")
    for sid, r, u in rows:
        if rules["両方"](u, r) and r != gold[sid]["reading"]:
            print("   ", gold[sid]["text"][:40], "| 今:", r[:40], "| 正:", gold[sid]["reading"][:40])


def cmd_llm(a):
    """DeepSeek（思考なし、一から読む）の読み。本番で読んだ文（本文が同じもの）はその読みを、まだの文はここで読ませる"""
    import concurrent.futures
    from types import SimpleNamespace
    items = jl(G2 / "items.jsonl")
    prod = {}
    for wid in {it["id"].split(":")[0] for it in items}:
        p = OUT / f"{wid}.llm.jsonl"
        if p.exists():
            for l in open(p, encoding="utf-8"):
                try:
                    d = json.loads(l)
                except json.JSONDecodeError:
                    continue
                prod[f"{wid}:{d['p']}:{d['s']}"] = d
    have = {}
    dest = G2 / "llm.jsonl"
    if dest.exists():
        have = {r["id"]: r for r in jl(dest)}
    out, todo = {}, []
    for it in items:
        d = prod.get(it["id"])
        # 本文の欄がない行（本文を残すようにする前に読んだ行）も、export.py と同じく使う
        if d and d.get("text") in (None, it["text"]):
            out[it["id"]] = {"id": it["id"], "reading": d["reading"], "from": "production"}
        elif it["id"] in have and have[it["id"]].get("from") == "here":
            out[it["id"]] = have[it["id"]]
        else:
            todo.append(it)
    print(f"本番の読みを使う {sum(1 for r in out.values() if r['from'] == 'production')}, ここで読ませる {len(todo)}")
    args = SimpleNamespace(mode="blind", base_url="https://opencode.ai/inference/go/openai/v1", model=a.model)
    extra = {"thinking": {"type": "disabled"}}
    key = llm_api.api_key()
    # 本番と同じく、同じ作品の文をまとめて 20 文ずつ頼む
    todo.sort(key=lambda it: it["id"])
    chunks = [todo[i:i + 20] for i in range(0, len(todo), 20)]
    with concurrent.futures.ThreadPoolExecutor(a.jobs) as ex:
        for results, bad, _u in ex.map(lambda c: llm_api.run_chunk(args, key, extra, c), chunks):
            for r in results:
                out[r["id"]] = {"id": r["id"], "reading": r["reading"], "from": "here"}
    write_jl(dest, [out[it["id"]] for it in items if it["id"] in out])
    print(f"written {len(out)}/{len(items)}")


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("sample")
    s.add_argument("--n", type=int, default=1540)
    s.add_argument("--per-file", type=int, default=100)
    s.add_argument("--seed", type=int, default=7)
    m = sub.add_parser("merge")
    m.add_argument("--per-file", type=int, default=50)
    sub.add_parser("finalize")
    sub.add_parser("carried")
    sub.add_parser("refresh")
    sub.add_parser("flags")
    l_ = sub.add_parser("llm")
    l_.add_argument("--jobs", type=int, default=16)
    l_.add_argument("--model", default="deepseek-v4.1-flash")
    a = p.parse_args()
    return {"sample": cmd_sample, "merge": cmd_merge, "finalize": cmd_finalize, "carried": cmd_carried, "refresh": cmd_refresh, "flags": cmd_flags, "llm": cmd_llm}[a.cmd](a)


if __name__ == "__main__":
    sys.exit(main())
