"""学習データ（第2版）。
A 文の途中（左文脈あり）：文の中のランダムな位置で切る（1文2か所）
B 文頭（文脈なし）：文の最初の3語のどこかで切る。何もない入力欄に打ち始めた場面
C 単語だけ（文脈なし）：内容語を1語だけ。読みの途中まで → 残り、語を全部打ったら → すぐ終わり（「です」などを付けない）
どれも 正解 = 切った位置を含む語の残り + </s>"""
import collections, json, math, random
from sudachipy import dictionary, tokenizer

rng = random.Random(5)
tk = dictionary.Dictionary(dict="core").create()
rows = [json.loads(l) for l in open("seg2.jsonl", encoding="utf-8")]
rng.shuffle(rows)
val_rows, train_rows = rows[:2000], rows[2000:]
CONTENT = {"名詞", "動詞", "形容詞", "形状詞", "副詞", "代名詞", "連体詞", "接続詞", "感動詞"}


def ends_of(units):
    ends, pos = [], 0
    for u in units:
        pos += len(u[0])
        ends.append(pos)
    return ends


def cut_example(reading, ends, c, left):
    end = next(e for e in ends if e >= c)
    return {"left": left, "prefix": reading[:c], "target": reading[c:end]}


def set_a(part):
    for r in part:
        reading = "".join(u[0] for u in r["units"])
        if len(reading) < 2:
            continue
        ends = ends_of(r["units"])
        for c in rng.sample(range(1, len(reading)), min(2, len(reading) - 1)):
            yield "A", cut_example(reading, ends, c, r["left"][-40:])


def set_b(part):
    for r in part:
        units = r["units"]
        reading = "".join(u[0] for u in units)
        ends = ends_of(units)
        limit = ends[min(2, len(ends) - 1)]
        if limit < 1:
            continue
        c = rng.randint(1, limit)
        yield "B", cut_example(reading, ends, c, "")


single_cache = {}
def single_morpheme(surface):
    if surface not in single_cache:
        single_cache[surface] = len(tk.tokenize(surface, tokenizer.Tokenizer.SplitMode.B)) == 1
    return single_cache[surface]


def word_counts(part):
    cnt = collections.Counter()
    for r in part:
        for rd, surf, pos in r["units"]:
            if pos in CONTENT and len(rd) >= 2 and all("ァ" <= ch <= "ヶ" or ch == "ー" for ch in rd):
                cnt[(rd, surf)] += 1
    return {k: v for k, v in cnt.items() if single_morpheme(k[1])}


def set_c(counts, n):
    # よく出る語ほど多く。ただし頻度そのままだと「こと・する」ばかりになるので平方根で
    keys = list(counts)
    weights = [math.sqrt(counts[k]) for k in keys]
    for (rd, surf) in rng.choices(keys, weights, k=n):
        c = rng.randint(1, len(rd))  # len(rd) なら語を全部打った → すぐ終わり
        yield "C", {"left": "", "prefix": rd[:c], "target": rd[c:]}


for name, part, n_c in (("train2", train_rows, 300000), ("val2", val_rows, 3000)):
    counts = word_counts(part if name == "train2" else rows)
    stats = collections.Counter()
    with open(f"{name}.jsonl", "w", encoding="utf-8") as f:
        for gen in (set_a(part), set_b(part), set_c(counts, n_c)):
            for kind, e in gen:
                f.write(json.dumps(e, ensure_ascii=False) + "\n")
                stats[kind] += 1
                stats[kind + "_end"] += e["target"] == ""
    print(name, {k: stats[k] for k in "ABC"}, "すぐ終わり:", {k: f"{100 * stats[k + '_end'] / max(1, stats[k]):.0f}%" for k in "ABC"}, "語の種類", len(counts))
