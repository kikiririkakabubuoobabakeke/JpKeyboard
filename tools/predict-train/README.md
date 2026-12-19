# 予測変換（語まで）のモデルの学習

> **注**: 日本語の予測変換はアプリ本体から撤去済み（ライブ変換に一本化）。このフォルダは研究用として残しており、生成モデルも APK には含めない。

`models/zenz-word-small-Q5_K_M.gguf` の作り方。zenz-v3.1-small を「打ちかけの読み → その語の残り + </s>」に学習させる。
語を打ち終えていれば何も書かずに終わる。撤去前のアプリでは予測変換の1つ目（語まで）にだけ使い、変換には使っていなかった。

## 手順

```
python fetch.py                     # zenz-v2.5-dataset（CC BY-SA 4.0 / ODC-BY）の一部を取り出す → raw.jsonl
python segment.py raw.jsonl seg2.jsonl 10000000   # Sudachi で語に区切る（読みが合う文だけ）
python make_examples2.py            # train2.jsonl / val2.jsonl（文の途中・文頭・単語だけの3種類）
cp train2.jsonl train.jsonl && cp val2.jsonl val.jsonl
hf download Miwa-Keita/zenz-v3.1-small --local-dir zenz-v3.1-small
python train.py zenz-v3.1-small word-small 1.0 --skip-before --bf16 --bs=32 --mem=13
# GGUF にする（llama.cpp の convert_hf_to_gguf.py と llama-quantize）。vocab.json / merges.txt は zenz-v3.1 のものをコピーしておく
python convert_hf_to_gguf.py word-small --outfile word-small-f16.gguf --outtype f16
llama-quantize word-small-f16.gguf zenz-word-small-Q5_K_M.gguf Q5_K_M
```

語の区切り：Sudachi の B 単位。動詞・形容詞に続く助動詞と「て/で」、接尾辞は前の語にくっつけ、名詞の後ろの「です・だ」は別の語にする
（単語だけ打ったときに「です」を付け足す癖を付けないため）。

## 評価（2026-10 の結果）

- 文脈ありの300問（`eval300.py`、predict の set.tsv）：語の残りをちょうど当てた数 170 → 198、出した予測の当たり率 54% → 56%
- 文脈なしで1語を打つ400問（`make_wordset.py` → `evalword.py`）：ぴったり 132 → 164、「です」などを付け足し 43 → 13
- （比べたのは、small に続きを書かせて辞書と確信度で区切る前の方法）

## WSL（RX 9070 XT）で学習するとき

librocdxg（ROCm/librocdxg の rocdxg-roct）を入れ、PyTorch は ROCm 7.2 版。次の2つが要る。

```
export HSA_ENABLE_DXG_DETECTION=1      # WSL の GPU を ROCm から使う
export ROCPROFILER_REGISTER_ENABLED=0  # 同梱の計測部品が WSL で落ちるので止める
```

`--bf16` で約7倍速い。`--mem=13` で GPU メモリを13GBまでにする（画面にも同じ GPU を使っているため）。
長時間全力で回るので、GPU のファンを絞っていると熱で電源ごと落ちる（ログを残さずに落ちた）。

評価のスクリプトは、作業場所の `../predict/set.tsv`（300問）と `../bench/nb_*.tsv`（評価用の文）を読む。置き場所に合わせて書き換えて使う。
