# JpKeyboard（Windows 版）

Android 版と同じ変換（zenz ＋ azooKey の辞書、ライブ変換）を、Windows の IME（TSF のテキストサービス）として使う。

## 作り

- `server/` 変換サーバー（`JpKeyboardServer.exe`）。モデルを1回だけ読み込み、名前付きパイプで変換を受ける。
  CapsLock を全角・半角の切り替えにするキーボードのフックもここにある（Shift+CapsLock は本来の CapsLock）。
  設定と登録した語のファイルを読むのもサーバー（`config.h`）。英単語の予測もここで出す（`english_words.h`）
- `tip/` テキストサービス（`JpKeyboardTip.dll`）。各アプリに読み込まれ、キーを受けて入力中の文字と候補ウィンドウを出す。
  変換はサーバーに頼む（アプリごとにモデルを読み込まないため）。設定と登録した語は、変換の結果に付けてサーバーから
  受け取る（ストアアプリなどの中ではファイルを読めないため）
- `common/` 両方で使うもの。ローマ字かな変換（Android 版の Composer と同じ）、ライブ変換の状態（同じく
  JpInputMethodService と同じ動き）、読みから出す記号、打ち間違いの直し方、登録した語の引き方、サーバーとのやり取りの形式。
  Windows に依存しないので、PC（Mac など）でも試せる
  - `tools/common_test.cpp`（`jpkbd_common_test`）：共通部分と設定の読み込みの単体テスト。モデルは要らない
  - `tools/live_test.cpp`（`jpkbd_live_test <models_dir> "nihon{wait}{sp}{en}" [設定のフォルダ]`）：本物の変換に
    キーの並びを流して、入力欄の表示を出す

## キー

| キー | 動き |
|---|---|
| CapsLock | 全角（ひらがな）と半角英数を切り替える |
| Shift+CapsLock | 本来の CapsLock |
| スペース | 最初の文節の候補を選び始める（候補ウィンドウが出る）。2回目からは次の候補。文字を消した直後は、まずライブ変換の表示に戻すだけ。挿入中は挿入をやめるだけ。入力中でないときは、設定で全角の空白にできる（Shift+スペースは半角のまま） |
| ↑ ↓ | 前・次の候補。Shift で打ち始めた英字の途中は、英単語の予測を選ぶ |
| ← → | 入力中の文字の途中に、文字を入れる位置を動かす（挿入）。挿入中はかなのまま見せる。→ で末尾まで来たら挿入をやめる |
| Tab / Shift+Tab | 打っている間に出る候補（登録した語・英単語の予測）を選ぶ |
| 1〜9 | 候補ウィンドウの候補を選んで、その文節を確定する |
| Enter | 確定。候補を選んでいればその文節だけ確定し、残りは入力中のまま。Tab で選んだ候補があればそれにする。挿入中は挿入をやめるだけ |
| Esc | 挿入中なら挿入を、Tab で選んでいれば選ぶのをやめる。候補を選んでいれば候補選びをやめる。どれでもなければ入力中の文字を捨てる |
| F6 / F7 / F9 / F10 | ひらがな / カタカナ / 全角英数 / 半角英数で見せる（Enter で確定） |
| Shift＋英字 | 確定するまで英字のまま入れる（「Mac」）。英単語の予測を出し、選ぶとその語にしてかな入力に戻る。その大文字まで消したら、かな入力に戻る |
| Backspace | 1文字消す。消したあとは、続けて打つかスペースを押すまで、かなのまま見せる。挿入中は入れる位置の前を消す |

## 設定と登録した語

`%APPDATA%\JpKeyboard` に置く。書き換えると、次に変換するときから使われる（変換サーバーの起動し直しは要らない）。

- `settings.ini`：初めて動いたときに既定値で作られる。既定値は Android 版と同じ

  | 名前 | 値 | 既定 |
  |---|---|---|
  | `engine` | 変換の構成：`標準` / `速さ重視` / `メモリ節約` | 標準 |
  | `typo_correction` | 打ち間違いの補正：1 / 0 | 1 |
  | `auto_commit_chars` | 入力中の読みがこの文字数を超えたら、先頭の文節を確定する。0 で確定しない | 20 |
  | `english_prediction` | 英単語の予測：1 / 0 | 1 |
  | `full_width_space` | 入力中でないときの空白を全角にする：1 / 0 | 0 |
  | `full_width_digits` | 数字を全角で入れる：1 / 0 | 0 |

