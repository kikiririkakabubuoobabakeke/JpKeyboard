"""zenz-v3.1-xsmall を「打ちかけの読み → その語の残り + </s>」に学習させる（全体を学習）。"""
import json, math, random, sys, time
import torch
from transformers import AutoTokenizer, AutoModelForCausalLM

BASE, OUT = sys.argv[1], sys.argv[2]
EPOCHS = float(sys.argv[3]) if len(sys.argv) > 3 else 1.0
# ROCm（AMD）の PyTorch も torch.cuda として見える
dev = "cuda" if torch.cuda.is_available() else "mps" if torch.backends.mps.is_available() else "cpu"
# GPU メモリの上限（--mem=13 なら 13GB まで）。画面にも同じ GPU を使っているので、使い切らないようにする
MEM_GB = float(next((a.split("=")[1] for a in sys.argv if a.startswith("--mem=")), 0))
if dev == "cuda" and MEM_GB > 0:
    total = torch.cuda.get_device_properties(0).total_memory / 2**30
    torch.cuda.set_per_process_memory_fraction(min(1.0, MEM_GB / total))
LR = float(next((a.split("=")[1] for a in sys.argv if a.startswith("--lr=")), 1e-4))
SEQ = 128  # 1つの例の長さの上限
# --fixed-len：長さを SEQ にそろえる（遅くなる。GPU メモリが増え続けるときだけ使う）
FIXED_LEN = "--fixed-len" in sys.argv
# --empty-cache：200ステップごとに使っていない GPU メモリを手放す（少し遅くなる）
EMPTY_CACHE = "--empty-cache" in sys.argv
print("device", dev, torch.cuda.get_device_name(0) if dev == "cuda" else "", flush=True)
tok = AutoTokenizer.from_pretrained(BASE)
model = AutoModelForCausalLM.from_pretrained(BASE).to(dev)
EOS = tok.convert_tokens_to_ids("</s>")
PAD = 1


def prompt(left, prefix):
    return ("" + left if left else "") + "" + prefix


def encode(e):
    p = tok(prompt(e["left"], e["prefix"]), add_special_tokens=False).input_ids[-100:]
    t = tok(e["target"], add_special_tokens=False).input_ids + [EOS] if e["target"] else [EOS]
    t = t[: SEQ - len(p)]
    return p + t, [-100] * len(p) + t


def load(path):
    return [encode(json.loads(l)) for l in open(path, encoding="utf-8")]


train, val = load("train.jsonl"), load("val.jsonl")
print("examples", len(train), len(val), flush=True)
# --bf16：計算を bf16 で行う（RX 9070 XT などで速くなる。重みと最適化は fp32 のまま）
BF16 = "--bf16" in sys.argv and dev == "cuda"
BS = int(next((a.split("=")[1] for a in sys.argv if a.startswith("--bs=")), 64))
steps = int(len(train) * EPOCHS / BS)
opt = torch.optim.AdamW(model.parameters(), lr=LR, weight_decay=0.01)
sched = torch.optim.lr_scheduler.LambdaLR(opt, lambda s: min(1.0, s / 300) * max(0.05, 1 - s / steps))


def batch(items):
    # 長さを16刻みにそろえる（形が毎回変わると、MPS は計算の準備をやり直して遅くなる）
    n = SEQ if FIXED_LEN else (max(len(x) for x, _ in items) + 15) // 16 * 16
    ids = torch.full((len(items), n), PAD)
    lab = torch.full((len(items), n), -100)
    att = torch.zeros((len(items), n), dtype=torch.long)
    for i, (x, y) in enumerate(items):
        ids[i, : len(x)] = torch.tensor(x)
        lab[i, : len(y)] = torch.tensor(y)
        att[i, : len(x)] = 1
    return ids.to(dev), lab.to(dev), att.to(dev)


@torch.no_grad()
def evaluate():
    model.eval()
    tot = cnt = 0.0
    exact = 0
    for i in range(0, len(val), 128):
        ids, lab, att = batch(val[i : i + 128])
        out = model(input_ids=ids, attention_mask=att, labels=lab)
        n = (lab[:, 1:] != -100).sum().item()
        tot += out.loss.item() * n
        cnt += n
        # 正解の語の残りを、1文字ずつ全部当てたか（教師強制での一致）
        pred = out.logits[:, :-1].argmax(-1)
        mask = lab[:, 1:] != -100
        exact += ((pred == lab[:, 1:]) | ~mask).all(dim=1).sum().item()
    model.train()
    return tot / cnt, exact / len(val)


print("before", evaluate(), flush=True) if "--skip-before" not in sys.argv else None
model.train()
order = list(range(len(train)))
rng = random.Random(0)
step, t0 = 0, time.time()
while step < steps:
    rng.shuffle(order)
    for i in range(0, len(order) - BS + 1, BS):
        ids, lab, att = batch([train[j] for j in order[i : i + BS]])
        with torch.autocast(device_type="cuda", dtype=torch.bfloat16, enabled=BF16):
            loss = model(input_ids=ids, attention_mask=att, labels=lab).loss
        loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        opt.step(); sched.step(); opt.zero_grad()
        step += 1
        if dev == "cuda" and EMPTY_CACHE and step % 200 == 0:
            torch.cuda.empty_cache()
        if step % 100 == 0 and step < 500:
            print(f"step {step}/{steps} {time.time() - t0:.0f}s", flush=True)
        if step % 1000 == 0 or step == steps:
            vl, ex = evaluate()
            print(f"step {step}/{steps} loss {loss.item():.3f} val {vl:.3f} 全部一致 {ex:.3f} {time.time() - t0:.0f}s", flush=True)
            model.save_pretrained(OUT)
            tok.save_pretrained(OUT)
        if step >= steps:
            break
model.save_pretrained(OUT)
tok.save_pretrained(OUT)
print("saved", OUT, flush=True)
