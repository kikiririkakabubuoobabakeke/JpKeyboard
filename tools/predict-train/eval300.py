"""300 問（predict/set.tsv）で、語の残りの予測を比べる。
set.tsv：id, 打ちかけの読み, 左文脈, 読み全体, 正解の文
比べるもの：学習したモデル（引数のチェックポイント）と、今の方法（predict/out_conf.tsv の「確信度も」の列）"""
import json, re, sys, time
import torch
from transformers import AutoTokenizer, AutoModelForCausalLM
sys.path.insert(0, ".")
from segment import units

ckpt = sys.argv[1]
dev = "cuda" if torch.cuda.is_available() else "mps" if torch.backends.mps.is_available() else "cpu"
tok = AutoTokenizer.from_pretrained(ckpt)
model = AutoModelForCausalLM.from_pretrained(ckpt).to(dev).eval()
EOS = tok.convert_tokens_to_ids("</s>")
S = [l.rstrip("\n").split("\t") for l in open("../predict/set.tsv", encoding="utf-8")]

# 正解の語の残り（正解の文を同じ規則で区切ったもの。読みが合わない問題は None）
def gold_word(prefix, full, text):
    u = units(text)
    if not u or "".join(r for r, _, _ in u) != full:
        return None
    pos = 0
    for r, _, _ in u:
        pos += len(r)
        if pos >= len(prefix):
            return full[len(prefix):pos]
    return ""

KATA = re.compile(r"^[ァ-ヶー]*")
preds, t = {}, 0.0
for i, prefix, left, full, text in S:
    p = ("" + left[-40:] if left else "") + "" + prefix
    ids = tok(p, return_tensors="pt", add_special_tokens=False).input_ids.to(dev)
    t0 = time.time()
    with torch.no_grad():
        g = model.generate(ids, max_new_tokens=12, do_sample=False, eos_token_id=EOS, pad_token_id=1)
    t += time.time() - t0
    out = tok.decode(g[0, ids.shape[1]:], skip_special_tokens=False).split("</s>")[0]
    preds[i] = KATA.match(out).group(0)

cur = {}
for l in open("../predict/out_conf.tsv", encoding="utf-8", errors="replace"):
    r = l.rstrip("\n").split("\t") + ["", ""]
    cur[r[0]] = r[2]

for name, P in (("今の方法（small＋辞書＋確信度）", cur), ("学習したモデル（xsmall）", preds)):
    ok = ng = none = exact = gold_n = 0
    for i, prefix, left, full, text in S:
        m = P.get(i, "")
        truth = full[len(prefix):]
        g = gold_word(prefix, full, text)
        if g is not None:
            gold_n += 1
            exact += (m == g)
        if not m:
            none += 1
        elif truth.startswith(m):
            ok += 1
        else:
            ng += 1
    print(f"{name}: 当たり {ok} 外れ {ng} 出さない {none} 当たり率 {100 * ok / max(1, ok + ng):.0f}%  語の残りぴったり {exact}/{gold_n}")
print(f"学習したモデルの予想 平均 {1000 * t / len(S):.1f}ms（Mac・MPS、参考）")
for i, prefix, left, full, text in S[:25]:
    print(f"  {prefix[-10:]:>10} | 今:{cur.get(i, ''):<8} 学習:{preds[i]:<8} 正解の続き:{full[len(prefix):][:10]}")