- `words.txt`：登録した語。1行に「よみ 語」（Android 版の単語の登録を、テキストで編集するときと同じ形）
- `words.json`：Android 版の単語の登録画面で「ファイルに書き出す」で作ったファイルを、そのまま置いてよい

登録した語は、読みがひらがなのものは変換の辞書にも入る（Android 版と同じく、含む候補に点を足す）。
読みの前方一致で、打っている間から候補ウィンドウに出る（「な」で「名無し太郎」、「0」で「0901111111」）。

## 変換の動き（Android 版と同じ）

- 文節の切れ目は、表示している変換結果から決める（表示している語の途中では切らない）。候補の先頭は、表示している
  変換のうちその文節に当たる部分。文節を選んでいる間も、後ろは変換したまま見せる
- 候補を選び始めたら、前後の文脈つきで並べ直す。読み全体の候補のときは辞書の候補も足す
  （「隣の客はよく」のあとの「かき」→「柿」）
- 候補には、読みをそのままカタカナにしたものを、なければ必ず最後に足す
- 読みが 20 文字（設定）を超えたら、先頭の文節を表示している変換のまま自動で確定する（長い文でも変換が遅くならない）
- 打ちかけの「n」は「ん」として変換する（「nihon」で Enter →「日本」）。表示に出すのは、指が 0.3 秒止まるか、
  スペース・Enter を押したとき（「の」「に」を打つたびにちらつかないように）
- 下書きは辞書の候補を使い、small が確かめて、食い違ったところから xsmall が書き直す（辞書がなければ、標準では
  xsmall が下書きを書く）。メモリ節約では xsmall を読み込まず、small が自分で書き直す
- 左の文脈は、入力を始めるときに入力欄のカーソルの前から読む（40文字）。カーソルの後ろ（50文字）も右の文脈にする。
  読めないアプリでは、このキーボードで確定した文字だけを文脈にする
- 打ち間違い：ローマ字にならずに英字が残ったとき（「kpnnnichiha」）は、物理キーボードで隣のキーに置き換えて
  打ち直した読みを辞書で比べ、よいものでも変換する。直した変換を1位に出すのは、確かめ役（small）の点数が、
  打ったままの読みの1位より高いときだけ（Android 版と同じ基準）。届かなければ2番目に出す

## Android 版との違い

`feature/live-conversion`（`e105f10`）と比べて洗い出したもの。

### 合わせたもの

| Android 版 | Windows 版 |
|---|---|
| 変換の構成「標準／速さ重視／メモリ節約」（`EngineConfig.Preset`） | `settings.ini` の `engine`。ライブ変換では標準も速さ重視も辞書の候補を下書きにするので、結果は同じ（Android 版と同じ）。メモリ節約は xsmall を読み込まない（Mac で常駐メモリ 261 → 226MB） |
| 自動確定の長さ（`live_auto_commit_chars`、既定 20、0 で切る） | `auto_commit_chars`。前は 20 に固定だった |
| 打ち間違いの補正（`typo_correction`） | 英字が残ったときの直し方（`KeyTypos.wholeFixes`）を、物理キーボードの隣のキーで行う。1位に出す基準も同じ |
| 登録した語（辞書に入れる・候補の先頭に出す `PinnedWords`・JSON の読み込み） | `words.txt` / `words.json`。候補ウィンドウに番号なしで出し、Tab と Enter で選ぶ |
| Shift で打ち始めた英字の途中の英単語の予測（`latinPredictions` / `pickLatinWord`） | 同じ一覧（`en-words.txt`）で、サーバーが出す。Tab か ↑↓ で選び Enter。選ぶとかな入力に戻り、英字だけなら確定 |
| 挿入（空白キーをなぞったあとに打つと途中に入る。`Composer.beginInsert` / `endInsert`） | ← → で入れる位置を動かす。空白・Enter で挿入をやめる（Android 版と同じ）。Esc も挿入をやめるだけ |
| 入力中でないときの空白（`full_width_space`） | `full_width_space`。Shift+スペースは半角 |
| 全角の数字（`full_width_digits`） | `full_width_digits` |
| 左の文脈を入力欄から読む・右の文脈 | 入力を始めるときに、TSF でカーソルの前後を読む |

### 合わせていないもの

