"""書き出した文と読みの組を、人の手でまとめて確かめる画面（Mac のブラウザで開く）。

    python review.py [--port 8765]      # http://127.0.0.1:8765/ を開く

確かめ方の種別ごと（export.py が data/aozora/dataset/ に書いたファイル）に、1ページ100〜500組で並べる。
決めたことは review_store.py の data/aozora/review/decisions.jsonl に足していき、次の export.py が使う。
ほかに data/aozora/review/sources/*.jsonl（同じ形の行。*_reading の欄は別の読み手の読みとして並べる）も一覧に出る。
"""
import argparse
import difflib
import json
import re
import sys
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from common import DATA  # noqa: E402
from review_store import CLEAR, EDITED, REVIEW, append_decisions, load_decisions  # noqa: E402

DEST = DATA / "dataset"
STEP = 50  # 索引に入れる行の間隔（ページの大きさはこの倍数）
SIZES = (100, 250, 500)
POOL_LABELS = {"ok": "問題なし", "wrong": "間違え", "hold": "保留", "review": "見直す", "edited": "書き換えただけ（未決定）"}

LABELS = {
    "aozora-A": ("確かめ済み", "A：手元の解析器＋DeepSeek＋申告の段まで一致"),
    "aozora-B": ("まだ", "B：手元の解析器とだけ一致（DeepSeek か申告の段がまだ）"),
    "llm-disagree": ("切り捨て", "DeepSeek と食い違い"),
    "flagged": ("切り捨て", "申告の段で迷った語あり"),
    "flag-reading-disagree": ("切り捨て", "申告の段の読みと食い違い"),
    "local-kytea": ("切り捨て", "KyTea と食い違い"),
    "local-openjtalk": ("切り捨て", "OpenJTalk と食い違い"),
    "local-kytea+openjtalk": ("切り捨て", "KyTea・OpenJTalk の両方と食い違い"),
    "local-no-vote": ("切り捨て", "手元の解析器で比べていない"),
}


def find_sources():
    """名前 → (ファイル, 群, 説明)"""
    out = {}
    for f in sorted(DEST.glob("aozora-*.jsonl")):
        if f.stem == "aozora-human":
            continue  # 人が確かめた文の書き出し（プールの一覧と同じもの）
        g, lab = LABELS.get(f.stem, ("ほか", f.stem))
        out[f.stem] = (f, g, lab)
    for f in sorted((DEST / "rejected").glob("*.jsonl")):
        g, lab = LABELS.get(f.stem, ("切り捨て", f.stem))
        if f.stem.startswith("rule-"):
            g, lab = "規則で外した", f"規則：{f.stem[5:]}"
        out[f.stem] = (f, g, lab)
    for f in sorted((REVIEW / "sources").glob("*.jsonl")):
        out["x-" + f.stem] = (f, "ほかの読み手", f.stem)
    return out


KANJI = re.compile(r"[\u3400-\u9fff\uf900-\ufaff々〆〇ヶ]")


def fill_kanji(alt, base):
    """別の読み手の読み（alt）に残った漢字を、元の読み（base）の同じところのかなで埋める。
    埋めたところだけ base に合わせ、ほかの食い違いはそのまま残す（画面で黄色に出る）。埋められなければ None"""
    if not KANJI.search(alt) or KANJI.search(base):
        return None
    out = []
    for op, a1, a2, b1, b2 in difflib.SequenceMatcher(None, alt, base, autojunk=False).get_opcodes():
        seg = alt[a1:a2]
        if op == "equal" or not KANJI.search(seg):
            out.append(seg)
        else:
            out.append(base[b1:b2])  # 漢字を含む食い違いは、元の読みのかなにする
    filled = "".join(out)
    return None if KANJI.search(filled) else filled


def fix_alts(r):
    """行の *_reading の欄の漢字を埋める（元の値は kanji_raw に残す）"""
    raw = {}
    for k in [k for k in r if k.endswith("_reading") and isinstance(r[k], str)]:
        filled = fill_kanji(r[k], r.get("reading", ""))
        if filled is not None:
            raw[k] = r[k]
            r[k] = filled
    if raw:
        r["kanji_raw"] = raw
    # 申告の段の「迷った語」の別の読み：元の読みにその語の読みが1か所だけあれば、そこを置き換えた読みを候補にする
    reading = r.get("reading", "")
    for u in r.get("unsure") or []:
        alts = [a for a in u.get("alts", []) if a and not KANJI.search(a)]
        here = [a for a in alts if reading.count(a) == 1]
        if len(here) != 1:
            continue
        for b in alts:
            if b != here[0]:
                r[f"迷った語「{u.get('word', '')}」→{b}_reading"] = reading.replace(here[0], b)


