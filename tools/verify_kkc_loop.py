#!/usr/bin/env python3
"""CPU-only numerical parity & decoding verification: PyTorch KKCModel vs C++ kkc_loop engine.

Verifies:
  1. BF16 25M (FP32 & FP16 exports)
  2. Exact+Hash hybrid 25M (FP32 & FP16 exports, testing exact n-gram binary search + hash fallback)
  3. MatQuant 25M (packed mixed-precision + MATQUANT_BP4 nested bit-planes across [4,4,4], [3,2,4], [2,2,2])
  4. Real Japanese sentences, context disambiguation, user dictionary <ent> slots (P1),
     soft keystroke noise (top-3 alt_ids/alt_w + entropy buckets), prefix/final mode, and multi-step KV/Canon/Engram histories.

STRICTLY CPU ONLY (CUDA_VISIBLE_DEVICES="" HIP_VISIBLE_DEVICES="").
"""
from __future__ import annotations

import argparse
import json
import os
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

os.environ["CUDA_VISIBLE_DEVICES"] = ""
os.environ["HIP_VISIBLE_DEVICES"] = ""
os.environ.setdefault("OPENBLAS_NUM_THREADS", "1")
os.environ.setdefault("OMP_NUM_THREADS", "4")

import numpy as np
import torch

# Add kkcexp to import path (read-only)
KKCEXP_ROOT = Path("/home/sasaki/kkc/kkcexp")
if str(KKCEXP_ROOT) not in sys.path:
    sys.path.insert(0, str(KKCEXP_ROOT))

from kkcexp.model.config import ModelConfig
from kkcexp.model.model import KKCModel, KVCache
from kkcexp.model.qat import apply_qat
from kkcexp.tok.tokenizer import Tokenizer
from kkcexp.data.examples import Record, Entry, encode_record, SEG_OUT


def build_alt_arrays(ids: list[int], noise: dict[int, list[tuple[int, float]]]):
    M = len(ids)
    ai = np.zeros((M, 3), dtype=np.int32)
    aw = np.zeros((M, 3), dtype=np.float32)
    ai[:, 0] = np.array(ids, dtype=np.int32)
    aw[:, 0] = 1.0
    for p, cands in (noise or {}).items():
        if p >= M:
            continue
        ai[p, :] = 0
        aw[p, :] = 0.0
        for j, (t, w) in enumerate(cands[:3]):
            ai[p, j] = int(t)
            aw[p, j] = float(w)
        s = float(aw[p].sum())
        if s > 0:
            aw[p] /= s
    return ai, aw


def load_pytorch_model(ckpt_dir: Path, tok: Tokenizer, use_matquant: bool = False):
    cfg = ModelConfig.load(ckpt_dir / "config.json")
    sd = torch.load(ckpt_dir / "model.pt", map_location="cpu", weights_only=False)
    if isinstance(sd, dict) and "model" in sd:
        sd = sd["model"]
    # Build model on CPU (handle ng_exact_keys shape mismatch if exact_path isn't relative to cwd)
    model = KKCModel(cfg, slot_ids=tok.slot_ids)
    if "ng_exact_keys" in sd and (model.ng_exact_keys is None or model.ng_exact_keys.shape != sd["ng_exact_keys"].shape):
        model.register_buffer("ng_exact_keys", torch.zeros_like(sd["ng_exact_keys"]), persistent=True)
        model.ng_table = torch.nn.Parameter(torch.zeros_like(sd["ng_table"]))
        model.ng_rows_region = (sd["ng_table"].shape[0] - sd["ng_exact_keys"].shape[0] * cfg.ngram.exact_heads) // cfg.ngram.regions
    model.load_state_dict(sd, strict=True)
    model.eval()
    ctrl = None
    if use_matquant:
        ctrl = apply_qat(model, "matquant", group_size=64)
        model.eval()
    return model, ctrl


def make_test_cases(tok: Tokenizer) -> list[tuple[str, Record]]:
    cases = []
    # 1. Context-dependent sentence
    cases.append((
        "context_haisha",
        Record(type="N4", entries=[], lctx=["歯", "が", "痛", "い", "の", "で", "、"],
               reading="キョウハイシャニイク", out=[], prefix=False),
    ))
    # 2. General sentence from eval12_w0
    eval_dir = KKCEXP_ROOT / "work" / "eval12_w0"
    if (eval_dir / "general.jsonl").exists():
        lines = (eval_dir / "general.jsonl").read_text(encoding="utf-8").splitlines()
        cases.append(("eval_general_1", Record.from_json(json.loads(lines[1]))))
        cases.append(("eval_general_2", Record.from_json(json.loads(lines[2]))))
    # 3. Real newword_P1 record with 13 user dictionary <ent> slots!
    if (eval_dir / "newword_P1.jsonl").exists():
        lines = (eval_dir / "newword_P1.jsonl").read_text(encoding="utf-8").splitlines()
        cases.append(("eval_newword_P1", Record.from_json(json.loads(lines[0]))))
    # 4. Real noisy record with top-3 soft keystroke noise & entropy buckets!
    if (eval_dir / "noisy.jsonl").exists():
        lines = (eval_dir / "noisy.jsonl").read_text(encoding="utf-8").splitlines()
        cases.append(("eval_noisy", Record.from_json(json.loads(lines[0]))))
    # 5. Prefix mode (<reserved_2>)
    cases.append((
        "prefix_mode",
        Record(type="N4", entries=[], lctx=["今日", "は"],
               reading="キョウハイシャニ", out=[], prefix=True),
    ))
    # 6. Right context (<reserved_4> <rctx>)
    cases.append((
        "v4_rctx_igai_outside",
        Record(type="N4", entries=[], lctx=[], rctx=["の", "選択", "肢"],
               reading="イガイ", out=[], prefix=False),
    ))
    cases.append((
        "v4_rctx_igai_surprising",
        Record(type="N4", entries=[], lctx=[], rctx=["な", "結果"],
               reading="イガイ", out=[], prefix=False),
    ))
    cases.append((
        "v4_rctx_tabe_ru",
        Record(type="N4", entries=[], lctx=[], rctx=["る"],
               reading="タベ", out=[], prefix=False),
    ))
    return cases


