# LFM3 tagger service

> 実装状況（2026-12-15）: `:tagger` の bound service、AIDL（`analyze` / `intent` / `oneTimeCode` / `symbolWords`）、生プロンプト API、非思考プロンプト（`<think></think>`）、
> `stripThinking`、タイムアウト、モデル初回ダウンロード、プロンプト先頭一致 KV キャッシュ再利用（`reuse_kept_prompt`）、
> IME からのタグ要求・外部アプリ操作の意図解析・認証コード抽出・記号検索の関連語展開まで実装済み。
> S25 Edge でモデル読み込み約2.1秒、タグ生成約2.0秒。
> 8GB RAM 未満端末での自動無効化と、モデルの更新通知・電池/発熱評価は未実装。

LFM3-1.7B を別プロセスで動かし、zenz に渡す `topic` / `style` / `preference` のタグ生成、自然文コマンドの意図解析、認証コードの補助抽出、記号検索の関連語展開を行うための設計。
方式は **同一アプリの別プロセス + bound service**。

## 目的

- キーボードの入力中に、左文脈から短いタグを作り zenz のプロンプト（EE04〜EE06）に渡す
- 同じモデル・プロセスを、エージェントの自然文コマンド解析・認証コード抽出・記号検索の関連語展開にも共用する
- モデルは IME プロセスに載せず、`:tagger` プロセスに隔離する
- タガーが落ちても・間に合わなくても、変換はタグなしで続行する

## 構成

```text
IME process (dev.jpkeyboard)
  └ bindService(BIND_AUTO_CREATE)
        ↓ AIDL
:tagger process
  ├ LFM3-1.7B Q4_K_M (約1.1GB)
  ├ llama.cpp context (n_ctx 768, 6 threads, nice 5)
  └ kept_prompt による先頭一致 KV キャッシュ再利用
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
  - サイズ: 1,099,627,808 bytes / SHA256: `3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4`
  - 途中再開（`.part` + `Range`）、完了後にサイズと SHA256 を検証
  - デバッグ時は `adb push` した外部領域（`getExternalFilesDir(null)`）の同名ファイルも使える
- 8GB RAM 未満・空きメモリ不足端末での自動無効化は方針として予定しているが、現行コードでは**未実装**。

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
    void oneTimeCode(int requestId, String text, ITaggerCallback callback);
    void symbolWords(int requestId, String query, ITaggerCallback callback);
    void cancel(int requestId);
}

// ITaggerCallback.aidl
package dev.jpkeyboard.tagger;

oneway interface ITaggerCallback {
    void onResult(int requestId, String json);
    void onError(int requestId, String message);
}
```

- いずれの要求も非同期。サービス側は単一ワーカーで同時に1本だけ処理し、新しい要求が来たら進行中の推論を打ち切る。
- `intent` は自然文（最大200文字）を外部アプリ操作の JSON に変換する。文章の生成・要約・推敲はしない。固定アクション（翻訳・地図・検索など）は `intent` を使わずモデルなしで動く。
- `oneTimeCode` は通知・SMS・Gmail 本文から英字まじりを含む認証コードを抽出する（タイムアウト 8秒）。
- `symbolWords` は絵文字・記号パネルの検索語（最大100文字）から関連語を 8〜12 語（JSON `{"words":[...]}`）展開する（タイムアウト 10秒、`SymbolSearchPrompt`）。
- Binder の生死は `DeathRecipient` で監視し、死んだら unbind / 再bind。

## ライフサイクル

- 機能別スイッチ（設定「外部連携 → LFM3」の「変換のタグ付け」「エージェント」「認証コードの読み取り」）のいずれかがオンでモデルがあれば、IME の `onCreate` / `onStartInputView` で bind する（記号検索時はモデルがあれば個別スイッチに関係なく起動）。`onDestroy` で unbind。
- 設定「LFM3 を常駐」がオフ（初期値）なら、キーボードを閉じてから3分たったら unbind し、モデル（約1.1GB、プロセス全体で約1.4GB）を手放す。次にキーボードを出したときに bind し直し、裏で読み込む（約2秒。その間はタグなしで変換する）。それより短く閉じているだけなら保持したまま。オンなら、キーボードを閉じても保持する。
- サービスの `onCreate` でモデルをバックグラウンドロード。IME は待たせない。
- モデルロード中は `isReady() == false`。準備できていなければ即 `onError`。
- OS に `:tagger` を落とされたら、次回キーボード表示時に再ロード。初回2秒程度かかるが、タグなしで変換は継続。

