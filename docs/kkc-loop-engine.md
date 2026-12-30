# Looped Transformer KKC CPU Inference Engine (`kkc_loop`)

Pure C++17, zero-dependency CPU inference engine and `.kkcl` model exporter for the frozen Looped Transformer Japanese Kana-Kanji Conversion (KKC) architecture.

## Supported Architecture

- **Looped Transformer**: parameterized `prelude / recur × T / coda` (`block` or `immediate` granularity), SwiGLU FFN, RMSNorm, RoPE, MHA/GQA, global/local/segment attention masks.
- **Canon AC**: 4-tap depthwise causal convolutions (`canonA`, `canonC`) with per-scheduled-layer causal history buffers.
- **StepEmb**: `loop_step_emb [T, d]` added at loop entry + per-iteration `iter_norm1` / `iter_norm2` RMSNorm weight deltas.
- **AttnRes**: Kimi-style attention-weighted residual pooling (`attn_res_pools`) across scheduled layer states.
- **2-Layer / 2-Region Engram**: `layers=[loop_entry, coda_entry]`, `in_loop="first"`, `regions=2`, orders `[2,3,4]`, short dilated causal conv + key-value gate, supporting both **Hash-only** and **Exact + low-freq Hash hybrid** (`ng_exact_keys` binary search + `ng_meta` hash + mmap'd `ng_table`).
- **Prefix/Final Mode & KV-Cache Prefix Reuse**: `<reserved_2>` (prefix) / `<reserved_3>` (final) right before `<out>`, preserving prompt KV/Canon/Engram cache up to `<in>`.
- **Soft Keystroke Input & User Dictionary Slots**: top-3 `alt_ids / alt_w` weighted embedding sum + entropy bucket embedding (`ent_emb`), and `<ent> ⟨E1⟩..⟨E16⟩ <yomi> <sub> <ex> <cls>` slot resolution.
- **Mixed-Precision + MatQuant Nested Bit-Planes (`.kkcl`)**:
  - `coda` 6-bit, `embed`/`prelude` 5-bit, `engram_proj` 4-bit (group-64 asymmetric), `ng_table` 8-bit (group-32 asymmetric, mmap'd), tiny control params FP32.
  - Loop body (`loop_qkv`, `loop_o`, `loop_up`, `loop_down`): single 4-bit nested bit-plane tensor (`MATQUANT_BP4`, 5 contiguous 64-byte-aligned arrays `[meta, plane3, plane2, plane1, plane0]`). At runtime, `[2,2,2]` never reads `plane1`/`plane0` (50% fewer bit-plane bytes), `[3,2,4]` slices 3/2/4 planes dynamically with zero extra memory.

## Building

### Linux / WSL (Make, no CMake required)
```bash
make -C core -j4 all
# Portable AVX2 build (non-AVX-512 CPUs):
make -C core -j4 ARCH_FLAGS="-mavx2 -mfma -mf16c" all
```

### CMake (Windows / Linux / Android NDK)
`kkc_loop_core` is built automatically as part of `core/CMakeLists.txt` (`KKC_LOOP_BUILD_TOOLS=ON` builds `kkc_loop_cli` and `kkc_loop_test`).

### Android (`arm64-v8a` / Android 15+ 16 KB page support)
- **ARM64 NEON SIMD kernels** (`-march=armv8.2-a+dotprod+fp16+i8mm`, no SVE for Snapdragon 8 Elite / Oryon compatibility): hand-tuned NEON implementations for `MATQUANT_BP4` (with 4-token prefill micro-batching and zero-touch bit-plane skipping), `Q4`/`Q5`/`Q6`/`Q8`, hardware `vcvt_f32_f16` FP16 ops, RMSNorm, and `dot`/`axpy`.
- **Tree-batched refine**: `kkc_loop_refine` keeps the verified draft, the extra dictionary drafts and the branch alternatives as one token tree after the prompt, so shared prefixes are computed once and every candidate advances in the same forward. Alternatives guess their tail from the accepted text and only re-run where the guess was wrong. Candidates and scores equal one-by-one scoring with `kkc_loop_score`.
- **i8mm batches**: with 2+ tokens the group-64 kernels use `smmla` (2 rows × 2 tokens); a single token uses `sdot`. Both sum each group as integers first, so scores do not depend on how tokens are batched.
- **Unpacked loop weights on ARM64**: `MATQUANT_BP4` tensors are expanded once at load to one byte per weight (about 10 MB for the 25M model) instead of re-assembling bit-planes on every multiply. 2/3-bit schedules mask the low bits of the same buffer, so results are identical. x86 still reads the bit-planes directly.
- **Direct APK `mmap` (`kkc_loop_model_load_fd`)**: `app/build.gradle.kts` sets `noCompress += "kkcl"` so `.kkcl` models in `models/` are mapped straight from `AssetFileDescriptor` without extracting to internal storage, with automatic `sysconf(_SC_PAGESIZE)` rounding for 16 KB page devices.
- **FP16 KV cache** (`fp16Kv = true` by default in `NativeLoopConverter` / `jpconv_loop_adapter`): halves KV cache RAM and attention memory bandwidth on mobile.
- **JNI / Kotlin bridge**: `app/src/main/cpp/jpconv_jni.cpp` + `app/src/main/java/dev/jpkeyboard/engine/NativeLoopConverter.kt`.

## Exporting PyTorch Checkpoints (CPU-only)

```bash
CUDA_VISIBLE_DEVICES="" HIP_VISIBLE_DEVICES="" /home/sasaki/kkc/.venv/bin/python \
  tools/export_kkc_loop.py \
  --ckpt-dir /home/sasaki/kkc/kkcexp/runs/ab25m_v2data/qat_matquant \
  --tokenizer /home/sasaki/kkc/kkcexp/work/tok_w0.json \
  --out /mnt/e/kkc_data/export_test/matquant_25m.kkcl \
  --mode matquant
```
Supported `--mode` values: `auto`, `matquant`, `fp16`, `fp32`.

## Running CLI, Tests, Benchmarks, and Parity Checks

```bash
# Single conversion
core/build-linux/kkc_loop_cli --model /mnt/e/kkc_data/export_test/matquant_25m.kkcl \
  --lctx "歯が痛いので、" --reading "きょうはいしゃにいく" --bits 4,4,4 --beam 4 --threads 4

# Testset evaluation
core/build-linux/kkc_loop_cli --model /mnt/e/kkc_data/export_test/matquant_25m.kkcl \
  --testset testset/conversion.tsv --bits 3,2,4 --beam 1 --threads 4

# CPU latency benchmark ([4,4,4], [3,2,4], [2,2,2] + incremental KV-reuse)
core/build-linux/kkc_loop_cli --model /mnt/e/kkc_data/export_test/matquant_25m.kkcl \
  --bench --threads 4 --iters 10

# C++ unit & integration tests
core/build-linux/kkc_loop_test /mnt/e/kkc_data/export_test/matquant_25m.kkcl

# PyTorch CPU vs C++ numerical parity verification
CUDA_VISIBLE_DEVICES="" HIP_VISIBLE_DEVICES="" OPENBLAS_NUM_THREADS=1 \
  /home/sasaki/kkc/.venv/bin/python tools/verify_kkc_loop.py --threads 4
```
