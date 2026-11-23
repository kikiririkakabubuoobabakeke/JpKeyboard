"""手元の解析器で読みが一致した文を、言語モデル（初期値 OpenCode Go の DeepSeek V4.1 Flash、思考なし）にも一から読ませる。

    python llm_pass.py <組のファイル> [...] [--need kytea,openjtalk] [--jobs 64] [--chunk 20] [--limit N]

- 対象：規則で外されなかった文（ok）のうち、out/<作品ID>.vote.jsonl で --need の解析器がすべて Sudachi と一致した文
- 結果：out/<作品ID>.llm.jsonl（1行1文：{"p", "s", "text", "reading"}）。すでに読ませた文は飛ばすので、止まっても続きから動かせる
- API キーは llm_api.py と同じ（環境変数 LLM_API_KEY か ~/.config/aozora-corpus/api_key）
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
from common import OUT, batch_ids  # noqa: E402

BASE_URL = "https://opencode.ai/inference/go/openai/v1"


def candidates(wid, need):
    src, vote = OUT / f"{wid}.jsonl", OUT / f"{wid}.vote.jsonl"
    if not src.exists() or not vote.exists():
        return []
    done = set()
    llm = OUT / f"{wid}.llm.jsonl"
    if llm.exists():
        for l in open(llm, encoding="utf-8"):
            try:
                d = json.loads(l)
            except json.JSONDecodeError:
                continue  # 書いている途中で止めた行。読み直す
            done.add((d["p"], d["s"]))
    votes = {}
    for l in open(vote, encoding="utf-8"):
        d = json.loads(l)
        votes[(d["p"], d["s"])] = d["votes"]
    out, prev = [], {}
    for l in open(src, encoding="utf-8"):
        x = json.loads(l)
        key = (x["p"], x["s"])
        left = prev.get(x["p"], "")
        prev[x["p"]] = x["text"]
        if not x["ok"] or key in done:
            continue
        v = votes.get(key)
        if v and all(v.get(n) for n in need):
            out.append({"id": f"{wid}:{x['p']}:{x['s']}", "wid": wid, "p": x["p"], "s": x["s"], "text": x["text"],
                        "left": left[-40:], **({"ruby": x["ruby"]} if x.get("ruby") else {})})
    return out


def main():
    p = argparse.ArgumentParser()
    p.add_argument("batches", nargs="+")
    p.add_argument("--need", default="kytea,openjtalk")
    p.add_argument("--model", default="deepseek-v4.1-flash")
    p.add_argument("--jobs", type=int, default=64)
    p.add_argument("--chunk", type=int, default=20)
    p.add_argument("--limit", type=int, default=0, help="試しに読ませる文の数の上限")
    a = p.parse_args()
    need = a.need.split(",")
    todo = []
    for bf in a.batches:
        for wid in batch_ids(bf):
            todo.extend(candidates(wid, need))
            if a.limit and len(todo) >= a.limit:
                break
    if a.limit:
        todo = todo[: a.limit]
    print(f"sentences to read: {len(todo)}", flush=True)
    key = llm_api.api_key()
    args = SimpleNamespace(mode="blind", base_url=BASE_URL, model=a.model)
    extra = {"thinking": {"type": "disabled"}}
    # 作品ごとにまとめて頼む（同じ作品の文は文脈が近い）。結果は作品ごとのファイルに足していく
    chunks = [todo[i:i + a.chunk] for i in range(0, len(todo), a.chunk)]
    locks = {}
    lock_all = threading.Lock()
    t0, done_n, failed, tokens = time.time(), 0, 0, {"prompt": 0, "completion": 0}

    def write(results, chunk):
        by = {}
        rec = {c["id"]: c for c in chunk}
        for r in results:
            c = rec[r["id"]]
            # 本文も残す（convert.py で作り直して文が変わったときに、古い読みを使わないため）
            by.setdefault(c["wid"], []).append({"p": c["p"], "s": c["s"], "text": c["text"],
                                                "reading": llm_api.clean(r["reading"], c["text"])})
        for wid, rows in by.items():
            with lock_all:
                lk = locks.setdefault(wid, threading.Lock())
            with lk, open(OUT / f"{wid}.llm.jsonl", "a", encoding="utf-8") as f:
                for row in rows:
                    f.write(json.dumps(row, ensure_ascii=False) + "\n")

    with concurrent.futures.ThreadPoolExecutor(a.jobs) as ex:
        futs = {ex.submit(llm_api.run_chunk, args, key, extra, c): c for c in chunks}
        for f in concurrent.futures.as_completed(futs):
            chunk = futs[f]
            results, bad, u = f.result()
            write(results, chunk)
            done_n += len(chunk)
            failed += bad
            for k in tokens:
                tokens[k] += u[k]
            if done_n % 2000 < a.chunk or done_n == len(todo):
                el = time.time() - t0
                print(f"{done_n}/{len(todo)} failed={failed} {done_n / el:.1f} sent/s tokens={tokens} {el:.0f}s", flush=True)


if __name__ == "__main__":
    sys.exit(main())