## 推論

- モデル: LFM3-1.7B Q4_K_M（約1.1GB）
- スレッド: `THREADS = 6`（S25 Edge で最速。8は遅い）、ワーカー優先度 `WORKER_NICE = 5`（変換スレッドを優先）
- コンテキスト: `N_CTX = 768`、`SEQ_MAX = 1`
- 生成: `jpconv_generate_raw` による **貪欲法（`argmax`）固定**（temperature / top_k / repeat_penalty なし）
  - 最大トークン数: タグ `80` / コマンド `96` / 認証コード `32` / 記号検索 `96`
  - 非思考サフィックス: `Lfm3Prompt.NO_THINK_SUFFIX = "<think></think>"`
- `reuse_kept_prompt` により、前回とプロンプト先頭が一致する部分の KV キャッシュを再利用する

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
- `confidence` が `0.6` 未満ならタグを捨てる
- JSON パースに失敗したらタグなし
- プロンプトで「英語を混ぜるな」「説明を書くな」を明示する

### topic のクリーニング（実装済み）

LFM3-1.7B は topic に「歯が痛いので、」「きょうはいしゃにいく」のような文をそのまま入れることがある。
そのまま zenz に渡すと変換が悪化する（PC の `testset/conversion.tsv` 14問で、タグなし 13/14 → 生タグ 12/14）。
きれいな名詞タグ（例: 歯 痛み 歯医者）なら 14/14 になったため、`TaggerTags` で次を行う。

- 助詞（は・が・を・に・で・と・へ・も・や・の）で分割
- 動詞・形容詞の語尾、ひらがなだけの断片、英字のみの断片、12文字超の語を落とす
- 2〜4語だけ残す。2語未満、または2文字以上の語がなければ **タグなし** にする
- タグを捨てた場合は zenz をタグなしで実行する（変換は止めない）

## トリガーとタイムアウト

- 打鍵ごとには動かさない。打鍵が来たら進行中のタグ要求を `cancel` する
- **アイドル 700ms** かつ前回要求から **最短 2.5秒** 間隔で実行する（`left.isNotEmpty() || reading.length >= 2` のとき。文末トリガーや直前文脈キャッシュは未実装）
- 各タイムアウト（`TaggerClient`）:
  - タグ生成（`analyze`）: **3.5秒**
  - 自然文コマンド（`intent`）: **10秒**
  - 認証コード抽出（`oneTimeCode`）: **8秒**
  - 記号検索関連語展開（`symbolWords`）: **10秒**

## フォールバック

- サービス未bind / モデル未ロード / タイムアウト / JSON不正 / confidence低い
  → タグなしで zenz を実行
- タグは変換の必須条件にしない

## llama.cpp の更新（完了）

`core/third_party/llama.cpp` は LFM3 対応版（0.8.0 / `0ec4027`、`src/models/lfm3.cpp` 含む）へ更新済み。`jpconv_model_params.disable_zenz_tokenizer = 1` と `jpconv_generate_raw` により、zenz と同じネイティブライブラリから LFM3 を動かしている。

## テスト・未確認項目

- キーボード表示→非表示→再表示でモデルが再ロードされない（常駐オン、または3分以内）
- 初回表示時にキーボードが固まらない（タガーは後から準備）
- タグ生成が 3.5s を超えたらタグなしで変換が進む
- `:tagger` を `adb shell am kill` しても IME が落ちない（`DeathRecipient` 実装済み、実機確認未）
- 8GB RAM 未満端末での無効化（機能自体が未実装）
- 30分入力して電池・発熱を測る（未実施）
- 40問の曖昧読みで、タグなし 14/40 → タグあり 32/40 を再現する（未実施）
- zenz の通常変換・ライブ変換に回帰がない

## 未決

- モデルの更新通知・バージョン管理（初回ダウンロードは実装済み）
- タグの confidence をモデルに自己申告させるか、JSON の妥当性で代用するか
- `:tagger` を前景サービスに昇格させる必要があるか（通知を出したくないので v1 は bound のみ）
