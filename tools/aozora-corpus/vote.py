"""ほかの解析器の読みと比べて、読みの確からしさを決める（読みの多数決）。

    python vote.py gold [--readers unidic,ipadic,...]        評価用の文（gold/gold.jsonl）で、組み合わせごとの残る割合と正解率を出す
    python vote.py batch <組のファイル> [--readers ...]      組の作品の文を比べて out/<作品ID>.vote.jsonl に書く

比べ方：Sudachi（convert.py の読み。ルビ・規則での直しを含む）と各解析器の、語の区切りがそろう位置で文を区間に分け、
区間ごとに読みを比べる。ルビで決めた区間と漢数字の規則で読んだ区間は比べない（ほかの解析器はルビを知らず、数の読みの規則も違うため）。
そのほかの規則で直した区間は比べる（規則の誤りも見つけるため）。
すべての区間で読みが同じなら、その解析器は「一致」。
"""
import argparse
import json
import sys
import unicodedata
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import convert  # noqa: E402
from common import OUT, batch_ids  # noqa: E402

GOLD = OUT.parent / "gold"


def norm(r):
    return unicodedata.normalize("NFKC", convert.to_hira(r)) if r else r


def locate(text, surfaces):
    """解析器の語（表記）の並びを本文の位置にする。空白は飛ばす"""
    out, pos = [], 0
    for s in surfaces:
        while pos < len(text) and text[pos].isspace() and not s.startswith(text[pos]):
            pos += 1
        i = text.find(s, pos)
        if i < 0 or i - pos > 2:
            return None
        out.append((i, i + len(s)))
        pos = i + len(s)
    return out


class MeCabReader:
    def __init__(self, dic):
        import fugashi
        if dic == "unidic":
            import unidic_lite
            self.t = fugashi.Tagger("-d " + unidic_lite.DICDIR)
            self.kana = lambda f: getattr(f, "kana", None)
        else:  # ipadic
            import ipadic
            self.t = fugashi.GenericTagger(ipadic.MECAB_ARGS)
            self.kana = lambda f: f[7] if len(f) > 7 and f[7] != "*" else None

    def tokens(self, text):
        ws = list(self.t(text))
        pos = locate(text, [w.surface for w in ws])
        if pos is None:
            return None
        out = []
        for (a, b), w in zip(pos, ws):
            k = self.kana(w.feature)
            out.append((a, b, norm(k) if k else w.surface))
        return out


    def tokens_batch(self, texts):
        return [self.tokens(t) for t in texts]


class KyTeaReader:
    """KyTea（語ごとに読みを分類器で推定する）。まとめて1回の実行で読む"""

    def tokens_batch(self, texts):
        import subprocess
        # 半角の空白は KyTea の区切りと紛れるので全角にして渡す（字数は同じ）
        inp = "".join(t.replace(" ", "　").replace("\n", "　") + "\n" for t in texts)
        out = subprocess.run(["kytea"], input=inp, capture_output=True, text=True).stdout.split("\n")
        res = []
        for t, line in zip(texts, out):
            toks = []
            for item in line.split(" "):
                if not item:
                    continue
                parts = item.replace("\\/", "\x00").split("/")
                parts = [x.replace("\x00", "/") for x in parts]
                if len(parts) < 3:
                    toks = None
                    break
                toks.append((parts[0], parts[-1]))
            if toks is None:
                res.append(None)
                continue
            tt = t.replace(" ", "　")
            pos = locate(tt, [w for w, _ in toks])
            res.append(None if pos is None else [(a, b, w if symbol_ok(w) else norm(r)) for (a, b), (w, r) in zip(pos, toks)])
        return res


