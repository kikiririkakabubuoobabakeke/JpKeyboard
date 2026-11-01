# LFM3 tagger service

> 実装状況（2026-11）: `:tagger` の bound service、AIDL、生プロンプト API、非思考プロンプト、
> `stripThinking`、タイムアウト、IME からのタグ要求、外部アプリ操作の意図解析まで実装済み。
> S25 Edge でモデル読み込み約2.1秒、タグ生成約2.0秒。
> モデルの配布方法（ダウンロード/同梱）と電池・発熱の評価は未決。

LFM3-1.7B を常駐させ、zenz に渡す `topic` / `style` / `preference` を作るための設計メモ。
v1 の方式は **同一アプリの別プロセス + bound service**。

## 目的

- キーボードの入力中に、左文脈から短いタグを作る
- タグは zenz のプロンプト（EE04〜EE06）に渡す
- モデルは IME プロセスに載せず、`:tagger` プロセスに隔離する
- タガーが落ちても・間に合わなくても、変換はタグなしで続行する

## 構成

```text
IME process (dev.jpkeyboard)
  └ bindService(BIND_AUTO_CREATE)
        ↓ AIDL
:tagger process
  ├ LFM3-1.7B Q4_K_M (約1.1GB)
  ├ llama.cpp context (n_ctx 512〜768, 6 threads)
  └ fixed prompt + KV cache
```

- `AndroidManifest.xml`:
  ```xml
  <service
      android:name=".tagger.TaggerService"
      android:process=":tagger"
      android:exported="false" />
  ```
- モデルはアプリ本体に同梱しない。設定画面から公式 GGUF をダウンロードし、`noBackupFilesDir/models/lfm3-1.7b-q4_k_m.gguf` に置く。
  - URL: `https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/main/LFM3-1.7B-Q4_K_M.gguf`
  - サイズ: 1,099,627,808 bytes / SHA256: `3793e1e6...05c93c4`
  - 途中再開（.part + Range）、完了後にサイズと SHA256 を検証
  - デバッグ時は `adb push` した外部領域の同名ファイルも使える
- 8GB RAM 未満、または空きメモリが少ない端末ではタガーを無効化する。

## AIDL

```aidl
// ITaggerService.aidl
package dev.jpkeyboard.tagger;

import dev.jpkeyboard.tagger.ITaggerCallback;

interface ITaggerService {
    void preload();
    boolean isReady();
    void analyze(int requestId, String leftContext, String reading, ITaggerCallback callback);
    void intent(int requestId, String command, ITaggerCallback callback);
    void cancel(int requestId);
}

// ITaggerCallback.aidl
package dev.jpkeyboard.tagger;

oneway interface ITaggerCallback {
    void onResult(int requestId, String json);
    void onError(int requestId, String message);
}
```

- `analyze` は非同期。サービス側で最新リクエストだけを処理し、古いものは捨てる。
- IME 側は 800ms〜1.2s でタイムアウトし、タグなしで進む。
- `intent` は自然文を外部アプリ操作の JSON に変換する。文章の生成・要約・推敲はしない。
  固定アクション（翻訳・地図・検索など）は `intent` を使わず、モデルなしで動く。
- Binder の生死は `DeathRecipient` で監視し、死んだら unbind / 再bind。

## ライフサイクル

- IME の `onCreate` で bind。`onDestroy` で unbind。
- 設定「LFM3 を常駐させる」がオフ（初期値）なら、キーボードを閉じてから3分たったら unbind し、モデル（約1.1GB）を手放す。
  次にキーボードを出したときに bind し直し、裏で読み込む（数秒。その間はタグなしで変換する）。それより短く閉じているだけなら保持したまま。
  オンなら、キーボードを閉じても保持する。
- サービスの `onCreate` でモデルをバックグラウンドロード。IME は待たせない。
- モデルロード中は `isReady() == false`。タグが必要なときだけ `analyze` し、準備できていなければ即 `onError`。
- OS に `:tagger` を落とされたら、次回キーボード表示時に再ロード。初回2秒程度かかるが、タグなしで変換は継続。

## 推論

