# LiConve のデザイン

最終更新: 2026-12-15

紙に細い線で書いたような平らでモノトーンの見た目を基本とし、**キーボード本体**（キー・候補バー・吹き出し・パネル）では「角なし・線区切り・紙の質感」を守っている。
一方、**設定画面**は 2026-12 の見直しで、キーボードで選んだテーマ色・フォントに動的に同期する「大きな角丸の明るい塗りカード＋丸いボタン」の構成へ変更した。

以下では、基本のモノトーン体系（ほかのアプリや Web で再現するための基準値を含む）と、現行のキーボード／設定画面それぞれの実装値をまとめる。

## 1. 考え方

### キーボード本体（および基本のモノトーン体系）

1. **線で区切る。** カード・角丸・影・塗った帯は使わない。まとまりや境目は細い線で示す。
2. **モノトーンが既定。** 既定配色には色相のある色を使わず、灰色の濃さで差を付ける（利用者が設定画面から色・プリセットを変えることもできる）。
3. **薄く、軽く。** コントラストは低め。基本は Regular を使い、大きさと濃さで差を付ける。
4. **紙の質感。** 地にごく薄いざらつきを重ねる。あると分かる程度で、見て気づくほどにはしない。
5. **四角い。** キー・候補バー・吹き出し・キーボード上のパネルは角を丸めない。
6. **言葉は短く。** 名前だけで分かるようにし、説明文や括弧書きは付けない。

### 設定画面（現行実装）

- **キーボード色・フォントに同期**: 端末のダークモードや壁紙の色（Dynamic Colors）には従わず、キーボードで選んだテーマ色（背景の輝度が 128 未満なら暗色扱い）とフォントに自動で合わせる。
- **角丸の明るい塗りカード**: まとまりは枠線や影のない `MaterialCardView`（角丸 `24dp`）で包み、地より少し明るい面で塗る。紙の質感は画面全体の地にだけ重ね、カードやダイアログには重ねない。
- **丸い操作ボタンとすっきりした上部**: 戻るボタン（`48dp`）・追加/保存ボタン（`56dp`）は正円。ホーム画面上部はロゴ、2段目以降は題名テキストを出さず戻るボタンだけを置く。

## 2. 色

### 2.1 既定モノトーンの色の一覧（`mono_*`）

既定のキーボード（「既定」プリセット）は明るい側で固定。端末のダークモードに追従させたい場合は「システム既定」プリセットを使う。

| 名前 | 明るい側 | 暗い側 | 使うところ |
| --- | --- | --- | --- |
| `bg` 地 | `#F2F2F2` | `#1F1F1F` | 画面の地。文字キーの地もこれ（地と同じ色にして、線だけで見せる） |
| `fill` 控えめな面 | `#EBEBEB` | `#252525` | 機能キー・下の段など、少しだけ地と分けたい面 |
| `surface` 浮かせる面 | `#F7F7F7` | `#2A2A2A` | 吹き出し・ダイアログ |
| `selected` 選んでいる面 | `#E2E2E2` | `#3C3C3C` | 浮かせる面の中で選んでいる所 |
| `pressed` 押したとき | `#DCDCDC` | `#363636` | 押している間の塗り |
| `text` 文字 | `#3D3D3D` | `#D4D4D4` | 本文・見出し・アイコン |
| `muted` 薄い文字 | `#969696` | `#7C7C7C` | 補足・値・無効なもの・見出しの区分名 |
| `accent` 差し色 | `#5E5E5E` | `#B0B0B0` | 主ボタン・選んでいるものの印・改行キー |
| `on-accent` 差し色の上 | `#F7F7F7` | `#1F1F1F` | 差し色で塗った面の上の文字 |
| `line` 区切り線 | `#2E3D3D3D` | `#2ED4D4D4` | キー・部品の区切り（文字の色の約 18%） |
| `line-strong` 濃い線 | `#BFBFBF` | `#525252` | 枠・浮かせる面の縁 |
| `line-soft` 薄い線 | `#DCDCDC` | `#353535` | ごく弱い区切り・設定画面の行区切り |

