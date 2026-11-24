# LiConve のデザイン

紙に細い線で書いたような、平らでモノトーンの見た目。LiConve（キーボードと設定画面）で作ったものを、ほかのアプリ・画面でも同じように作れるよう、
決まりと値を1つにまとめる。色・字・大きさは固定で、使う人が変える前提にはしない。

## 1. 考え方

1. **線で区切る。** カード・角丸・影・塗った帯は使わない。まとまりや境目は細い線で示す。
2. **モノトーン。** 色相のある色は使わない。強調したいところも、灰色の濃さで差を付ける。
3. **薄く、軽く。** コントラストは低め。太字は使わず、大きさと濃さだけで差を付ける。
4. **紙の質感。** 地にごく薄いざらつきを重ねる。あると分かる程度で、見て気づくほどにはしない。
5. **四角い。** 角は丸めない。ボタン・入力欄・ダイアログ・ポップアップもすべて四角。
6. **言葉は短く。** 名前だけで分かるようにし、説明文や括弧書きは付けない。

## 2. 色

### 2.1 色の一覧

使う色はこれだけ。明るい側が基本。暗い側は、端末の暗い表示に合わせたいときだけ使う（同じ役割の色を入れ替えるだけで、作りは変えない）。

| 名前 | 明るい側 | 暗い側 | 使うところ |
| --- | --- | --- | --- |
| `bg` 地 | `#F2F2F2` | `#1F1F1F` | 画面の地。押せる部品の地もこれ（地と同じ色にして、線だけで見せる） |
| `fill` 控えめな面 | `#EBEBEB` | `#252525` | 補助のボタン・下の段など、少しだけ地と分けたい面 |
| `surface` 浮かせる面 | `#F7F7F7` | `#2A2A2A` | ポップアップ・吹き出し・ダイアログ |
| `selected` 選んでいる面 | `#E2E2E2` | `#3C3C3C` | 浮かせる面の中で選んでいる所 |
| `pressed` 押したとき | `#DCDCDC` | `#363636` | 押している間の塗り・波紋 |
| `text` 文字 | `#3D3D3D` | `#D4D4D4` | 本文・見出し・アイコン |
| `muted` 薄い文字 | `#969696` | `#7C7C7C` | 補足・値・無効なもの・見出しの区分名 |
| `accent` 差し色 | `#5E5E5E` | `#B0B0B0` | 主ボタン・選んでいるものの印・決定 |
| `on-accent` 差し色の上 | `#F7F7F7` | `#1F1F1F` | 差し色で塗った面の上の文字 |
| `line` 区切り線 | `#2E3D3D3D` | `#2ED4D4D4` | 行・部品の区切り（文字の色の約 18%） |
| `line-strong` 濃い線 | `#BFBFBF` | `#525252` | 枠・浮かせる面の縁・まとまりの上下 |
| `line-soft` 薄い線 | `#DCDCDC` | `#353535` | 見出しの帯の下・ごく弱い区切り |

### 2.2 色の作り方の式

上の表は、地・文字・差し色の 3 色から次の式で作ってある。暗い側を作り直すときや、ほかの灰色に寄せたいときに使う。
`mix(a, b, r)` は a と b を r の割合で混ぜる（r=0 なら a、1 なら b。RGB の各成分を線形に）。

| 色 | 式 |
| --- | --- |
| `fill` | `mix(bg, text, 0.04)` |
| `surface` | 明るい側は `mix(bg, #FFFFFF, 0.4)`（地より少し白く）、暗い側は `mix(bg, text, 0.06)` |
| `pressed` / `line-soft` | `mix(bg, text, 0.12)` |
| `line-strong` | `mix(bg, text, 0.28)` |
| `line` | `text` の不透明度を 18% に |
| `muted` | およそ `mix(text, bg, 0.45)` |
| `on-accent` | 差し色の明るさ（0.299R+0.587G+0.114B）が 160 を超えれば `#1B1C1E`、それ以外は白に近い色（明るい側の `surface`） |

