package dev.jpkeyboard.settings

import android.content.Context
import android.content.SharedPreferences
import dev.jpkeyboard.agent.ExternalAppSettings
import dev.jpkeyboard.engine.Drafter
import dev.jpkeyboard.engine.EngineConfig
import dev.jpkeyboard.engine.ZenzModel
import dev.jpkeyboard.keyboard.FlickMap
import dev.jpkeyboard.keyboard.ToolbarButton
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 設定値。設定画面（res/xml/preferences.xml）と同じキー・同じ初期値を使う。
 * 初期値のうち仕様で「作りながら決める」になっているものは仮の値。
 */
class Prefs internal constructor(
    private val sp: SharedPreferences,
    storeDir: File,
) {
    constructor(context: Context) : this(
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE),
        resolveStoreDir(context),
    )

    private val store: LargeDataStore = storeFor(storeDir)

    // ---- 見た目と大きさ ----

    /** 1段の高さ（dp、縦向き）。数字の列の分だけ縦に伸びるので調整できるようにする */
    var keyHeightDp: Int
        get() = sp.getInt(KEY_HEIGHT, 52)
        set(v) = sp.edit().putInt(KEY_HEIGHT, v).apply()

    /** 1段の高さ（dp、横向き） */
    var keyHeightLandscapeDp: Int
        get() = sp.getInt(KEY_HEIGHT_LANDSCAPE, 40)
        set(v) = sp.edit().putInt(KEY_HEIGHT_LANDSCAPE, v).apply()

    /**
     * キーの文字の大きさ（%）。100% は以前の 70%（[TEXT_SCALE_BASE]）。
     * 以前の値（key_text_scale）があれば、今の単位に直して使う
     */
    var keyTextScalePercent: Int
        get() = rescaledPercent(KEY_TEXT_SCALE_V2, KEY_TEXT_SCALE)
        set(v) = sp.edit().putInt(KEY_TEXT_SCALE_V2, v).apply()

    /** キーボードの英字の字の種類 */
    var keyboardFontLatin: dev.jpkeyboard.keyboard.KeyboardFont
        get() = dev.jpkeyboard.keyboard.KeyboardFont.of(sp.getString(KEYBOARD_FONT_LATIN, null), dev.jpkeyboard.keyboard.KeyboardFont.DEFAULT_LATIN)
        set(v) = sp.edit().putString(KEYBOARD_FONT_LATIN, v.name).apply()

    /** キーボードの日本語（かな・漢字）の字の種類 */
    var keyboardFontJapanese: dev.jpkeyboard.keyboard.KeyboardFont
        get() = dev.jpkeyboard.keyboard.KeyboardFont.of(sp.getString(KEYBOARD_FONT_JAPANESE, null), dev.jpkeyboard.keyboard.KeyboardFont.DEFAULT_JAPANESE)
        set(v) = sp.edit().putString(KEYBOARD_FONT_JAPANESE, v.name).apply()

    /**
     * 候補の文字の大きさ（%。候補バーの高さから決めた大きさに掛ける）。100% は以前の 70%（[TEXT_SCALE_BASE]）。
     * 以前の値（candidate_text_scale）があれば、今の単位に直して使う
     */
    var candidateTextScalePercent: Int
        get() = rescaledPercent(CANDIDATE_TEXT_SCALE_V2, CANDIDATE_TEXT_SCALE)
        set(v) = sp.edit().putInt(CANDIDATE_TEXT_SCALE_V2, v).apply()

    /** ツールバーのボタンの大きさ（%）。100% は以前の大きさの 70%（[TEXT_SCALE_BASE]） */
    var toolbarIconScalePercent: Int
        get() = sp.getInt(TOOLBAR_ICON_SCALE, 100)
        set(v) = sp.edit().putInt(TOOLBAR_ICON_SCALE, v).apply()

    /** 以前の単位（今の 100% が 70%）で保存した大きさを、今の単位に直す（5% 刻み）。なければ 100% */
    private fun rescaledPercent(key: String, oldKey: String): Int {
        if (sp.contains(key)) return sp.getInt(key, 100)
        val old = sp.getInt(oldKey, -1)
        if (old <= 0) return 100
        return (Math.round(old / TEXT_SCALE_BASE / 5f) * 5)
    }

    /** 候補バーの高さ（dp） */
    var candidateHeightDp: Int
        get() = sp.getInt(CANDIDATE_HEIGHT, 40)
        set(v) = sp.edit().putInt(CANDIDATE_HEIGHT, v).apply()

    /** キーの上に吹き出しを出す */
    var keyPreview: Boolean
        get() = sp.getBoolean(KEY_PREVIEW, true)
        set(v) = sp.edit().putBoolean(KEY_PREVIEW, v).apply()

    /** SMS や通知で届いた認証コードを候補バーに出す */
    var oneTimeCode: Boolean
        get() = sp.getBoolean(ONE_TIME_CODE, true)
        set(v) = sp.edit().putBoolean(ONE_TIME_CODE, v).apply()

    /** 利用者が選んだキーボードの色。選んでいない色は null（初期値を使う） */
    data class ThemeColors(
        val background: Int? = null,
        val key: Int? = null,
        val funcKey: Int? = null,
        val text: Int? = null,
        val accent: Int? = null,
        /** 全体に混ぜる色（色合い） */
        val tint: Int? = null,
        /** 候補バーまわりの地と文字（null ならキーボードと同じ） */
        val barBackground: Int? = null,
        val barText: Int? = null,
        /** 何も選んでいない色を「システム既定」（以前の既定）にする。false なら「既定」（モノトーン） */
        val systemBase: Boolean = false,
    )

    val themeColors: ThemeColors
        get() = ThemeColors(
            background = color(THEME_BACKGROUND),
            key = color(THEME_KEY),
            funcKey = color(THEME_FUNC_KEY),
            text = color(THEME_TEXT),
            accent = color(THEME_ACCENT),
            tint = color(THEME_TINT),
            barBackground = color(THEME_BAR_BACKGROUND),
            barText = color(THEME_BAR_TEXT),
            systemBase = themeSystemBase,
        )

    /** 色の土台を「システム既定」にするか（false なら「既定」＝モノトーン） */
    var themeSystemBase: Boolean
        get() = sp.getBoolean(THEME_SYSTEM_BASE, false)
        set(v) = sp.edit().putBoolean(THEME_SYSTEM_BASE, v).apply()

    /** 全体の色合いの強さ（%） */
    val themeTintPercent: Int get() = sp.getInt(THEME_TINT_PERCENT, 0)

    /** 「#RRGGBB」で保存した色。なければ null */
    private fun color(key: String): Int? = parseColor(sp.getString(key, null))

    fun setColor(key: String, color: Int?) {
        sp.edit().apply {
            if (color == null) remove(key) else putString(key, formatColor(color))
        }.apply()
    }

    fun setTintPercent(percent: Int) = sp.edit().putInt(THEME_TINT_PERCENT, percent).apply()

    /** 認証コードを読む Gmail のアカウント。パスワードは Keystore の鍵で暗号化して持つ */
    val gmailAccount: dev.jpkeyboard.otp.GmailImap.Account?
        get() {
            val address = sp.getString(GMAIL_ADDRESS, null)?.takeIf { it.isNotBlank() } ?: run {
                gmailCache = null
                return null
            }
            val sealed = sp.getString(GMAIL_PASSWORD, null) ?: run {
                gmailCache = null
                return null
            }
            gmailCache?.takeIf { it.address == address && it.sealed == sealed }?.let { return it.account }
            val password = dev.jpkeyboard.otp.SecretBox.open(sealed) ?: return null
            return dev.jpkeyboard.otp.GmailImap.Account(address, password).also {
                gmailCache = GmailCache(address, sealed, it)
            }
        }

    val gmailAddress: String? get() = sp.getString(GMAIL_ADDRESS, null)

    /** Gmail（IMAP）から認証コードを読む。オフならアカウントを残したまま止める */
    val gmailEnabled: Boolean get() = sp.getBoolean(GMAIL_ENABLED, false)

    fun setGmailEnabled(enabled: Boolean) = sp.edit().putBoolean(GMAIL_ENABLED, enabled).apply()

    /** Gmail を見てよい状態か（認証コードの機能と Gmail の両方がオンで、アカウントがある） */
    val gmailActive: Boolean get() = oneTimeCode && gmailEnabled && gmailAddress != null

    fun setGmailAccount(account: dev.jpkeyboard.otp.GmailImap.Account?) {
        if (account == null) {
            gmailCache = null
            sp.edit().remove(GMAIL_ADDRESS).remove(GMAIL_PASSWORD).apply()
        } else {
            val sealed = dev.jpkeyboard.otp.SecretBox.seal(account.password)
            gmailCache = GmailCache(account.address, sealed, account)
            sp.edit().putString(GMAIL_ADDRESS, account.address).putString(GMAIL_PASSWORD, sealed).apply()
        }
    }

    // ---- 打鍵の反応 ----

    var vibrate: Boolean
        get() = sp.getBoolean(VIBRATE, true)
        set(v) = sp.edit().putBoolean(VIBRATE, v).apply()
    var sound: Boolean
        get() = sp.getBoolean(SOUND, false)
        set(v) = sp.edit().putBoolean(SOUND, v).apply()

    // ---- 入力 ----

    /** 数字を全角で入れる。初期値は「常に半角」 */
    var fullWidthDigits: Boolean
        get() = sp.getBoolean(FULL_WIDTH_DIGITS, false)
        set(v) = sp.edit().putBoolean(FULL_WIDTH_DIGITS, v).apply()

    /** かな入力中の空白を全角にする */
    var fullWidthSpace: Boolean
        get() = sp.getBoolean(FULL_WIDTH_SPACE, false)
        set(v) = sp.edit().putBoolean(FULL_WIDTH_SPACE, v).apply()

    /** 英字入力で文の始めを自動で大文字にする */
    var autoCaps: Boolean
        get() = sp.getBoolean(AUTO_CAPS, false)
        set(v) = sp.edit().putBoolean(AUTO_CAPS, v).apply()

    /** 空白キーを左右になぞってカーソルを動かす */
    var spaceCursor: Boolean
        get() = sp.getBoolean(SPACE_CURSOR, true)
        set(v) = sp.edit().putBoolean(SPACE_CURSOR, v).apply()

    /** 候補バーに出すツールバーのボタン（入力中でないとき） */
    var toolbarButtons: List<ToolbarButton>
        get() {
            // 並び順つき（「,」区切り）。なければ、前の版の並び順なしの保存（集合）を読む
            sp.getString(TOOLBAR_BUTTONS_ORDER, null)?.let { saved ->
                val undoAdded = sp.getBoolean(TOOLBAR_UNDO_ADDED, false)
                val cutRemoved = sp.getBoolean(TOOLBAR_CUT_REMOVED, false)
                if (undoAdded && cutRemoved) {
                    toolbarButtonsCache?.takeIf { it.saved == saved }?.let { return it.value }
                }
                val list = saved.split(',').mapNotNull { n -> ToolbarButton.entries.firstOrNull { it.name == n } }
                // 「元に戻す」は後から足した既定のボタン。並びを保存していても、一度だけ右端に足す
                var fixed = list
                if (!undoAdded && ToolbarButton.UNDO !in fixed) fixed = fixed + ToolbarButton.UNDO
                // 「切り取り」は既定から外した。前の既定で入っていたものを、一度だけ外す
                if (!cutRemoved) fixed = fixed - ToolbarButton.CUT
                val serialized = if (!undoAdded || !cutRemoved) {
                    val s = fixed.joinToString(",") { it.name }
                    sp.edit().putString(TOOLBAR_BUTTONS_ORDER, s)
                        .putBoolean(TOOLBAR_UNDO_ADDED, true)
                        .putBoolean(TOOLBAR_CUT_REMOVED, true).apply()
                    s
                } else {
                    saved
                }
                toolbarButtonsCache = SavedCache(serialized, fixed)
                return fixed
            }
            val set = sp.getStringSet(TOOLBAR_BUTTONS, null) ?: return ToolbarButton.DEFAULT
            // 前の初期値のまま保存されていれば、新しい初期値を使う
            if (set in OLD_TOOLBAR_DEFAULTS) return ToolbarButton.DEFAULT
            return ToolbarButton.entries.filter { it.name in set }
        }
        set(v) {
            val serialized = v.joinToString(",") { it.name }
            sp.edit().putString(TOOLBAR_BUTTONS_ORDER, serialized).apply()
            if (sp.getBoolean(TOOLBAR_UNDO_ADDED, false) && sp.getBoolean(TOOLBAR_CUT_REMOVED, false)) {
                toolbarButtonsCache = SavedCache(serialized, v.toList())
            } else {
                toolbarButtonsCache = null
            }
        }

    // ---- フリック ----

    /** フリックと判定する距離（dp） */
    var flickThresholdDp: Int
        // 前の初期値（28）のまま保存されていれば、新しい初期値を使う
        get() = sp.getInt(FLICK_THRESHOLD, DEFAULT_FLICK_THRESHOLD_DP).let { if (it == 28) DEFAULT_FLICK_THRESHOLD_DP else it }
        set(v) = sp.edit().putInt(FLICK_THRESHOLD, v).apply()

    /** 触れてからフリックを受け付けるまでの時間（ms） */
    var flickMinDurationMs: Int
        // 前の初期値（120）のまま保存されていれば、新しい初期値を使う
        get() = sp.getInt(FLICK_MIN_DURATION, DEFAULT_FLICK_MIN_DURATION_MS).let { if (it == 120) DEFAULT_FLICK_MIN_DURATION_MS else it }
        set(v) = sp.edit().putInt(FLICK_MIN_DURATION, v).apply()

    /**
     * 記号の範囲外許容距離（dp）。記号のある向きに指を動かしても、これ以上動かしたらフリックではなく別のキーへの打ち直しにする。
     * 決めていなければ [DEFAULT_RETARGET_DISTANCE_DP]
     */
    var retargetDistanceDp: Int
        get() = sp.getInt(RETARGET_DISTANCE, 0).takeIf { it > 0 } ?: DEFAULT_RETARGET_DISTANCE_DP
        set(v) = sp.edit().putInt(RETARGET_DISTANCE, v).apply()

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

    /** 変換の構成（下書き・確かめ直し・書き直しの割り当て）。「カスタム」なら個別の設定から組み立てる */
    val engineConfig: EngineConfig
        get() {
            migrateEngineConfig()
            val preset = sp.getString(ENGINE_CONFIG, null)
                ?.let { runCatching { EngineConfig.Preset.valueOf(it) }.getOrNull() }
                ?: EngineConfig.Preset.LOOP_MATQUANT
            preset.config?.let { return it }
            val drafter = sp.getString(ENGINE_DRAFTER, null)
                ?.let { runCatching { Drafter.valueOf(it) }.getOrNull() }
                ?: Drafter.XSMALL
            // 「確かめ直さない」は選べなくしたので、前の版で選んでいたら small で確かめ直す
            val verifier = when (sp.getString(ENGINE_VERIFIER, null)) {
                ZenzModel.XSMALL.name -> ZenzModel.XSMALL
                else -> ZenzModel.SMALL
            }
            // 書き直しは small か xsmall を選ぶ。前の版の「確かめ直しと同じ」は、確かめ直しのモデルにする
            val rewriter = when (sp.getString(ENGINE_REWRITER, null)) {
                ZenzModel.SMALL.name -> ZenzModel.SMALL
                SELF -> verifier
                else -> ZenzModel.XSMALL
            }
            return EngineConfig(drafter, verifier, rewriter)
        }

    /** 前の版の「small単体」「xsmall単体」は、同じ組み合わせの「カスタム」に置き換える */
    private fun migrateEngineConfig() {
        val single = when (sp.getString(ENGINE_CONFIG, null)) {
            "SMALL_ONLY" -> Drafter.SMALL
            "XSMALL_ONLY" -> Drafter.XSMALL
            else -> return
        }
        sp.edit()
            .putString(ENGINE_CONFIG, EngineConfig.Preset.CUSTOM.name)
            .putString(ENGINE_DRAFTER, single.name)
            .apply()
    }

    /** 辞書だけで変換した候補も確かめ直しに足すか */
    var useDictionary: Boolean
        get() = sp.getBoolean(USE_DICTIONARY, true)
        set(v) = sp.edit().putBoolean(USE_DICTIONARY, v).apply()

    /** 英字入力で、打ちかけの英単語の続きを候補バーに出すか */
    var englishPrediction: Boolean
        get() = sp.getBoolean(ENGLISH_PREDICTION, true)
        set(v) = sp.edit().putBoolean(ENGLISH_PREDICTION, v).apply()

    var enginePresetName: String
        get() {
            migrateEngineConfig()
            return sp.getString(ENGINE_CONFIG, EngineConfig.Preset.LOOP_MATQUANT.name) ?: EngineConfig.Preset.LOOP_MATQUANT.name
        }
        set(v) = sp.edit().putString(ENGINE_CONFIG, v).apply()

    var engineDrafterName: String
        get() = sp.getString(ENGINE_DRAFTER, Drafter.XSMALL.name) ?: Drafter.XSMALL.name
        set(v) = sp.edit().putString(ENGINE_DRAFTER, v).apply()

    var engineVerifierName: String
        // 前の版の「確かめ直さない」は選べなくなったので small として扱う
        get() = sp.getString(ENGINE_VERIFIER, ZenzModel.SMALL.name)?.takeIf { it != NONE } ?: ZenzModel.SMALL.name
        set(v) = sp.edit().putString(ENGINE_VERIFIER, v).apply()

    var engineRewriterName: String
        get() = when (val v = sp.getString(ENGINE_REWRITER, ZenzModel.XSMALL.name)) {
            // 前の版の「確かめ直しと同じ」は、いまの確かめ直しのモデルとして見せる
            SELF -> if (engineVerifierName == ZenzModel.XSMALL.name) ZenzModel.XSMALL.name else ZenzModel.SMALL.name
            null -> ZenzModel.XSMALL.name
            else -> v
        }
        set(v) = sp.edit().putString(ENGINE_REWRITER, v).apply()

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
    var agentEnabled: Boolean
        get() = sp.getBoolean(AGENT_ENABLED, true)
        set(v) = sp.edit().putBoolean(AGENT_ENABLED, v).apply()

    /**
     * LFM3 で変換のタグ（話題・文体）を作る。前はエージェントのオン・オフと一緒だったので、
     * まだ選んでいなければエージェントと同じにする
     */
    var lfmTagging: Boolean
        get() = sp.getBoolean(LFM_TAGGING, agentEnabled)
        set(v) = sp.edit().putBoolean(LFM_TAGGING, v).apply()

    /** LFM3 で認証コード（英字まじりのものも）を取り出す。まだ選んでいなければエージェントと同じにする */
    var lfmOneTimeCode: Boolean
        get() = sp.getBoolean(LFM_ONE_TIME_CODE, agentEnabled)
        set(v) = sp.edit().putBoolean(LFM_ONE_TIME_CODE, v).apply()

    /** LFM3 をどれかに使う（使わなければモデルを読み込まない） */
    val lfmNeeded: Boolean get() = agentEnabled || lfmTagging || lfmOneTimeCode

    /** キーボードを閉じても LFM3 を読み込んだままにする。オフなら閉じてしばらくたったら止める */
    var agentResident: Boolean
        get() = sp.getBoolean(AGENT_RESIDENT, false)
        set(v) = sp.edit().putBoolean(AGENT_RESIDENT, v).apply()

    /** 入力中の読みをその場で漢字かな交じり文にする */
    var liveConversion: Boolean
        get() = sp.getBoolean(LIVE_CONVERSION, true)
        set(v) = sp.edit().putBoolean(LIVE_CONVERSION, v).apply()

    /**
     * ライブ変換で、入力中の読みがこの文字数を超えたら、先頭の文節を自動で確定する。0 なら自動では確定しない。
     * 確定せずに長く打つと、打つたびに全体を変換し直すので、変換が追いつかなくなる
     */
    var liveAutoCommitChars: Int
        get() = sp.getInt(LIVE_AUTO_COMMIT_CHARS, DEFAULT_LIVE_AUTO_COMMIT_CHARS)
        set(v) = sp.edit().putInt(LIVE_AUTO_COMMIT_CHARS, v).apply()

    /** 打ち間違い（隣のキーを押した）を直した候補も出すか */
    var typoCorrection: Boolean
        get() = sp.getBoolean(TYPO_CORRECTION, true)
        set(v) = sp.edit().putBoolean(TYPO_CORRECTION, v).apply()

    /** 登録した語の変更検知用バージョン。変更のたびに増える */
    val userWordsVersion: Long
        get() = store.getUserWordsVersion(sp)

    var userWordsText: String
        get() = store.getUserWordsText(sp)
        set(v) = store.setUserWordsText(sp, v)

    /**
     * 登録した語（読み, 語）。保存は1行に「よみ 語」（空白かタブで区切る）のテキストで、テキストで編集するときもこの形
     */
    var userWords: List<Pair<String, String>>
        get() = store.getUserWords(sp)
        set(v) = store.setUserWords(sp, v)

    /** 並べ直しを始めるまでの待ち時間（仮に100ms。未決事項） */
    var rerankDelayMs: Int
        get() = sp.getInt(RERANK_DELAY, 0)
        set(v) = sp.edit().putInt(RERANK_DELAY, v).apply()

    /** 候補を表示してから、並べ直しで入れ替えてよくなるまでの時間（仮。未決事項） */
    var candidateHoldMs: Int
        get() = sp.getInt(CANDIDATE_HOLD, 0)
        set(v) = sp.edit().putInt(CANDIDATE_HOLD, v).apply()

    /** ブラウザ以外に文脈を使わないアプリ */
    var extraContextExcludedPackages: Set<String>
        get() = sp.getStringSet(CONTEXT_EXCLUDED, null) ?: emptySet()
        set(v) = sp.edit().putStringSet(CONTEXT_EXCLUDED, v).apply()

    /** 文脈を使ってよいブラウザ。ブラウザは初めは文脈を使わず、ここに入れたものだけ使う */
    var contextAllowedBrowsers: Set<String>
        get() = sp.getStringSet(CONTEXT_ALLOWED_BROWSERS, null) ?: emptySet()
        set(v) = sp.edit().putStringSet(CONTEXT_ALLOWED_BROWSERS, v).apply()

    /** 最近使った絵文字・記号（新しい順） */
    var recentSymbols: List<String>
        get() = sp.getString(RECENT_SYMBOLS, null)?.split('\n')?.filter { it.isNotEmpty() } ?: emptyList()
        set(v) = sp.edit().putString(RECENT_SYMBOLS, v.joinToString("\n")).apply()

    /** 使う人が絵文字・顔文字・記号に付けたタグ（文字 → タグ）。もとからのタグに足して、検索で使う */
    var symbolTags: Map<String, List<String>>
        get() = store.getSymbolTags(sp)
        set(v) = store.setSymbolTags(sp, v)

    /** 登録した顔文字（登録した順）。絵文字の一覧の「顔文字」の先頭に出す */
    var userKaomoji: List<String>
        get() = store.getUserKaomoji(sp)
        set(v) = store.setUserKaomoji(sp, v)

    /**
     * 使う人が作った色の組み合わせ。1つは JSON のオブジェクト
     * {"name", "background", "key", "funcKey", "text", "accent", "tint", "tintPercent", "barBackground", "barText"}（色は省略で既定）
     */
    var userThemePresets: List<org.json.JSONObject>
        get() = runCatching {
            val a = org.json.JSONArray(sp.getString(USER_THEME_PRESETS, "[]"))
            List(a.length()) { a.getJSONObject(it) }
        }.getOrDefault(emptyList())
        set(v) = sp.edit().putString(USER_THEME_PRESETS, org.json.JSONArray(v).toString()).apply()

    /** 消した、もとからある色の組み合わせの名前 */
    var hiddenThemePresets: Set<String>
        get() = sp.getStringSet(HIDDEN_THEME_PRESETS, null) ?: emptySet()
        set(v) = sp.edit().putStringSet(HIDDEN_THEME_PRESETS, v).apply()

    /**
     * キーの入れ替え（もとの位置の文字 → そこに置く文字）。「ab,ba」のように「位置の字＋置く字」を「,」で区切る。
     * 入れ替えていなければ空
     */
    var keyMap: Map<Char, Char>
        get() {
            val saved = sp.getString(KEY_MAP, "").orEmpty()
            keyMapCache?.takeIf { it.saved == saved }?.let { return it.value }
            val parsed = if (saved.isEmpty()) {
                emptyMap()
            } else {
                saved.split(',').filter { it.length == 2 }.associate { it[0] to it[1] }
            }
            keyMapCache = SavedCache(saved, parsed)
            return parsed
        }
        set(v) {
            val filtered = v.filter { (a, b) -> a != b }
            val serialized = filtered.entries.joinToString(",") { "${it.key}${it.value}" }
            sp.edit().putString(KEY_MAP, serialized).apply()
            keyMapCache = SavedCache(serialized, filtered)
        }

    /** 打った英単語を覚えて、予測で先に出す */
    var englishLearning: Boolean
        get() = sp.getBoolean(ENGLISH_LEARNING, true)
        set(v) = sp.edit().putBoolean(ENGLISH_LEARNING, v).apply()

    /** 登録した英単語（1行に1語） */
    var englishUserWords: List<String>
        get() {
            val saved = sp.getString(ENGLISH_USER_WORDS, "").orEmpty()
            englishUserWordsCache?.takeIf { it.saved == saved }?.let { return it.value }
            val parsed = if (saved.isEmpty()) {
                emptyList()
            } else {
                saved.lines().map { it.trim() }.filter { it.isNotEmpty() }
            }
            englishUserWordsCache = SavedCache(saved, parsed)
            return parsed
        }
        set(v) {
            val cleaned = v.distinct()
            val serialized = cleaned.joinToString("\n")
            sp.edit().putString(ENGLISH_USER_WORDS, serialized).apply()
            englishUserWordsCache = SavedCache(serialized, cleaned.map { it.trim() }.filter { it.isNotEmpty() })
        }

    /** 打って覚えた英単語と使った回数 */
    var englishLearned: Map<String, Int>
        get() = store.getEnglishLearned(sp)
        set(v) = store.setEnglishLearned(sp, v)

    /** 覚えた英単語を忘れる（大文字・小文字は区別しない）。忘れたら true */
    fun forgetEnglish(word: String): Boolean = store.forgetEnglish(sp, word)

    /** 英単語を1回使ったことを覚える。多くなったら、回数の少ないものから忘れる */
    fun learnEnglish(word: String) {
        if (!dev.jpkeyboard.input.UserEnglishWords.learnable(word)) return
        store.learnEnglish(sp, word)
    }

    /** コピーしたものを履歴に残す */
    var clipboardHistoryEnabled: Boolean
        get() = sp.getBoolean(CLIPBOARD_HISTORY_ENABLED, true)
        set(v) = sp.edit().putBoolean(CLIPBOARD_HISTORY_ENABLED, v).apply()

    /** クリップボードの履歴（新しい順）。改行を含むことがあるので JSON の配列で持つ */
    var clipboardHistory: List<String>
        get() = store.getClipboardHistory(sp)
        set(v) = store.setClipboardHistory(sp, v)

    /** 履歴の先頭に足す（同じものは前から消して先頭へ）。長すぎるものは残さない */
    fun addClipboardHistory(text: String) {
        if (text.isBlank() || text.length > MAX_CLIPBOARD_CHARS) return
        store.addClipboardHistory(sp, text)
    }

    fun removeClipboardHistory(text: String) {
        store.removeClipboardHistory(sp, text)
    }

    /** 複数の履歴を1回の更新・書込でまとめて消す */
    fun removeClipboardHistory(items: Collection<String>) {
        if (items.isEmpty()) return
        store.removeClipboardHistoryBatch(sp, items)
    }

    /** 設定を初期化する。登録した単語・最近使った記号・クリップボードの履歴は残す */
    fun resetSettings() {
        // まだファイルへ移行していない旧 SharedPreferences データがあれば、clear 前に移行して保護する
        store.migrateAllFromPrefs(sp)
        // 登録した単語・最近使った記号・クリップボードの履歴・Gmail のアカウント（入れ直すのが手間なもの）は残す
        // （USER_WORDS, SYMBOL_TAGS, USER_KAOMOJI, CLIPBOARD_HISTORY, ENGLISH_LEARNED は個別ファイルで保持される）
        val kept = listOf(RECENT_SYMBOLS, ENGLISH_USER_WORDS, USER_THEME_PRESETS, GMAIL_ADDRESS, GMAIL_PASSWORD)
            .mapNotNull { key -> sp.getString(key, null)?.let { key to it } }
        sp.edit().clear().apply()
        sp.edit().apply {
            for ((key, value) in kept) putString(key, value)
        }.apply()
        flickMapCache = null
        flickMapSaved = null
    }

    /** 使った絵文字・記号を「最近」の先頭に入れる */
    fun addRecentSymbol(s: String) {
        recentSymbols = (listOf(s) + recentSymbols.filter { it != s }).take(MAX_RECENT_SYMBOLS)
    }

    /** 保留中のバックグラウンド書込を完了させる（テスト・終了時の整合用） */
    internal fun flush() {
        store.flush()
    }

    private data class SavedCache<T>(val saved: String, val value: T)
    private data class GmailCache(val address: String, val sealed: String, val account: dev.jpkeyboard.otp.GmailImap.Account)

    /**
     * 肥大化しやすい5項目（クリップボード履歴・学習英単語・ユーザー単語・記号タグ・登録顔文字）を
     * 単一 settings.xml から分離して個別ファイルで管理するストア。
     * プロセス内メモリキャッシュで未変更時のディスク読込・JSON パースをゼロにし、
     * 書込は単一バックグラウンドスレッドでデバウンス＋アトミック書換を行う。
     */
    private class LargeDataStore(private val dir: File) {
        private val lock = Any()
        private val pendingFutures = HashMap<String, ScheduledFuture<*>>()

        private var clipboardLoaded = false
        private var clipboardCache: List<String> = emptyList()

        private var englishLoaded = false
        private var englishCache: Map<String, Int> = emptyMap()

        private var userWordsLoaded = false
        private var userWordsTextCache: String = ""
        private var userWordsCache: List<Pair<String, String>> = emptyList()
        private val userWordsVer = AtomicLong(0L)

        private var symbolTagsLoaded = false
        private var symbolTagsCache: Map<String, List<String>> = emptyMap()

        private var kaomojiLoaded = false
        private var kaomojiCache: List<String> = emptyList()

        fun migrateAllFromPrefs(sp: SharedPreferences) {
            getClipboardHistory(sp)
            getEnglishLearned(sp)
            getUserWords(sp)
            getSymbolTags(sp)
            getUserKaomoji(sp)
        }

        // ---- clipboard_history ----

        fun getClipboardHistory(sp: SharedPreferences): List<String> = synchronized(lock) {
            ensureClipboardLoaded(sp)
            clipboardCache
        }

        fun setClipboardHistory(sp: SharedPreferences, value: List<String>) = synchronized(lock) {
            ensureClipboardLoaded(sp)
            val snapshot = value.toList()
            if (clipboardCache == snapshot) return
            clipboardCache = snapshot
            scheduleWrite(FILE_CLIPBOARD, FAST_DEBOUNCE_MS) {
                val cur = synchronized(lock) { clipboardCache }
                org.json.JSONArray(cur).toString()
            }
        }

        fun addClipboardHistory(sp: SharedPreferences, text: String) = synchronized(lock) {
            ensureClipboardLoaded(sp)
            val now = clipboardCache
            if (now.firstOrNull() == text) return
            val updated = ArrayList<String>(minOf(now.size + 1, MAX_CLIPBOARD_HISTORY))
            updated.add(text)
            for (item in now) {
                if (item != text) {
                    updated.add(item)
                    if (updated.size >= MAX_CLIPBOARD_HISTORY) break
                }
            }
            clipboardCache = updated
            scheduleWrite(FILE_CLIPBOARD, FAST_DEBOUNCE_MS) {
                val cur = synchronized(lock) { clipboardCache }
                org.json.JSONArray(cur).toString()
            }
        }

        fun removeClipboardHistory(sp: SharedPreferences, text: String) = synchronized(lock) {
            ensureClipboardLoaded(sp)
            val now = clipboardCache
            if (text !in now) return
            clipboardCache = now.filter { it != text }
            scheduleWrite(FILE_CLIPBOARD, FAST_DEBOUNCE_MS) {
                val cur = synchronized(lock) { clipboardCache }
                org.json.JSONArray(cur).toString()
            }
        }

        fun removeClipboardHistoryBatch(sp: SharedPreferences, items: Collection<String>) = synchronized(lock) {
            ensureClipboardLoaded(sp)
            val now = clipboardCache
            if (now.isEmpty()) return
            val removeSet = if (items is Set<String>) items else items.toHashSet()
            val updated = now.filter { it !in removeSet }
            if (updated.size == now.size) return
            clipboardCache = updated
            scheduleWrite(FILE_CLIPBOARD, FAST_DEBOUNCE_MS) {
                val cur = synchronized(lock) { clipboardCache }
                org.json.JSONArray(cur).toString()
            }
        }

        private fun ensureClipboardLoaded(sp: SharedPreferences) {
            if (clipboardLoaded) return
            val raw = loadOrMigrate(FILE_CLIPBOARD, sp, CLIPBOARD_HISTORY)
            clipboardCache = if (raw.isNullOrEmpty()) {
                emptyList()
            } else {
                runCatching {
                    val a = org.json.JSONArray(raw)
                    List(a.length()) { a.getString(it) }
                }.getOrDefault(emptyList())
            }
            clipboardLoaded = true
        }

        // ---- english_learned ----

        fun getEnglishLearned(sp: SharedPreferences): Map<String, Int> = synchronized(lock) {
            ensureEnglishLoaded(sp)
            englishCache
        }

        fun setEnglishLearned(sp: SharedPreferences, value: Map<String, Int>) = synchronized(lock) {
            ensureEnglishLoaded(sp)
            val snapshot = LinkedHashMap(value)
            if (englishCache == snapshot) return
            englishCache = snapshot
            scheduleWrite(FILE_ENGLISH_LEARNED, FAST_DEBOUNCE_MS) {
                val cur = synchronized(lock) { englishCache }
                org.json.JSONObject(cur).toString()
            }
        }

        fun forgetEnglish(sp: SharedPreferences, word: String): Boolean = synchronized(lock) {
            ensureEnglishLoaded(sp)
            val key = englishCache.keys.firstOrNull { it.equals(word, ignoreCase = true) } ?: return false
            val next = LinkedHashMap(englishCache)
            next.remove(key)
            englishCache = next
            scheduleWrite(FILE_ENGLISH_LEARNED, FAST_DEBOUNCE_MS) {
                val cur = synchronized(lock) { englishCache }
                org.json.JSONObject(cur).toString()
            }
            true
        }

        fun learnEnglish(sp: SharedPreferences, word: String) = synchronized(lock) {
            ensureEnglishLoaded(sp)
            val now = LinkedHashMap(englishCache)
            // 大文字・小文字の違いはまとめる（いちばん新しく打った形で覚える）
            val old = now.keys.firstOrNull { it.equals(word, ignoreCase = true) }
            val count = (old?.let { now.remove(it) } ?: 0) + 1
            now[word] = count
            if (now.size > MAX_ENGLISH_LEARNED) {
                now.entries.sortedBy { it.value }.take(now.size - MAX_ENGLISH_LEARNED).forEach { now.remove(it.key) }
            }
            englishCache = now
            scheduleWrite(FILE_ENGLISH_LEARNED, LEARN_DEBOUNCE_MS) {
                val cur = synchronized(lock) { englishCache }
                org.json.JSONObject(cur).toString()
            }
        }

        private fun ensureEnglishLoaded(sp: SharedPreferences) {
            if (englishLoaded) return
            val raw = loadOrMigrate(FILE_ENGLISH_LEARNED, sp, ENGLISH_LEARNED)
            englishCache = if (raw.isNullOrEmpty()) {
                emptyMap()
            } else {
                runCatching {
                    val o = org.json.JSONObject(raw)
                    val out = LinkedHashMap<String, Int>(o.length())
                    val keys = o.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        out[k] = o.getInt(k)
                    }
                    out
                }.getOrDefault(emptyMap())
            }
            englishLoaded = true
        }

        // ---- user_words ----

        fun getUserWordsVersion(sp: SharedPreferences): Long = synchronized(lock) {
            ensureUserWordsLoaded(sp)
            userWordsVer.get()
        }

        fun getUserWordsText(sp: SharedPreferences): String = synchronized(lock) {
            ensureUserWordsLoaded(sp)
            userWordsTextCache
        }

        fun setUserWordsText(sp: SharedPreferences, text: String) = synchronized(lock) {
            ensureUserWordsLoaded(sp)
            if (userWordsTextCache == text) return
            userWordsTextCache = text
            userWordsCache = parseUserWords(text)
            userWordsVer.incrementAndGet()
            scheduleWrite(FILE_USER_WORDS, FAST_DEBOUNCE_MS) {
                synchronized(lock) { userWordsTextCache }
            }
        }

        fun getUserWords(sp: SharedPreferences): List<Pair<String, String>> = synchronized(lock) {
            ensureUserWordsLoaded(sp)
            userWordsCache
        }

        fun setUserWords(sp: SharedPreferences, words: List<Pair<String, String>>) = synchronized(lock) {
            ensureUserWordsLoaded(sp)
            val text = words.joinToString("\n") { (r, w) -> "$r $w" }
            if (userWordsTextCache == text) return
            userWordsTextCache = text
            userWordsCache = parseUserWords(text)
            userWordsVer.incrementAndGet()
            scheduleWrite(FILE_USER_WORDS, FAST_DEBOUNCE_MS) {
                synchronized(lock) { userWordsTextCache }
            }
        }

        private fun ensureUserWordsLoaded(sp: SharedPreferences) {
            if (userWordsLoaded) return
            val raw = loadOrMigrate(FILE_USER_WORDS, sp, USER_WORDS).orEmpty()
            userWordsTextCache = raw
            userWordsCache = if (raw.isEmpty()) emptyList() else parseUserWords(raw)
            userWordsVer.compareAndSet(0L, 1L)
            userWordsLoaded = true
        }

        // ---- symbol_tags ----

        fun getSymbolTags(sp: SharedPreferences): Map<String, List<String>> = synchronized(lock) {
            ensureSymbolTagsLoaded(sp)
            symbolTagsCache
        }

        fun setSymbolTags(sp: SharedPreferences, tags: Map<String, List<String>>) = synchronized(lock) {
            ensureSymbolTagsLoaded(sp)
            val cleaned = LinkedHashMap<String, List<String>>()
            for ((k, v) in tags) {
                if (v.isNotEmpty()) cleaned[k] = v.toList()
            }
            if (symbolTagsCache == cleaned) return
            symbolTagsCache = cleaned
            scheduleWrite(FILE_SYMBOL_TAGS, FAST_DEBOUNCE_MS) {
                val cur = synchronized(lock) { symbolTagsCache }
                org.json.JSONObject(cur.mapValues { org.json.JSONArray(it.value) }).toString()
            }
        }

        private fun ensureSymbolTagsLoaded(sp: SharedPreferences) {
            if (symbolTagsLoaded) return
            val raw = loadOrMigrate(FILE_SYMBOL_TAGS, sp, SYMBOL_TAGS)
            symbolTagsCache = if (raw.isNullOrEmpty()) {
                emptyMap()
            } else {
                runCatching {
                    val o = org.json.JSONObject(raw)
                    val out = LinkedHashMap<String, List<String>>(o.length())
                    val keys = o.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val a = o.getJSONArray(k)
                        out[k] = List(a.length()) { a.getString(it) }
                    }
                    out
                }.getOrDefault(emptyMap())
            }
            symbolTagsLoaded = true
        }

        // ---- user_kaomoji ----

        fun getUserKaomoji(sp: SharedPreferences): List<String> = synchronized(lock) {
            ensureKaomojiLoaded(sp)
            kaomojiCache
        }

        fun setUserKaomoji(sp: SharedPreferences, items: List<String>) = synchronized(lock) {
            ensureKaomojiLoaded(sp)
            val cleaned = items.filter { it.isNotBlank() }.distinct()
            if (kaomojiCache == cleaned) return
            kaomojiCache = cleaned
            scheduleWrite(FILE_USER_KAOMOJI, FAST_DEBOUNCE_MS) {
                val cur = synchronized(lock) { kaomojiCache }
                cur.joinToString("\n")
            }
        }

        private fun ensureKaomojiLoaded(sp: SharedPreferences) {
            if (kaomojiLoaded) return
            val raw = loadOrMigrate(FILE_USER_KAOMOJI, sp, USER_KAOMOJI).orEmpty()
            kaomojiCache = if (raw.isEmpty()) emptyList() else raw.split('\n').filter { it.isNotBlank() }
            kaomojiLoaded = true
        }

        // ---- file I/O & migration ----

        private fun loadOrMigrate(fileName: String, sp: SharedPreferences, spKey: String): String? {
            val file = File(dir, fileName)
            if (file.isFile) {
                val content = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
                if (sp.contains(spKey)) {
                    sp.edit().remove(spKey).apply()
                }
                return content
            }
            if (sp.contains(spKey)) {
                val legacy = sp.getString(spKey, null)
                if (legacy != null) {
                    if (writeAtomic(file, legacy)) {
                        sp.edit().remove(spKey).apply()
                    }
                } else {
                    sp.edit().remove(spKey).apply()
                }
                return legacy
            }
            return null
        }

        private fun scheduleWrite(fileName: String, delayMs: Long, serialize: () -> String) {
            pendingFutures.remove(fileName)?.cancel(false)
            val file = File(dir, fileName)
            val future = ioExecutor.schedule({
                runCatching {
                    val content = serialize()
                    writeAtomic(file, content)
                }
            }, delayMs, TimeUnit.MILLISECONDS)
            pendingFutures[fileName] = future
        }

        private fun writeAtomic(target: File, content: String): Boolean {
            return runCatching {
                val parent = target.parentFile
                if (parent != null && !parent.exists()) parent.mkdirs()
                val tmp = File(parent, "${target.name}.tmp")
                tmp.writeText(content, Charsets.UTF_8)
                try {
                    Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: Exception) {
                    try {
                        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: Exception) {
                        if (!tmp.renameTo(target)) {
                            if (target.exists()) target.delete()
                            tmp.renameTo(target)
                        }
                    }
                }
                true
            }.getOrDefault(false)
        }

        fun flush() {
            val futures = synchronized(lock) { pendingFutures.values.toList() }
            for (f in futures) {
                runCatching { f.get(5, TimeUnit.SECONDS) }
            }
        }
    }

    companion object {
        const val NAME = "settings"
        private const val STORE_DIR = "jpkbd_store"
        private const val FILE_CLIPBOARD = "clipboard_history.json"
        private const val FILE_ENGLISH_LEARNED = "english_learned.json"
        private const val FILE_USER_WORDS = "user_words.txt"
        private const val FILE_SYMBOL_TAGS = "symbol_tags.json"
        private const val FILE_USER_KAOMOJI = "user_kaomoji.txt"
        private const val FAST_DEBOUNCE_MS = 50L
        private const val LEARN_DEBOUNCE_MS = 300L

        private val USER_WORD_SEP = Regex("[\\s\u3000]+")

        private val ioExecutor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "JpKbd.PrefsIO").apply { isDaemon = true }
        }
        private val stores = ConcurrentHashMap<String, LargeDataStore>()

        @Volatile private var gmailCache: GmailCache? = null
        @Volatile private var englishUserWordsCache: SavedCache<List<String>>? = null
        @Volatile private var keyMapCache: SavedCache<Map<Char, Char>>? = null
        @Volatile private var toolbarButtonsCache: SavedCache<List<ToolbarButton>>? = null

        private fun resolveStoreDir(context: Context): File {
            val app = runCatching { context.applicationContext }.getOrNull() ?: context
            val base = app.noBackupFilesDir ?: app.filesDir
            return File(base, STORE_DIR)
        }

        private fun storeFor(dir: File): LargeDataStore {
            val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            return stores.computeIfAbsent(key) { LargeDataStore(dir) }
        }

        internal fun clearCachesForTest() {
            stores.clear()
            gmailCache = null
            englishUserWordsCache = null
            keyMapCache = null
            toolbarButtonsCache = null
        }

        const val MAX_RECENT_SYMBOLS = 40
        const val DEFAULT_FLICK_THRESHOLD_DP = 24
        const val DEFAULT_FLICK_MIN_DURATION_MS = 70
        /**
         * 自動で確定し始める読みの長さの初期値。実機（S25 Edge）で、読みが20文字までなら確かめ直しが打鍵の95%で
         * 次の打鍵までに終わり（中央値 55ms）、21〜40文字では 36%（156ms）だった
         */
        const val DEFAULT_LIVE_AUTO_COMMIT_CHARS = 20
        /** 記号の範囲外許容距離の初期値（dp） */
        const val DEFAULT_RETARGET_DISTANCE_DP = 70
        const val MIN_RETARGET_DISTANCE_DP = 20
        const val MAX_RETARGET_DISTANCE_DP = 160
        private val OLD_TOOLBAR_DEFAULT = setOf("CURSOR_LEFT", "CURSOR_RIGHT", "TYPE_CLIPBOARD", "SETTINGS", "HIDE")
        private val OLD_TOOLBAR_DEFAULTS = setOf(
            OLD_TOOLBAR_DEFAULT,
            setOf("SYMBOLS") + OLD_TOOLBAR_DEFAULT,
            // 絵文字・エージェント・貼り付け・設定・閉じる（2026-11 までの初期値）
            setOf("SYMBOLS", "AGENT", "TYPE_CLIPBOARD", "SETTINGS", "HIDE"),
            // すべて選択・切り取り・コピー・貼り付け（クリップボードの履歴を足す前の初期値）
            setOf("SELECT_ALL", "CUT", "COPY", "TYPE_CLIPBOARD"),
        )
        const val RECENT_SYMBOLS = "recent_symbols"
        const val SYMBOL_TAGS = "symbol_tags"
        const val USER_KAOMOJI = "user_kaomoji"
        const val CONTEXT_ALLOWED_BROWSERS = "context_allowed_browsers"
        const val CLIPBOARD_HISTORY = "clipboard_history"
        const val ENGLISH_LEARNING = "english_learning"
        const val KEY_MAP = "key_map"
        const val USER_THEME_PRESETS = "user_theme_presets"
        const val HIDDEN_THEME_PRESETS = "hidden_theme_presets"
        const val ENGLISH_USER_WORDS = "english_user_words"
        const val ENGLISH_LEARNED = "english_learned"
        private const val MAX_ENGLISH_LEARNED = 1000
        const val CLIPBOARD_HISTORY_ENABLED = "clipboard_history_enabled"
        private const val MAX_CLIPBOARD_HISTORY = 50
        private const val MAX_CLIPBOARD_CHARS = 5000

        const val KEY_HEIGHT = "key_height_dp"
        const val KEY_HEIGHT_LANDSCAPE = "key_height_landscape_dp"
        const val KEY_TEXT_SCALE = "key_text_scale"
        const val CANDIDATE_HEIGHT = "candidate_height_dp"
        const val CANDIDATE_TEXT_SCALE = "candidate_text_scale"
        const val CANDIDATE_TEXT_SCALE_V2 = "candidate_text_scale_v2"
        const val KEY_TEXT_SCALE_V2 = "key_text_scale_v2"
        const val TOOLBAR_ICON_SCALE = "toolbar_icon_scale"

        /** 文字の大きさ 100% のときに、もとの大きさ（キーの高さ・候補バーの高さから決めた大きさ）に掛ける割合 */
        const val TEXT_SCALE_BASE = 0.7f
        const val KEYBOARD_FONT_LATIN = "keyboard_font_latin"
        const val KEYBOARD_FONT_JAPANESE = "keyboard_font_japanese"
        const val KEY_PREVIEW = "key_preview"
        const val ONE_TIME_CODE = "one_time_code"
        const val GMAIL_ADDRESS = "gmail_address"
        const val GMAIL_ENABLED = "gmail_enabled"
        const val GMAIL_PASSWORD = "gmail_password"
        const val THEME_BACKGROUND = "theme_background"
        const val THEME_KEY = "theme_key"
        const val THEME_FUNC_KEY = "theme_func_key"
        const val THEME_TEXT = "theme_text"
        const val THEME_ACCENT = "theme_accent"
        const val THEME_TINT = "theme_tint"
        const val THEME_TINT_PERCENT = "theme_tint_percent"
        const val THEME_BAR_BACKGROUND = "theme_bar_background"
        const val THEME_BAR_TEXT = "theme_bar_text"
        const val THEME_SYSTEM_BASE = "theme_system_base"
        val THEME_COLOR_KEYS = listOf(
            THEME_BACKGROUND, THEME_KEY, THEME_FUNC_KEY, THEME_TEXT, THEME_ACCENT, THEME_TINT,
            THEME_BAR_BACKGROUND, THEME_BAR_TEXT,
        )

        /** 「#RRGGBB」を色に。読めなければ null */
        /** 1行に「よみ 語」のテキストを (読み, 語) の並びにする。形の合わない行は飛ばす */
        fun parseUserWords(text: String): List<Pair<String, String>> = text.lineSequence().mapNotNull { line ->
            val parts = line.trim().split(USER_WORD_SEP, limit = 2)
            if (parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) parts[0] to parts[1] else null
        }.toList()

        fun parseColor(text: String?): Int? {
            val hex = text?.trim()?.removePrefix("#") ?: return null
            if (hex.length != 6) return null
            return hex.toIntOrNull(16)?.let { it or 0xFF000000.toInt() }
        }

        fun formatColor(color: Int): String = "#%06X".format(color and 0xFFFFFF)
        const val VIBRATE = "vibrate"
        const val SOUND = "sound"
        const val FULL_WIDTH_DIGITS = "full_width_digits"
        const val FULL_WIDTH_SPACE = "full_width_space"
        const val AUTO_CAPS = "auto_caps"
        const val SPACE_CURSOR = "space_cursor"
        const val TOOLBAR_BUTTONS = "toolbar_buttons"
        const val TOOLBAR_BUTTONS_ORDER = "toolbar_buttons_order"
        const val TOOLBAR_UNDO_ADDED = "toolbar_undo_added"
        const val TOOLBAR_CUT_REMOVED = "toolbar_cut_removed"
        const val FLICK_THRESHOLD = "flick_threshold_dp"
        const val FLICK_MIN_DURATION = "flick_min_duration_ms"
        const val FLICK_MAP = "flick_map"
        const val RETARGET_DISTANCE = "retarget_distance_dp"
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
        const val LIVE_AUTO_COMMIT_CHARS = "live_auto_commit_chars"
        const val ENGLISH_PREDICTION = "english_prediction"
        const val AGENT_ENABLED = "agent_enabled"
        const val LFM_TAGGING = "lfm_tagging"
        const val LFM_ONE_TIME_CODE = "lfm_one_time_code"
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
