"""zenz-v2.5-dataset（CC BY-SA 4.0 / ODC-BY）から、ファイル内のばらばらの位置の一部だけを取り出す。"""
import json, random, sys
import requests
from huggingface_hub import hf_hub_url

def sample(fname, size, n_chunks, chunk, seed):
    url = hf_hub_url("Miwa-Keita/zenz-v2.5-dataset", fname, repo_type="dataset")
    rng = random.Random(seed)
    out = []
    for k in range(n_chunks):
        start = rng.randrange(0, size - chunk)
        r = requests.get(url, headers={"Range": f"bytes={start}-{start + chunk - 1}"}, timeout=120)
        r.raise_for_status()
        lines = r.content.split(b"\n")[1:-1]  # 途中で切れた最初と最後の行は捨てる
        for l in lines:
            try:
                out.append(json.loads(l))
            except Exception:
                pass
        print(fname, k, len(out), file=sys.stderr, flush=True)
    return out

rows = sample("train_llm-jp-corpus-v3.jsonl", 32384375603, 40, 2_000_000, 1) + \
       sample("train_wikipedia.jsonl", 4131415181, 10, 2_000_000, 2)
with open("raw.jsonl", "w", encoding="utf-8") as f:
    for r in rows:
        f.write(json.dumps(r, ensure_ascii=False) + "\n")
print(len(rows))
