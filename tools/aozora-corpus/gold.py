"""読みの正解つきの評価用の文（gold）を作る・使う。

    python gold.py sample [--per-batch 50]      各組の使える文から選び、gold/sample-NN.jsonl に書く（今の読みは入れない）
    python gold.py merge                        gold/annot-NN.jsonl（読みを付けた結果）と今の読みを比べ、
                                                食い違った文を gold/disagree-NN.jsonl に書く（裁定に回す）
    python gold.py finalize                     裁定の結果（gold/judge-NN.jsonl）を合わせて gold/gold.jsonl にする
    python gold.py eval [--out-dir DIR]         gold.jsonl の正解と、out/（または DIR）の今の読みを比べて正解率を出す
    python gold.py build --annot FILE           言語モデルが一から付けた読み（FILE）と今の読みが同じ文はそれを正解にし、
                                                違う文は別の強いモデル（--judge-model）に裁定させて gold/gold.jsonl を作る
    python gold.py score FILE                   読みのファイル（{"id","reading"} の JSONL）の正解率を gold.jsonl で測る

文の ID は「作品ID:段落:文」。
"""
import argparse
import glob
import json
import random
import sys

from common import BATCHES, DATA, OUT, batch_ids

GOLD = DATA / "gold"


def load_sentences(out_dir, wid):
    path = out_dir / f"{wid}.jsonl"
    return [json.loads(l) for l in open(path, encoding="utf-8")] if path.exists() else []


def sentence_id(wid, x):
    return f"{wid}:{x['p']}:{x['s']}"


def cmd_sample(a):
    GOLD.mkdir(parents=True, exist_ok=True)
    for bf in sorted(BATCHES.glob("batch-*.txt")):
        n = int(bf.stem.split("-")[1])
        ids = batch_ids(bf)
        if not all((OUT / f"{w}.meta.json").exists() for w in ids):
            continue
        rnd = random.Random(2000 + n)
        pool = []
        for wid in ids:
            xs = load_sentences(OUT, wid)
            for i, x in enumerate(xs):
                if x["ok"] and 8 <= len(x["text"]) <= 120:
                    prev = xs[i - 1]["text"] if i > 0 and xs[i - 1]["p"] == x["p"] else ""
                    pool.append((wid, x, prev))
        picks = rnd.sample(pool, min(a.per_batch, len(pool)))
        with open(GOLD / f"sample-{n:02d}.jsonl", "w", encoding="utf-8") as f:
            for wid, x, prev in picks:
                rec = {"id": sentence_id(wid, x), "left": prev[-40:], "text": x["text"]}
                if x.get("ruby"):
                    rec["ruby"] = [[s, e, r] for s, e, r, _ in x["ruby"]]
                f.write(json.dumps(rec, ensure_ascii=False) + "\n")
        print(f"sample-{n:02d}: {len(picks)}")


def current_readings(out_dir, ids):
    by_work = {}
    for sid in ids:
        by_work.setdefault(sid.split(":")[0], []).append(sid)
    out = {}
    for wid, sids in by_work.items():
        xs = {sentence_id(wid, x): x for x in load_sentences(out_dir, wid)}
        for sid in sids:
            if sid in xs:
                out[sid] = xs[sid]["reading"]
    return out


def cmd_merge(_):
    for path in sorted(GOLD.glob("annot-*.jsonl")):
        n = path.stem.split("-")[1]
        sample = {json.loads(l)["id"]: json.loads(l) for l in open(GOLD / f"sample-{n}.jsonl", encoding="utf-8")}
        annot = {json.loads(l)["id"]: json.loads(l)["reading"] for l in open(path, encoding="utf-8")}
        cur = current_readings(OUT, list(sample))
        dis = []
        for sid, rec in sample.items():
            if sid in annot and annot[sid] != cur.get(sid):
                dis.append({**rec, "a": annot[sid], "b": cur.get(sid, "")})
        with open(GOLD / f"disagree-{n}.jsonl", "w", encoding="utf-8") as f:
            for d in dis:
                f.write(json.dumps(d, ensure_ascii=False) + "\n")
        print(f"{n}: sampled {len(sample)}, annotated {len(annot)}, disagree {len(dis)}")


def cmd_finalize(_):
    gold = []
    for path in sorted(GOLD.glob("sample-*.jsonl")):
        n = path.stem.split("-")[1]
        sample = [json.loads(l) for l in open(path, encoding="utf-8")]
        annot_path = GOLD / f"annot-{n}.jsonl"
        if not annot_path.exists():
            continue
        annot = {json.loads(l)["id"]: json.loads(l)["reading"] for l in open(annot_path, encoding="utf-8")}
        judge = {}
        jp = GOLD / f"judge-{n}.jsonl"
        if jp.exists():
            for l in open(jp, encoding="utf-8"):
                j = json.loads(l)
                judge[j["id"]] = j["reading"]
        for rec in sample:
            sid = rec["id"]
            if sid not in annot:
                continue
            reading = judge.get(sid, annot[sid])
            if reading:  # 裁定で「正解を決められない」（空）とした文は使わない
                gold.append({"id": sid, "left": rec.get("left", ""), "text": rec["text"], "reading": reading})
    with open(GOLD / "gold.jsonl", "w", encoding="utf-8") as f:
        for g in gold:
            f.write(json.dumps(g, ensure_ascii=False) + "\n")
    print("gold", len(gold))