## 3. 線

- **太さ**：0.7dp（画面では 1 画素より細くしない。Web では 1px）。どの線も同じ太さ。押している・入力中の枠だけ 1dp。
- **まとまりの境目**：端から端まで、まとまりの上と下にだけ引く（左右は引かない）。まとまりどうしは 10dp 空け、線が二重に見えないようにする。
- **一覧の行の間**：左右を 16dp ずつ空けて引く。
- **横に並んだ部品の間**：縦の線。高さいっぱいの部品（段・バー）では上下を高さの 20% ずつ短く、文字の部品（候補・タブ）の間では高さの 45% の長さで真ん中に。
- **画面の見出しの下**：端から端まで 1 本（`line-soft`）。帯を塗ったり影を付けたりはしない。

## 4. 紙の質感

地の色を塗ったうえに、2 枚のノイズを重ねる。どちらもアプリで 1 回だけ作り、繰り返して貼る。浮かせる面にも同じものを重ねる。

| | 細かい粒 | ゆるいむら |
| --- | --- | --- |
| 絵の大きさ | 160×160 px | 24×24 px |
| 1 画素の大きさ | 0.6dp（なめらかに拡大） | 14dp（なめらかに拡大） |
| 点の作り方 | 正規分布の乱数 g。g≥0 なら白、g<0 なら黒。不透明度は min(1, \|g\|/2.4) | 同じ式で、2.4 の代わりに 1.6 |
| 重ねる濃さ | 明るい地 2%（5/255）、暗い地 2.4%（6/255） | 0.8%（2/255） |

白と黒が半々なので、明るい地にも暗い地にも同じ絵を使える。濃さはこれ以上上げない（上げると汚れに見える）。

## 5. 字

- **字の種類**：M+ FONTS（SIL Open Font License 1.1）。英字は **M+ 1 Code**、かな・漢字は **M+ 3**。
  英字にだけ M+ 1 Code を使うには、M+ 1 Code の字の対応表を英字の範囲だけにしたものを先に並べ、次に M+ 3 を並べる（[tools/fonts/](../tools/fonts/README.md)）。
- **太さ**：Regular だけ。太字は使わない。強調は大きさと濃さで。
- **大きさ**：

| 名前 | 大きさ | 色 | 使うところ |
| --- | --- | --- | --- |
| 画面の見出し | 22sp | `text` | 画面のいちばん上 |
| 本文・行の名前 | 16sp | `text` | 一覧の行・本文 |
| 小さい名前 | 15sp | `text` | スライダーの名前など、部品の上の名前 |
| 補足・値 | 13sp | `muted` | 行の補足・値・ヒント |
| 区分の見出し | 12sp、字間 0.08em | `muted` | まとまりの上の見出し |
| 札 | 11sp | `text` / `muted` | 状態の札 |

## 6. 余白と寸法

- **余白の段**：2・4・6・8・10・12・14・16・20・22・32dp だけを使う。
- **画面の余白**：左右 16dp、上 8dp、下 32dp。
- **押せる部品の高さ**：最小 44dp。行・ボタンの基本は 48dp 前後（中身の上下に 14dp）。
- **アイコン**：線の絵。24dp の絵を、部品の中では 17dp（24 の 70%）か 20dp で。地・丸い背景は付けない。色は `text`（主）か `muted`（補助）。

## 7. 部品

### 7.1 画面の作り

- **見出しの帯**：地と同じ色。題名（22sp）と戻る矢印（`text`）だけ。下に `line-soft` の線。
- **区分の見出し**：12sp・字間 0.08em・`muted`。上 22dp・下 6dp。
- **まとまり**：上下に `line-strong` の線を引いた、地と同じ色の箱。中に行を並べる。

### 7.2 一覧の行

