# LiConve（JpKeyboard）

zenz と azooKey の辞書で変換するオンデバイス日本語キーボード（Android 版・Windows 版）。Android アプリの表示名は **LiConve**（パッケージ名・リポジトリ名・Windows 版は `dev.jpkeyboard` / `JpKeyboard`）。

- 仕様書: [docs/spec.md](docs/spec.md)
- 実装状況と今後の予定: [docs/roadmap.md](docs/roadmap.md)
- デザイン: [docs/design.md](docs/design.md)
- 辞書と zenz への渡し方: [docs/dictionary.md](docs/dictionary.md)
- LFM3 タガーサービス: [docs/tagger-service.md](docs/tagger-service.md)
- ライブ変換の初期設計メモ: [docs/live-conversion.md](docs/live-conversion.md)
- 調査メモ: [docs/research-sumire.md](docs/research-sumire.md)
- Windows 版（TSF）: [windows/README.md](windows/README.md)

## ビルド（Android）

```
./gradlew :app:assembleDebug
```

ユニットテスト（現在 24 ファイル・191 件）：

```
./gradlew :app:testDebugUnitTest
```

Windows 環境でユーザーフォルダ名に日本語が入っているとテスト用プロセスが起動できない（Gradle の引数ファイルが文字化けする）。その場合は ASCII パスの `GRADLE_USER_HOME`（例：`GRADLE_USER_HOME='D:\gradle-home'`）を指定して回す。

主なビルドオプション：

- `-PdevSuffix=true`: 別のアプリ（`dev.jpkeyboard.dev`、表示名「LiConve dev」）としてビルドする。別の PC でビルドした APK と署名が違って上書きできないときに、消さずに並べて入れられる
- `-PwithX86=true`: `arm64-v8a` に加えて `x86_64`（エミュレータ用）もビルドする
- `-PwithVulkan=true` / `-Pglslc=<path>`: Vulkan（GPU 推論）を組み込む

GPU（Vulkan）での推論は、ビルドはできるが実機（Galaxy S25 Edge、Adreno 830）では動かなかったので、設定画面には出していない（NDK にない Vulkan の C++ ヘッダと SPIR-V のヘッダが要る。`app/src/main/cpp/CMakeLists.txt` の先頭を参照）。
モデルの読み込みまでは通るが、zenz の配布モデル（Q5_K_M）に含まれる Q6_K の重みを計算するシェーダー（`mul_mat_vec_q6_k_f32_f32`）をドライバが作れず、最初の計算で落ちる。シェーダーのコンパイラを新しくしても、Vulkan の機能を個別に止めても変わらなかった。量子化を解いた f16 のモデルなら動く可能性はあるが、試していない（small が 74MB → 192MB になる）。

実機で CPU（と、Vulkan を組み込んだときは GPU）の速さを測るには
`adb shell am start --activity-clear-top -n <アプリID>/dev.jpkeyboard.settings.SettingsActivity --ez bench true`（結果は `adb logcat -s JpKbd.Bench`）。
S25 Edge の CPU では、文脈ありで候補出しの中央値 24〜26ms、確かめ直し 51〜57ms。
スレッド数（`--es bench_threads 2,4,6`）は 6 にしている（4〜6 の中で最も安定して速かった。発熱と電池への影響は測っていない）。S25 Edge では 8 が極端に遅く（候補出し 約450ms）、2 以下は 4 の約2倍。
4〜6 は本体の温まり具合による差（1.3〜1.5倍）のほうが大きく、6 が最も安定していた（確かめ直し 48〜53ms、4 は 50〜78ms）。

## 実機で入れる

