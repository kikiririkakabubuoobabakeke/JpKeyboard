"""台帳（data/aozora/ledger.csv）を作る・更新する・まとめる。

    python ledger.py update-index       青空文庫から最新の作品一覧を取り、台帳に反映する（新しい作品・更新された作品・消えた作品）
    python ledger.py init               手元の作品一覧から台帳を作る・反映する（著作権の切れた作品だけ。既にあれば状態を引き継ぐ）
    python ledger.py batches --size 500 対象でまだ組のない作品を組に分ける（batches/batch-NNNN.txt）
    python ledger.py sync               raw/ と out/ を見て、台帳の状態と数を更新する
    python ledger.py summary            状態ごとの数、組ごとの進み具合、確かめた結果をまとめて出す
"""
import argparse
import collections
import csv
import datetime
import io
import json
import shutil
import sys
import urllib.request
import zipfile

from common import (BATCHES, DATA, INDEX_CSV, LEDGER, OUT, QA, RAW, TARGET_ORTHOGRAPHY, batch_ids,
                    read_ledger, write_ledger)

INDEX_URL = "https://www.aozora.gr.jp/index_pages/list_person_all_extended_utf8.zip"
UA = "aozora-reading-corpus/0.1 (kana-kanji conversion research)"
CHANGES_LOG = DATA / "logs" / "index_changes.log"


def now():
    return datetime.datetime.now().isoformat(timespec="seconds")


def forget_outputs(wid):
    """作り直すために、取ったテキストと結果を消す"""
    for path in (RAW / f"{wid}.zip", RAW / f"{wid}.error", OUT / f"{wid}.jsonl", OUT / f"{wid}.meta.json"):
        path.unlink(missing_ok=True)


def cmd_init(_):
    """作品一覧（index/）を台帳に反映する。

    - 新しく載った作品（新しく著作権が切れた作品・新しく公開された作品）は pending で足す（組はまだない）
    - テキストの URL が変わった作品（青空文庫で直された作品）は、取ったものと結果を消して pending に戻し、組を外す
      （次の `batches` で新しい組に入る）
    - 一覧から消えた作品・著作権のある作品になった作品は removed にする（結果は使わない）
    - それ以外は、これまでの状態と組を引き継ぐ
    変えたことは logs/index_changes.log に書く
    """
    rows = list(csv.DictReader(open(INDEX_CSV, encoding="utf-8-sig")))
    works = collections.OrderedDict()
    for r in rows:
        works.setdefault(r["作品ID"], []).append(r)
    old = {r["work_id"]: r for r in read_ledger()} if LEDGER.exists() else {}
    out = []
    changes = collections.Counter()
    log = []
    seen = set()
    for wid, rs in works.items():
        r0 = rs[0]
        # 著作権の切れた作品だけ（作品・関わった人のどれにも著作権がない）
        if r0["作品著作権フラグ"] != "なし" or any(x["人物著作権フラグ"] != "なし" for x in rs):
            continue
        if not r0["テキストファイルURL"].endswith(".zip"):
            continue
        seen.add(wid)
        authors = "・".join(f'{x["姓"]} {x["名"]}'.strip() for x in rs if x["役割フラグ"] == "著者") or f'{r0["姓"]} {r0["名"]}'.strip()
        target = r0["文字遣い種別"] in TARGET_ORTHOGRAPHY
        row = {
            "work_id": wid, "title": r0["作品名"], "author": authors, "orthography": r0["文字遣い種別"],
            "text_url": r0["テキストファイルURL"], "card_url": r0["図書カードURL"],
            "status": "pending" if target else "skipped_orthography",
            "updated_at": now(),
        }
        prev = old.get(wid)
        if prev is None:
            if old:
                changes["added"] += 1
                log.append(f"added {wid} {row['title']}")
        elif prev.get("text_url") and prev["text_url"] != row["text_url"] and prev.get("status") not in ("pending", "skipped_orthography", ""):
            # 青空文庫でテキストが直された：取り直して作り直す
            forget_outputs(wid)
            changes["updated"] += 1
            log.append(f"updated {wid} {prev['text_url']} -> {row['text_url']}")
        elif prev.get("status") == "removed" or (prev.get("status") == "skipped_orthography") != (not target):
            pass  # 一覧に戻ってきた・文字遣いが変わった：新しい作品と同じに扱う
        else:
            for k in ("status", "batch", "sentences", "ok_sentences", "chars", "ruby_spans", "ruby_fix", "error", "updated_at"):
                row[k] = prev.get(k, "")
        out.append(row)
    for wid, prev in old.items():
        if wid not in seen:
            gone = dict(prev)
            if gone.get("status") != "removed":
                changes["removed"] += 1
                log.append(f"removed {wid} {prev.get('title', '')}")
                gone["status"] = "removed"
                gone["updated_at"] = now()
            out.append(gone)
    write_ledger(out)
    if log:
        CHANGES_LOG.parent.mkdir(parents=True, exist_ok=True)
        with open(CHANGES_LOG, "a", encoding="utf-8") as f:
            f.write(f"# {now()} {INDEX_CSV.name}\n" + "".join(l + "\n" for l in log))
    c = collections.Counter(r["status"] for r in out)
    print(f"works {len(out)}  " + "  ".join(f"{k}={v}" for k, v in c.items())
          + ("  changes: " + " ".join(f"{k}={v}" for k, v in changes.items()) if changes else ""))