- 余白は左右 16dp・上下 14dp。名前（16sp `text`）の下 2dp に補足（13sp `muted`）。補足は要るときだけ。
- 次の画面に進む行は、右端に 20dp の「›」（`muted`、左に 6dp）。
- スイッチなど行の右に置く部品は、左に 8dp 空ける。
- 行の先頭のアイコンは 36dp の枠に 8dp の余白（絵は 20dp）、右に 14dp。`muted`。
- 押すと `pressed` の波紋（角なし）。
- 行の間は左右 16dp 空けた `line`。
- 長い文字は 1〜2 行で切り、末尾を「…」に。

### 7.3 ボタン

塗ったボタンは使わない。

| 種類 | 見た目 |
| --- | --- |
| 文字のボタン（ダイアログ・控えめな操作） | 文字だけ（`accent`）。枠も地もなし。押すと `pressed` の波紋 |
| 枠のボタン | `line-strong` の 0.7dp の四角で囲む。文字は `text` |
| 主ボタン | `accent` の 0.7dp の四角で囲む。文字も `accent` |
| 控えめな面のボタン（下の段など） | `fill` で平らに塗る。枠なし。隣との境目は上下 20% 短い縦線 |
| 追加ボタン（＋） | 画面の右下、端から 20dp。56dp の正方形を `bg` で塗り、`line-strong` の線で囲む。「＋」は 26sp `text` |

押している間は、枠を 1dp・`text` の色にし、地を `pressed` に。

### 7.4 入力欄

- `line-strong` の 0.7dp の四角で囲む。地は透明。左右 12dp の余白。
- 入力先になっている間は、枠を 1dp・`text` の色に。
- ヒントの文字は `muted`。

### 7.5 選ぶ部品

- **スイッチ**：つまみ `text`、オンの線 `muted`、オフの線 `line-strong`。
- **スライダー**：太い帯と刻みの点は使わない。線の太さ 2dp（動かした側 `muted`、残り `line-strong`）。つまみは幅 3dp・高さ 22dp の縦棒（`text`）で、線との間を 4dp 空ける。つまみのまわりの光る輪は出さない。名前は左上、値は右上（13sp `muted`、単位は値の側に「52 dp」「100%」）。
- **単一選択・複数選択の一覧**（ダイアログ）：選択肢の文字は `text`（薄くしない）。印は `accent`。
- **タブ**：選んでいるものは `text`、ほかは `muted`。太字にはしない。下に `accent` の 1.5dp の線。
- **選んでいる項目**（横に並んだ候補など）：塗らない。`accent` の 1.5dp の下線を、左右 10dp・下 7dp 空けて引く。
- **状態の札**（「有効」など）：塗らない。0.7dp の線の四角（有効なら `text`、そうでなければ `line-strong`）。左右 8dp・上下 3dp。

### 7.6 浮かせる部品

- **ダイアログ**：角なし。地は `surface`。題名・本文・文字のボタン。影は端末の標準のままでよいが、強くしない。
- **ポップアップ・吹き出し**：影なし。`surface` に紙の質感を重ね、`line-strong` の 0.7dp で囲む。中で選んでいる所は `selected` で塗る。
- **下から出す一覧**（キーボードの場所に重ねる一覧など）：地は紙の質感の `bg`。上の見出し（13sp `muted`）と中身の境目は端から端までの `line`。下の段は控えめな面のボタン（7.3）。

### 7.7 空のとき・知らせ

- 一覧が空のときは、真ん中に 1 行だけ（`muted`、左右 24dp）。絵は出さない。
- 操作の結果は短い知らせ（トースト）で 1 行。

## 8. 言葉

- 名前は短く、それだけで分かるものにする。説明の文は付けない（付けるのは、取り消せない操作の確認だけ）。
- 括弧書きは使わない。区別が要るときは言い換える（「キーの高さ（縦）」→「縦向きのキーの高さ」）。例外は大きさの目安（「未ダウンロード（約1.1GB）」）。
- 単位は値の側に付ける。名前に「（dp）」「（%）」を入れない。
- 似た意味の言葉を並べない（「速さ重視」と「軽さ重視」ではなく「速さ重視」と「メモリ節約」）。
- 選択肢に中身の技術的な名前を出さない（フォント名やモデル名ではなく「タイプA」「標準」など）。
- 動詞で終える操作名（「書き出す」「消す」）、名詞で終える項目名（「単語の登録」）。