```
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

アプリを開き「キーボードを有効にする」→「キーボードを切り替える」。

## Windows 版

`windows/` に TSF テキストサービス（`JpKeyboardTip.dll`）と変換サーバー（`JpKeyboardServer.exe`）、クロスプラットフォームの共通ロジック・単体テスト（`jpkbd_common_test` 126 項目・`jpkbd_live_test`）、Inno Setup インストーラーを置いている。ビルドと使い方は [windows/README.md](windows/README.md)。

## 入力欄の文脈ログ確認

文脈は「新しい入力欄が来たら必ずリセット」で作ってある。アプリごとの入力欄の切り替わり方は次のログで確かめられる（LINE での確認結果は下のメモを参照）。

```
adb logcat -s JpKbd.Context
```

トークや欄を切り替えるたびに `startInput ... restarting=false reset=true` が出れば想定どおり。同じ `fieldId` で `restarting=true` しか出ない場合は `InputContextTracker.shouldReset` を確認する。

## 辞書（任意）

azooKey の辞書（[azooKey_dictionary_storage](https://github.com/ensan-hcl/azooKey_dictionary_storage)、Apache-2.0）を1つのファイルにまとめて `models/` に置くと、確かめ直しのときに「辞書だけで変換した候補」も small に見せる。置かなければ辞書なしで動く。

```
git clone --depth 1 https://github.com/ensan-hcl/azooKey_dictionary_storage
python tools/pack_dictionary.py azooKey_dictionary_storage/Dictionary models/azookey-dict.jpdict
```

PC のテスト集ランナーでは `--dict models/azookey-dict.jpdict` を付ける（`--dict-only 1` で辞書だけの変換を測れる）。

英字入力の単語の予測には、AOSP LatinIME の英語の単語一覧（`dictionaries/en_US_wordlist.combined.gz`、Apache-2.0、約16万語・頻度付き）を使う。不適切な語を除いて `models/en-words.txt` にする（置かなければ辞書由来の英単語予測は出ない）。

```
curl -s "https://android.googlesource.com/platform/packages/inputmethods/LatinIME/+/refs/heads/main/dictionaries/en_US_wordlist.combined.gz?format=TEXT" | base64 -d > en_US_wordlist.combined.gz
python tools/pack_english_words.py en_US_wordlist.combined.gz models/en-words.txt
```

日本語の予測変換は撤去した（ライブ変換に一本化）。研究用の `tools/predict-train/` は残しているが、アプリでは使わない。
予測用のモデル（`zenz-word-small` / `zenz-v2.5-medium`）は `JpKeyboard-research-models/` に移し、APK には含めない。

## 変換の中核（C++）と周辺ツール

`core/` に置く。Android（JNI、`app/src/main/cpp`）、Windows 版（`windows/`）、PC の評価・テストツールで同じソースを使う。
モデルは `models/` に置く（git 管理外）。取得元は [docs/research-sumire.md](docs/research-sumire.md) の表のとおり（zenz-v3.2、Q5_K_M）。

テスト集（`testset/conversion.tsv`）を PC で回す（`JPCONV_BUILD_TOOLS=ON` で `jpconv_testset`・`jpconv_raw`・`jpconv_clause_rank`・`jpconv_score_server` の 4 ツールをビルドできる）：

```
cmake -S core -B core/build-pc -G "Visual Studio 17 2022" -A x64 -DJPCONV_BUILD_TOOLS=ON
cmake --build core/build-pc --config Release --target jpconv_testset
core/build-pc/Release/jpconv_testset.exe --gen models/zenz-v3.2-xsmall-Q5_K_M.gguf --score models/zenz-v3.2-small-Q5_K_M.gguf --refine 1
```

`--refine 1` がアプリと同じ流れ（xsmall の候補を small で確かめて直す）。付けなければ以前の「small で並べ直すだけ」になり、比べられる。
テスト集の列は「読み、期待する変換、左文脈、メモ、右文脈」（ランナー自体は 6 列目の登録語、7〜9 列目の `topic` / `style` / `preference` にも対応）。

実機での時間は `adb logcat -s JpKbd.Engine` に出る（入力の中身は出さない）。

その他のツール（`tools/`）：

- `tools/aozora-corpus/`: 青空文庫の読みつきコーパス作成・検証・人手レビュー画面（[README](tools/aozora-corpus/README.md)）
- `tools/conversion-eval/`: AJIMEE-Bench を使った zenz モデル比較（[README](tools/conversion-eval/README.md)）
- `tools/fonts/`: M+ FONTS の英字サブセット化（[README](tools/fonts/README.md)）
- `tools/icon/`: アプリアイコン生成スクリプト
- `tools/pack_symbol_tags.py`: Mozc 由来の絵文字・記号タグ生成
- `tools/predict-train/`: 予測変換モデル学習（研究用残置、[README](tools/predict-train/README.md)）

## 進み具合（フェーズ1）

- [x] 1. 調査
- [x] 2. 骨組み
- [x] 3. 変換の中核：xsmall の複数系列同時生成 → small での確かめ直し（下書きと食い違った位置から small が書き直す）→ 区切りを指定した変換（確定部分を文脈に渡して残りだけを変換）
- [~] 4. 候補バーと直し方（区切りの伸縮、直し方の流れ）：候補バー・ライブ変換・文節確定・自動確定・範囲伸縮・途中挿入まで実装済み。任意文節の再変換は未実装
- [x] 5. 打ち心地（フリック記号、フリック判定距離）：フリック編集・キー入れ替え・斜め許容・句読点連続短フリック・記号の範囲外許容距離・アンカーまで実装済み
- [~] 6. クリップボードの打ち込みと一時メモ欄：クリップボード打ち込み・履歴パネル・ツールバー Undo は実装済み。一時メモ欄は未実装
- [~] 7. 条件付きパスワード生成とセキュリティ要件：セキュリティ要件（バックアップ無効・Keystore 暗号化・シークレット欄抑止・非ログ化）は実装済み。条件付きパスワード生成は未実装

## 作りながら分かったこと（仕様の未決事項への回答）

- 投機的デコード：xsmall と small のトークナイザーは完全に同じ（6000語彙、文字単位）。使える
- zenz は v3.1 ではなく v3.2 を使う。xsmall・small ともあり、右文脈にも対応、ライセンス表記は Apache-2.0
- zenz は候補の終わりに EOS ではなく別の終端トークンを出す。採点ではこれを数えないと正しい順位にならない
- PC（Windows、CPU 8スレッド）での参考値：xsmall の生成 約15ms、small での採点 約25ms
- テスト集の失敗例：文脈「熱が下がらないので、」でも「今日歯医者に行く」になる（xsmall・small とも）
- LINE（2026-10-03、S25 Edge で確認）：メッセージ欄の `fieldId` はどのトークでも同じ。別のトークを開くと必ず
  `restarting=false` で来るので「新しく開かれたら必ずリセット」で相手の切り替えを検出できる。送信後は
  `restarting=true` で来るので、同じトークの中では文脈が続く。同じトークでキーボードを閉じて開き直したときもリセットされる
- 実機（S25 Edge）の時間：xsmall の生成 中央値26ms・最大41ms、small での採点 中央値33ms・最大43ms、
  モデルの読み込み xsmall 57ms・small 129ms
- 「は」のような1文字の助詞だけだと、zenz が終端を出さずに候補が0件になることがある（読みそのものは出る）
- small で並べ直すだけでは、xsmall が出した候補の中からしか選べない。azooKey の Zenzai と同じく、xsmall の候補を下書きにして
  small でまとめて確かめ、食い違った位置から書き直すようにした（`jpconv_refine`）。small が迷った位置からは別候補も作る。
  AJIMEE-Bench（200問、長い文）の1位正解率は 72.5% → 85.0%、候補のどこかに正解がある割合は 73% → 90.5%。
  Anthy コーパス（1745問、短い文、正解は1通りだけ）では 67.9% → 70.0%、候補内は 72.0% → 82.9%（Mac の CPU で測定）
- zenz は「文脈＋読み＋変換結果」の合計がおよそ240文字を超えると急に崩れる（240〜279文字で正解率19%、280文字以上で0%）。
  文脈200文字では読みが20文字程度でもこの長さに届くので、左右の文脈は azooKey と同じ40文字までにし、
  読みが長いときはさらに削る（`core/src/jpconv.cpp` の `to_conditions`）。短い入力でも、文脈200文字は40文字より3倍ほど遅い
- 辞書（azooKey の辞書を C++ で読む。`core/src/dict.cpp`）：辞書だけの変換は AJIMEE-Bench で1位 46.5%、azooKey 本体とは200問中177問で同じ結果。
  1問あたり約1ms（Mac）。確かめ直しに辞書の候補を3件足すと、1位は 170問のまま変わらず、候補のどこかに正解がある問題が 181 → 186問に増える。
  テスト集の「熱が下がらないので、」→「今日は医者に行く」も候補の2番目に出るようになった（1位は「今日歯医者に行く」のまま）
- 候補の並べ方に辞書の点数を足す（スコア融合。`jpconv_refine_params.dict_weight`）：small の確率が僅差のときに、辞書で見て自然な語の並びを上にする。
  重み 0.02〜0.2 のどれでも AJIMEE-Bench の1位正解が増え（171 → 173〜174問）、0.05〜0.1 では悪くなった問題がなかった。アプリは 0.05。
  長い文での確かめ直しの時間は約7%増える
- 打鍵間の計算の使い回し（`jpconv_model.kept_prompt`）：プロンプトの先頭が前回と同じなら流し直さない。
  文脈40文字がある状態で1語を1文字ずつ打ち終えるまでの合計は、候補出し 74 → 48ms、確かめ直し 206 → 100ms（Mac）。結果はほぼ変わらない
- ライブ変換では下書きを辞書にする（`ConversionEngine` の `DRAFT_FROM_DICTIONARY`）：ライブ変換は確かめ直した結果だけを表示するので、
  xsmall が打鍵のたびに書く下書き（枝分かれ4＋文脈なし）は、確かめ直しの下書きにしか使われていなかった。
  辞書の候補を下書きにすると、1位の正解は AJIMEE-Bench 172 → 172 / 200、Anthy 1230 → 1229 / 1745、短文 412 → 411 / 500 で、
  1回の変換（下書き＋確かめ直し）は 112 → 72ms、69 → 46ms、93 → 52ms（Mac、4スレッド）。xsmall の枝分かれを1にする案は
  その中間（84ms、54ms、57ms）だった。候補のどこかに正解がある割合は少し下がる（Anthy 1517 → 1500）
- 長い読みの打鍵間先行検証（`ConversionEngine.runChunk`）：12文字以上の読みでは、打鍵のすき間に末尾8文字より前を文節ごとに専用の別モデルハンドル（`chunkHandles`）で先に確かめ直すことで、文全体確かめ直しの KV キャッシュ再利用を壊さずに仮表示を先行更新する（文全体確かめ直しは最低 150ms 待つ）
- モデルと辞書は APK の中から直接読む（`jpconv_model_load_fd`・`jpconv_dict_load_fd`）：llama.cpp に、大きなファイルの途中に
  埋め込まれたモデルを読む入口（`llama_model_load_from_file_ptr`）がある。書き出しをやめたので、約120MB の二重保持と初回の書き出しがなくなる
- 打ち切ったあとも使い回す（`core/src/jpconv.cpp` の `decode`）：以前は、推論を打ち切るたびに計算結果を全部捨てていた。
  確かめ直しは打鍵の少しあとに始まるので、ふつうに打っていると次の打鍵で打ち切られやすく、使い回しが効かなかった。
  llama.cpp は打ち切られたぶんを自分で取り除くので、流し終えていた部分は残す。
  1文字ごとに確かめ直しを途中で打ち切り、最後の1文字だけ終える打ち方で、最後の確かめ直しは中央値 39 → 29ms（Mac、4スレッド）。
  打ち切りを差し込んだ82回の確かめ直しのうち、使い回しなしの結果と1位が違ったのは1回（「らいしゅ」で、点数の差 0.05 の2候補が入れ替わった。
  打ち切らない使い回しでも出る丸めの差と同じ種類）。実機の時間は未計測
- 単語の登録（`jpconv_dict_set_user_words`）：登録した語は辞書の変換に入り、テストした10語すべてが候補に出た。
  1位に出るのは加点（`user_word_bonus`）しだいで、0 で1語、2 で4語、5 で5語。加点を大きくすると、読みが同じ別の語を打ちたい場面で
  登録した語が出てしまう（文脈に合わない語を登録した62問で、加点 2 なら5問、3 なら10問、5 なら15問が誤りになる）。アプリは 2
- 数の変換（「にじゅうさん→23」）は専用の処理を入れていないが、zenz が出す。試した10個のうち8個が1位、残りも候補内。
  AJIMEE-Bench の「読みはかなで正解に数字がある」16問は11問が1位正解
- 打ち間違いの訂正（設定でオン・オフ）：アプリでは、隣のキーを押した打ち間違いだけを直す（`jpconv_dict_correct_reading_ex` に `use_kana_table=0`）。
  下の数字は、濁点などの付け忘れの表（`jpconv_dict_correct_reading`）で測ったもの。この表はかなを直接打つフリック入力用で、
  ローマ字入力では起きない打ち間違いなので、打ち間違いのない入力が 174 → 170問に減るぶんだけ損だった。表は中核に残してある
- 濁点などの付け忘れの表での訂正：辞書を引くときに、濁点・半濁点・小書きの付け忘れを直した読みも許す
  （表は azooKey と同じ）。直した読みのほうが辞書の点数でよければ、その読みでもう一度変換して候補に足す。
  差が大きければ1位に、小さければ2番目に出す。AJIMEE-Bench で、濁点などを1つ落とした入力の1位正解は 22 → 122問（候補内は 28 → 151問）、
  打ち間違いのない入力は 174 → 170問（候補内は 186問のまま）。必ず1位に出すと前者は140問まで増えるが、後者が162問に下がる。
  azooKey の辞書変換（常に訂正を混ぜる方式）では、打ち間違いのない入力が 88 → 75問に下がった
- zenz-v3.1-small（追加学習の土台の候補）を v3.2-small と比べた（`tools/conversion-eval/`）。左文脈ありの変換は同点（AJIMEE-Bench 172 / 200）、
  文脈なしは v3.1 が上（167 対 161）。v3.1 は右文脈を学習しておらず、渡すと 142問に落ちる。文節の候補の並べ直しは v3.1 が3〜6ポイント低い
- 左文脈は効く。AJIMEE-Bench の左文脈つき100問で、文脈を渡さないと small の正解が 83問 → 73問に減る。
  右文脈（途中に戻って打つとき）も少し効く（200問で 170 → 173問）
- azooKey がユーザ辞書の語に使っている「辞書:語(よみ)」という条件の書き方は、zenz-v3.2 では周りの変換を崩す
  （azooKey 本体で正解率 86.0% → 72.5%）。単語を覚えさせる機能を作るときは、この書き方を使わない
