#!/usr/bin/env python3
"""Export a PyTorch KKCModel checkpoint (+ tokenizer JSON) to the mmap-friendly .kkcl binary format.

Supports:
  - fp32     : Full FP32 reference weights (for exact numerical parity checks)
  - fp16     : FP16 dense & n-gram weights, FP32 control params
  - matquant : Production mixed-precision + MatQuant nested 4-bit bit-planes
               (coda 6b, embed 5b, prelude 5b, engram_proj 4b, ng_table 8b/G32,
                loop body MATQUANT_BP4 2⊂3⊂4 bit / G64, control params FP32)
  - auto     : Uses matquant if qat_meta.json has scheme=='matquant', else fp16

Always runs strictly on CPU.
"""
from __future__ import annotations

import argparse
import json
import os
import struct
import sys
from pathlib import Path

os.environ.setdefault("CUDA_VISIBLE_DEVICES", "")
os.environ.setdefault("HIP_VISIBLE_DEVICES", "")

import numpy as np
import torch

MAGIC = b"KKCL0001"
VERSION = 1
ALIGN = 64

DTYPE_F32 = 0
DTYPE_F16 = 1
DTYPE_I64 = 2
DTYPE_QASYM_4 = 10
DTYPE_QASYM_5 = 11
DTYPE_QASYM_6 = 12
DTYPE_QASYM_8 = 13
DTYPE_MATQUANT_BP4 = 20

DTYPE_NAMES = {
    DTYPE_F32: "f32",
    DTYPE_F16: "f16",
    DTYPE_I64: "i64",
    DTYPE_QASYM_4: "q4_g64",
    DTYPE_QASYM_5: "q5_g64",
    DTYPE_QASYM_6: "q6_g64",
    DTYPE_QASYM_8: "q8",
    DTYPE_MATQUANT_BP4: "mq_bp4",
}

FLAG_HAS_MATQUANT = 1 << 0
FLAG_HAS_EXACT_NGRAM = 1 << 1


def align_up(n: int, a: int = ALIGN) -> int:
    return (n + a - 1) & ~(a - 1)


def pad_groups_np(w: np.ndarray, group_size: int) -> tuple[np.ndarray, int]:
    """Pad last dimension of 2D float32 array [R, D] to multiple of group_size -> [R, NG, G]."""
    assert w.ndim == 2
    R, D = w.shape
    g = min(group_size, D)
    pad = (g - (D % g)) % g
    if pad:
        w = np.pad(w, ((0, 0), (0, pad)), mode="constant", constant_values=0.0)
    ng = w.shape[1] // g
    return w.reshape(R, ng, g), g


def quantize_asym_groups(w: np.ndarray, bits: int, group_size: int) -> tuple[np.ndarray, np.ndarray, np.ndarray, int]:
    """Exact NumPy equivalent of qat.fake_quant_asym_ste quantization grid."""
    wf = np.ascontiguousarray(w, dtype=np.float32)
    x, g = pad_groups_np(wf, group_size)  # [R, NG, G]
    qmax = float((1 << bits) - 1)
    xmin = x.min(axis=-1, keepdims=True)
    xmax = x.max(axis=-1, keepdims=True)
    scale = np.maximum(xmax - xmin, 1e-8) / qmax
    # Match torch.round (round half to even, same as np.rint)
    q = np.clip(np.rint((x - xmin) / scale), 0.0, qmax).astype(np.uint8)
    scale_f16 = scale[..., 0].astype(np.float16).view(np.uint16)  # [R, NG]
    xmin_f16 = xmin[..., 0].astype(np.float16).view(np.uint16)    # [R, NG]
    return q, scale_f16, xmin_f16, g


