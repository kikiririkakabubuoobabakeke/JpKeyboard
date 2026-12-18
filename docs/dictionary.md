# 辞書と、zenz への辞書の渡し方

LiConve が使っている辞書（azooKey の辞書）の中身・読み方と、変換の流れのどこで辞書を使い、zenz（言語モデル）にどう渡しているかの記録。
値はこの文書を更新した時点（2026-12-15、`main`）のコードと同じ。

関係するファイル：

| ファイル | 役割 |
| --- | --- |
| `tools/pack_dictionary.py` | azooKey の辞書のフォルダを1つのファイル（`azookey-dict.jpdict`）にまとめる |
| `core/src/dict.cpp`・`core/src/dict.h` | 辞書を読み、辞書だけでかな漢字変換する（ラティスと探索）。文節の切れ目・打ち間違いの訂正・候補の辞書の点数もここ |
| `core/include/jpconv.h` | C の API（`jpconv_dict_*`、`jpconv_refine` の `dict`・`dict_weight`・`user_word_bonus`） |
| `core/src/jpconv.cpp` | zenz での生成・採点・確かめ直し（`jpconv_refine`）。辞書の点数を候補の点数に足す |
| `app/src/main/cpp/jpconv_jni.cpp` | Kotlin から呼ぶ JNI |
| `app/src/main/java/dev/jpkeyboard/engine/NativeConverter.kt` | JNI の宣言 |
| `app/src/main/java/dev/jpkeyboard/engine/ConversionEngine.kt` | 変換の流れ（下書き → 確かめ直し）。辞書の候補をどこでどれだけ zenz に渡すかを決める |
| `app/src/main/java/dev/jpkeyboard/engine/ModelFiles.kt` | assets の辞書ファイルを開く（`azookey-dict.jpdict`） |

## 1. 辞書そのもの

### 1.1 出どころとライセンス