def cmd_update_index(a):
    """青空文庫から最新の作品一覧を取り、前の一覧は日付を付けて残してから、台帳に反映する"""
    req = urllib.request.Request(INDEX_URL, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=120) as r:
        data = r.read()
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        name = next(n for n in z.namelist() if n.endswith(".csv"))
        csv_bytes = z.read(name)
    if INDEX_CSV.exists():
        if INDEX_CSV.read_bytes() == csv_bytes:
            print("作品一覧は前回と同じ")
        stamp = datetime.date.today().strftime("%Y%m%d")
        shutil.copy2(INDEX_CSV, INDEX_CSV.with_name(f"{INDEX_CSV.stem}_{stamp}.csv"))
    INDEX_CSV.parent.mkdir(parents=True, exist_ok=True)
    INDEX_CSV.write_bytes(csv_bytes)
    cmd_init(a)


def cmd_batches(a):
    rows = read_ledger()
    BATCHES.mkdir(parents=True, exist_ok=True)
    existing = sorted(BATCHES.glob("batch-*.txt"))
    n = int(existing[-1].stem.split("-")[1]) if existing else 0
    todo = [r for r in rows if r["status"] == "pending" and not r["batch"]]
    made = 0
    for i in range(0, len(todo), a.size):
        n += 1
        name = f"batch-{n:04d}"
        chunk = todo[i:i + a.size]
        (BATCHES / f"{name}.txt").write_text("".join(r["work_id"] + "\n" for r in chunk), encoding="utf-8")
        for r in chunk:
            r["batch"] = name
        made += 1
    write_ledger(rows)
    print(f"made {made} batches ({len(todo)} works)")


def cmd_sync(_):
    rows = read_ledger()
    for r in rows:
        if r["status"] in ("skipped_orthography", "removed"):
            continue
        wid = r["work_id"]
        meta = OUT / f"{wid}.meta.json"
        if meta.exists():
            m = json.load(open(meta, encoding="utf-8"))
            r["status"] = m.get("status", "failed")
            r["error"] = m.get("error", "")
            for k in ("sentences", "ok_sentences", "chars", "ruby_spans", "ruby_fix"):
                r[k] = m.get(k, "")
            r["updated_at"] = m.get("converted_at", r["updated_at"])
        elif (RAW / f"{wid}.zip").exists():
            r["status"] = "downloaded"
        elif (RAW / f"{wid}.error").exists():
            r["status"] = "failed"
            r["error"] = (RAW / f"{wid}.error").read_text(encoding="utf-8").strip()[:200]
        else:
            r["status"] = "pending"
    write_ledger(rows)
    c = collections.Counter(r["status"] for r in rows)
    print("  ".join(f"{k}={v}" for k, v in sorted(c.items())))


def cmd_summary(_):
    rows = read_ledger()
    c = collections.Counter(r["status"] for r in rows)
    print("状態: " + "  ".join(f"{k}={v}" for k, v in sorted(c.items())))
    done = [r for r in rows if r["status"] == "done"]
    s = sum(int(r["sentences"] or 0) for r in done)
    ok = sum(int(r["ok_sentences"] or 0) for r in done)
    ch = sum(int(r["chars"] or 0) for r in done)
    print(f"作った文: {s}（規則で外されなかった文 {ok}。読みの正しさは未確認）  文字数: {ch}")
    by_batch = collections.defaultdict(collections.Counter)
    for r in rows:
        if r["batch"]:
            by_batch[r["batch"]][r["status"]] += 1
    for b in sorted(by_batch):
        qa = QA / f"{b}.json"
        note = ""
        if qa.exists():
            q = json.load(open(qa, encoding="utf-8"))
            note = (f"  確かめた文 {q.get('sampled', '?')} 読みの誤り {q.get('reading_errors', '?')} 本文の誤り {q.get('text_errors', '?')}"
                    f"（VERSION {q.get('convert_version', '?')}）")
        print(f"{b}: " + " ".join(f"{k}={v}" for k, v in sorted(by_batch[b].items())) + note)


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("init")
    sub.add_parser("update-index")
    b = sub.add_parser("batches")
    b.add_argument("--size", type=int, default=500)
    sub.add_parser("sync")
    sub.add_parser("summary")
    a = p.parse_args()
    DATA.mkdir(parents=True, exist_ok=True)
    {"init": cmd_init, "update-index": cmd_update_index, "batches": cmd_batches, "sync": cmd_sync,
     "summary": cmd_summary}[a.cmd](a)


if __name__ == "__main__":
    sys.exit(main())
