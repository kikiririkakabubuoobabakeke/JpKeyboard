"""A の文（Sudachi・KyTea・OpenJTalk・DeepSeek の読みが一致した文）を、DeepSeek にもう一度一から読ませ、
「この文脈で読みに迷った語」を申告させる。申告のあった文は A から外す（export.py）。

    python flag_pass.py <組のファイル> [...] [--jobs 32] [--chunk 20]   本番：out/<作品ID>.flag.jsonl に書く
    python flag_pass.py --gold [--jobs 8]                              評価用の文：gold2/unsure.jsonl に書く

- 読みの段（llm_pass.py）の指示文に申告を足すと、読みそのものの正解率が下がった（評価用の714文で 82.8% → 76.2%）。
  そのため読みは今の指示文のまま決め、申告はこの別の段で取る
- 結果：1行1文 {"p", "s", "text", "reading", "unsure": [{"word", "alts"}]}。読ませた文は飛ばすので、止まっても続きから動かせる
- API キーは llm_api.py と同じ
"""
import argparse
import concurrent.futures
import json
import sys
import threading
import time
from pathlib import Path
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parent))
import llm_api  # noqa: E402
from common import DATA, OUT, batch_ids  # noqa: E402
from llm import RULES  # noqa: E402

BASE_URL = "https://opencode.ai/inference/go/openai/v1"
G2 = DATA / "gold2"
OUTPUT_UNSURE = """出力：入力と同じ順で、1行に1つ {"i": 番号, "reading": "読み", "unsure": [...]} という JSON だけを出力してください。
unsure には、この文脈で読みが1つに決まらない語や、自分の読みに自信がない語を {"word": "本文での表記", "alts": ["考えられる読み", ...]} で挙げてください
（alts の最初は reading で使った読み）。迷いがなければ空の配列 []。説明・前置き・コードブロックは書かないでください。"""


def read_jl(path):
    out = []
    if path.exists():
        for l in open(path, encoding="utf-8"):
            try:
                out.append(json.loads(l))
            except json.JSONDecodeError:
                continue  # 書いている途中で止めた行
    return out


def ask(a, key, recs):
    """20文ずつ頼み、{"id", "reading", "unsure"} の並びを返す。返ってこなかった文は入れない（次の周で読み直す）"""
    lines = []
    for i, r in enumerate(recs):
        item = {"i": i, "text": r["text"]}
        if r.get("left"):
            item["left"] = r["left"]
        if r.get("ruby"):
            item["ruby"] = [x[:3] for x in r["ruby"]]
        lines.append(json.dumps(item, ensure_ascii=False))
    try:
        text, _u = llm_api.chat(a.base_url, key, a.model, RULES + "\n" + OUTPUT_UNSURE, "\n".join(lines),
                                {"thinking": {"type": "disabled"}})
    except Exception as e:  # noqa: BLE001  1回の失敗で全体を止めない
        print(f"error: {type(e).__name__}: {e}"[:200], file=sys.stderr, flush=True)
        return []
    out = []
    for line in text.splitlines():
        line = line.strip()
        if not line.startswith("{"):
            continue
        try:
            o = json.loads(line)
        except json.JSONDecodeError:
            continue
        i = o.get("i")
        if isinstance(i, int) and 0 <= i < len(recs) and isinstance(o.get("reading"), str):
            uns = o.get("unsure") if isinstance(o.get("unsure"), list) else []
            out.append({"id": recs[i]["id"], "reading": llm_api.clean(o["reading"], recs[i]["text"]),
                        "unsure": [u for u in uns if isinstance(u, dict)]})
    return out


def a_candidates(wid, need):
    """A の文のうち、まだ申告を取っていない文"""
    src, vote, llm = OUT / f"{wid}.jsonl", OUT / f"{wid}.vote.jsonl", OUT / f"{wid}.llm.jsonl"
    if not (src.exists() and vote.exists() and llm.exists()):
        return []
    done = {(d["p"], d["s"]) for d in read_jl(OUT / f"{wid}.flag.jsonl")}
    votes = {(d["p"], d["s"]): d["votes"] for d in read_jl(vote)}
    ds = {(d["p"], d["s"]): d for d in read_jl(llm)}
    out, prev = [], {}
    for l in open(src, encoding="utf-8"):
        x = json.loads(l)
        key = (x["p"], x["s"])
        left = prev.get(x["p"], "")
        prev[x["p"]] = x["text"]
        if not x["ok"] or key in done:
            continue
        v, d = votes.get(key), ds.get(key)
        if not (v and all(v.get(n) for n in need) and d and d.get("text") in (None, x["text"])
                and d["reading"] == x["reading"]):
            continue
        out.append({"id": f"{wid}:{x['p']}:{x['s']}", "wid": wid, "p": x["p"], "s": x["s"], "text": x["text"],
                    "left": left[-40:], **({"ruby": x["ruby"]} if x.get("ruby") else {})})
    return out


def run(a, todo, write):
    key = llm_api.api_key()
    chunks = [todo[i:i + a.chunk] for i in range(0, len(todo), a.chunk)]
    t0, n = time.time(), 0
    with concurrent.futures.ThreadPoolExecutor(a.jobs) as ex:
        futs = {ex.submit(ask, a, key, c): c for c in chunks}
        for f in concurrent.futures.as_completed(futs):
            res = f.result()
            write(res, futs[f])
            n += len(futs[f])
            if n % 2000 < a.chunk or n == len(todo):
                el = time.time() - t0
                print(f"{n}/{len(todo)} {n / el:.1f} sent/s {el:.0f}s", flush=True)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("batches", nargs="*")
    p.add_argument("--gold", action="store_true", help="評価用の文（gold2/sample-all.jsonl）に申告を付ける")
    p.add_argument("--need", default="kytea,openjtalk")
    p.add_argument("--model", default="deepseek-v4.1-flash")
    p.add_argument("--jobs", type=int, default=32)
    p.add_argument("--chunk", type=int, default=20)
    a = p.parse_args()
    a.base_url = BASE_URL
    if a.gold:
        dest = G2 / "unsure.jsonl"
        done = {r["id"] for r in read_jl(dest)}
        todo = sorted((r for r in read_jl(G2 / "sample-all.jsonl") if r["id"] not in done), key=lambda r: r["id"])
        print(f"sentences to read: {len(todo)}", flush=True)
        lock = threading.Lock()

        def write(res, _chunk):
            with lock, open(dest, "a", encoding="utf-8") as f:
                for r in res:
                    f.write(json.dumps(r, ensure_ascii=False) + "\n")
        run(a, todo, write)
        return 0
    todo = []
    for bf in a.batches:
        for wid in batch_ids(bf):
            todo.extend(a_candidates(wid, a.need.split(",")))
    print(f"sentences to read: {len(todo)}", flush=True)
    locks, lock_all = {}, threading.Lock()

    def write(res, chunk):
        rec = {c["id"]: c for c in chunk}
        by = {}
        for r in res:
            c = rec[r["id"]]
            by.setdefault(c["wid"], []).append({"p": c["p"], "s": c["s"], "text": c["text"],
                                                "reading": r["reading"], "unsure": r["unsure"]})
        for wid, rows in by.items():
            with lock_all:
                lk = locks.setdefault(wid, threading.Lock())
            with lk, open(OUT / f"{wid}.flag.jsonl", "a", encoding="utf-8") as f:
                for row in rows:
                    f.write(json.dumps(row, ensure_ascii=False) + "\n")
    run(a, todo, write)
    return 0


if __name__ == "__main__":
    sys.exit(main())