## 9. 作り方

### 9.1 Android（Material 3）

- **テーマ**：`Theme.Material3.DayNight.NoActionBar` を土台に、色の役割を次のように当てる。壁紙の色（Dynamic Colors）は使わない。

| Material の役割 | 色 |
| --- | --- |
| `android:colorBackground` / `colorSurface` / `colorSurfaceContainer*`（Lowest・Low・既定） | `bg` |
| `colorSurfaceVariant` / `colorSurfaceContainerHigh*` | `mix(bg, text, 0.06)` |
| `colorOnSurface` / `colorOnBackground` / `android:textColorPrimary` | `text` |
| `colorOnSurfaceVariant` / `android:textColorSecondary` / `android:textColorHint` / `colorControlNormal` | `muted` |
| `colorOutline` | `line-strong` |
| `colorOutlineVariant` | `line-soft` |
| `colorPrimary` / `colorSecondary` / `colorTertiary` | `accent` |
| `colorOnPrimary` / `colorOnSecondary` | `on-accent` |
| `colorPrimaryContainer` / `colorSecondaryContainer` | `mix(bg, accent, 0.18)` |
| `colorOnPrimaryContainer` / `colorOnSecondaryContainer` | `text` |

- **角**：`shapeAppearanceCorner{Small,Medium,Large,ExtraLarge}` をすべて 0dp。カードを使うなら `cardElevation=0`・`radius=0`。
- **ダイアログ**：`materialAlertDialogTheme` を `ThemeOverlay.Material3.MaterialAlertDialog` の子にし、`android:textColorAlertDialogListItem` を `text` に（標準だと選択肢が薄い）。
- **まとまり**：上下にだけ線を描く `Drawable` を背景に（`settings/SettingsUi.kt` の `RuleDrawable`）。
- **紙の質感**：ノイズの絵を `BitmapShader`（`TileMode.REPEAT`、`Paint.FILTER_BITMAP_FLAG`）にし、`setLocalMatrix` で拡大して地の上に重ねる（`keyboard/Paper.kt`）。
- **字**：`Typeface.CustomFallbackBuilder` で「M+ 1 Code（英字だけにしたもの）→ M+ 3 → 端末の字」の順に並べる。部品をコードで作る画面とレイアウトから作る画面が混ざるときは、窓の部品を `OnGlobalLayoutListener` でたどって `TextView` の字を付け替える。ダイアログも作るときに同じことをする（`settings/AppFonts.kt`）。
- **スライダー**：Material の `Slider` を `trackHeight=2dp`・`isTickVisible=false`・`thumbWidth=3dp`・`thumbHeight=22dp`・`thumbTrackGapSize=4dp`・`haloRadius=0` に。
- **ステータスバー**：地と同じ色。アイコンは地が明るければ暗く（`isAppearanceLightStatusBars`）。

### 9.2 Web（CSS）