@torch.no_grad()
def verify_model(
    label: str,
    ckpt_dir: Path,
    kkcl_path: Path,
    tok: Tokenizer,
    cli_bin: Path,
    cases: list[tuple[str, Record]],
    use_matquant: bool = False,
    schedules: list[list[int]] | None = None,
    threads: int = 4,
    decode_steps: int = 32,
):
    model, ctrl = load_pytorch_model(ckpt_dir, tok, use_matquant=use_matquant)
    pt_flag = bool(model.cfg.prefix_token)
    schedules = schedules or [[4, 4, 4]]

    print(f"\n==================== {label} ====================")
    print(f"  ckpt : {ckpt_dir}")
    print(f"  kkcl : {kkcl_path} ({kkcl_path.stat().st_size / (1024*1024):.2f} MB)")

    all_ok = True
    for sched in schedules:
        if ctrl is not None:
            ctrl.set_step_bits(sched)

        # Run PyTorch greedy rollouts & collect exact (alt_ids, alt_w, seg) steps to replay in C++
        pt_results = []
        parity_steps_all = []
        for cname, rec in cases:
            ids, seg, noise = encode_record(tok, rec, with_output=False, prefix_token=pt_flag)
            ai0, aw0 = build_alt_arrays(ids, noise)
            sg0 = np.array(seg, dtype=np.int8)

            cache = KVCache(model.cfg, B=1, Tmax=512, device=torch.device("cpu"), dtype=torch.float32)
            # Step 0: prefill prompt
            h = model.forward_step(
                torch.from_numpy(ai0[None]).long(),
                torch.from_numpy(aw0[None]).float(),
                torch.from_numpy(sg0[None]).long(),
                cache,
            )
            lg0 = model.logits(h[0, -1:]).squeeze(0).float().numpy()[:len(tok.tokens)]  # [V]

            steps_for_cpp = [(ai0, aw0, sg0, 0)]
            pt_logits_list = [lg0]
            gen_toks = []
            cur_lg = lg0
            for _ in range(decode_steps):
                nxt = int(np.argmax(cur_lg))
                if nxt == tok.eos:
                    break
                gen_toks.append(nxt)
                ai_s = np.array([[nxt, 0, 0]], dtype=np.int32)
                aw_s = np.array([[1.0, 0.0, 0.0]], dtype=np.float32)
                sg_s = np.array([SEG_OUT], dtype=np.int8)
                h = model.forward_step(
                    torch.from_numpy(ai_s[None]).long(),
                    torch.from_numpy(aw_s[None]).float(),
                    torch.from_numpy(sg_s[None]).long(),
                    cache,
                )
                cur_lg = model.logits(h[0, -1:]).squeeze(0).float().numpy()[:len(tok.tokens)]
                steps_for_cpp.append((ai_s, aw_s, sg_s, 0))
                pt_logits_list.append(cur_lg)

            slots = [""] * 16
            for e in rec.entries:
                slots[e.slot] = e.surface
            pt_text = tok.decode(gen_toks, slots)
            pt_results.append((cname, pt_logits_list, gen_toks, pt_text, slots))
            parity_steps_all.append(steps_for_cpp)

        # Write parity binary input and run C++ engine
        with tempfile.TemporaryDirectory() as td:
            in_bin = Path(td) / "parity_in.bin"
            out_bin = Path(td) / "parity_out.bin"
            with open(in_bin, "wb") as f:
                f.write(struct.pack("<I", len(parity_steps_all)))
                for steps in parity_steps_all:
                    f.write(struct.pack("<II", len(steps), len(sched)))
                    for b in sched:
                        f.write(struct.pack("<i", b))
                    for ai, aw, sg, all_lg in steps:
                        M = ai.shape[0]
                        f.write(struct.pack("<II", M, all_lg))
                        f.write(ai.tobytes())
                        f.write(aw.tobytes())
                        f.write(sg.tobytes())

            subprocess.run(
                [str(cli_bin), "--model", str(kkcl_path), "--threads", str(threads),
                 "--parity-in", str(in_bin), "--parity-out", str(out_bin)],
                check=True,
            )

            with open(out_bin, "rb") as f:
                (V,) = struct.unpack("<I", f.read(4))
                cpp_all = []
                for steps in parity_steps_all:
                    case_lgs = []
                    for _ in steps:
                        (rows,) = struct.unpack("<I", f.read(4))
                        arr = np.frombuffer(f.read(rows * V * 4), dtype=np.float32).reshape(rows, V)
                        case_lgs.append(arr[0])
                    cpp_all.append(case_lgs)

        # Compare logits & greedy argmax token-by-token
        max_diffs, mean_diffs, cos_sims = [], [], []
        top1_matches, top1_total = 0, 0
        exact_str_matches = 0
        print(f"  --- Schedule {sched} ---")
        for (cname, pt_lgs, pt_toks, pt_text, slots), cpp_lgs in zip(pt_results, cpp_all):
            c_max = 0.0
            c_cos_min = 1.0
            cpp_toks = []
            for p_lg, c_lg in zip(pt_lgs, cpp_lgs):
                diff = np.abs(p_lg - c_lg)
                md = float(diff.max())
                c_max = max(c_max, md)
                max_diffs.append(md)
                mean_diffs.append(float(diff.mean()))
                cos = float(np.dot(p_lg, c_lg) / (np.linalg.norm(p_lg) * np.linalg.norm(c_lg) + 1e-12))
                c_cos_min = min(c_cos_min, cos)
                cos_sims.append(cos)
                p_top = int(np.argmax(p_lg))
                c_top = int(np.argmax(c_lg))
                top1_total += 1
                if p_top == c_top:
                    top1_matches += 1
                if c_top != tok.eos and len(cpp_toks) < len(pt_toks):
                    cpp_toks.append(c_top)
            cpp_text = tok.decode(cpp_toks, slots)
            same_txt = (pt_text == cpp_text)
            if same_txt:
                exact_str_matches += 1
            print(f"    {cname:16s} | max_diff={c_max:.3e} min_cos={c_cos_min:.7f} | match={same_txt} | out={pt_text[:30]}")
            if not same_txt:
                print(f"      PT : {pt_text}")
                print(f"      CPP: {cpp_text}")

        print(f"  Summary {sched}: max_abs_diff={max(max_diffs):.3e}, mean_abs_diff={np.mean(mean_diffs):.3e}, "
              f"min_cos={min(cos_sims):.7f}, top1={top1_matches}/{top1_total}, exact_decode={exact_str_matches}/{len(cases)}")
        cos_thresh = 0.995 if use_matquant else 0.9999
        if min(cos_sims) < cos_thresh or top1_matches != top1_total:
            all_ok = False
    return all_ok


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cli", type=Path, default=Path("/mnt/d/JpKeyboard/core/build-linux/kkc_loop_cli"))
    ap.add_argument("--export-dir", type=Path, default=Path("/mnt/e/kkc_data/export_test"))
    ap.add_argument("--tokenizer", type=Path, default=KKCEXP_ROOT / "work" / "tok_w0.json")
    ap.add_argument("--threads", type=int, default=4)
    args = ap.parse_args()

    torch.set_num_threads(min(4, args.threads))
    tok = Tokenizer.load(args.tokenizer)
    cases = make_test_cases(tok)

    ok = True
    ok &= verify_model(
        "1. BF16 25M (FP32 reference export)",
        KKCEXP_ROOT / "runs/ab25m_v2data/l25_v2data_2layer_reg2",
        args.export_dir / "bf16_25m_f32.kkcl",
        tok, args.cli, cases, use_matquant=False, threads=args.threads,
    )
    ok &= verify_model(
        "2. BF16 25M (FP16 export)",
        KKCEXP_ROOT / "runs/ab25m_v2data/l25_v2data_2layer_reg2",
        args.export_dir / "bf16_25m_f16.kkcl",
        tok, args.cli, cases, use_matquant=False, threads=args.threads,
    )
    ok &= verify_model(
        "3. Exact+Hash Hybrid 25M (FP16 export)",
        KKCEXP_ROOT / "runs/l25_eng_exact_hybrid",
        args.export_dir / "exact_hybrid_25m_f16.kkcl",
        tok, args.cli, cases, use_matquant=False, threads=args.threads,
    )
    ok &= verify_model(
        "4. MatQuant 25M (Nested 2/3/4-bit Bit-Planes + Mixed Precision)",
        KKCEXP_ROOT / "runs/ab25m_v2data/qat_matquant",
        args.export_dir / "matquant_25m.kkcl",
        tok, args.cli, cases, use_matquant=True,
        schedules=[[4, 4, 4], [3, 2, 4], [2, 2, 2]],
        threads=args.threads,
    )

    if not ok:
        print("\n[PARITY FAILED]")
        sys.exit(1)
    print("\n[ALL PARITY CHECKS PASSED!]")


if __name__ == "__main__":
    main()