※設定画面の静的フォールバック（`brand_*`、`res/values/colors.xml`・`values-night/colors.xml`）は、明：`bg=#F4F4F4` / `text=#3A3A3A` / `muted=#8C8C8C` / `accent=#6E6E6E` / `outline=#C4C4C4` / `surface_variant=#E8E8E8`、暗：`bg=#1C1C1C` / `text=#DADADA` / `muted=#8E8E8E` / `accent=#ABABAB` / `outline=#555555` / `outline_variant=#2F2F2F`。実行時はキーボードのテーマ色で動的に上書きされる。

### 2.2 色の作り方の式

`mix(a, b, r)` は a と b を r の割合で混ぜる（r=0 なら a、1 なら b。RGB の各成分を線形に）。

- **キーボードのカスタムテーマ派生（`KeyboardTheme.load`）**:
  - キー押下色 `pressed`: `mix(key, text, 0.30)`（候補バーは `0.25`）
  - 吹き出し `balloon`: `mix(key, text, 0.08)`、吹き出し選択中 `balloonSelected`: `mix(balloon, accent, 0.35)`
  - 区切り線 `divider`: `text` の不透明度 20%（`0x33`）
  - 差し色の上の文字 `readableOn`: 輝度（`0.299R + 0.587G + 0.114B`）が 160 を超えれば `#1B1C1E`、それ以外は `#FFFFFF`
- **設定画面の同期色（`SettingsActivity`）**:
  - カード面 `cardColor(t)`: 明るい地なら `mix(bg, #FFFFFF, 0.85)`、暗い地なら `mix(bg, text, 0.08)`
  - 選択範囲 `sync_selection`: `mix(bg, text, 0.22)`
  - 戻るボタン枠線: `mix(bg, text, 0.12)`
- **基準モノトーン体系（Web 再現用）**:
  - `fill` = `mix(bg, text, 0.04)` / `surface` = 明 `mix(bg, #FFF, 0.4)`・暗 `mix(bg, text, 0.06)` / `pressed`・`line-soft` = `mix(bg, text, 0.12)` / `line-strong` = `mix(bg, text, 0.28)` / `line` = `text` 18% / `muted` = およそ `mix(text, bg, 0.45)`

## 3. 線

- **太さ**：0.7dp（画面では 1 画素より細くしない。Web では 1px）。押している・入力中の枠だけ 1dp。
- **一覧の行の間**：設定画面のカード内では左右 16dp ずつ空けて `line-soft` を引く。
- **横に並んだ部品の間**：縦の線。高さいっぱいの部品（段・バー）では上下を高さの 20% ずつ短く、文字の部品（候補・タブ）の間では高さの 45% の長さで真ん中に。
- **画面の見出しの下**：現行の設定画面では見出し帯の下に線を引かない。

## 4. 紙の質感

地の色を塗ったうえに、2 枚のノイズを重ねる（`keyboard/Paper.kt`）。どちらもアプリで 1 回だけ作り、繰り返して貼る。キーボード本体・吹き出し・キーボード上の各パネルに重ねる（設定画面ではルート地 `R.id.root` のみに重ね、カードやダイアログには重ねない）。

| | 細かい粒 | ゆるいむら |
| --- | --- | --- |
| 絵の大きさ | 160×160 px | 24×24 px |
| 1 画素の大きさ | 0.6dp（なめらかに拡大） | 14dp（なめらかに拡大） |
| 点の作り方 | 正規分布の乱数 g。g≥0 なら白、g<0 なら黒。不透明度は min(1, \|g\|/2.4) | 同じ式で、2.4 の代わりに 1.6 |
| 重ねる濃さ | 明るい地 2%（5/255）、暗い地 2.4%（6/255） | 0.8%（2/255） |

白と黒が半々なので、明るい地にも暗い地にも同じ絵を使える。濃さはこれ以上上げない（上げると汚れに見える）。

## 5. 字

