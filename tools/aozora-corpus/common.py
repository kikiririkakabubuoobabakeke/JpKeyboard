"""青空文庫の読みつきコーパス作りで共通に使うもの（置き場所と台帳の読み書き）。"""
import csv
import json
import os
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DATA = Path(os.environ.get("AOZORA_DATA", ROOT / "data" / "aozora"))
INDEX_CSV = DATA / "index" / "list_person_all_extended_utf8.csv"
LEDGER = DATA / "ledger.csv"
RAW = DATA / "raw"        # 作品ごとの zip（<作品ID>.zip）。取れなかったら <作品ID>.error
OUT = DATA / "out"        # 作品ごとの結果（<作品ID>.jsonl と <作品ID>.meta.json）
PLAIN = DATA / "plain"    # 作品ごとの、ルビと注記を外した本文（<作品ID>.txt。1行1段落）
BATCHES = DATA / "batches"  # 組ごとの作品ID の一覧（batch-0001.txt …）
QA = DATA / "qa"          # サブエージェントが組ごとに確かめた結果（batch-0001.json）

# 台帳の列
LEDGER_FIELDS = [
    "work_id", "title", "author", "orthography", "status", "batch",
    "sentences", "ok_sentences", "chars", "ruby_spans", "ruby_fix", "error", "updated_at",
    "text_url", "card_url",
]

# 状態：
#   skipped_orthography  新字新仮名でない（旧仮名・旧字）。読みと表記が今の書き方とずれるので、いまは作らない
#   pending              まだ取っていない
#   downloaded           zip を取った
#   done                 本文と読みを作った
#   failed               取れなかった・読めなかった（error に理由）
TARGET_ORTHOGRAPHY = {"新字新仮名"}


def read_ledger():
    with open(LEDGER, encoding="utf-8", newline="") as f:
        return list(csv.DictReader(f))


def write_ledger(rows):
    # 途中で止まっても台帳が壊れないよう、別のファイルに書いてから置き換える
    fd, tmp = tempfile.mkstemp(dir=DATA, prefix=".ledger-", suffix=".csv")
    with os.fdopen(fd, "w", encoding="utf-8", newline="") as f:
        w = csv.DictWriter(f, fieldnames=LEDGER_FIELDS)
        w.writeheader()
        for r in rows:
            w.writerow({k: r.get(k, "") for k in LEDGER_FIELDS})
    os.replace(tmp, LEDGER)


def write_json_atomic(path: Path, obj):
    fd, tmp = tempfile.mkstemp(dir=path.parent, prefix="." + path.name + "-")
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False, indent=1)
    os.replace(tmp, path)


def batch_ids(batch_file):
    return [l.strip() for l in open(batch_file, encoding="utf-8") if l.strip() and not l.startswith("#")]
