"""文脈なしで1語を打つ場面（wordset.tsv）での評価。
ぴったり：語の残りを過不足なく当てた（語を全部打ってあれば「出さない」が正解）
付け足し：語の残りまでは合っているが、その先（「です」など）まで付け足した
足りない：語の途中で止めた   違う語：それ以外
引数：モデルのチェックポイント（なしなら今の方法だけ）"""
import json, re, sys
S = [l.rstrip("\n").split("\t") for l in open("wordset.tsv", encoding="utf-8")]
preds = {}
cur = {l.split("\t")[0]: (l.rstrip("\n").split("\t") + ["", ""])[2] for l in open("wordset_cur.tsv", encoding="utf-8", errors="replace")}
methods = [("今の方法（small＋辞書＋確信度）", cur)]
if len(sys.argv) > 1:
    import torch
    from transformers import AutoTokenizer, AutoModelForCausalLM
    ckpt = sys.argv[1]
    dev = "cuda" if torch.cuda.is_available() else "mps" if torch.backends.mps.is_available() else "cpu"
    tok = AutoTokenizer.from_pretrained(ckpt); m = AutoModelForCausalLM.from_pretrained(ckpt).to(dev).eval()
    EOS = tok.convert_tokens_to_ids("</s>"); KATA = re.compile(r"^[ァ-ヶー]*")
    for i, prefix, gold, surf in S:
        ids = tok("" + prefix, return_tensors="pt", add_special_tokens=False).input_ids.to(dev)
        with torch.no_grad():
            g = m.generate(ids, max_new_tokens=12, do_sample=False, eos_token_id=EOS, pad_token_id=1)
        preds[i] = KATA.match(tok.decode(g[0, ids.shape[1]:]).split("</s>")[0]).group(0)
    methods.append((f"学習したモデル（{ckpt}）", preds))
for name, P in methods:
    c = {"ぴったり": 0, "付け足し": 0, "足りない": 0, "違う語": 0}
    for i, prefix, gold, surf in S:
        p = P.get(i, "")
        if p == gold: c["ぴったり"] += 1
        elif p.startswith(gold): c["付け足し"] += 1
        elif gold.startswith(p): c["足りない"] += 1
        else: c["違う語"] += 1
    print(name, c)
if preds:
    for i, prefix, gold, surf in S[:20]:
        print(f"  {prefix:>8}（{surf}）| 今:{cur.get(i,''):<8} 学習:{preds[i]:<8} 正解:{gold}")