- **字の種類**：M+ FONTS（SIL Open Font License 1.1）。既定では英字は **M+ 1 Code**（タイプA）、かな・漢字は **M+ 3**（タイプB）。設定「見た目 → フォント」で英字・日本語それぞれタイプA / タイプB を切り替えられ、キーボードと設定画面の両方に反映する（[tools/fonts/](../tools/fonts/README.md)）。
- **太さ**：基本は Regular だが、一部の強調箇所（記号パネルの選択中タブ、変換一覧の先頭候補、認証コードの数字、エージェントパネル見出し、キー割り当て画面のチップ・キー表示）では Bold を使用する（`AppFonts.apply` でも weight 600 以上の太字は維持する）。
- **大きさ**：

| 名前 | 大きさ | 色 | 使うところ |
| --- | --- | --- | --- |
| ホーム画面の行 | 17sp | `text` | 設定ホーム画面の項目名 |
| 本文・行の名前 | 16sp | `text` | サブ画面の一覧行・本文 |
| 小さい名前 | 15sp | `text` | スライダーの名前など、部品の上の名前 |
| 補足・値 | 13sp | `muted` | 行の補足・値・ヒント |
| 区分の見出し | 12sp、字間 0.08em | `muted` | まとまりの上の見出し |
| 札 | 11sp | `text` / `muted` | 状態の札 |

## 6. 余白と寸法

- **余白の段**：2・4・6・8・10・12・14・16・20・22・32dp を基本に使う（設定サブ画面のカード間は `36dp`）。
- **画面の余白**：左右 16dp、上 0dp（先頭カード上余白 12dp）、下 32dp。
- **押せる部品の高さ**：基本は 44〜48dp 前後（サブ画面の行は上下 14dp、ホーム画面の行は上下 8dp）。
- **アイコン**：線の絵。24dp の絵を、部品の中では 17dp（ツールバー、サイズ設定で可変）か 20dp で。色は設定画面の行では既定 `text`（補助は `muted`）。

## 7. 部品

### 7.1 設定画面の作り

- **見出しの帯**：高さ `72dp`、地と同じ色、下線なし。ホーム画面は中央にロゴ（`ic_title_logo`、高さ `44dp`、`topMargin=6dp`）。2段目以降は題名テキストを出さず、左に **直径 `48dp` の正円戻るボタン**（`cardColor` 塗り、`mix(bg, text, 0.12)` の `0.7dp` 枠、`ic_chevron_left` inset `12dp`）のみを置く。
- **区分の見出し**：12sp・字間 0.08em・`muted`。上 12dp・下 4dp（最上部 6dp、ホーム先頭 4dp）。
- **まとまり（カード）**：`MaterialCardView`、角丸 **`24dp`**、`elevation = 0`、枠線なし、背景 `cardColor(t)`。まとまり間はホーム `12dp`、サブ画面 `36dp`。

### 7.2 一覧の行

- サブ画面は余白 左右 16dp・上下 14dp、名前（16sp `text`）の下 2dp に補足（13sp `muted`）。ホーム画面は上下 8dp・名前 17sp・先頭アイコン枠 40dp。
- 次の画面に進む行は、右端に 20dp の「›」（`muted`、左に 6dp）。
- スイッチなど行の右に置く部品は、左に 8dp 空ける。
- 押したときの波紋は設定行では付けない（`Color.TRANSPARENT`）。
- 行の間は左右 16dp 空けた `line-soft`。
- 長い文字は 1〜2 行で切り、末尾を「…」に。

### 7.3 ボタン

| 種類 | 見た目 |
| --- | --- |
| 文字のボタン（ダイアログ・控えめな操作） | 文字だけ（`accent`）。枠も地もなし |
| 枠のボタン | `line-strong` の 0.7dp の四角で囲む。文字は `text` |
| 主ボタン | `accent` の 0.7dp の四角で囲む。文字も `accent` |
| 控えめな面のボタン（キーボードパネルの下段など） | `fill` で平らに塗る。枠なし。隣との境目は上下 20% 短い縦線 |
| 追加／保存ボタン（＋・`ic_save`） | 画面の右下、端から 20dp。**直径 `56dp` の正円**を `cardColor` で塗り、`line-soft` 枠、`elevation = 2dp` の影を付ける |
| 色編集ダイアログの決定ボタン | Material 塗りボタン（`41×33dp`、`ic_check`） |