- モデル: LFM3-1.7B Q4_K_M（約1.1GB）
- スレッド: 6（S25 Edge で最速。8は遅い）
- コンテキスト: 512〜768
- 生成: 最大 80〜120 tokens、temperature 0.1、top_k 50、repeat_penalty 1.1
- システム+指示文の KV キャッシュを保持し、可変部分（左文脈+読み）だけを流す
- 1回のタグ生成は 0.5〜1秒を目標。間に合わなければタグなし

## タグ仕様

```json
{
  "topic": "請求書 経理 会計",
  "style": "丁寧",
  "preference": "漢字多め",
  "confidence": 0.8
}
```

- `topic` は **日本語の具体的な名詞2〜4個**。英語・説明・記号は禁止
- `style` は `丁寧 / カジュアル / 技術的 / 簡潔 / 感情的` のいずれか
- `preference` は短い日本語（例: 漢字多め、英字は半角、ですます調）
- `confidence` が 0.6 未満ならタグを捨てる
- JSON パースに失敗したらタグなし
- プロンプトで「英語を混ぜるな」「説明を書くな」を明示する

### topic のクリーニング（実装済み）

LFM3-1.7B は topic に「歯が痛いので、」「きょうはいしゃにいく」のような文をそのまま入れることがある。
そのまま zenz に渡すと変換が悪化する（PC の `testset/conversion.tsv` 14問で、タグなし 13/14 → 生タグ 12/14）。
きれいな名詞タグ（例: 歯 痛み 歯医者）なら 14/14 になったため、`TaggerTags` で次を行う。

- 助詞（は・が・を・に・で・と・へ・も・や・の）で分割
- 動詞・形容詞の語尾、ひらがなだけの断片、1文字の断片を落とす
- 2〜4語だけ残す。2語未満、または2文字以上の語がなければ **タグなし** にする
- タグを捨てた場合は zenz をタグなしで実行する（変換は止めない）

## トリガーとキャッシュ

- 打鍵ごとには動かさない
- 文末（。！？改行）、500ms 以上のポーズ、アプリ/入力欄の切り替えで更新
- 直前のタグと文脈が同じなら再利用
- 入力が短すぎる（例: 2文字未満）ときはタグなしでよい

## フォールバック

- サービス未bind / モデル未ロード / タイムアウト / JSON不正 / confidence低い
  → タグなしで zenz を実行
- タグは変換の必須条件にしない

## 前提: llama.cpp の更新

**重要**: 現在アプリに入っている `core/third_party/llama.cpp` は LFM3 に対応していない。
PC 実験は最新の llama.cpp（`lfm3` 対応）で行った。

選択肢:

1. `core/third_party/llama.cpp` を LFM3 対応版に更新する
   - `src/models/lfm3.cpp` が入る
   - zenz 用の pre-tokenizer 対応（`jpconv.cpp` 側）と、llama.cpp の内部 API 変更を再確認
   - これが本命。ただし zenz の回帰テストが必要
2. LFM3 専用の native library を別にビルドする
   - `:tagger` プロセスだけ最新 llama.cpp を使う
   - APK に llama.cpp が2つ入る。サイズ・ビルド管理が重い
3. LFM3 を諦めて、別の小型モデル（LFM2 など）を使う
   - 現行 llama.cpp で動く可能性があるが、タグ精度は再評価

まず 1 を試し、zenz の変換精度・速度が落ちないことを確認する。
落ちる場合は 2 に逃げる。

## テスト

- キーボード表示→非表示→再表示でモデルが再ロードされない
- 初回表示時にキーボードが固まらない（タガーは後から準備）
- タグ生成が 1.2s を超えたらタグなしで変換が進む
- `:tagger` を `adb shell am kill` しても IME が落ちない
- 8GB RAM 端末でタガーが無効になる
- 30分入力して電池・発熱を測る
- 40問の曖昧読みで、タグなし 14/40 → タグあり 32/40 を再現する
- zenz の通常変換・ライブ変換に回帰がない

## 未決

- モデルの更新通知・バージョン管理（初回ダウンロードは実装済み）
- KV キャッシュの具体的な保持方法（llama.cpp の seq_rm/seq_cp を使うか）
- タグの confidence をモデルに自己申告させるか、JSON の妥当性で代用するか
- `:tagger` を前景サービスに昇格させる必要があるか（通知を出したくないので v1 は bound のみ）
