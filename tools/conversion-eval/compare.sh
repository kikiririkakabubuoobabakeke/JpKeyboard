#!/bin/bash
# 確かめ役（small）のモデルを、アプリと同じ変換の流れで比べる。
#
#   tools/conversion-eval/compare.sh <ビルドフォルダ> <TSV のフォルダ> <結果のフォルダ> <名前>=<small.gguf> [<名前>=<small.gguf> ...]
#
# ビルドフォルダは core を -DJPCONV_BUILD_TOOLS=ON でビルドしたもの（jpconv_testset と jpconv_clause_rank がある）。
# TSV は make_ajimee.py で作ったもの。xsmall と辞書はリポジトリの models/ のものを使う（XSMALL・DICT で変えられる）。
# 結果は「<設定>_<名前>_<TSV>.txt」に1つずつ書き、最後に1位の数をまとめて出す。macOS の bash 3 でも動く。
# jpconv_testset は全問正解でないと 0 以外で終わるので、set -e は使わない
set -u
BUILD=$1; SETS=$2; OUT=$3; shift 3
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
XSMALL=${XSMALL:-$ROOT/models/zenz-v3.2-xsmall-Q5_K_M.gguf}
DICT=${DICT:-$ROOT/models/azookey-dict.jpdict}
THREADS=${THREADS:-4}
T=$BUILD/jpconv_testset
C=$BUILD/jpconv_clause_rank
mkdir -p "$OUT"
for spec in "$@"; do
  name=${spec%%=*}; small=${spec#*=}
  for set in ajimee ajimee_noctx ajimee_right; do
    # ライブ変換（アプリの初期値）：辞書の下書き → small が確かめ、食い違ったら xsmall が書き直す。辞書の点数の重み 0.05
    "$T" --gen "$XSMALL" --score "$small" --set "$SETS/$set.tsv" --refine 1 --alts 4 --dict "$DICT" --dict-n 3 \
      --dict-draft 1 --fusion 0.05 --threads "$THREADS" > "$OUT/live_${name}_${set}.txt" 2>/dev/null
    # small が自分で書き直す（xsmall を使わない。small だけの違いを見る）
    "$T" --score "$small" --set "$SETS/$set.tsv" --refine 1 --alts 4 --dict "$DICT" --dict-n 3 \
      --dict-draft 1 --fusion 0.05 --threads "$THREADS" > "$OUT/self_${name}_${set}.txt" 2>/dev/null
  done
  # 変換一覧を開いたとき：xsmall の下書き（枝分かれ4）＋辞書の候補3件 → small が確かめる
  "$T" --gen "$XSMALL" --score "$small" --set "$SETS/ajimee.tsv" --refine 1 --alts 4 --branches 4 --dict "$DICT" \
    --dict-n 3 --fusion 0.05 --threads "$THREADS" > "$OUT/expanded_${name}_ajimee.txt" 2>/dev/null
  # リポジトリのテスト集
  "$T" --gen "$XSMALL" --score "$small" --set "$ROOT/testset/conversion.tsv" --refine 1 --alts 4 --dict "$DICT" \
    --dict-n 3 --dict-draft 1 --fusion 0.05 --threads "$THREADS" > "$OUT/live_${name}_testset.txt" 2>/dev/null
  # 文節の候補の並べ直し：右文脈なし / 入力欄の後ろだけ / 後ろが正しい変換 / 後ろがかなのまま
  "$C" "$small" "$DICT" "$SETS/ajimee_noright.tsv" none "$THREADS" > "$OUT/clause_${name}_empty.txt" 2>/dev/null
  for mode in none true kana; do
    "$C" "$small" "$DICT" "$SETS/ajimee_right.tsv" "$mode" "$THREADS" > "$OUT/clause_${name}_${mode}.txt" 2>/dev/null
  done
done
cd "$OUT"
for f in *.txt; do
  printf '%-34s %s\n' "${f%.txt}" "$(grep -h '^1位\|^right=' "$f" | head -1)"
done
