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

## キー

| キー | 動き |
|---|---|
| CapsLock | 全角（ひらがな）と半角英数を切り替える |
| Shift+CapsLock | 本来の CapsLock |
| スペース | 最初の文節の候補を選び始める（候補ウィンドウが出る）。2回目からは次の候補 |
| ↑ ↓ | 前・次の候補 |
| 1〜9 | 候補ウィンドウの候補を選んで、その文節を確定する |
| Enter | 確定。候補を選んでいればその文節だけ確定し、残りは入力中のまま |
| Esc | 候補選びをやめる。選んでいなければ入力中の文字を捨てる |
| F6 / F7 / F9 / F10 | ひらがな / カタカナ / 全角英数 / 半角英数で見せる（Enter で確定） |
| Shift＋英字 | 確定するまで英字のまま入れる（「Mac」） |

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
