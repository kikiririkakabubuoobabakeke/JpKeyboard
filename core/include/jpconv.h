/*
 * jpconv: zenz によるかな漢字変換の中核。
 *
 * Android（JNI）・Windows（TSF）・Mac（Swift）から同じ形で呼べるよう、外との境界は C の関数だけにする。
 * 文字列はすべて UTF-8。読みはひらがなで渡す（カタカナへの変換は中で行う）。
 *
 * 1つの jpconv_model は1つのモデルと推論用の状態を持つ。同じモデルへの呼び出しは中で直列化される。
 * jpconv_cancel だけはどのスレッドからでも即座に呼べ、走っている推論を打ち切る。
 */
#ifndef JPCONV_H
#define JPCONV_H

#ifdef __cplusplus
extern "C" {
#endif

typedef struct jpconv_model jpconv_model;

/* 戻り値 */
#define JPCONV_OK            0
#define JPCONV_ERR_INVALID  -1  /* 引数が不正、またはプロンプトが文脈長を超える */
#define JPCONV_ERR_DECODE   -2  /* 推論の失敗 */
#define JPCONV_CANCELLED    -3  /* jpconv_cancel で打ち切られた */
#define JPCONV_ERR_BUFFER   -4  /* 出力バッファが足りない */

typedef struct {
    int n_threads;   /* 0 以下なら 4 */
    int n_seq_max;   /* 同時に流す系列の上限。0 以下なら 16 */
    int n_ctx;       /* 全系列で共有する文脈長。0 以下なら 1024 */
    int n_gpu_layers; /* GPU に載せる層の数。0 なら CPU だけ。GPU の機能を組み込んでいないビルドでは無視される */
    /* zenz 用のトークナイザー上書きをしないなら 1。LFM3 など zenz 以外のモデルを読むときに使う */
    int disable_zenz_tokenizer;
} jpconv_model_params;

/* zenz-v3 のプロンプトに載せる条件。使わないものは NULL か空文字列 */
typedef struct {
    const char *profile;       /* アプリごとの短い説明など */
    const char *left_context;  /* いまの入力欄でこのキーボードが打った文字 */
    const char *right_context; /* v3.2 のみ */
    const char *topic;         /* v3 の話題条件。NULL か空なら使わない */
    const char *style;         /* v3 の文体条件 */
    const char *preference;    /* v3 の変換の好み */
} jpconv_conditions;

/* 候補を集めるときの指定 */
typedef struct {
    int n_branches;          /* 文脈ありの先頭候補から枝分かれさせる数（上位複数）。1 なら枝分かれなし。文脈長に収まらなければ自動で減らす */
    int include_no_context;  /* 文脈なしの系列も同時に流すか（文脈があるときだけ意味がある） */
    int max_tokens;          /* 1候補の最大トークン数（zenz は1文字1トークン程度） */
} jpconv_generate_params;

jpconv_model *jpconv_model_load(const char *gguf_path, const jpconv_model_params *params);
void jpconv_model_free(jpconv_model *model);

/*
 * 文脈は、いま書いている文の部分だけを使う（左は最後の句点・感嘆符・疑問符・改行より後ろ、右は最初のそれまで）。
 * 1 を渡すと、文の区切りで切らずに上限（40文字）まで使う。比べるときだけ使う。
 */
void jpconv_set_whole_context(int enabled);

/*
 * 前回の呼び出しとプロンプトの先頭が同じとき、その部分の計算結果を使い回すか（初期値は使い回す）。
 * 速くなるだけで、結果はほぼ変わらない（計算のまとめ方が変わるぶんの丸めの差は出る）。0 にするのは速さを比べるときだけ。
 */
void jpconv_model_set_reuse(jpconv_model *model, int enabled);

/* 走っている推論を打ち切る。次の呼び出しには影響しない */
void jpconv_cancel(jpconv_model *model);

/*
 * 候補を出す。結果は out に「候補\0候補\0…」の形で詰め、scores に各候補の対数確率の和を入れる。
 * 先頭はいつも「文脈ありで入力全体を変換した候補」（文脈なしなら入力全体の貪欲解）。重複は取り除く。
 * 戻り値：候補数（0 以上）またはエラー
 */
int jpconv_generate(jpconv_model *model,
                    const jpconv_conditions *cond,
                    const char *reading,
                    const jpconv_generate_params *params,
                    char *out, int out_size,
                    float *scores, int max_candidates);

/*
 * zenz のプロンプトを使わず、渡したプロンプトをそのまま流して貪欲法で続きを書く。
 * LFM3 などの汎用モデル用。out に UTF-8 の生成結果を入れてバイト数を返す（失敗は負の値）。
 */
int jpconv_generate_raw(jpconv_model *model,
                        const char *prompt,
                        int max_tokens,
                        char *out, int out_size);

/*
 * 候補を採点する。scores[i] に candidates[i] の対数確率の和（終端まで含む）を入れる。
 * 候補は1回の推論でまとめて流す。
 */
int jpconv_score(jpconv_model *model,
                 const jpconv_conditions *cond,
                 const char *reading,
                 const char *const *candidates, int n_candidates,
                 float *scores);

/*
 * 予測変換のために、打ちかけの読みの続きを予想する。zenz は読みの続きも覚えているので、それを最大 max_chars 文字書かせる。
 * out に続きの読み（カタカナ）を入れ、その文字数を返す（予想できなければ 0）。
 * 予想した読みは、jpconv_dict_word_end で語の終わりまでに区切ってから、読みの後ろにつないで変換する
 */
int jpconv_predict_reading(jpconv_model *model,
                           const jpconv_conditions *cond,
                           const char *reading,
                           int max_chars,
                           char *out, int out_size);

/*
 * jpconv_predict_reading と同じだが、続きの書き出しを first_options（かな、ひらがなでもカタカナでもよい）のどれかに限る。
 * 打ちかけのローマ字（「りょうr」の r）があるとき、入りうるかな（ら・り・る・れ・ろ・りゃ…・っ）を渡すと、
 * その中から最も確率の高いもので書き出す（「料理」の「リ」）。out の続きには書き出しの部分も含む。
 * confidence を渡すと（max_chars 個ぶん）、続きの各文字を選んだときの確率が入る。語の中では高く、語の切れ目の直後で下がるので、
 * jpconv_dict_word_end_at で予測をどこで区切るかの手がかりにする
 */
int jpconv_predict_reading_from(jpconv_model *model,
                                const jpconv_conditions *cond,
                                const char *reading,
                                const char *const *first_options, int n_options,
                                int max_chars,
                                char *out, int out_size,
                                float *confidence);

/*
 * 予測変換用（語の残りを書くように学習したモデルで使う）。打ちかけの読みの続きを、1文字目で枝分かれさせて
 * それぞれ語の終わり（モデルが終端を出す所）まで書き、確率の高い順に最大 n_words 個返す（「ハイ」→「ケイ」「ゴ」）。
 * out は「続き\0続き\0…」（カタカナ）、scores はそれぞれの対数確率（語の終わりまで含む）。
 * end_prob には、打った読みのままで語が終わる確率が入る（高ければ、もう語を打ち終えている）。
 * first_options は jpconv_predict_reading_from と同じ（打ちかけのローマ字から入りうるかな）。戻り値は語の数
 */
int jpconv_predict_words(jpconv_model *model,
                         const jpconv_conditions *cond,
                         const char *reading,
                         const char *const *first_options, int n_options,
                         int n_words, int max_chars,
                         char *out, int out_size,
                         float *scores, float *end_prob);

/* 下書きを検証して直すときの指定 */
typedef struct {
    int max_tokens;       /* 1候補の最大トークン数 */
    int max_rounds;       /* 下書きを書き直す回数の上限。超えたら残りは検証役だけで書く。0 以下なら 8 */
    int n_alternatives;   /* 検証役が迷った位置から作る別候補の数。系列数と文脈長に収まらなければ自動で減らす */
    float alt_min_ratio;  /* 1位の文字に対する確率の比がこれ以上の文字を別候補にする。0 以下なら 0.25 */
    /* ここから下は辞書を使うときだけ。使わなければ 0 のままでよい */
    struct jpconv_dict *dict;  /* 候補を並べるときに辞書の点数も使う */
    float dict_weight;         /* 辞書の点数の重み。検証役の対数確率に「重み×（辞書の点数－候補の中で最高の辞書の点数）」を足す */
    float user_word_bonus;     /* 利用者が登録した語を含む候補に足す点 */
    /*
     * 1 なら drafts は下書きにだけ使い、候補には入れない（採点もしない）。
     * 予測変換で、すでにある変換結果を下書きにして、伸ばした読みを速く変換するときに使う
     */
    int drafts_as_hint_only;
} jpconv_refine_params;

/*
 * 下書きを検証役で確かめ、食い違った位置から書き直す（azooKey の Zenzai と同じ流れ。下書きは辞書ではなく drafter が書く）。
 * 候補は次の3種類で、検証役の対数確率（辞書を渡したときは辞書の点数も足したもの）の高い順に並べる。
 *   - 検証役が1文字ずつ自分で書いた場合と同じ文字列（下書きと合っている間は、まとめて確かめるだけで済む）
 *   - 検証役が迷った位置で別の文字を選び、続きを書いた候補
 *   - drafts（すでにある候補）
 *
 * drafter：下書きを書くモデル。NULL か verifier と同じなら、検証役が自分で書く。
 * drafts：すでにある候補（jpconv_generate の結果など）。drafts[0] を最初の下書きに使う。なければ NULL と 0。
 * out・scores・戻り値は jpconv_generate と同じ形。scores は検証役の対数確率の和（終端まで含む）。
 */
int jpconv_refine(jpconv_model *drafter, jpconv_model *verifier,
                  const jpconv_conditions *cond,
                  const char *reading,
                  const char *const *drafts, int n_drafts,
                  const jpconv_refine_params *params,
                  char *out, int out_size,
                  float *scores, int max_candidates);

/*
 * 辞書だけの変換（azooKey の辞書。tools/pack_dictionary.py でまとめたファイルを読む）。
 * zenz が知らない固有名詞や専門用語を候補に入れるために使う。結果は jpconv_refine の drafts に渡して、検証役に選ばせる。
 */
typedef struct jpconv_dict jpconv_dict;

/* path が NULL か空なら、空の辞書を作る（登録した語だけを使う） */
jpconv_dict *jpconv_dict_load(const char *path);
void jpconv_dict_free(jpconv_dict *dict);

/*
 * 利用者が登録した語を入れ替える（前に入れたものは消える）。読みはひらがな。戻り値は入った語の数。
 * 登録した語は辞書の変換に使われ、jpconv_refine_params.user_word_bonus で候補の上位に出やすくできる。
 */
int jpconv_dict_set_user_words(jpconv_dict *dict, const char *const *readings, const char *const *words, int n);

/*
 * 打ち間違い（濁点・半濁点・小書きの付け忘れ）を直した読みを求める。
 * 直した読みのほうが、打ったままの読みより辞書の点数がよいとき、out に直した読み（カタカナ）を入れて 1 を返す。
 * margin には点数の差（直す根拠の強さ）が入る。直す必要がなければ 0 を返す。
 * 直した読みは、もう一度 jpconv_dict_convert や jpconv_refine に渡して変換する。
 */
int jpconv_dict_correct_reading(jpconv_dict *dict, const char *reading, char *out, int out_size, float *margin);

/*
 * 読み全体を辞書で変換する。out・戻り値は jpconv_generate と同じ形で、辞書の点数の高い順。
 * scores は辞書の点数（語の出やすさと品詞のつながりやすさの対数の和）で、モデルの対数確率とは比べられない。
 */
int jpconv_dict_convert(jpconv_dict *dict, const char *reading,
                        char *out, int out_size, float *scores, int max_candidates);

/*
 * 予測変換で、どこまでを1つの予測として出すかを決める。reading を辞書で区切り、
 * from 文字目（打ち終えた位置）を含む語の終わりの位置（文字数）を返す。打った読みですでに語が完結しているなら from。
 * 例：「キョウハイイテンキデスネ」と from=8（テンまで）なら 9（テンキまで）。「ハイケイニハ」と 3 なら 4（背景まで）。
 *     「テンキガヨクテ」と 3 なら 3（天気で完結。語までの予測は出さない）
 */
int jpconv_dict_word_end(jpconv_dict *dict, const char *reading, int from);

/*
 * jpconv_dict_word_end と同じだが、cuts（語の切れ目らしい位置。zenz が次の文字を決めかねた位置）も使う。
 * cut_confidence[i] は、その位置の次の文字を zenz が選んだときの確率（jpconv_predict_reading_from の confidence）。
 * 辞書で決めた終わりより手前に、辞書で見ても区切って不自然でない cuts があれば、そこで止める
 * （確率が低いほど、辞書の点数の悪化を広く許す）。from と同じ位置が選ばれたら from を返す（打った読みで語が完結している）
 */
int jpconv_dict_word_end_at(jpconv_dict *dict, const char *reading, int from,
                            const int *cuts, const float *cut_confidence, int n_cuts);

/*
 * reading を辞書で区切ったとき、最後の文節の手前の切れ目の位置（文字数）。切れ目がなければ 0。
 * 予測した読みが文字数の上限で途中で切れたとき、最後の不完全な文節を落とすのに使う
 */
int jpconv_dict_last_clause_end(jpconv_dict *dict, const char *reading);

/*
 * 先頭から数えて最初の文節の終わり（読みの文字数）。文節の切れ目がなければ 0。
 * ライブ変換で「最初の文節だけ候補にして、確定したら残りを続ける」ために使う。
 */
int jpconv_dict_first_clause_end(jpconv_dict *dict, const char *reading);

#ifdef __cplusplus
}
#endif

#endif /* JPCONV_H */
