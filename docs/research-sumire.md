# 調査メモ：Sumire（フェーズ1の1）

参照したもの：[KazumaProject/JapaneseKeyboard](https://github.com/KazumaProject/JapaneseKeyboard)（MIT）、コミット `93922ed`（2026-09-30）。
コードは参考資料として読んだだけで、このリポジトリには取り込んでいない。取り込むときは出典をファイル先頭に書く。

## zenz の呼び方

- プロンプトは私用領域の文字を区切りに使う。`zenz/src/main/cpp/zenz_bridge.cpp` の `build_zenz_prompt`
  - `U+EE00` 入力、`U+EE01` 出力、`U+EE02` 左文脈、`U+EE03` プロフィール、`U+EE04` 話題、`U+EE05` 文体、`U+EE06` 好み、`U+EE07` 右文脈（v3.2）
  - 並び：条件（プロフィール→話題→文体→好み）→ 左文脈 → 右文脈 → `EE00` + 読み → `EE01`。続きをモデルが生成し、EOS か私用領域の文字が出たら終わり
  - **読みはカタカナで渡す**（`insertString.hiraganaToKatakana()`）
  - 半角スペースは全角に、改行は削除してから渡す（`preprocess_text`）
  - 文脈やプロフィールに `U+EE00`〜`U+EE0F` が混じるとプロンプトの文法が壊れるので、取り除いてから入れる（`sanitize_prompt_field`）。こちらでも必須
- 生成は貪欲法で1候補だけ（`pure_greedy_decoding`）。毎回 KV キャッシュを消してプロンプトから流し直している
- 採点は候補ごとに平均対数確率（`score_candidate_avg_logprob_reuse_prompt_locked`）。プロンプト部分を一度だけ流して使い回す
- 打ち切りは「リクエスト番号」を原子変数で持ち、`llama_set_abort_callback` で古いリクエストの推論を止める。仕様の「新しい打鍵で即打ち切り」はこの形でよい
- 推論は `:zenz` という別プロセスのサービスに置き、Binder で呼んでいる。ネイティブ側が落ちてもキーボードが巻き添えにならない。こちらも同じ構成にする

## llama.cpp のビルド

- `zenz/src/main/cpp/llama.cpp` は azooKey 版 llama.cpp（[azooKey/llama.cpp](https://github.com/azooKey/llama.cpp)）のサブモジュール、コミット `88b97a4`（2025-04）。API は `llama_kv_cache_clear` などの旧名
- CMake は `add_subdirectory(llama.cpp)` で静的リンク、`-O3 -ffast-math -fno-finite-math-only`。デバッグビルドは既定で最適化なしで、推論が極端に遅くなる。速さを測るときは必ず最適化ありで
- ABI は arm64-v8a（デバッグ）、arm64-v8a と x86_64（リリース）
- モデルはビルド時に Hugging Face から取ってきて assets に入れる（`scripts/prepare_zenz_model.sh`）

## モデル（2026-10-01 時点の Hugging Face）

| リポジトリ | ファイル | サイズ | ライセンス表記 |
| --- | --- | --- | --- |
| Miwa-Keita/zenz-v3.2-xsmall-gguf | ggml-model-Q5_K_M.gguf | 21.0MB | apache-2.0 |
| Miwa-Keita/zenz-v3.2-small-gguf | ggml-model-Q5_K_M.gguf | 73.9MB | apache-2.0 |
| Miwa-Keita/zenz-v3.1-xsmall-gguf | ggml-model-Q5_K_M.gguf | 21.0MB | cc-by-sa-4.0 |
| Miwa-Keita/zenz-v3.1-small-gguf | ggml-model-Q5_K_M.gguf | 73.9MB | cc-by-sa-4.0 |

v3.2 は xsmall・small の両方がそろっていて、右文脈にも対応している。仕様では v3.1（CC-BY-SA）を想定していたが、v3.2 を基本にするのがよさそう。

## 入力欄とのやりとり

- Sumire は文脈を `getTextBeforeCursor` で入力欄から読んでいる。こちらは仕様どおり「このキーボードで打った文字だけ」なので、ここは参考にしない
- `IME_FLAG_NO_PERSONALIZED_LEARNING` を見て学習を止めている。こちらは文脈も残さない

## 使わないもの

- 辞書変換・学習・Gemma 連携・手書き・独自キーボード編集など、仕様にない機能はすべて対象外
- `IMEService.kt` は約3万行あり、構成の手本にはしない
