"""組の結果から、確かめるための文を選んで出す（サブエージェントが読みを点検するのに使う）。

    python sample.py data/aozora/batches/batch-0001.txt [--n 60] [--seed 1]

使える文（ok）から n 個（ルビのない文・ルビのある文・ルビを引き継いだかルビの外を別に読んだ文を同じくらいずつ）と、
使えない文（ok でない）から10個を、作品ID・本文・読み・flags の順に出す。
"""
import argparse
import json
import random

from common import OUT, batch_ids


def main():
    p = argparse.ArgumentParser()
    p.add_argument("batch")
    p.add_argument("--n", type=int, default=60)
    p.add_argument("--seed", type=int, default=1)
    a = p.parse_args()
    rnd = random.Random(a.seed)
    plain, ruby, carried, bad = [], [], [], []
    for wid in batch_ids(a.batch):
        path = OUT / f"{wid}.jsonl"
        if not path.exists():
            continue
        for line in open(path, encoding="utf-8"):
            x = json.loads(line)
            x["work_id"] = wid
            f = set(x["flags"])
            if not x["ok"]:
                bad.append(x)
            elif f & {"ruby_carry", "ruby_split"}:
                carried.append(x)
            elif "ruby" in f:
                ruby.append(x)
            elif "nojp" not in f:
                plain.append(x)
    k = a.n // 3
    picks = (rnd.sample(plain, min(k, len(plain))) + rnd.sample(ruby, min(k, len(ruby)))
             + rnd.sample(carried, min(a.n - 2 * k, len(carried))))
    print(f"# ok: plain={len(plain)} ruby={len(ruby)} carried_or_split={len(carried)}  not ok={len(bad)}")
    for i, x in enumerate(picks, 1):
        print(f"{i}\t{x['work_id']}\t{x['text']}\t{x['reading']}\t{','.join(x['flags'])}")
    print("# not ok")
    for x in rnd.sample(bad, min(10, len(bad))):
        print(f"-\t{x['work_id']}\t{x['text']}\t{x['reading']}\t{','.join(x['flags'])}")


if __name__ == "__main__":
    main()
