package dev.jpkeyboard.engine

/**
 * zenz のモデル。ファイルは assets に同梱する。
 * kvF32：KV キャッシュを f32 にして読み込む（f16 だと計算が壊れるモデル）。nCtx：文脈長（0 なら既定）
 */
enum class ZenzModel(val assetName: String, val kvF32: Boolean = false, val nCtx: Int = 0) {
    XSMALL("zenz-v3.2-xsmall-Q5_K_M.gguf"),
    SMALL("zenz-v3.2-small-Q5_K_M.gguf"),
}

/** 打つたびにすぐ出す候補（下書き）を、何で作るか */
enum class Drafter(val model: ZenzModel?) {
    XSMALL(ZenzModel.XSMALL),
    SMALL(ZenzModel.SMALL),
    /** azooKey の辞書。1ms ほどで出るが、1位の質は xsmall より低い */
    DICTIONARY(null),
}

/**
 * 変換の流れの組み合わせ。
 *
 * @param drafter 打つたびにすぐ出す候補を作るもの。確かめ直すときは、これが下書きになる
 * @param verifier 指が止まったら確かめ直すモデル。null なら確かめ直さず、下書きをそのまま出す
 * @param rewriter 下書きと確かめ直しが食い違ったとき、その位置からの続きを書くモデル。
 *   verifier と同じなら検証役が自分で書く（xsmall を読み込まずに済む）
 */
data class EngineConfig(val drafter: Drafter, val verifier: ZenzModel?, val rewriter: ZenzModel) {

    /** 読み込むモデル */
    val models: Set<ZenzModel>
        get() = setOfNotNull(drafter.model, verifier, rewriter.takeIf { verifier != null })

    /** 設定画面の「変換の構成」で選べる組み合わせ。値は preferences.xml の engine_config と同じ */
    enum class Preset(val config: EngineConfig?) {
        /** xsmall が下書きを書き、small が確かめ直す。最初に出る候補の質が高い */
        XSMALL_SMALL(DEFAULT),
        /** 辞書が下書き、食い違ったら xsmall が書き直し、small が確かめ直す。確かめ直しまでの合計が最も速い */
        DICT_SMALL(EngineConfig(Drafter.DICTIONARY, ZenzModel.SMALL, ZenzModel.XSMALL)),
        /** 辞書が下書き、small が確かめ直して自分で書き直す。xsmall を読み込まないので軽い */
        DICT_SMALL_LITE(EngineConfig(Drafter.DICTIONARY, ZenzModel.SMALL, ZenzModel.SMALL)),
        /** 下書き・確かめ直し・書き直しを個別に選ぶ */
        CUSTOM(null),
    }

    companion object {
        // Preset から参照するので、Preset を使わずに作る（Preset から先に読み込まれると、循環して null になる）
        val DEFAULT = EngineConfig(Drafter.XSMALL, ZenzModel.SMALL, ZenzModel.XSMALL)
    }
}