def cmd_eval(a):
    from pathlib import Path
    out_dir = Path(a.out_dir) if a.out_dir else OUT
    gold = [json.loads(l) for l in open(GOLD / "gold.jsonl", encoding="utf-8")]
    cur = current_readings(out_dir, [g["id"] for g in gold])
    ok = 0
    wrong = []
    for g in gold:
        r = cur.get(g["id"], "")
        if r == g["reading"]:
            ok += 1
        else:
            wrong.append((g, r))
    print(f"sentences {len(gold)}  correct {ok}  ({100 * ok / len(gold):.1f}%)")
    if a.show:
        for g, r in wrong[: a.show]:
            print(f"- {g['text']}\n  gold {g['reading']}\n  now  {r}")


JUDGE_NOTE = """各行には本文（text）と、読みの候補 a・b があります。規則に従って正しい読みを決め、a か b が正しければその読みを、
どちらも誤りなら正しい読みを書いてください。
出力：入力と同じ順で、1行に1つ {"i": 番号, "reading": "正しい読み"} という JSON だけ。説明は書かない。"""


def cmd_build(a):
    import concurrent.futures
    sys.path.insert(0, str(__import__("pathlib").Path(__file__).resolve().parent))
    import llm_api
    from llm import RULES, has_kanji, parse
    sample = {}
    for path in sorted(GOLD.glob("sample-[0-9]*.jsonl")):
        for l in open(path, encoding="utf-8"):
            r = json.loads(l)
            sample[r["id"]] = r
    annot = {json.loads(l)["id"]: json.loads(l)["reading"] for l in open(a.annot, encoding="utf-8")}
    cur = current_readings(OUT, list(sample))
    agree, dis = {}, []
    for sid, rec in sample.items():
        x, y = annot.get(sid), cur.get(sid)
        if x is None or y is None:
            continue
        x = llm_api.clean(x, rec["text"])
        if x == y:
            agree[sid] = x
        else:
            dis.append({**rec, "a": x, "b": y})
    print(f"agree {len(agree)}  disagree {len(dis)}", flush=True)
    key = llm_api.api_key()
    judged = {}

    def run(chunk):
        lines = []
        for i, r in enumerate(chunk):
            item = {"i": i, "text": r["text"], "a": r["a"], "b": r["b"]}
            if r.get("left"):
                item["left"] = r["left"]
            if r.get("ruby"):
                item["ruby"] = r["ruby"]
            lines.append(json.dumps(item, ensure_ascii=False))
        for _ in range(3):
            try:
                text, _u = llm_api.chat(a.base_url, key, a.judge_model, RULES + "\n" + JUDGE_NOTE, "\n".join(lines), {})
            except Exception as e:  # noqa: BLE001
                print("error", e, file=sys.stderr)
                continue
            got = parse(text, len(chunk))
            out = {}
            for i, r in enumerate(chunk):
                g = got.get(i)
                if g is not None:
                    g = llm_api.clean(g, r["text"])
                    if not has_kanji(g):
                        out[r["id"]] = g
            if len(out) == len(chunk):
                return out
        return out

    chunks = [dis[i:i + 10] for i in range(0, len(dis), 10)]
    with concurrent.futures.ThreadPoolExecutor(16) as ex:
        for out in ex.map(run, chunks):
            judged.update(out)
    # gold.jsonl（人が確かめた正解）を上書きしないよう、別のファイルに書く
    with open(GOLD / "gold-auto.jsonl", "w", encoding="utf-8") as f:
        for sid, rec in sample.items():
            if sid in agree:
                reading, src = agree[sid], "agree"
            elif sid in judged and judged[sid]:
                d = next(x for x in dis if x["id"] == sid)
                reading = judged[sid]
                src = "judge_a" if reading == d["a"] else "judge_b" if reading == d["b"] else "judge_new"
            else:
                continue
            f.write(json.dumps({"id": sid, "left": rec.get("left", ""), "text": rec["text"], "reading": reading,
                                "source": src}, ensure_ascii=False) + "\n")
    import collections
    c = collections.Counter(json.loads(l)["source"] for l in open(GOLD / "gold-auto.jsonl", encoding="utf-8"))
    print("gold-auto", sum(c.values()), dict(c))


def cmd_score(a):
    gold = {json.loads(l)["id"]: json.loads(l) for l in open(GOLD / "gold.jsonl", encoding="utf-8")}
    got = {json.loads(l)["id"]: json.loads(l)["reading"] for l in open(a.file, encoding="utf-8")}
    n = sum(1 for k in gold if k in got)
    ok = sum(1 for k in gold if got.get(k) == gold[k]["reading"])
    print(f"{a.file}: scored {n}  correct {ok}  ({100 * ok / max(n, 1):.1f}%)")


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("sample")
    s.add_argument("--per-batch", type=int, default=50)
    sub.add_parser("merge")
    sub.add_parser("finalize")
    e = sub.add_parser("eval")
    e.add_argument("--out-dir")
    e.add_argument("--show", type=int, default=0)
    b = sub.add_parser("build")
    b.add_argument("--annot", required=True)
    b.add_argument("--base-url", default="https://opencode.ai/inference/go/openai/v1")
    b.add_argument("--judge-model", default="deepseek-v4.1-flash")
    sc = sub.add_parser("score")
    sc.add_argument("file")
    a = p.parse_args()
    {"sample": cmd_sample, "merge": cmd_merge, "finalize": cmd_finalize, "eval": cmd_eval, "build": cmd_build,
     "score": cmd_score}[a.cmd](a)


if __name__ == "__main__":
    sys.exit(main())