| Android 版 | 理由 |
|---|---|
| 位置ごとの打ち間違いの補正（かなの文字数が変わらない間違い。「ko」を「mo」） | 指がキーのどこに落ちたかを使う。物理キーボードでは分からず、位置を見ないと正しく打った文の 4.4% で1位が別の読みに変わった（Android 版の測定） |
| 変換する範囲の指定（入力中の文字をタップ・空白キーをなぞる） | ← → を挿入に使った。範囲の指定を物理キーボードに合わせるなら Shift+← → などが要るが、文節の選び直しと合わせて決めたい |
| 変換一覧（候補を広げると、モデルで枝分かれを増やして下書きを書く） | 画面のキーボードの機能。Windows の候補ウィンドウは、ライブ変換の候補をそのまま出す |
| ライブ変換のオン・オフ、辞書を使う設定、確かめ直しの待ち時間、候補の入れ替えを待つ時間、構成を自分で選ぶ | Windows 版は常にライブ変換で、サーバーは最新の要求だけをすぐ確かめ直すので、待ち時間の設定は意味がない。使い道が見えるまで足さない |
| 文脈を使わないアプリ（ブラウザは初めは使わない） | Windows 版はどのアプリでも読む（読んだ文字はこのパソコンの変換サーバーにだけ渡し、ログにも書かない）。困るアプリが見つかったら足す |
| 英字入力（半角英数）での英単語の予測、文頭の大文字 | Windows の半角英数ではキーをそのままアプリに渡している |
| 単語の登録画面・設定画面 | 画面はない。ファイルを書き換える |
| フリック、ツールバー、クリップボードの履歴、見た目、フォント、LFM3（話題・文体のタグ、エージェント、認証コード） | 画面のキーボードや Android だけの機能 |

### 確かめたこと

- Mac で `jpkbd_common_test`（126 項目）と `jpkbd_live_test` を通した：登録した語（「nanasi」→ Tab → Enter で「名無し太郎」）、
  英単語の予測（「nihonnnoWin」→「日本のWinning」→ 続けて打つとかな）、挿入（末尾から ← で先頭へ動かして「ashita」→
  スペース →「明日私は学校に行く」）、打ち間違い（「benkyouwpsuru」→「勉強をする」、「hpnnwoyomu」→「本を読む」。
  「kpi」「http」のように英字をわざと打ったものは打ったまま）、メモリ節約の構成、自動確定を切る設定
- **Windows の実機では未確認**。この Mac には Windows 向けのコンパイラがないので、テキストサービス（`tip/`）と
  サーバーの Windows だけの部分（`server/main.cpp` ほか）は、ビルドも確かめていない。とくに確かめたいもの：
  入力欄から文脈を読む（アプリごとに読めるか）、挿入中のカーソルの位置、候補ウィンドウの番号なしの表示と
  「Tab で選ぶ」、全角の空白、設定ファイルの書き換えがすぐ効くこと

## ビルド（Windows）

Visual Studio 2022 Build Tools（C++）と CMake が要る。`core/` と `windows/` を同じ親フォルダに置く。

```bat
cmake -S windows -B build64 -G "Visual Studio 17 2022" -A x64 -DGGML_NATIVE=OFF -DGGML_AVX2=ON -DGGML_FMA=ON -DGGML_F16C=ON
cmake --build build64 --config Release --parallel
cmake -S windows -B build32 -G "Visual Studio 17 2022" -A Win32 -DJPKBD_TIP_ONLY=ON
cmake --build build32 --config Release --parallel
```

モデル（`zenz-v3.2-xsmall-Q5_K_M.gguf`、`zenz-v3.2-small-Q5_K_M.gguf`、`azookey-dict.jpdict`）と、
英単語の一覧（`en-words.txt`。なくても動く。作り方はリポジトリの README）を `build64\Release\models\` に置いてから、
管理者の PowerShell で入れる。

```powershell
powershell -ExecutionPolicy Bypass -File windows\install.ps1 -AddToLanguageList
```

外すときは `windows\uninstall.ps1`。変換サーバーのログは `%LOCALAPPDATA%\JpKeyboard\server.log`（入力の中身は書かない）。

PC（Mac など）で共通部分を試すとき：

```sh
cmake -S windows -B build-pc -G Ninja -DCMAKE_BUILD_TYPE=Release
ninja -C build-pc jpkbd_common_test jpkbd_live_test
build-pc/jpkbd_common_test
build-pc/jpkbd_live_test models "nanasi{tab}{en}" 設定のフォルダ
```
