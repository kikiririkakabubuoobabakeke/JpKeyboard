"""作品のテキスト（zip）を青空文庫から取る。1件ずつ、間を空けて取る（サイトに負担をかけない）。

    python fetch.py data/aozora/batches/batch-0001.txt [batch-0002.txt ...] [--interval 1.0]

取った zip は raw/<作品ID>.zip。取れなければ raw/<作品ID>.error に理由を書く。既に取ったものは飛ばす。
同時に複数動かさないこと（間隔の決まりが崩れる）。
"""
import argparse
import os
import sys
import tempfile
import time
import urllib.error
import urllib.request

from common import RAW, batch_ids, read_ledger

UA = "aozora-reading-corpus/0.1 (kana-kanji conversion research; 1 request per second)"


def get(url, tries=3):
    for t in range(tries):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": UA})
            with urllib.request.urlopen(req, timeout=60) as r:
                return r.read()
        except urllib.error.HTTPError as e:
            if e.code < 500 or t == tries - 1:
                raise
        except (urllib.error.URLError, TimeoutError):
            if t == tries - 1:
                raise
        time.sleep(10 * (t + 1))


def main():
    p = argparse.ArgumentParser()
    p.add_argument("batches", nargs="+")
    p.add_argument("--interval", type=float, default=1.0)
    a = p.parse_args()
    RAW.mkdir(parents=True, exist_ok=True)
    urls = {r["work_id"]: r["text_url"] for r in read_ledger()}
    for bf in a.batches:
        ids = batch_ids(bf)
        got = skipped = failed = 0
        for wid in ids:
            dest = RAW / f"{wid}.zip"
            if dest.exists():
                skipped += 1
                continue
            t0 = time.time()
            try:
                data = get(urls[wid])
                fd, tmp = tempfile.mkstemp(dir=RAW, prefix=f".{wid}-")
                with os.fdopen(fd, "wb") as f:
                    f.write(data)
                os.replace(tmp, dest)
                (RAW / f"{wid}.error").unlink(missing_ok=True)
                got += 1
            except Exception as e:  # noqa: BLE001  取れなかった理由を残して次へ
                (RAW / f"{wid}.error").write_text(f"{type(e).__name__}: {e}\n", encoding="utf-8")
                failed += 1
            time.sleep(max(0.0, a.interval - (time.time() - t0)))
        print(f"{os.path.basename(bf)}: got={got} skipped={skipped} failed={failed}", flush=True)


if __name__ == "__main__":
    sys.exit(main())