```css
:root {
  --bg: #F2F2F2; --fill: #EBEBEB; --surface: #F7F7F7; --selected: #E2E2E2; --pressed: #DCDCDC;
  --text: #3D3D3D; --muted: #969696; --accent: #5E5E5E; --on-accent: #F7F7F7;
  --line: rgba(61, 61, 61, .18); --line-strong: #BFBFBF; --line-soft: #DCDCDC;
}
@media (prefers-color-scheme: dark) {
  :root {
    --bg: #1F1F1F; --fill: #252525; --surface: #2A2A2A; --selected: #3C3C3C; --pressed: #363636;
    --text: #D4D4D4; --muted: #7C7C7C; --accent: #B0B0B0; --on-accent: #1F1F1F;
    --line: rgba(212, 212, 212, .18); --line-strong: #525252; --line-soft: #353535;
  }
}
* { border-radius: 0; box-shadow: none; }
body {
  background: var(--bg); color: var(--text);
  font-family: "M PLUS 1 Code", "M PLUS 3", system-ui, sans-serif; font-weight: 400;
}
/* 紙の質感：細かい粒（160px のノイズ画像を 0.6 倍に相当）とゆるいむらを、ごく薄く重ねる */
body::before {
  content: ""; position: fixed; inset: 0; pointer-events: none; opacity: .02;
  background-image: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='96' height='96'%3E%3Cfilter id='n'%3E%3CfeTurbulence type='fractalNoise' baseFrequency='1.1' numOctaves='1' stitchTiles='stitch'/%3E%3CfeColorMatrix values='0 0 0 0 0.5 0 0 0 0 0.5 0 0 0 0 0.5 0 0 0 1.6 -0.3'/%3E%3C/filter%3E%3Crect width='100%25' height='100%25' filter='url(%23n)'/%3E%3C/svg%3E");
}
.group { border-top: 1px solid var(--line-strong); border-bottom: 1px solid var(--line-strong); margin: 10px 0; }
.row { padding: 14px 16px; font-size: 16px; }
.row + .row { border-top: 1px solid var(--line); margin: 0 16px; padding: 14px 0; }
.row small { display: block; margin-top: 2px; font-size: 13px; color: var(--muted); }
.section { font-size: 12px; letter-spacing: .08em; color: var(--muted); padding: 22px 0 6px; }
.button { background: none; border: 1px solid var(--line-strong); color: var(--text); min-height: 44px; padding: 0 14px; }
.button.primary { border-color: var(--accent); color: var(--accent); }
.button:active { background: var(--pressed); border-color: var(--text); }
input, textarea { background: none; border: 1px solid var(--line-strong); color: var(--text); padding: 0 12px; }
input:focus, textarea:focus { outline: none; border-color: var(--text); }
```

Web 用のフォントは M+ FONTS の配布元（https://github.com/coz-m/MPLUS_FONTS）の `fonts/MPLUS1Code/webfonts`・`fonts/MPLUS3/webfonts` にある。英字を M+ 1 Code、日本語を M+ 3 にするには、`@font-face` で M+ 1 Code に `unicode-range: U+0020-007E, U+00A0-024F;` を付けて、`font-family` の先に並べる。

## 10. ほかの画面に当てるときの順番

1. 色を 2.1 の表に置き換える（壁紙の色・ブランドの色は使わない）。
2. 角・影・塗った帯・カードをなくし、まとまりを上下の線に変える（3）。
3. 地に紙の質感を重ねる（4）。
4. 字を M+ にし、太字をやめる（5）。
5. 余白と部品を 6・7 の値に合わせる。
6. 言葉を 8 の決まりで見直す。

## 付録：キーボードでの使い方

LiConve のキーボードでは、上の決まりを次のように当てている。

- **キー**：角丸の札にせず、キーの範囲を平らに塗る。文字キーは `bg`（線だけが見える）、機能キーは `fill`、押している間は `pressed`。段の間は端から端までの `line`、キーの間は上下 20% 短い縦線。
- **キーの文字**：段の高さ h（52dp）に対して、文字キー `h×0.31`、機能キー `h×0.24`、記号のヒント `h×0.15`。
- **押しているキーのカード**：7.6 のポップアップ。左右に記号があればキー幅の 1.8 倍（最小 72dp）、なければ 1.1 倍（最小 44dp）。上下に記号があれば段の高さの 2.1 倍、なければ 1.5 倍。下端がキーの上 1/4 に重なる。
- **候補バー**：高さ 40dp。候補の文字は `高さ×0.29`。候補の間は高さ 45% の縦線。選んでいる候補は 7.5 の下線。ツールバーのアイコンは 17dp。
