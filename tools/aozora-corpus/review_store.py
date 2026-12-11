"""人の手で確かめた結果（review.py が書き、export.py が読む）。

data/aozora/review/decisions.jsonl に、決めるたびに1行ずつ足していく（同じ文は後の行が勝つ）：
    {"id": "作品ID:段落:文", "status": プール, "text": 本文, "reading": 読み,
     "orig_text": 決めたときの元の本文, "orig_reading": 元の読み, "src": どの一覧で決めたか, "at": 時刻}
- status："ok"（問題なし。学習に使う）、"wrong"（間違え）、"hold"（一旦保留）、"review"（見直す）、
  ほかの名前（自分で作ったプール）。前の名前 "later" は review、"drop" は wrong として読む。
  "edited" は書き換えただけでまだ決めていない組（学習には使わない）。"clear" は決めたことの取り消し
- text・reading は決めたあとの値（書き換えたならその値）
- id が「元のid+読み」の組は、画面の「両方OK」で足した、同じ文のもう1つの正しい読み
- export.py は、元の本文（orig_text）が今の本文と同じ文にだけ当てはめる（作り直して文が変わったら使わない）
"""
import json
import time
from pathlib import Path

from common import DATA

REVIEW = DATA / "review"
DECISIONS = REVIEW / "decisions.jsonl"
OK = "ok"
EDITED = "edited"  # 書き換えただけで、まだどのプールにも決めていない
CLEAR = "clear"
OLD_NAMES = {"later": "review", "drop": "wrong"}  # 前のプールの名前


def load_decisions(path=DECISIONS):
    """id → 最後に決めたこと（取り消したものは入れない）"""
    out = {}
    if Path(path).exists():
        for l in open(path, encoding="utf-8"):
            try:
                d = json.loads(l)
            except json.JSONDecodeError:
                continue  # 書いている途中で止めた行
            d["status"] = OLD_NAMES.get(d.get("status"), d.get("status"))
            if d.get("status") == CLEAR:
                out.pop(d["id"], None)
            else:
                out[d["id"]] = d
    return out


def append_decisions(recs, path=DECISIONS):
    Path(path).parent.mkdir(parents=True, exist_ok=True)
    now = time.strftime("%Y-%m-%dT%H:%M:%S")
    with open(path, "a", encoding="utf-8") as f:
        for r in recs:
            r.setdefault("at", now)
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