def pack_qasym_8(w: np.ndarray, group_size: int) -> tuple[bytes, int]:
    q, sc, xm, g = quantize_asym_groups(w, 8, group_size)  # q: [R, NG, G]
    R, NG, G = q.shape
    n = R * NG
    sc_b = sc.reshape(n, 1).view(np.uint8)   # [n, 2]
    xm_b = xm.reshape(n, 1).view(np.uint8)   # [n, 2]
    q_b = q.reshape(n, G)                    # [n, G]
    packed = np.concatenate([sc_b, xm_b, q_b], axis=1)
    return packed.tobytes(), g


def pack_qasym_4(w: np.ndarray, group_size: int = 64) -> tuple[bytes, int]:
    assert group_size == 64
    q, sc, xm, g = quantize_asym_groups(w, 4, group_size)
    assert g == 64
    R, NG, _ = q.shape
    n = R * NG
    qf = q.reshape(n, 64)
    lo_hi = (qf[:, :32] & 0x0F) | ((qf[:, 32:] & 0x0F) << 4)  # [n, 32]
    sc_b = sc.reshape(n, 1).view(np.uint8)
    xm_b = xm.reshape(n, 1).view(np.uint8)
    packed = np.concatenate([sc_b, xm_b, lo_hi], axis=1)
    return packed.tobytes(), g


def pack_qasym_5(w: np.ndarray, group_size: int = 64) -> tuple[bytes, int]:
    assert group_size == 64
    q, sc, xm, g = quantize_asym_groups(w, 5, group_size)
    assert g == 64
    R, NG, _ = q.shape
    n = R * NG
    qf = q.reshape(n, 64)
    lo_hi = (qf[:, :32] & 0x0F) | ((qf[:, 32:] & 0x0F) << 4)  # [n, 32]
    hi1_bits = (qf >> 4) & 1                                   # [n, 64]
    # Pack 64 bits LSB-first into 8 bytes (little-endian uint64)
    hi1_bytes = np.packbits(hi1_bits, axis=1, bitorder="little")  # [n, 8]
    sc_b = sc.reshape(n, 1).view(np.uint8)
    xm_b = xm.reshape(n, 1).view(np.uint8)
    packed = np.concatenate([sc_b, xm_b, lo_hi, hi1_bytes], axis=1)
    return packed.tobytes(), g


def pack_qasym_6(w: np.ndarray, group_size: int = 64) -> tuple[bytes, int]:
    assert group_size in (32, 64), f"Unsupported QASYM_6 group_size: {group_size}"
    q, sc, xm, g = quantize_asym_groups(w, 6, group_size)
    assert g == group_size
    R, NG, _ = q.shape
    n = R * NG
    qf = q.reshape(n, g)
    half = g // 2
    qtr = g // 4
    lo_hi = (qf[:, :half] & 0x0F) | ((qf[:, half:] & 0x0F) << 4)  # [n, g/2]
    h = (qf >> 4) & 0x03                                           # [n, g]
    hi2 = (
        (h[:, 0:qtr])
        | (h[:, qtr : 2 * qtr] << 2)
        | (h[:, 2 * qtr : 3 * qtr] << 4)
        | (h[:, 3 * qtr : g] << 6)
    ).astype(np.uint8)                                             # [n, g/4]
    sc_b = sc.reshape(n, 1).view(np.uint8)
    xm_b = xm.reshape(n, 1).view(np.uint8)
    packed = np.concatenate([sc_b, xm_b, lo_hi, hi2], axis=1)      # G=64: 52B, G=32: 28B
    return packed.tobytes(), g


