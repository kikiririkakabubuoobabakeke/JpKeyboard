# JpKeyboard（Windows 版）

Android 版と同じ変換（zenz ＋ azooKey の辞書、ライブ変換）を、Windows の IME（TSF のテキストサービス）として使う。

## 作り

- `server/` 変換サーバー（`JpKeyboardServer.exe`）。モデルを1回だけ読み込み、名前付きパイプで変換を受ける。
  CapsLock を全角・半角の切り替えにするキーボードのフックもここにある（Shift+CapsLock は本来の CapsLock）
- `tip/` テキストサービス（`JpKeyboardTip.dll`）。各アプリに読み込まれ、キーを受けて入力中の文字と候補ウィンドウを出す。
  変換はサーバーに頼む（アプリごとにモデルを読み込まないため）
- `common/` 両方で使うもの。ローマ字かな変換（Android 版の Composer と同じ）、ライブ変換の状態（同じく
  JpInputMethodService と同じ動き）、読みから出す記号、サーバーとのやり取りの形式。Windows に依存しないので、
  `tools/live_test.cpp` で PC（Mac など）でも試せる
  （`jpkbd_live_test <models_dir> "nihon{wait}{sp}{en}"` のようにキーの並びを流す）

## キー

| キー | 動き |
|---|---|
| CapsLock | 全角（ひらがな）と半角英数を切り替える |
| Shift+CapsLock | 本来の CapsLock |
| スペース | 最初の文節の候補を選び始める（候補ウィンドウが出る）。2回目からは次の候補。文字を消した直後は、まずライブ変換の表示に戻すだけ |
| ↑ ↓ | 前・次の候補 |
| 1〜9 | 候補ウィンドウの候補を選んで、その文節を確定する |
| Enter | 確定。候補を選んでいればその文節だけ確定し、残りは入力中のまま |
| Esc | 候補選びをやめる。選んでいなければ入力中の文字を捨てる |
| F6 / F7 / F9 / F10 | ひらがな / カタカナ / 全角英数 / 半角英数で見せる（Enter で確定） |
| Shift＋英字 | 確定するまで英字のまま入れる（「Mac」）。その大文字まで消したら、かな入力に戻る |
| Backspace | 1文字消す。消したあとは、続けて打つかスペースを押すまで、かなのまま見せる |

## 変換の動き（Android 版と同じ）

- 文節の切れ目は、表示している変換結果から決める（表示している語の途中では切らない）。候補の先頭は、表示している
  変換のうちその文節に当たる部分。文節を選んでいる間も、後ろは変換したまま見せる
- 候補を選び始めたら、前後の文脈つきで並べ直す。読み全体の候補のときは辞書の候補も足す
  （「隣の客はよく」のあとの「かき」→「柿」）
- 候補には、読みをそのままカタカナにしたものを、なければ必ず最後に足す
- 読みが20文字を超えたら、先頭の文節を表示している変換のまま自動で確定する（長い文でも変換が遅くならない）
- 打ちかけの「n」は「ん」として変換する（「nihon」で Enter →「日本」）。表示に出すのは、指が 0.3 秒止まるか、
  スペース・Enter を押したとき（「の」「に」を打つたびにちらつかないように）
- 下書きは辞書の候補を使い、small が確かめて、食い違ったところから xsmall が書き直す（辞書がなければ xsmall が下書き）
- 打ち間違いの訂正はしない（Android 版が直すのは、画面のキーボードで隣のキーを押したものだけ）

Android 版にあって Windows 版にないもの：変換する範囲の指定、左の文脈を入力欄から読むこと（このキーボードで
確定した文字だけを文脈にする）、登録した語、設定画面。

## ビルド（Windows）

Visual Studio 2022 Build Tools（C++）と CMake が要る。`core/` と `windows/` を同じ親フォルダに置く。

```bat
cmake -S windows -B build64 -G "Visual Studio 17 2022" -A x64 -DGGML_NATIVE=OFF -DGGML_AVX2=ON -DGGML_FMA=ON -DGGML_F16C=ON
cmake --build build64 --config Release --parallel
cmake -S windows -B build32 -G "Visual Studio 17 2022" -A Win32 -DJPKBD_TIP_ONLY=ON
cmake --build build32 --config Release --parallel
```

モデル（`zenz-v3.2-xsmall-Q5_K_M.gguf`、`zenz-v3.2-small-Q5_K_M.gguf`、`azookey-dict.jpdict`）を
`build64\Release\models\` に置いてから、管理者の PowerShell で入れる。

```powershell
powershell -ExecutionPolicy Bypass -File windows\install.ps1 -AddToLanguageList
```

外すときは `windows\uninstall.ps1`。変換サーバーのログは `%LOCALAPPDATA%\JpKeyboard\server.log`（入力の中身は書かない）。
