package dev.jpkeyboard.settings

import android.content.Context
import dev.jpkeyboard.agent.ExternalAppSettings
import dev.jpkeyboard.engine.Drafter
import dev.jpkeyboard.engine.EngineConfig
import dev.jpkeyboard.engine.ZenzModel
import dev.jpkeyboard.keyboard.FlickMap
import dev.jpkeyboard.keyboard.ToolbarButton

/**
 * 設定値。設定画面（res/xml/preferences.xml）と同じキー・同じ初期値を使う。
 * 初期値のうち仕様で「作りながら決める」になっているものは仮の値。
 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    // ---- 見た目と大きさ ----

    /** 1段の高さ（dp、縦向き）。数字の列の分だけ縦に伸びるので調整できるようにする */
    val keyHeightDp: Int get() = sp.getInt(KEY_HEIGHT, 52)

    /** 1段の高さ（dp、横向き） */
    val keyHeightLandscapeDp: Int get() = sp.getInt(KEY_HEIGHT_LANDSCAPE, 40)

    /** キーの文字の大きさ（%） */
    val keyTextScalePercent: Int get() = sp.getInt(KEY_TEXT_SCALE, 100)

    /** 候補バーの高さ（dp） */
    val candidateHeightDp: Int get() = sp.getInt(CANDIDATE_HEIGHT, 42)

    /** キーの上に吹き出しを出す */
    val keyPreview: Boolean get() = sp.getBoolean(KEY_PREVIEW, true)

    // ---- 打鍵の反応 ----

    val vibrate: Boolean get() = sp.getBoolean(VIBRATE, true)
    val sound: Boolean get() = sp.getBoolean(SOUND, false)

    // ---- 入力 ----

    /** 数字を全角で入れる。初期値は「常に半角」 */
    val fullWidthDigits: Boolean get() = sp.getBoolean(FULL_WIDTH_DIGITS, false)

    /** かな入力中の空白を全角にする */
    val fullWidthSpace: Boolean get() = sp.getBoolean(FULL_WIDTH_SPACE, false)

    /** 英字入力で文の始めを自動で大文字にする */
    val autoCaps: Boolean get() = sp.getBoolean(AUTO_CAPS, true)

    /** 空白キーを左右になぞってカーソルを動かす */
    val spaceCursor: Boolean get() = sp.getBoolean(SPACE_CURSOR, true)

    /** 候補バーに出すツールバーのボタン（入力中でないとき） */
    val toolbarButtons: List<ToolbarButton>
        get() {
            val set = sp.getStringSet(TOOLBAR_BUTTONS, null) ?: return ToolbarButton.DEFAULT
            // 前の初期値のまま保存されていれば、新しい初期値（エージェントを足したもの）を使う
            if (set in OLD_TOOLBAR_DEFAULTS) return ToolbarButton.DEFAULT
            return ToolbarButton.entries.filter { it.name in set }
        }

    // ---- フリック ----

    /** フリックと判定する距離（dp） */
    val flickThresholdDp: Int
        // 前の初期値（28）のまま保存されていれば、新しい初期値を使う
        get() = sp.getInt(FLICK_THRESHOLD, DEFAULT_FLICK_THRESHOLD_DP).let { if (it == 28) DEFAULT_FLICK_THRESHOLD_DP else it }

    /** 触れてからフリックを受け付けるまでの時間（ms） */
    val flickMinDurationMs: Int
        // 前の初期値（120）のまま保存されていれば、新しい初期値を使う
        get() = sp.getInt(FLICK_MIN_DURATION, DEFAULT_FLICK_MIN_DURATION_MS).let { if (it == 120) DEFAULT_FLICK_MIN_DURATION_MS else it }

    /** フリックの割り当て（[FlickMap] の書式） */
    var flickMapText: String
        // 以前の初期値のまま保存されていれば、新しい初期値として返す
        get() = FlickMap.load(sp.getString(FLICK_MAP, null)).serialize()
        set(v) = sp.edit().putString(FLICK_MAP, v).apply()

    private var flickMapSaved: String? = null
    private var flickMapCache: FlickMap? = null

    /** フリックの割り当て。キーボードを出すたびに読むので、保存された文字列が変わったときだけ読み直す */
    val flickMap: FlickMap
        get() {
            val saved = sp.getString(FLICK_MAP, null)
            flickMapCache?.takeIf { saved == flickMapSaved }?.let { return it }
            return FlickMap.load(saved).also {
                flickMapCache = it
                flickMapSaved = saved
            }
        }

    // ---- 変換 ----

    /** 変換の構成（下書き・確かめ直し・書き直しの割り当て）。「自分で選ぶ」なら個別の設定から組み立てる */
    val engineConfig: EngineConfig
        get() {
            migrateEngineConfig()
            val preset = runCatching { EngineConfig.Preset.valueOf(sp.getString(ENGINE_CONFIG, null)!!) }
                .getOrDefault(EngineConfig.Preset.XSMALL_SMALL)
            preset.config?.let { return it }
            val drafter = runCatching { Drafter.valueOf(sp.getString(ENGINE_DRAFTER, null)!!) }.getOrDefault(Drafter.XSMALL)
            val verifier = when (sp.getString(ENGINE_VERIFIER, null)) {
                NONE -> null
                ZenzModel.XSMALL.name -> ZenzModel.XSMALL
                else -> ZenzModel.SMALL
            }
            val rewriter = if (sp.getString(ENGINE_REWRITER, null) == SELF) verifier ?: ZenzModel.XSMALL else ZenzModel.XSMALL
            return EngineConfig(drafter, verifier, rewriter)
        }

    /** 前の版の「small単体」「xsmall単体」は、同じ組み合わせの「自分で選ぶ」に置き換える */
    private fun migrateEngineConfig() {
        val single = when (sp.getString(ENGINE_CONFIG, null)) {
            "SMALL_ONLY" -> Drafter.SMALL
            "XSMALL_ONLY" -> Drafter.XSMALL
            else -> return
        }
        sp.edit()
            .putString(ENGINE_CONFIG, EngineConfig.Preset.CUSTOM.name)
            .putString(ENGINE_DRAFTER, single.name)
            .putString(ENGINE_VERIFIER, NONE)
            .apply()
    }

    /** 辞書だけで変換した候補も確かめ直しに足すか */
    val useDictionary: Boolean get() = sp.getBoolean(USE_DICTIONARY, true)

    /** 英字入力で、打ちかけの英単語の続きを候補バーに出すか */
    val englishPrediction: Boolean get() = sp.getBoolean(ENGLISH_PREDICTION, true)

    // ---- 外部アプリ ----

    /** 翻訳を開く方法（選択・Google 翻訳・URL） */
    var externalTranslateMode: String
        get() = sp.getString(EXTERNAL_TRANSLATE_MODE, ExternalAppSettings.TRANSLATE_CHOOSER)
            ?: ExternalAppSettings.TRANSLATE_CHOOSER
        set(v) = sp.edit().putString(EXTERNAL_TRANSLATE_MODE, v).apply()

    /** 翻訳のURL。{text} に選択テキストが入る */
    var externalTranslateUrl: String
        get() = sp.getString(EXTERNAL_TRANSLATE_URL, DEFAULT_EXTERNAL_TRANSLATE_URL) ?: DEFAULT_EXTERNAL_TRANSLATE_URL
        set(v) = sp.edit().putString(EXTERNAL_TRANSLATE_URL, v).apply()

    /** 地図を開く方法（端末のアプリ・URI） */
    var externalMapMode: String
        get() = sp.getString(EXTERNAL_MAP_MODE, ExternalAppSettings.MAP_SYSTEM) ?: ExternalAppSettings.MAP_SYSTEM
        set(v) = sp.edit().putString(EXTERNAL_MAP_MODE, v).apply()

    /** 地図のURI。{query} に選択テキストが入る */
    var externalMapUri: String
        get() = sp.getString(EXTERNAL_MAP_URI, DEFAULT_EXTERNAL_MAP_URI) ?: DEFAULT_EXTERNAL_MAP_URI
        set(v) = sp.edit().putString(EXTERNAL_MAP_URI, v).apply()

    /** 検索を開く方法（端末の検索・URL） */
    var externalSearchMode: String
        get() = sp.getString(EXTERNAL_SEARCH_MODE, ExternalAppSettings.SEARCH_SYSTEM)
            ?: ExternalAppSettings.SEARCH_SYSTEM
        set(v) = sp.edit().putString(EXTERNAL_SEARCH_MODE, v).apply()

    /** 検索のURL。{query} に選択テキストが入る */
    var externalSearchUrl: String
        get() = sp.getString(EXTERNAL_SEARCH_URL, DEFAULT_EXTERNAL_SEARCH_URL) ?: DEFAULT_EXTERNAL_SEARCH_URL
        set(v) = sp.edit().putString(EXTERNAL_SEARCH_URL, v).apply()

    // ---- エージェント ----

    /** 端末内の LFM3 を使う */
    val agentEnabled: Boolean get() = sp.getBoolean(AGENT_ENABLED, true)

    /** キーボードを閉じても LFM3 を読み込んだままにする。オフなら閉じてしばらくたったら止める */
    val agentResident: Boolean get() = sp.getBoolean(AGENT_RESIDENT, false)

    /** 入力中の読みをその場で漢字かな交じり文にする */
    val liveConversion: Boolean get() = sp.getBoolean(LIVE_CONVERSION, true)

    /** 打ち間違い（濁点・半濁点・小書きの付け忘れ）を直した候補も出すか */
    val typoCorrection: Boolean get() = sp.getBoolean(TYPO_CORRECTION, true)

    /**
     * 登録した語。設定画面では1行に「よみ 語」（空白かタブで区切る）で書く。読みはひらがな
     */
    val userWords: List<Pair<String, String>>
        get() = sp.getString(USER_WORDS, "").orEmpty().lineSequence().mapNotNull { line ->
            val parts = line.trim().split(Regex("[\\s\u3000]+"), limit = 2)
            if (parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) parts[0] to parts[1] else null
        }.toList()

    /** 並べ直しを始めるまでの待ち時間（仮に100ms。未決事項） */
    val rerankDelayMs: Int get() = sp.getInt(RERANK_DELAY, 100)

    /** 候補を表示してから、並べ直しで入れ替えてよくなるまでの時間（仮。未決事項） */
    val candidateHoldMs: Int get() = sp.getInt(CANDIDATE_HOLD, 300)

    /** ブラウザ以外に文脈を使わないアプリ */
    var extraContextExcludedPackages: Set<String>
        get() = sp.getStringSet(CONTEXT_EXCLUDED, emptySet())!!
        set(v) = sp.edit().putStringSet(CONTEXT_EXCLUDED, v).apply()

    /** 最近使った絵文字・記号（新しい順） */
    var recentSymbols: List<String>
        get() = sp.getString(RECENT_SYMBOLS, null)?.split('\n')?.filter { it.isNotEmpty() } ?: emptyList()
        set(v) = sp.edit().putString(RECENT_SYMBOLS, v.joinToString("\n")).apply()

    /** 設定を初期化する。登録した単語と最近使った記号は残す */
    fun resetSettings() {
        val words = sp.getString(USER_WORDS, null)
        val recent = sp.getString(RECENT_SYMBOLS, null)
        sp.edit().clear().apply()
        sp.edit().apply {
            if (words != null) putString(USER_WORDS, words)
            if (recent != null) putString(RECENT_SYMBOLS, recent)
        }.apply()
    }

    /** 使った絵文字・記号を「最近」の先頭に入れる */
    fun addRecentSymbol(s: String) {
        recentSymbols = (listOf(s) + recentSymbols.filter { it != s }).take(MAX_RECENT_SYMBOLS)
    }

    companion object {
        const val NAME = "settings"
        const val MAX_RECENT_SYMBOLS = 40
        const val DEFAULT_FLICK_THRESHOLD_DP = 24
        const val DEFAULT_FLICK_MIN_DURATION_MS = 70
        private val OLD_TOOLBAR_DEFAULT = setOf("CURSOR_LEFT", "CURSOR_RIGHT", "TYPE_CLIPBOARD", "SETTINGS", "HIDE")
        private val OLD_TOOLBAR_DEFAULTS = setOf(
            OLD_TOOLBAR_DEFAULT,
            setOf("SYMBOLS") + OLD_TOOLBAR_DEFAULT,
        )
        const val RECENT_SYMBOLS = "recent_symbols"

        const val KEY_HEIGHT = "key_height_dp"
        const val KEY_HEIGHT_LANDSCAPE = "key_height_landscape_dp"
        const val KEY_TEXT_SCALE = "key_text_scale"
        const val CANDIDATE_HEIGHT = "candidate_height_dp"
        const val KEY_PREVIEW = "key_preview"
        const val VIBRATE = "vibrate"
        const val SOUND = "sound"
        const val FULL_WIDTH_DIGITS = "full_width_digits"
        const val FULL_WIDTH_SPACE = "full_width_space"
        const val AUTO_CAPS = "auto_caps"
        const val SPACE_CURSOR = "space_cursor"
        const val TOOLBAR_BUTTONS = "toolbar_buttons"
        const val FLICK_THRESHOLD = "flick_threshold_dp"
        const val FLICK_MIN_DURATION = "flick_min_duration_ms"
        const val FLICK_MAP = "flick_map"
        const val ENGINE_CONFIG = "engine_config"
        const val ENGINE_DRAFTER = "engine_drafter"
        const val ENGINE_VERIFIER = "engine_verifier"
        const val ENGINE_REWRITER = "engine_rewriter"
        /** engine_verifier の「確かめ直さない」 */
        const val NONE = "NONE"
        /** engine_rewriter の「確かめ直すモデル自身」 */
        const val SELF = "SELF"
        const val USE_DICTIONARY = "use_dictionary"
        const val USER_WORDS = "user_words"
        const val TYPO_CORRECTION = "typo_correction"
        const val LIVE_CONVERSION = "live_conversion"
        const val ENGLISH_PREDICTION = "english_prediction"
        const val AGENT_ENABLED = "agent_enabled"
        const val AGENT_RESIDENT = "agent_resident"
        const val RERANK_DELAY = "rerank_delay_ms"
        const val CANDIDATE_HOLD = "candidate_hold_ms"
        const val CONTEXT_EXCLUDED = "context_excluded_packages"
        const val EXTERNAL_TRANSLATE_MODE = "external_translate_mode"
        const val EXTERNAL_TRANSLATE_URL = "external_translate_url"
        const val EXTERNAL_MAP_MODE = "external_map_mode"
        const val EXTERNAL_MAP_URI = "external_map_uri"
        const val EXTERNAL_SEARCH_MODE = "external_search_mode"
        const val EXTERNAL_SEARCH_URL = "external_search_url"
        const val DEFAULT_EXTERNAL_TRANSLATE_URL = "https://translate.google.com/?text={text}"
        const val DEFAULT_EXTERNAL_MAP_URI = "geo:0,0?q={query}"
        const val DEFAULT_EXTERNAL_SEARCH_URL = "https://www.google.com/search?q={query}"
    }
}