### 7.4 入力欄

- `line-strong` の 0.7dp の枠で囲む。地は透明。左右 12dp の余白。
- 入力先になっている間は、枠を 1dp・`text` の色に。ヒントの文字は `muted`。

### 7.5 選ぶ部品

- **スイッチ**：`MaterialSwitch` を 0.8 倍縮小した完全半円ピル溝（`52×32dp`、半径 `16dp`）。つまみ `text`、オンの線 `muted`、オフの線 `line-strong`。
- **スライダー**：線の太さ 2dp（動かした側 `muted`、残り `line-strong`）。つまみは幅 3dp・高さ 22dp の縦棒（`text`）で、線との間を 4dp 空け、光る輪は出さない。名前は左上、値は右上（13sp `muted`、単位は値の側）。色編集ダイアログのみ標準 `SeekBar` と丸い色見本（`24dp`）を使う。
- **単一選択・複数選択の一覧**（ダイアログ）：選択肢の文字は `text`（薄くしない）。印は `accent`。
- **タブ**：選んでいるものは `text`、ほかは `muted`（絵文字・記号パネルでは選択中タブを太字にし、下線は引かない）。
- **選んでいる候補**（候補バー）：塗らない。`accent` の 1.5dp の下線を、左右 10dp・下 7dp 空けて引く。
- **状態の札**（「有効」「使用中」など）：塗らない。0.7dp の線の四角（有効なら `text`、そうでなければ `line-strong`）。左右 8dp・上下 3dp。

### 7.6 浮かせる部品

- **ダイアログ**：角丸 **`28dp`**（設定画面のダイアログ・キーボード内の確認ダイアログとも）。地は `surface`。題名・本文・文字のボタン。
- **キーボードの吹き出し**：角なし・影なし。`surface`（カスタム時は `mix(key, text, 0.08)`）に紙の質感を重ね、`line-strong` の 0.7dp で囲む。中で選んでいる所は `selected` で塗る。
- **キーボード上のパネル**（絵文字・記号、クリップボード、変換一覧）：角なし。地は紙の質感の `bg`。見出し（13sp `muted`）と中身の境目は端から端までの `line`。下の段は控えめな面のボタン（7.3）。

### 7.7 空のとき・知らせ

- 一覧が空のときは、真ん中に 1 行だけ（`muted`、左右 24dp）。絵は出さない。
- 操作の結果は短い知らせ（トースト）で 1 行。

## 8. 言葉

- 名前は短く、それだけで分かるものにする。説明の文は付けない（付けるのは、取り消せない操作の確認だけ）。
- 括弧書きは使わない。区別が要るときは言い換える（「キーの高さ（縦）」→「縦向きのキーの高さ」）。例外は大きさの目安（「未ダウンロード（約1.1GB）」）。
- 単位は値の側に付ける。名前に「（dp）」「（%）」を入れない。
- 似た意味の言葉を並べない（「速さ重視」と「軽さ重視」ではなく「速さ重視」と「メモリ節約」）。
- 選択肢に中身の技術的な名前を出さない（フォント名やモデル名ではなく「タイプA」「精度重視」など）。
- 動詞で終える操作名（「書き出す」「消す」）、名詞で終える項目名（「単語の登録」）。

## 9. 作り方

### 9.1 Android（Material 3）

- **テーマ**：`Theme.Material3.DayNight.NoActionBar` を土台にし、実行時に `ColorResourcesOverride` と `ThemeOverlay.LiConve.KeyboardColors` でキーボードのテーマ色を動的注入する（壁紙の Dynamic Colors は使わない）。設定画面の配色変更時は 250ms 後に `recreate()` する。