- [azooKey_dictionary_storage](https://github.com/ensan-hcl/azooKey_dictionary_storage)（Apache License 2.0）の `Dictionary` フォルダ。
- 読み方と変換の計算は、azooKey の [AzooKeyKanaKanjiConverter](https://github.com/azooKey/AzooKeyKanaKanjiConverter)（MIT）の次のファイルを読んで C++ で書き直した。コードは取り込んでいない。
  - `DictionaryManagement/DataStructure/LOUDS.swift`、`extension LOUDS.swift`、`DicdataStore.swift`
  - `ConversionAlgorithms/Core/FullInputProcessing.swift`、`RegisteredNode.swift`、`Kana2Kanji.swift`
- 入れていないもの：azooKey の学習、予測変換用のデータ（`p/`）、「にじゅうさん → 23」のような数の変換。

### 1.2 まとめ方（`tools/pack_dictionary.py`）

```
git clone --depth 1 https://github.com/ensan-hcl/azooKey_dictionary_storage
python tools/pack_dictionary.py azooKey_dictionary_storage/Dictionary models/azookey-dict.jpdict
```

- 入れるファイル：`mm.binary`（意味のつながりの点）、`cb/*.binary`（品詞の連接コスト）、`louds/` の `*.louds`・`*.loudschars2`・`*.loudstxt3`・`*.chid`。
- 形式：`JPDICT1\0`、ファイル数（u32）、各ファイルの [名前の長さ（u16）、名前（UTF-8）、位置（u64）、大きさ（u64）]、中身（8バイト境界）。数はリトルエンディアン。
- 大きさは約 24MB。Android では数千個の小さいファイルを assets から書き出すと遅いので、1つにまとめて assets に入れている。
- アプリでは assets のファイルを開いた fd から `jpconv_dict_load_fd` でメモリに写像して読む（コピーしない）。PC のツールは `jpconv_dict_load` でファイルを読む。

### 1.3 中身の形

- **トライ**：読みの1文字目ごとに LOUDS のトライが1つ（`louds/<1文字目>.louds`・`.loudschars2`）。ノード番号 1 が根。
- **語のデータ**：トライのノード番号 2048 個ごとに1ファイル（`.loudstxt3`）。1つの読みに複数の語（表記・左右の品詞 ID・意味 ID・出やすさ）。
- **品詞の連接コスト**：`cb/<左の品詞>.binary`。品詞は 1319 種類（`kCidCount`）。
- **意味のつながり**：`mm.binary`。意味 ID は 502 種類（`kMidCount`）。文節どうしの意味のつながりの点に使う。
- azooKey と同じ値：1語の読みは20文字まで（`kMaxWordChars`）、出やすさが -17 より低い語は使わない（`kValueThreshold`）、つながりの表にない組み合わせは -25（`kUnknownConnection`）。

### 1.4 登録した語

- 設定の「単語の登録」の語は `jpconv_dict_set_user_words` で辞書に入れる（入れ直すと前のものは消える）。読みはひらがな。
- 出やすさは -7（`kUserWordValue`。ふつうの名詞の -8〜-12 より少し出やすい）。品詞は固有名詞として扱う。
- 辞書を使わない設定でも、登録した語があれば辞書の変換は通す（登録した語を候補に入れるため）。

## 2. 辞書だけの変換（`core/src/dict.cpp`）

### 2.1 ラティスと探索

1. 読みの各位置から始まる語を、トライで引いて並べる（`build_lattice`）。打ち間違いの訂正を使うときは、直した読みでも引く（→ 2.4）。
   辞書にない文字の位置には、その文字そのものを語として足す（カタカナ・ひらがなは固有名詞の扱いで出にくさ -13〜-14、記号は記号の品詞）。読みがどこかで途切れて変換できなくなるのを防ぐ。
2. 読みの先頭から終わりまで、語をつないだ並びを探す（`search`）。点数は「語の出やすさ」と「前の語の右の品詞 → 次の語の左の品詞の連接コスト」の和（対数）。
3. 語ごと・位置ごとに、そこまでのつながり方を上位5つまで覚える（`kNBest`）。1位だけだと、最後に足す文節どうしの意味のつながりで逆転する候補を取りこぼすため。
4. 最後に、文節どうしの意味のつながり（`mm.binary`）の点を足して並べ直す。
5. 結果は `jpconv_dict_convert` で、辞書の点数の高い順に返す。この点数はモデルの対数確率とは尺度が違うので、そのままは比べない。

### 2.2 文節の切れ目

- 語の種類（azooKey の `DicdataStore.wordTypes`。品詞 ID から決める）で切れ目を決める：前に付く語・内容語・後ろに付く語・文頭文末。後ろの語が「前に付く語」か「内容語」で、前の語が「前に付く語」でないところが切れ目（「今日は｜天気が」）。
- 補正：
  - 最初の文節が「…はとても」のように副詞で終わるときは、副詞の前の助詞の後ろ（「…は」）で切る。
  - カタカナの複合語（「ニューラルネットワーク」）の途中では切らない。
- `jpconv_dict_first_clause_end`：辞書だけで変換したときの最初の文節の終わり。
- `jpconv_dict_first_clause_end_of`：表示している変換結果（zenz の出した文）を辞書の語の並びとして読み直して、その切れ目を使う。表示している語の途中で切らないため。読めなければ前者を使う。
- `jpconv_dict_align_prefix`：変換結果のうち、読みの先頭 n 文字に当たる部分。ライブ変換で、最初の文節の候補の先頭を「表示している文のその部分」にするために使う。

### 2.3 語の終わりの判定

- `jpconv_dict_word_end`・`jpconv_dict_word_end_at`：元は予測変換用に作った API で、現在は日本語予測変換を撤去したため、最初の文節切れ目が取れないときのフォールバック（`ConversionEngine.firstWordEnd`）でのみ `from = 0`・`cuts` 空で呼んでいる。

### 2.4 打ち間違いの訂正

- 濁点・半濁点・小書きの付け忘れの表（azooKey の `directPossibleTypo` と同じ。「カ → ガ（重み 7）」など）と、キーボードで隣のキーを押したかもしれない位置ごとの候補（`KeyTypos`）で、読みを直した場合も引く。
- 1語の中で直してよい重みの合計は 3.5 × 3（azooKey の `TypoCorrectionGenerator.maxPenalty`）。
- 直した読みのほうが辞書の点数がよいとき、その読みと点数の差（直す根拠の強さ）を返す（`jpconv_dict_correct_reading`・`_ex`）。ローマ字入力では濁点の表は使わない（`use_kana_table = 0`）。

## 3. zenz への渡し方

zenz に辞書を渡す方法は3つある。**(a) 下書きとして渡す**、**(b) 候補の点数に辞書の点数を足す**、**(c) 確かめ直しのあとの候補の後ろに並べる**。
プロンプト（zenz に入れる文字列）そのものには辞書の情報は入れていない。

### 3.1 変換の流れ（`ConversionEngine.request`）

1. 読み全体を辞書だけで変換する（`dictConvert`、上位32件 `DICTIONARY_LISTED` と各点数）。
2. **下書き**：
   - 「精度重視」（`XSMALL_SMALL`）でライブ変換を表示しているときは、xsmall で下書きを書かず、辞書の候補を下書きにする（`DRAFT_FROM_DICTIONARY = true`）。下書きは確かめ直しを速くするためのもので、1位は small が決めるので結果はほとんど変わらない。
   - 変換一覧を開いているとき・ライブ変換でないときは、xsmall が4系列（`BRANCHES`、一覧では12）で下書きを書く。
   - 「速さ重視」「メモリ節約」は、はじめから辞書が下書き（`Drafter.DICTIONARY`）。
3. **確かめ直し**（`jpconv_refine`）：small（確かめ役）が下書きを1文字ずつ確かめ、食い違った位置から書き直す。迷った位置からは別候補を4つまで作る（`ALTERNATIVES`）。
   - ここで zenz に渡す下書き（`drafts`）：
     - モデルの下書きがあるとき：モデルの1位 → 辞書の上位3件（`DICTIONARY_CANDIDATES`）→ モデルの残り。
     - 辞書が下書きのとき：辞書の上位3件だけ。
     - （`dictionaryFirst` 経路：辞書の上位12件 `DICTIONARY_FIRST_CANDIDATES` ＋モデルの上位4件 `DICTIONARY_FIRST_MODEL`。コードは残っているが現行の `JpInputMethodService` からは未使用）
   - 渡せる数に限りがあるので、辞書の候補は上位だけを渡す。
4. **辞書の点数の融合**（3.2）で並べ直す。
5. 打ち間違いの訂正（3.4）。
6. **後ろに並べる**：確かめ直した候補のあとに、辞書の候補のうち辞書の1位から点数の差が 8 以内（`DICTIONARY_LISTED_MARGIN`）のものを並べる（順位は変えない）。差が大きいものは区切りを誤った崩れた候補が多いので出さない。

### 3.2 辞書の点数の融合（`jpconv_refine` の中）

確かめ直したそれぞれの候補について：

```
点数 = small の対数確率の和
     − dict_weight × (候補の中で最高の辞書の点数 − この候補の辞書の点数)
     + user_word_bonus（登録した語を含むとき）
```

- 候補の辞書の点数（`dict_score`）は、候補の表記を辞書の語の並びとして読んだときの点数。語の並びとして読めない候補（辞書にない語を含む）は、差を 30 として扱う（`kUnalignedDictGap`）。
- `dict_weight = 0.05`（`DICTIONARY_WEIGHT`）。AJIMEE-Bench で 0.02〜0.2 のどれでも1位の正解が増え、0.05〜0.1 では悪くなった問題がなかった。
- `user_word_bonus = 2`（`USER_WORD_BONUS`）。10語のテストで4語が1位になり、合わない場面での誤りは62問中5問。
- small の確率が僅差のときに、辞書で見て自然な語の並びのほうが上に来る（azooKey の Zenzai で試されたスコア融合と同じ考え方）。
- 「辞書候補」をオフにすると `dict_weight = 0`。登録した語の点だけは足す。

### 3.3 最初の文節の候補（ライブ変換）

- 文節の切れ目は、確かめ直した1位を辞書の語の並びとして読んで決める（2.2）。
- 文節の候補は、その読みを辞書だけで変換した上位24件（`CLAUSE_CANDIDATES`）。先頭には、表示している文のその文節に当たる部分を置く。
- 候補を選び始めたとき・変換一覧を開いたときは、文節の候補を前後の文脈つきで small に採点させて並べ直す（`rankCandidates`）。読み全体を選んでいるときは、辞書の候補（上位32件）も足して採点する。足した候補は、いちばんよい候補から対数確率の差が 6 以内（`RANK_ADD_MARGIN`）のものだけ残す。
  - 例：「隣の客はよく｜かき｜食う客だ」の「柿」は、辞書の順では14番目、並べ直すと4番目。

### 3.4 打ち間違いの訂正（`withTypoCorrection`）

- 辞書で直した読みが見つかり、根拠（点数の差）が 3 以上（`TYPO_MIN_MARGIN`）のときだけ、直した読みで辞書の上位3件を下書きにして、もう一度確かめ直す。
- 1位に出すのは、根拠が 6 以上（`TYPO_CONFIDENT_MARGIN`）で、しかも small の点数でも直した読みの1位のほうがよいとき（`TYPO_MODEL_GAIN = 0`）。そうでなければ2番目に出す。

### 3.5 打っている途中の確かめ直し

- 読みが長いとき（12文字以上）、打鍵のすき間に、打っている位置から8文字（`CHUNK_DISTANCE`）より前の部分を、先頭から辞書の文節ごとに確かめ直す（`runChunk`）。
- 文全体の確かめ直しが使うモデルハンドル（`handles`）の KV キャッシュ再利用を壊さないよう、専用の別モデルハンドル（`chunkHandles`、同時系列数 `CHUNK_SEQ_MAX = 8`）を使う。
- 各文節では、その読みを辞書だけで変換した上位3件を下書きにし、それより前に確かめ直した表記を左の文脈、後ろの読み12文字（`CHUNK_RIGHT_CONTEXT`）を右の文脈にして `jpconv_refine`（`alternatives = 0`）に渡す。辞書の点数の融合も同じ重み。
- 3文字（`MIN_CHUNK`）より短い文節は次とつなげる。端まで来たら先頭からもう一周（最大 `MAX_CHUNK_ROUNDS = 3` 周）。
- この経路が動くとき、文全体の確かめ直しは最低 150ms（`FULL_VERIFY_PAUSE_MS`）待ち、待ち時間に達したら `chunkHandles` を打ち切って文全体の確かめ直しへ切り替える。

## 4. zenz の条件（プロンプト）

辞書はプロンプトには入れない。プロンプトに入るのは次のものだけ（`core/src/prompt.h`、zenz-v3.2 の書式）。

- 左の文脈（確定した文字。文脈を読まない設定のアプリでは入れない）
- 右の文脈（カーソルの後ろ）
- 話題・文体・好み（LFM3 のタグ付けを使うとき）
- 読み（カタカナにして渡す）

## 5. 定数の一覧

| 名前 | 値 | 場所 | 意味 |
| --- | --- | --- | --- |
| `DICTIONARY_LISTED` | 32 | ConversionEngine | 辞書だけの変換で取る件数 |
| `DICTIONARY_LISTED_MARGIN` | 8 | ConversionEngine | 後ろに並べる辞書の候補の、1位からの点数の差の上限 |
| `DICTIONARY_CANDIDATES` | 3 | ConversionEngine | 確かめ直しの下書きに入れる辞書の候補の数 |
| `DICTIONARY_FIRST_CANDIDATES` | 12 | ConversionEngine | 最初の文節（辞書優先・現在未使用）で下書きにする辞書の候補の数 |
| `DICTIONARY_FIRST_MODEL` | 4 | ConversionEngine | 同、補助に足すモデルの候補の数 |
| `DICTIONARY_WEIGHT` | 0.05 | ConversionEngine | 辞書の点数の融合の重み |
| `USER_WORD_BONUS` | 2 | ConversionEngine | 登録した語を含む候補に足す点 |
| `CLAUSE_CANDIDATES` | 24 | ConversionEngine | 文節の候補（辞書だけ）の数 |
| `RANK_ADD_MARGIN` | 6 | ConversionEngine | 並べ直しで足す辞書の候補の、いちばんよい候補からの差の上限 |
| `TYPO_MIN_MARGIN` / `TYPO_CONFIDENT_MARGIN` | 3 / 6 | ConversionEngine | 打ち間違いの訂正を試す・1位に出す根拠 |
| `CHUNK_DISTANCE` / `MIN_CHUNK` / `CHUNK_RIGHT_CONTEXT` | 8 / 3 / 12 | ConversionEngine | 打っている途中の確かめ直し |
| `CHUNK_SEQ_MAX` / `MAX_CHUNK_ROUNDS` / `FULL_VERIFY_PAUSE_MS` | 8 / 3 / 150 | ConversionEngine | 打っている途中の確かめ直し用ハンドル系列数・最大周回・全文待機時間（ms） |
| `kUnalignedDictGap` | 30 | jpconv.cpp | 辞書の語の並びとして読めない候補の点数の差 |
| `kNBest` | 5 | dict.cpp | 語ごとに覚えるつながり方の数 |
| `kUserWordValue` | -7 | dict.cpp | 登録した語の出やすさ |
| `kValueThreshold` | -17 | dict.cpp | これより出にくい語は使わない |
| `kMaxWordChars` | 20 | dict.cpp | 1語の読みの最大文字数 |
| `kMaxTypoPenalty` | 10.5 | dict.cpp | 1語の中で直してよい打ち間違いの重みの合計 |