def pack_matquant_bp4(w: np.ndarray, group_size: int = 64) -> tuple[bytes, int]:
    """Pack 4-bit nested bit-planes: 5 contiguous 64B-aligned sub-arrays [meta, plane3, plane2, plane1, plane0].

    Matches qat.fake_quant_matquant_ste exactly:
      q4 = 8*b3 + 4*b2 + 2*b1 + b0
      active=4 -> (q4) * scale + xmin
      active=3 -> (8*b3 + 4*b2 + 2*b1 + 0.5) * scale + xmin
      active=2 -> (8*b3 + 4*b2 + 1.5) * scale + xmin
    """
    assert group_size == 64
    q, sc, xm, g = quantize_asym_groups(w, 4, group_size)
    assert g == 64
    R, NG, _ = q.shape
    n = R * NG
    qf = q.reshape(n, 64)
    meta = np.stack([sc.reshape(n), xm.reshape(n)], axis=1).tobytes()  # 4 * n bytes

    def pack_plane(bit_idx: int) -> bytes:
        bits = (qf >> bit_idx) & 1  # [n, 64]
        return np.packbits(bits, axis=1, bitorder="little").tobytes()  # 8 * n bytes

    parts = [meta, pack_plane(3), pack_plane(2), pack_plane(1), pack_plane(0)]
    buf = bytearray()
    for part in parts:
        buf.extend(part)
        rem = len(buf) % ALIGN
        if rem:
            buf.extend(b"\x00" * (ALIGN - rem))
    return bytes(buf), g


def classify_tensor(name: str, cfg: dict) -> str:
    lp = cfg["loop"]
    pre_end = int(lp.get("prelude", 0))
    rec_end = pre_end + int(lp.get("recur", 0))
    if name == "embed.weight":
        return "embed"
    if name == "ng_table":
        return "ng_table"
    if name.startswith("engram.") and (name.endswith(".wk.weight") or name.endswith(".wv.weight")):
        return "engram_proj"
    if name.startswith("blocks."):
        parts = name.split(".")
        bi = int(parts[1])
        rest = ".".join(parts[2:])
        if rest in ("attn.qkv.weight", "attn.o.weight", "up.weight", "down.weight"):
            if bi < pre_end:
                return "prelude"
            if bi < rec_end:
                return "loop"
            return "coda"
    return "ctrl"


