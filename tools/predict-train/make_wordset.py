"""文脈なしで1語を打つ場面の評価問題。評価用の文（nb_short / nb_dialogue の正解）に出てくる内容語から作る。
出力 wordset.tsv：id, 打ちかけの読み, 正解の語の残り, 語（表記）"""
import json, random
from segment import units
rng = random.Random(11)
words = {}
for name in ("nb_short", "nb_dialogue"):
    for line in open(f"../bench/{name}.tsv", encoding="utf-8"):
        f = line.rstrip("\n").split("\t")
        u = units(f[1])
        if not u or "".join(x for x, _, _ in u) != f[0]:
            continue
        for rd, surf, pos in u:
            if pos in ("名詞", "動詞", "形容詞", "形状詞", "副詞") and len(rd) >= 2 and all("ァ" <= c <= "ヶ" or c == "ー" for c in rd):
                words[(rd, surf)] = 1
keys = sorted(words)
rng.shuffle(keys)
with open("wordset.tsv", "w", encoding="utf-8") as out:
    for i, (rd, surf) in enumerate(keys[:400]):
        c = rng.randint(1, len(rd))
        out.write(f"{i}\t{rd[:c]}\t{rd[c:]}\t{surf}\n")
print(len(keys), "語から400問")