class OpenJTalkReader:
    """OpenJTalk（音声合成の読み。辞書は NAIST-jdic）"""

    def __init__(self):
        import pyopenjtalk
        self.pj = pyopenjtalk

    def tokens(self, text):
        try:
            nodes = self.pj.run_frontend(text)
        except Exception:  # noqa: BLE001
            return None
        surf = [n["string"] for n in nodes]
        pos = locate(text, surf)
        if pos is None:
            return None
        return [(a, b, n["string"] if symbol_ok(n["string"]) else norm(n["read"])) for (a, b), n in zip(pos, nodes)]

    def tokens_batch(self, texts):
        return [self.tokens(t) for t in texts]


class FileReader:
    """言語モデルなどが付けた文全体の読み（{"id","reading"} の JSONL）。語の区切りがないので、文全体の読みで比べる"""

    def __init__(self, path):
        self.by_text = {}
        self.path = path

    def load(self, ids_texts):
        rec = {json.loads(l)["id"]: json.loads(l)["reading"] for l in open(self.path, encoding="utf-8")}
        self.by_text = {t: rec.get(i) for i, t in ids_texts}


def make_reader(name):
    if name in ("unidic", "ipadic"):
        return MeCabReader(name)
    if name == "kytea":
        return KyTeaReader()
    if name == "openjtalk":
        return OpenJTalkReader()
    raise SystemExit(f"unknown reader {name}")


# 比べない区間の決め方（--skip で変えられる）
SKIP = {"ruby", "num"}


def symbol_ok(s):
    return all(not (convert.is_kanji(c) or convert.is_kana(c)) for c in s)


def agree(text, base, other):
    """base（Sudachi の語ごとの読み）と other（ほかの解析器の語ごとの読み）が、比べる区間ですべて同じか"""
    if other is None:
        return False
    cuts_a = {0, len(text)} | {a for a, _, _, _ in base} | {b for _, b, _, _ in base}
    cuts_b = {0, len(text)} | {a for a, _, _ in other} | {b for _, b, _ in other}
    cuts = sorted(cuts_a & cuts_b)
    for x, y in zip(cuts, cuts[1:]):
        bs = [t for t in base if t[0] >= x and t[1] <= y]
        if any(t[3] in SKIP for t in bs):
            continue  # ルビ・漢数字の規則で決めた区間は比べない
        os_ = [t for t in other if t[0] >= x and t[1] <= y]
        ra = "".join(norm(t[2]) for t in bs)
        rb = "".join(t[2] for t in os_)
        if ra != rb:
            # 記号だけの区間（読みが表記のまま）の違いは見ない
            if symbol_ok(text[x:y]):
                continue
            return False
    return True


def analyze(reader, readers, text, rubies):
    return analyze_batch(reader, readers, [(text, rubies)])[0]


def analyze_batch(reader, readers, items):
    """[(本文, ルビ)] → [(Sudachi の読み, {解析器: 一致したか})]"""
    texts = [convert.expand_kana_repeat(t) for t, _ in items]
    bases = []
    for (t, rub) in items:
        reading, flags, base = reader.read(t, rub, spans=True)
        bases.append((reading, base))
    others = {name: r.tokens_batch(texts) for name, r in readers.items()}
    out = []
    for i, t in enumerate(texts):
        reading, base = bases[i]
        out.append((reading, {name: agree(t, base, others[name][i]) for name in readers}))
    return out