| Material の役割 | 設定画面での色（`SettingsActivity` 動的同期） |
| --- | --- |
| `android:colorBackground` / `colorSurface` / `colorSurfaceContainerLowest` | `bg` |
| `colorSurfaceContainer` / `colorSurfaceContainerLow` | `cardColor(t)`（明 `mix(bg, #FFF, 0.85)`、暗 `mix(bg, text, 0.08)`） |
| `colorSurfaceVariant` / `colorSurfaceContainerHigh*` | `mix(bg, text, 0.06)` |
| `colorOnSurface` / `colorOnBackground` / `android:textColorPrimary` / `colorControlActivated` | `text` |
| `colorOnSurfaceVariant` / `android:textColorSecondary` / `android:textColorHint` / `colorControlNormal` | `muted` |
| `colorOutline` | `line-strong` |
| `colorOutlineVariant` | `line-soft` |
| `colorPrimary` / `colorSecondary` / `colorTertiary` | `accent` |
| `colorOnPrimary` / `colorOnSecondary` | `on-accent` |
| `colorPrimaryContainer` / `colorSecondaryContainer` | `mix(bg, accent, 0.18)` |
| `colorOnPrimaryContainer` / `colorOnSecondaryContainer` | `text` |

- **角（設定画面）**：`shapeAppearanceCornerSmall=12dp`、`Medium=16dp`、`Large=24dp`、`ExtraLarge=28dp`（すべて `rounded`）。カードは `radius=24dp`・`cardElevation=0`・枠線なし（以前の `RuleDrawable` は未使用）。
- **ダイアログ**：`materialAlertDialogTheme` を `ThemeOverlay.Material3.MaterialAlertDialog` の子にし、`android:textColorAlertDialogListItem` を `text` に（標準だと選択肢が薄い）。
- **紙の質感**：ノイズの絵を `BitmapShader`（`TileMode.REPEAT`、`Paint.FILTER_BITMAP_FLAG`）にし、`setLocalMatrix` で拡大して地の上に重ねる（`keyboard/Paper.kt`）。
- **字**：`Typeface.CustomFallbackBuilder` で「英字サブセット（M+ 1 Code または M+ 3）→ 日本語フォント → 端末の字」の順に並べる。画面の部品を `OnGlobalLayoutListener` でたどって `TextView` の字を付け替え、ダイアログにも同様に適用する（`settings/AppFonts.kt`、`keyboard/KeyboardFonts.kt`）。
- **スライダー**：Material の `Slider` を `trackHeight=2dp`・`isTickVisible=false`・`thumbWidth=3dp`・`thumbHeight=22dp`・`thumbTrackGapSize=4dp`・`haloRadius=0` に。
- **ステータスバー**：地と同じ色。アイコンは背景輝度が 128 以上なら暗く（`isAppearanceLightStatusBars`）。

### 9.2 Web（CSS：平らなモノトーン体系の再現例）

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

## 付録：キーボードでの使い方

LiConve のキーボードでは、既定（文字・アイコン倍率 100%）で次のように当てている（高さ・倍率は設定「見た目 → 大きさ」で変更可能）。

- **キー**：角丸の札にせず、キーの範囲を平らに塗る。文字キーは `bg`（線だけが見える）、機能キーは `fill`、押している間は `pressed`。段の間は端から端までの `line`、キーの間は上下 20% 短い縦線。
- **キーの文字**：段の高さ h（既定 52dp）に対して、既定倍率（100% × 基準 0.7）で文字キー `h×0.308`、機能キー `h×0.238`、記号のヒント `h×0.147`。
- **押しているキーのカード**：7.6 の吹き出し。左右に記号があればキー幅の 1.8 倍（最小 72dp）、なければ 1.1 倍（最小 44dp）。上下に記号があれば段の高さの 2.1 倍、なければ 1.5 倍。下端がキーの上 1/4 に重なる。
- **候補バー**：高さ 40dp（既定）。候補の文字は `高さ×0.294`（既定倍率時）。候補の間は高さ 45% の縦線。選んでいる候補は 7.5 の下線。ツールバーのアイコンは 16.8dp（既定倍率時）。