class Index:
    """ファイルの STEP 行ごとの位置。ファイルが変わったら作り直す"""

    def __init__(self):
        self.lock = threading.Lock()
        self.cache = {}  # path → (size, mtime, offsets, lines)

    def get(self, path):
        st = path.stat()
        key = (st.st_size, st.st_mtime)
        with self.lock:
            c = self.cache.get(path)
            if c and c[0] == key:
                return c[1], c[2]
            offs, n, pos = [], 0, 0
            with open(path, "rb") as f:
                for line in f:
                    if n % STEP == 0:
                        offs.append(pos)
                    pos += len(line)
                    n += 1
            self.cache[path] = (key, offs, n)
            return offs, n

    def known(self, path):
        c = self.cache.get(path)
        return c[2] if c else None

    def read(self, path, start, count):
        offs, n = self.get(path)
        if start >= n:
            return []
        rows = []
        with open(path, "rb") as f:
            f.seek(offs[start // STEP])
            skip = start % STEP
            for i, line in enumerate(f):
                if i < skip:
                    continue
                if len(rows) >= count:
                    break
                try:
                    rows.append(json.loads(line))
                except json.JSONDecodeError:
                    rows.append({"id": f"?{start + len(rows)}", "text": "", "reading": "", "broken": True})
        return rows


class State:
    def __init__(self):
        self.lock = threading.Lock()
        self.decisions = load_decisions()
        self.index = Index()
        self.sources = find_sources()

    def pool_rows(self, pool):
        rows = [d for d in self.decisions.values() if d["status"] == pool]
        rows.sort(key=lambda d: d.get("at", ""))
        return [{"id": d["id"], "text": d["orig_text"], "reading": d["orig_reading"], "src": d.get("src"),
                 "left": ""} for d in rows]

    def rows(self, src, start, count):
        if src.startswith("pool:"):
            rows = self.pool_rows(src[5:])
            return rows[start:start + count], len(rows)
        path = self.sources[src][0]
        rows = self.index.read(path, start, count)
        return rows, self.index.get(path)[1]

    def source_list(self):
        by_src, pools = {}, {}
        for d in self.decisions.values():
            by_src.setdefault(d.get("src"), {}).setdefault(d["status"], 0)
            by_src[d.get("src")][d["status"]] += 1
            pools[d["status"]] = pools.get(d["status"], 0) + 1
        out = []
        for name, (path, group, label) in self.sources.items():
            out.append({"name": name, "group": group, "label": label, "count": self.index.known(path),
                        "decided": by_src.get(name, {})})
        order = list(POOL_LABELS)
        for pool in sorted(pools, key=lambda p: (order.index(p) if p in order else len(order), p)):
            label = POOL_LABELS.get(pool, pool)
            out.append({"name": "pool:" + pool, "group": "プール（決めた組）", "label": label,
                        "count": pools[pool], "decided": {}})
        return out


STATE = None
PAGE = (HERE / "review.html").read_bytes


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def send(self, obj, code=200, ctype="application/json; charset=utf-8"):
        body = obj if isinstance(obj, bytes) else json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items()}
        try:
            if u.path == "/":
                return self.send(PAGE(), ctype="text/html; charset=utf-8")
            if u.path == "/api/sources":
                return self.send(STATE.source_list())
            if u.path == "/api/page":
                return self.send(self.page(q["src"], int(q.get("page", 0)), self.size(q)))
            if u.path == "/api/next":
                return self.send(self.next_undecided(q["src"], int(q.get("from", 0)), self.size(q)))
        except (KeyError, ValueError) as e:
            return self.send({"error": f"bad request: {e}"}, 400)
        self.send({"error": "not found"}, 404)

    @staticmethod
    def size(q):
        s = int(q.get("size", 500))
        return s if s in SIZES else 500

    def page(self, src, page, size):
        if src not in STATE.sources and not src.startswith("pool:"):
            raise KeyError(src)
        rows, total = STATE.rows(src, page * size, size)
        dec = STATE.decisions
        for i, r in enumerate(rows):
            fix_alts(r)
            r["n"] = page * size + i
            d = dec.get(r["id"])
            if d:
                r["decision"] = {k: d[k] for k in ("status", "text", "reading", "at") if k in d}
        return {"src": src, "page": page, "size": size, "total": total, "pages": max(1, -(-total // size)),
                "rows": rows}

    def next_undecided(self, src, start, size):
        rows, total = STATE.rows(src, 0, 0)
        pages = -(-total // size)
        for p in range(start, pages):
            rows, _ = STATE.rows(src, p * size, size)
            if any(STATE.decisions.get(r["id"], {}).get("status", EDITED) == EDITED for r in rows):
                return {"page": p}
        return {"page": None}

    def do_POST(self):
        if self.path != "/api/decide":
            return self.send({"error": "not found"}, 404)
        try:
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            items = body["items"]
            recs = []
            for it in items:
                st = str(it["status"]).strip()
                if not st:
                    raise ValueError("status")
                rec = {"id": it["id"], "status": st, "src": it.get("src")}
                if st != CLEAR:
                    rec.update(text=it["text"], reading=it["reading"],
                               orig_text=it["orig_text"], orig_reading=it["orig_reading"])
                recs.append(rec)
        except (KeyError, ValueError, TypeError) as e:
            return self.send({"error": f"bad request: {e}"}, 400)
        with STATE.lock:
            append_decisions(recs)
            for r in recs:
                if r["status"] == CLEAR:
                    STATE.decisions.pop(r["id"], None)
                else:
                    STATE.decisions[r["id"]] = r
        self.send({"saved": len(recs)})


def warm():
    for path, _, _ in list(STATE.sources.values()):
        try:
            STATE.index.get(path)
        except OSError:
            pass


def main():
    global STATE
    p = argparse.ArgumentParser()
    p.add_argument("--port", type=int, default=8765)
    p.add_argument("--host", default="127.0.0.1")
    a = p.parse_args()
    STATE = State()
    threading.Thread(target=warm, daemon=True).start()
    srv = ThreadingHTTPServer((a.host, a.port), Handler)
    print(f"http://{a.host}:{a.port}/  （決めたこと：{len(STATE.decisions)}組、保存先 {REVIEW / 'decisions.jsonl'}）")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    sys.exit(main())