def cmd_gold(a):
    SKIP.clear()
    SKIP.update(a.skip.split(","))
    names = a.readers.split(",")
    reader = convert.Reader()
    readers = {n: make_reader(n) for n in names}
    gdir = Path(a.gold_dir) if a.gold_dir else GOLD
    gold = [json.loads(l) for l in open(gdir / "gold.jsonl", encoding="utf-8")]
    sample = {json.loads(l)["id"]: json.loads(l) for l in open(gdir / "sample-all.jsonl", encoding="utf-8")}
    if a.kind:
        gold = [g for g in gold if g.get("kind") == a.kind]
    # ルビの4つ目は、ほかの箇所から持ってきたルビか（gold2 にはある。前回の gold にはない）
    items = [(g["text"], [(r[0], r[1], r[2], bool(r[3]) if len(r) > 3 else False)
                          for r in sample[g["id"]].get("ruby", [])]) for g in gold]
    rows = [(reading == g["reading"], votes) for g, (reading, votes) in zip(gold, analyze_batch(reader, readers, items))]
    if a.llm:
        # 言語モデルの読みは文全体で比べる（後始末をしてから）
        import llm_api
        rec = {json.loads(l)["id"]: json.loads(l)["reading"] for l in open(a.llm, encoding="utf-8")}
        for (ok, votes), g, (reading, _) in zip(rows, gold, analyze_batch(reader, {}, items)):
            x = rec.get(g["id"])
            votes["llm"] = x is not None and llm_api.clean(x, g["text"]) == reading
        names = names + ["llm"]
    for name in names:
        print(f"{name}: agrees with Sudachi on {sum(v[name] for _, v in rows)}/{len(rows)}")
    n = len(rows)
    print(f"Sudachi alone: {sum(c for c, _ in rows)}/{n} = {100 * sum(c for c, _ in rows) / n:.1f}%")
    import itertools
    for k in range(1, len(names) + 1):
        for combo in itertools.combinations(names, k):
            kept = [c for c, v in rows if all(v[x] for x in combo)]
            if kept:
                print(f"keep if Sudachi agrees with {'+'.join(combo):30s}: kept {len(kept)}/{n} ({100 * len(kept) / n:.0f}%), "
                      f"correct {sum(kept)}/{len(kept)} = {100 * sum(kept) / len(kept):.1f}%")


def cmd_batch(a):
    """組の作品の、規則で外されなかった文（ok）について、各解析器が Sudachi の読みと一致したかを
    out/<作品ID>.vote.jsonl に書く（1行1文：{"p", "s", "votes": {解析器: true/false}}）。作ってあれば飛ばす"""
    SKIP.clear()
    SKIP.update(a.skip.split(","))
    names = a.readers.split(",")
    reader = convert.Reader()
    readers = {n: make_reader(n) for n in names}
    done = 0
    for wid in batch_ids(a.batch):
        dest = OUT / f"{wid}.vote.jsonl"
        src = OUT / f"{wid}.jsonl"
        if not src.exists() or (dest.exists() and not a.force and dest.stat().st_mtime > src.stat().st_mtime):
            continue
        xs = [json.loads(l) for l in open(src, encoding="utf-8")]
        oks = [x for x in xs if x["ok"]]
        items = [(x["text"], [(s_, e_, r_, bool(c_)) for s_, e_, r_, c_ in x.get("ruby", [])]) for x in oks]
        res = analyze_batch(reader, readers, items) if items else []
        tmp = OUT / f".{wid}.vote.jsonl.tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            for x, (reading, votes) in zip(oks, res):
                f.write(json.dumps({"p": x["p"], "s": x["s"], "votes": votes,
                                    **({"mismatch": True} if reading != x["reading"] else {})}, ensure_ascii=False) + "\n")
        tmp.replace(dest)
        done += 1
    print(f"{a.batch}: voted {done} works")


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    g = sub.add_parser("gold")
    g.add_argument("--readers", default="unidic")
    g.add_argument("--skip", default="ruby,num", help="比べない区間（ruby,num,rule）")
    g.add_argument("--llm", help="言語モデルの読み（{id, reading} の JSONL）も読み手に加える")
    g.add_argument("--gold-dir", help="評価用の文のディレクトリ（gold.jsonl と sample-all.jsonl。初期値は gold/）")
    g.add_argument("--kind", help="gold2 の文のうち new か old だけ使う")
    b = sub.add_parser("batch")
    b.add_argument("batch")
    b.add_argument("--readers", default="ipadic,kytea,openjtalk")
    b.add_argument("--skip", default="ruby,num")
    b.add_argument("--force", action="store_true")
    a = p.parse_args()
    {"gold": cmd_gold, "batch": cmd_batch}[a.cmd](a)


if __name__ == "__main__":
    sys.exit(main())
