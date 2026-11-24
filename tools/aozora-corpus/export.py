"""読みの確かめ方の段階ごとに、学習用の文を書き出す。

    python export.py [--need kytea,openjtalk] [--no-flag-reading]

data/aozora/dataset/ に書く（1行1文：{"id", "left", "text", "reading"}。left は同じ段落の直前の文の末尾40字）：
- aozora-A.jsonl：確かめ終えた文。Sudachi の読みが、手元の解析器（--need）と DeepSeek（out/*.llm.jsonl）のすべてと一致し、
  申告の段（out/*.flag.jsonl。flag_pass.py）でも迷った語がなく、そこでの読みも一致した文
- aozora-B.jsonl：手元の解析器とは一致したが、まだ確かめ終えていない文（DeepSeek か申告の段が済んでいない）
DeepSeek と食い違った文・迷った語を申告された文・申告の段の読みと食い違った文は、どちらにも入れない。
正解率は README の「読みの確かめ方」を参照。台帳で done の作品だけを使う（removed の作品は使わない）。

切り捨てた文は、切り捨て方ごとに data/aozora/dataset/rejected/ に書く（同じ形に、理由を調べるための欄を足す）：
- rule-<しるし>.jsonl：規則で外した文（ok が false）。しるしは RULE_ORDER の順で最初に当たったもの。flags に全部のしるし
  （rule-empty.jsonl は、しるしはないが読みが空の文）
- local-<食い違った解析器>.jsonl：手元の解析器と食い違った文（local-kytea・local-openjtalk・local-kytea+openjtalk）。votes つき。
  local-no-vote.jsonl は比べた結果がない文
- llm-disagree.jsonl：DeepSeek と食い違った文。llm_reading に DeepSeek の読み
- flagged.jsonl：申告の段で迷った語を申告された文。unsure に申告、flag_reading にそこでの読み
- flag-reading-disagree.jsonl：申告はなかったが、申告の段の読みと食い違った文。flag_reading つき
"""
import argparse
import collections
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from common import DATA, OUT, read_ledger  # noqa: E402

DEST = DATA / "dataset"
REJ = DEST / "rejected"
# 規則で外した文を、どのしるしのファイルに入れるか（先に当たったもの）
RULE_ORDER = ["nojp", "gaiji", "kunoji", "oubun", "kanbun", "big_kana", "kanji_digits", "unread"]


def read_rows(path):
    """(段落, 文) → 行。本文の欄がある行は (本文, 行) で持つ。書いている途中で止めた行は飛ばす"""
    out = {}
    if path.exists():
        for l in open(path, encoding="utf-8"):
            try:
                d = json.loads(l)
            except json.JSONDecodeError:
                continue
            out[(d["p"], d["s"])] = d
    return out


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--need", default="kytea,openjtalk")
    p.add_argument("--no-flag-reading", action="store_true", help="申告の段の読みが一致することは求めない")
    a = p.parse_args()
    need = a.need.split(",")
    DEST.mkdir(parents=True, exist_ok=True)
    fa = open(DEST / "aozora-A.jsonl.tmp", "w", encoding="utf-8")
    fb = open(DEST / "aozora-B.jsonl.tmp", "w", encoding="utf-8")
    REJ.mkdir(parents=True, exist_ok=True)
    for old_tmp in REJ.glob("*.tmp"):
        old_tmp.unlink()
    rej_files = {}
    rej_count = collections.Counter()

    def reject(name, base, **extra):
        f = rej_files.get(name)
        if f is None:
            f = rej_files[name] = open(REJ / f"{name}.jsonl.tmp", "w", encoding="utf-8")
        f.write(json.dumps({**base, **extra}, ensure_ascii=False) + "\n")
        rej_count[name] += 1

    c = collections.Counter()
    chars = collections.Counter()
    for row in read_ledger():
        if row["status"] != "done":
            continue
        wid = row["work_id"]
        src, vote = OUT / f"{wid}.jsonl", OUT / f"{wid}.vote.jsonl"
        if not src.exists() or not vote.exists():
            c["no_vote_works"] += 1
            continue
        votes = {k: d["votes"] for k, d in read_rows(vote).items()}
        llm = read_rows(OUT / f"{wid}.llm.jsonl")
        flag = read_rows(OUT / f"{wid}.flag.jsonl")
        prev = {}
        for l in open(src, encoding="utf-8"):
            x = json.loads(l)
            key = (x["p"], x["s"])
            left = prev.get(x["p"], "")[-40:]
            prev[x["p"]] = x["text"]
            base = {"id": f"{wid}:{key[0]}:{key[1]}", "left": left, "text": x["text"], "reading": x["reading"]}
            if not x["ok"]:
                flags = set(x.get("flags", []))
                rule = next((r for r in RULE_ORDER if r in flags), "empty")
                reject(f"rule-{rule}", base, flags=sorted(flags))
                continue
            c["ok"] += 1
            v = votes.get(key)
            if not v:
                reject("local-no-vote", base)
                continue
            if not all(v.get(n) for n in need):
                reject("local-" + "+".join(n for n in need if not v.get(n)), base, votes=v)
                continue
            rec = json.dumps(base, ensure_ascii=False) + "\n"
            d = llm.get(key)
            if d is not None and d.get("text") not in (None, x["text"]):
                d = None  # 作り直して文が変わった：古い読みは使わない
            f = flag.get(key)
            if f is not None and f.get("text") != x["text"]:
                f = None
            if d is None:
                fb.write(rec)
                c["B_no_llm"] += 1
                chars["B"] += len(x["text"])
            elif d["reading"] != x["reading"]:
                c["llm_disagree"] += 1
                reject("llm-disagree", base, llm_reading=d["reading"])
            elif f is None:
                fb.write(rec)
                c["B_no_flag"] += 1
                chars["B"] += len(x["text"])
            elif f["unsure"]:
                c["flagged"] += 1
                reject("flagged", base, unsure=f["unsure"], flag_reading=f["reading"])
            elif not a.no_flag_reading and f["reading"] != x["reading"]:
                c["flag_reading_disagree"] += 1
                reject("flag-reading-disagree", base, flag_reading=f["reading"])
            else:
                fa.write(rec)
                c["A"] += 1
                chars["A"] += len(x["text"])
    fa.close()
    fb.close()
    (DEST / "aozora-A.jsonl.tmp").replace(DEST / "aozora-A.jsonl")
    (DEST / "aozora-B.jsonl.tmp").replace(DEST / "aozora-B.jsonl")
    for name, f in rej_files.items():
        f.close()
        (REJ / f"{name}.jsonl.tmp").replace(REJ / f"{name}.jsonl")
    # 今回は1文もなかった切り捨て方の古いファイルは消す（前の書き出しの残りを今のものと取り違えないため）
    for old_file in REJ.glob("*.jsonl"):
        if old_file.stem not in rej_files:
            old_file.unlink()
    print(dict(c), "chars", dict(chars))
    print("rejected:", dict(sorted(rej_count.items())))


if __name__ == "__main__":
    sys.exit(main())