def export_model(
    model_pt: Path,
    config_json: Path,
    tokenizer_json: Path,
    out_path: Path,
    mode: str = "auto",
    qat_meta_json: Path | None = None,
    group_size: int = 64,
    ng_group_size: int = 32,
    ng_bits: int = 0,
):
    cfg = json.loads(config_json.read_text(encoding="utf-8"))
    tok = json.loads(tokenizer_json.read_text(encoding="utf-8"))

    qat_meta = None
    if qat_meta_json and qat_meta_json.exists():
        qat_meta = json.loads(qat_meta_json.read_text(encoding="utf-8"))

    if mode == "auto":
        if qat_meta and qat_meta.get("scheme") == "matquant":
            mode = "matquant"
        else:
            mode = "fp16"

    if ng_bits <= 0:
        # Match qat.py MATQUANT_NONLOOP_BITS["ng_table"] = 6 unless qat_meta overrides
        if qat_meta and isinstance(qat_meta.get("ng_quant_bits"), int):
            ng_bits = int(qat_meta["ng_quant_bits"])
        else:
            ng_bits = 6

    sd = torch.load(model_pt, map_location="cpu", weights_only=False)
    if isinstance(sd, dict) and "model" in sd:
        sd = sd["model"]

    # Slice TPU/MXU-padded vocab rows (e.g. 5632 -> 5519) so mobile .kkcl has zero bloat
    tok_vocab = len(tok["tokens"])
    if "embed.weight" in sd:
        emb_rows = int(sd["embed.weight"].shape[0])
        if emb_rows > tok_vocab:
            sd["embed.weight"] = sd["embed.weight"][:tok_vocab].contiguous()
            print(f"Sliced padded embed.weight: {emb_rows} -> {tok_vocab} rows")
        cfg["vocab_size"] = int(sd["embed.weight"].shape[0])
    if "lm_head.weight" in sd and int(sd["lm_head.weight"].shape[0]) > tok_vocab:
        sd["lm_head.weight"] = sd["lm_head.weight"][:tok_vocab].contiguous()
    d_model = int(cfg["d_model"])
    ffn_hidden = int(cfg.get("ffn_hidden", 0))
    if ffn_hidden == 0:
        ffn_mult = float(cfg.get("ffn_mult", 8.0 / 3.0))
        ffn_hidden = int(round(ffn_mult * d_model / 64.0)) * 64
    cfg["ffn_dim"] = ffn_hidden

    lp = cfg["loop"]
    n_unique = (
        int(lp["prelude"]) + int(lp["recur"]) + int(lp["coda"])
        if int(lp.get("recur", 0)) > 0
        else int(cfg["n_layers"])
    )
    cfg["n_unique"] = n_unique
    if not cfg.get("layer_types"):
        cfg["layer_types"] = ["global"] * n_unique

    ng = cfg["ngram"]
    ng_enabled = bool(ng.get("enabled", False))
    exact_count = 0
    ng_rows_region = 0
    if ng_enabled:
        if "ng_exact_keys" in sd and sd["ng_exact_keys"].numel() > 0:
            exact_count = int(sd["ng_exact_keys"].shape[0])
        elif ng.get("exact_path"):
            ep = Path(ng["exact_path"])
            if not ep.exists():
                # Try relative to kkcexp root if checkpoint lives under runs/...
                for parent in model_pt.resolve().parents:
                    cand = parent / ng["exact_path"]
                    if cand.exists():
                        ep = cand
                        break
            if ep.exists():
                npz = np.load(ep)
                parts = [(np.int64(o) << 57) | npz[f"keys_{o}"].astype(np.int64) for o in ng["orders"]]
                ex_arr = np.sort(np.concatenate(parts)) if parts else np.zeros(0, dtype=np.int64)
                sd["ng_exact_keys"] = torch.from_numpy(ex_arr)
                exact_count = int(ex_arr.shape[0])
        ng_table_rows = int(sd["ng_table"].shape[0])
        ex_rows = exact_count * int(ng.get("exact_heads", 2))
        ng_rows_region = (ng_table_rows - ex_rows) // int(ng.get("regions", 1))
        ng["exact_count"] = exact_count
        ng["ng_rows_region"] = ng_rows_region
        ng_group_size = min(ng_group_size, int(ng["dim"]))

    # Tokenizer metadata
    tokens = tok["tokens"]
    types = tok["types"]
    tok2id = {t: i for i, t in enumerate(tokens)}
    slot_ids = [tok2id[f"⟨E{i}⟩"] for i in range(1, 17)]
    special_ids = {
        "pad": tok2id["[PAD]"],
        "bos": tok2id["<s>"],
        "eos": tok2id["</s>"],
        "unk": tok2id["[UNK]"],
        "byte0": tok2id["<0x00>"],
        "ent": tok2id["<ent>"],
        "yomi": tok2id["<yomi>"],
        "sub": tok2id["<sub>"],
        "ex": tok2id["<ex>"],
        "var": tok2id["<var>"],
        "lctx": tok2id["<lctx>"],
        "hyp": tok2id["<hyp>"],
        "in": tok2id["<in>"],
        "out": tok2id["<out>"],
        "newline": tok2id["<reserved_0>"],
        "tab": tok2id["<reserved_1>"],
        "prefix_mode": tok2id["<reserved_2>"],
        "final_mode": tok2id["<reserved_3>"],
        "rctx": tok2id.get("<reserved_4>", -1),
    }
    cls_ids = {
        c: tok2id[f"<cls:{c}>"]
        for c in ["製品", "社名", "人名", "地名", "作品", "サービス", "専門語", "その他"]
    }

    header_obj = {
        "format": "kkcl",
        "version": VERSION,
        "quant_mode": mode,
        "group_size": group_size,
        "ng_group_size": ng_group_size,
        "ng_bits": ng_bits,
        "config": cfg,
        "tokenizer": {
            "tokens": tokens,
            "types": types,
            "slot_ids": slot_ids,
            "special_ids": special_ids,
            "cls_ids": cls_ids,
        },
    }
    header_json = json.dumps(header_obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")

    # Serialize tensors
    tensor_blobs: list[tuple[str, int, tuple[int, ...], int, bytes]] = []
    has_matquant = False
    stats_bytes: dict[str, int] = {}

    for name, tensor in sd.items():
        # Skip auxiliary MTP heads if present (training only)
        if name.startswith("mtp."):
            continue
        t_cpu = tensor.detach().cpu()
        shape = tuple(int(s) for s in t_cpu.shape)

        if name in ("ng_meta", "ng_exact_keys"):
            arr = np.ascontiguousarray(t_cpu.numpy(), dtype=np.int64)
            tensor_blobs.append((name, DTYPE_I64, shape, 0, arr.tobytes()))
            stats_bytes["i64_meta"] = stats_bytes.get("i64_meta", 0) + arr.nbytes
            continue

        role = classify_tensor(name, cfg)

        if mode == "fp32" or role == "ctrl":
            arr = np.ascontiguousarray(t_cpu.float().numpy(), dtype=np.float32)
            tensor_blobs.append((name, DTYPE_F32, shape, 0, arr.tobytes()))
            stats_bytes[role + "_f32"] = stats_bytes.get(role + "_f32", 0) + arr.nbytes
        elif mode == "fp16":
            arr = np.ascontiguousarray(t_cpu.float().numpy(), dtype=np.float16)
            tensor_blobs.append((name, DTYPE_F16, shape, 0, arr.tobytes()))
            stats_bytes[role + "_f16"] = stats_bytes.get(role + "_f16", 0) + arr.nbytes
        elif mode == "matquant":
            w_np = t_cpu.float().numpy()
            if role == "loop":
                blob, g = pack_matquant_bp4(w_np, group_size=group_size)
                dt = DTYPE_MATQUANT_BP4
                has_matquant = True
            elif role == "coda":
                blob, g = pack_qasym_6(w_np, group_size=group_size)
                dt = DTYPE_QASYM_6
            elif role in ("embed", "prelude"):
                blob, g = pack_qasym_5(w_np, group_size=group_size)
                dt = DTYPE_QASYM_5
            elif role == "engram_proj":
                blob, g = pack_qasym_4(w_np, group_size=group_size)
                dt = DTYPE_QASYM_4
            elif role == "ng_table":
                if ng_bits == 6 and ng_group_size in (32, 64):
                    blob, g = pack_qasym_6(w_np, group_size=ng_group_size)
                    dt = DTYPE_QASYM_6
                else:
                    blob, g = pack_qasym_8(w_np, group_size=ng_group_size)
                    dt = DTYPE_QASYM_8
            else:
                arr = np.ascontiguousarray(w_np, dtype=np.float32)
                blob, g, dt = arr.tobytes(), 0, DTYPE_F32
            tensor_blobs.append((name, dt, shape, g, blob))
            dt_tag = f"q6_g{g}" if dt == DTYPE_QASYM_6 else DTYPE_NAMES[dt]
            key = f"{role}_{dt_tag}"
            stats_bytes[key] = stats_bytes.get(key, 0) + len(blob)
        else:
            raise ValueError(f"Unsupported mode: {mode}")

    flags = 0
    if has_matquant:
        flags |= FLAG_HAS_MATQUANT
    if exact_count > 0:
        flags |= FLAG_HAS_EXACT_NGRAM

    # Compute file offsets (all 64-byte aligned)
    file_header_size = 64
    header_json_off = file_header_size
    toc_off = align_up(header_json_off + len(header_json))
    toc_entry_size = 128
    data_cursor = align_up(toc_off + len(tensor_blobs) * toc_entry_size)

    toc_entries = []
    for name, dt, shape, g, blob in tensor_blobs:
        name_b = name.encode("utf-8")
        if len(name_b) >= 64:
            raise ValueError(f"Tensor name too long (>=64 bytes): {name}")
        padded_shape = list(shape) + [0] * (4 - len(shape))
        entry = struct.pack(
            "<64sII4QIIQQ",
            name_b,
            dt,
            len(shape),
            padded_shape[0],
            padded_shape[1],
            padded_shape[2],
            padded_shape[3],
            g,
            0,
            data_cursor,
            len(blob),
        )
        assert len(entry) == toc_entry_size
        toc_entries.append((entry, data_cursor, blob))
        data_cursor = align_up(data_cursor + len(blob))

    file_header = struct.pack(
        "<8sIIQQQI5I",
        MAGIC,
        VERSION,
        flags,
        header_json_off,
        len(header_json),
        toc_off,
        len(tensor_blobs),
        0, 0, 0, 0, 0,
    )
    assert len(file_header) == file_header_size

    out_path.parent.mkdir(parents=True, exist_ok=True)
    with open(out_path, "wb") as f:
        f.write(file_header)
        f.write(header_json)
        if f.tell() < toc_off:
            f.write(b"\x00" * (toc_off - f.tell()))
        for entry, _, _ in toc_entries:
            f.write(entry)
        for _, off, blob in toc_entries:
            if f.tell() < off:
                f.write(b"\x00" * (off - f.tell()))
            f.write(blob)
        # Pad final length to 64B
        rem = f.tell() % ALIGN
        if rem:
            f.write(b"\x00" * (ALIGN - rem))

    total_mb = out_path.stat().st_size / (1024 * 1024)
    print(f"Exported {out_path} ({total_mb:.2f} MB, mode={mode}, tensors={len(tensor_blobs)}, exact_keys={exact_count})")
    for k, v in sorted(stats_bytes.items()):
        print(f"  {k:24s}: {v / (1024 * 1024):6.2f} MB")


def main():
    ap = argparse.ArgumentParser(description="Export PyTorch KKCModel checkpoint to .kkcl binary format")
    ap.add_argument("--ckpt-dir", type=Path, help="Checkpoint directory containing model.pt & config.json")
    ap.add_argument("--model-pt", type=Path, help="Explicit path to model.pt")
    ap.add_argument("--config-json", type=Path, help="Explicit path to config.json")
    ap.add_argument("--qat-meta", type=Path, help="Optional path to qat_meta.json")
    ap.add_argument("--tokenizer", type=Path, required=True, help="Path to tokenizer JSON (e.g. tok_w0.json)")
    ap.add_argument("--out", type=Path, required=True, help="Output .kkcl file path")
    ap.add_argument("--mode", choices=["auto", "fp32", "fp16", "matquant"], default="auto")
    ap.add_argument("--group-size", type=int, default=64)
    ap.add_argument("--ng-group-size", type=int, default=32)
    ap.add_argument("--ng-bits", type=int, choices=[0, 6, 8], default=0,
                    help="ng_table quantization bits in matquant mode (0=auto: 6-bit per MATQUANT_NONLOOP_BITS)")
    args = ap.parse_args()

    model_pt = args.model_pt or (args.ckpt_dir / "model.pt" if args.ckpt_dir else None)
    config_json = args.config_json or (args.ckpt_dir / "config.json" if args.ckpt_dir else None)
    qat_meta = args.qat_meta or (args.ckpt_dir / "qat_meta.json" if args.ckpt_dir else None)
    if not model_pt or not config_json:
        ap.error("Provide --ckpt-dir or both --model-pt and --config-json")

    export_model(
        model_pt=model_pt,
        config_json=config_json,
        tokenizer_json=args.tokenizer,
        out_path=args.out,
        mode=args.mode,
        qat_meta_json=qat_meta,
        group_size=args.group_size,
        ng_group_size=args.ng_group_size,
        ng_bits=args.ng_bits,
    )


if __name__ == "__main__":
    main()
