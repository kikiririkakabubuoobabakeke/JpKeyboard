package dev.jpkeyboard.engine

/** zenz のモデル。ファイルは assets に同梱する。 */
enum class ZenzModel(val assetName: String) {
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

/** 同梱 Looped Transformer v3.2 MatQuant モデル（設定画面で 76M 精度重視 / 25M 速さ重視を切替可能） */
enum class LoopModel(val assetName: String) {
    M76("kkc_loop_76m_v32_matquant.kkcl"),
    M25("kkc_loop_25m_v32_matquant.kkcl"),
}

/**
 * 変換の流れの組み合わせ。
 *
 * @param drafter 打つたびにすぐ出す候補を作るもの。確かめ直すときは、これが下書きになる
 * @param verifier 指が止まったら確かめ直すモデル。null なら確かめ直さず、下書きをそのまま出す
 * @param rewriter 下書きと確かめ直しが食い違ったとき、その位置からの続きを書くモデル。
 *   verifier と同じなら検証役が自分で書く（xsmall を読み込まずに済む）
 */
data class EngineConfig(
    val drafter: Drafter,
    val verifier: ZenzModel?,
    val rewriter: ZenzModel,
    /** true のときは zenz GGUF の代わりに同梱の Looped Transformer v3.2 MatQuant (.kkcl) を使う */
    val useLoopModel: Boolean = false,
    /** [useLoopModel] == true のときに使用する Looped モデル（76M 高精度 / 25M 高速） */
    val loopModel: LoopModel = LoopModel.M76,
) {

    /** 読み込む zenz GGUF モデル（Looped KKC モード時は不要） */
    val models: Set<ZenzModel>
        get() = if (useLoopModel) emptySet() else setOfNotNull(drafter.model, verifier, rewriter.takeIf { verifier != null })

    /** 設定画面の「変換の構成」で選べる組み合わせ。値は preferences.xml の engine_config と同じ */
    enum class Preset(val config: EngineConfig?) {
        /** Looped Transformer 76M v3.2 MatQuant（左文脈強化＋Counter-<hyp>＋辞書協調・93.3MiB、精度重視） */
        LOOP_MATQUANT(LOOP_DEFAULT),
        /** Looped Transformer 25M v3.2 MatQuant（左文脈強化＋Counter-<hyp>＋辞書協調・29.7MiB、速さ重視） */
        LOOP_MATQUANT_25M(LOOP_25M),
        /** xsmall が下書きを書き、small が確かめ直す。最初に出る候補の質が高い */
        XSMALL_SMALL(ZENZ_DEFAULT),
        /** 辞書が下書き、食い違ったら xsmall が書き直し、small が確かめ直す。確かめ直しまでの合計が最も速い（「速さ重視」） */
        DICT_SMALL(EngineConfig(Drafter.DICTIONARY, ZenzModel.SMALL, ZenzModel.XSMALL)),
        /** 辞書が下書き、small が確かめ直して自分で書き直す。xsmall を読み込まないのでメモリが少なくて済む（「メモリ節約」） */
        DICT_SMALL_LITE(EngineConfig(Drafter.DICTIONARY, ZenzModel.SMALL, ZenzModel.SMALL)),
        /** 下書き・確かめ直し・書き直しを個別に選ぶ */
        CUSTOM(null),
    }

    companion object {
        // Preset から参照するので、Preset を使わずに作る（Preset から先に読み込まれると、循環して null になる）
        val LOOP_DEFAULT = EngineConfig(Drafter.DICTIONARY, null, ZenzModel.XSMALL, useLoopModel = true, loopModel = LoopModel.M76)
        val LOOP_25M = EngineConfig(Drafter.DICTIONARY, null, ZenzModel.XSMALL, useLoopModel = true, loopModel = LoopModel.M25)
        val ZENZ_DEFAULT = EngineConfig(Drafter.XSMALL, ZenzModel.SMALL, ZenzModel.XSMALL)
        val DEFAULT = LOOP_DEFAULT
    }
}
