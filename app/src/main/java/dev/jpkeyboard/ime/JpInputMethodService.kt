package dev.jpkeyboard.ime

import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.UnderlineSpan
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import dev.jpkeyboard.agent.ExternalAction
import dev.jpkeyboard.agent.ExternalIntents
import dev.jpkeyboard.agent.IntentCall
import dev.jpkeyboard.context.BrowserPackages
import dev.jpkeyboard.context.FieldInfo
import dev.jpkeyboard.context.FieldKind
import dev.jpkeyboard.context.InputContextTracker
import dev.jpkeyboard.context.toFieldInfo
import dev.jpkeyboard.engine.ConversionEngine
import dev.jpkeyboard.input.CharForms
import dev.jpkeyboard.input.Composer
import dev.jpkeyboard.input.EnglishWords
import dev.jpkeyboard.input.SymbolReadings
import dev.jpkeyboard.keyboard.CandidateBar
import dev.jpkeyboard.keyboard.CandidatePanel
import dev.jpkeyboard.keyboard.AgentPanel
import dev.jpkeyboard.keyboard.FlickDirection
import dev.jpkeyboard.keyboard.KeyAction
import dev.jpkeyboard.keyboard.KeyboardView
import dev.jpkeyboard.keyboard.SymbolPanel
import dev.jpkeyboard.keyboard.ToolbarButton
import dev.jpkeyboard.settings.Prefs
import dev.jpkeyboard.settings.SettingsActivity
import dev.jpkeyboard.tagger.IntentPrompt
import dev.jpkeyboard.tagger.Lfm3Model
import dev.jpkeyboard.tagger.TaggerClient
import dev.jpkeyboard.tagger.TaggerTags
import java.time.LocalDateTime

class JpInputMethodService : InputMethodService() {

    private val composer = Composer()
    private lateinit var prefs: Prefs
    private lateinit var tracker: InputContextTracker
    private lateinit var engine: ConversionEngine
    private var field: FieldInfo? = null

    private lateinit var tagger: TaggerClient
    private val taggerHandler = Handler(Looper.getMainLooper())
    /** いまの入力欄に合ったタグ。null ならタグなしで変換する */
    private var taggerTags: TaggerTags? = null
    /** 入力欄が変わるたびに増やす。古いタグ要求の結果を捨てるのに使う */
    private var taggerFieldToken = 0
    /** タグ要求の世代。新しい要求が始まったら、古い結果は使わない */
    private var taggerSerial = 0
    private var taggerRequestedAt = 0L
    /** 走っているタグ要求。打鍵が来たら止める（LFM3 が CPU を使い続けると、変換が何秒も遅れる） */
    private var taggerRequestId: Int? = null
    private val taggerRunnable = Runnable { requestTaggerTags() }
    /**
     * キーボードを閉じたまましばらくたったら、LFM3（約1.1GB）を読み込んでいるタガーを止めてメモリを返す（設定で常駐させていなければ）。
     * 次にキーボードを出したときに裏で読み込み直す（読み込みが終わるまでは、タグなしで変換する）
     */
    private val taggerIdleStop = Runnable {
        if (tagger.isBound) {
            tagger.stop()
            Log.d(LOG_CONTEXT, "tagger stopped (idle)")
        }
    }

    private var keyboard: KeyboardView? = null
    private var candidateBar: CandidateBar? = null
    private var candidatePanel: CandidatePanel? = null
    private var symbolPanel: SymbolPanel? = null
    private var agentPanel: AgentPanel? = null
    /** キーボードを含むIME全体のルート。パネルの表示で高さが変わったときに再配置する */
    private var inputRoot: View? = null
    /**
     * キーボードの入力先をエージェントパネルの入力欄にしているか。しているあいだは、確定・入力中の文字・削除・
     * カーソル移動をすべてパネルの欄（[AgentPanel.connection]）に向ける
     */
    private var agentEditing = false
    /** 選択テキストやクリップボード由来の固定対象。キーを打つと解除する */
    private var agentOverrideText: String? = null
    /** 直前にパネルへ表示した対象文 */
    private var lastAgentText: String = ""
    /** エージェント要求の世代。閉じて開き直したときに古い結果を捨てる */
    private var agentSerial: Int = 0
    private var agentRequestId: Int? = null
    /** コマンドのプレビュー後に実行するIntent */
    private var pendingIntent: Intent? = null
    /** 変換一覧を開いているか */
    private var expanded = false
    /** いま出している候補（変換一覧にも使う） */
    private var currentCandidates: List<String> = emptyList()
    /** ライブ変換で表示している surface。null ならかなのまま */
    private var liveSurface: String? = null
    /** liveSurface が対応している読み */
    private var liveReading: String = ""
    /** 文全体の仮表示（1位候補）。確定は liveSurface/liveReading の文節だけ */
    private var liveProvisional: String? = null
    private var liveProvisionalReading: String = ""
    /** ライブ変換の候補と、スペースで選んでいる位置 */
    private var liveCandidates: List<String> = emptyList()
    private var liveIndex: Int = 0
    /** ユーザーがスペースやタップで候補を選んだか。確かめ直しで勝手に先頭へ戻さないために使う */
    private var liveManualSelection: Boolean = false
    /** スペースの初回で、次の候補更新時に1位を選ぶ待ち */
    private var selectFirstPending: Boolean = false
    /** 候補バーに出している候補が対応している読み。打鍵で読みが変わったら古い候補を使わない */
    private var candidateReading: String = ""
    private var lastShiftAt = 0L
    /** 英単語の予測に使う単語の一覧。読み込みは別のスレッドで行い、終わるまでは null */
    @Volatile private var englishWords: EnglishWords? = null

    /**
     * 変換する範囲の終わり（入力中の文字の先頭から数えた文字数）。null なら入力中の文字すべて。
     * 入力欄で入力中の文字の途中をタップするか、入力中に左右の矢印を押すと決まる
     */
    private var rangeEnd: Int? = null
    /** 入力中の文字が入力欄のどこから始まるか。入力欄から知らされるまでは -1 */
    private var composingStart = -1
    /** この時刻までに届くカーソルの知らせは、自分で動かしたぶんとみなして範囲に反映しない */
    private var ownSelectionUntil = 0L
    /**
     * 入力中の文字の外側の文脈（左、右）。入力中は変わらないので、入力欄から読むのは入力を始めたときの1回だけにする
     * （読むたびにアプリとの間でやり取りが起きる）。確定したり入力中の状態を捨てたりしたら読み直す
     */
    private var outerContext: Pair<String, String>? = null
    /** 直前の打鍵が入力中の文字を消すものだったか。消したときは候補をすぐ確かめ直す */
    private var deleted = false
    /**
     * 全角（かな）入力で Shift を使って大文字を打ったか。打ったら確定するまで英字のまま入れる
     * （「Mac」と打ちたいのが「Mあc」にならないように）
     */
    private var latinRun = false

    /** 文字種ボタンで切り替えて見せている文字種。null なら変換のまま。Enter で確定する */
    private enum class FormPreview { KATAKANA, HALF_WIDTH, FULL_WIDTH }
    private var formPreview: FormPreview? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        val browsers = BrowserPackages.query(this)
        tracker = InputContextTracker(excludedPackages = { browsers + prefs.extraContextExcludedPackages })
        engine = ConversionEngine(this)
        engine.prepare(prefs.engineConfig)
        tagger = TaggerClient(this)
        if (prefs.agentEnabled && Lfm3Model.isDownloaded(this)) tagger.start()
        // 16万語ほどあるので、画面のスレッドでは読まない
        Thread({
            englishWords = runCatching { assets.open(ENGLISH_WORDS_ASSET).use { EnglishWords.load(it) } }
                .onFailure { Log.w(LOG_CONTEXT, "english words not loaded", it) }
                .getOrNull()
        }, "JpKbd.EnglishWords").start()
    }

    override fun onDestroy() {
        taggerHandler.removeCallbacks(taggerRunnable)
        taggerHandler.removeCallbacks(taggerIdleStop)
        tagger.stop()
        engine.release()
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        val bar = CandidateBar(
            this, onCandidate = ::selectCandidate, onSuggestion = ::commitSuggestion, onCharForm = ::commitCharForm,
            onToolbar = ::onToolbar, onExpand = { setExpanded(!expanded) },
        )
        val kb = KeyboardView(this, ::onKey)
        val panel = CandidatePanel(this, onCandidate = ::selectCandidate).apply { visibility = View.GONE }
        val symbols = SymbolPanel(
            this,
            onSymbol = ::commitSymbol,
            onBackspace = { onKey(KeyAction.Backspace) },
            onClose = { setSymbolPanel(false) },
            recent = { prefs.recentSymbols },
        ).apply { visibility = View.GONE }
        val agent = AgentPanel(
            this,
            onAction = ::runExternalAction,
            onExecute = ::submitAgentPanel,
            onPaste = ::pasteAgentClipboard,
            onClose = { setAgentPanel(false) },
            onInputTap = ::startAgentEditing,
        ).apply { visibility = View.GONE }
        symbolPanel = symbols
        agentPanel = agent
        candidateBar = bar
        keyboard = kb
        candidatePanel = panel
        expanded = false
        applyPrefs()
        // 変換一覧はキーボードと同じ場所に重ねて出す
        val keyArea = FrameLayout(this).apply {
            addView(kb, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
            addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 0))
            addView(symbols, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 0))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // エージェントはキーボードの上に出す。キーボードは隠さないので、開いたまま入力できる
            addView(agent, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(prefs.candidateHeightDp)))
            addView(keyArea, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            // Android 15 以降はキーボードも画面の下端まで描かれる。3ボタンのナビゲーションバーに重ならないよう、その分だけ持ち上げる
            setBackgroundColor(getColor(dev.jpkeyboard.R.color.keyboard_bg))
            setOnApplyWindowInsetsListener { v, insets ->
                val nav = insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout())
                v.setPadding(nav.left, 0, nav.right, nav.bottom)
                insets
            }
        }
        inputRoot = root
        return root
    }

    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        val f = attribute.toFieldInfo()
        val reset = tracker.onStartInput(f, restarting)
        field = f
        agentOverrideText = null
        pendingIntent = null
        // 入力欄が変わったら、前の欄のタグは使わない
        taggerFieldToken++
        taggerSerial++
        taggerTags = null
        taggerHandler.removeCallbacks(taggerRunnable)
        hideAgentPanel()
        clearComposer()
        // LINE などで「トークを切り替えると入力欄が作り直されるか」を実機で確かめるためのログ。
        // adb logcat -s JpKbd.Context で見られる。シークレット欄でも中身は出さない。
        Log.d(
            LOG_CONTEXT,
            "startInput pkg=${f.packageName} fieldId=${f.fieldId} kind=${f.kind} " +
                "noLearning=${f.noLearning} restarting=$restarting reset=$reset contextEnabled=${tracker.isContextEnabled}",
        )
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        taggerHandler.removeCallbacks(taggerIdleStop)
        val kb = keyboard ?: return
        // 設定画面で変えた値を反映する。変換の構成も、変わっていれば読み込み直す
        applyPrefs()
        engine.prepare(prefs.engineConfig)
        // モデルをダウンロードした直後や、しばらく閉じていて止めたあとでも、キーボードを出したときに読み込み直す
        if (prefs.agentEnabled && Lfm3Model.isDownloaded(this)) {
            if (!tagger.isBound) tagger.start() else tagger.preload()
        } else if (tagger.isBound) {
            tagger.stop()
        }
        // 新しい入力欄では、欄の種類に合ったモードから始める。
        // 同じ欄の作り直し（LINE の送信後など）でも、欄が空になっていれば最初のモードに戻す
        if (!restarting || isFieldEmpty()) {
            kb.mode = if (field?.startsInAlphanumeric == true) KeyboardView.Mode.ALPHA else KeyboardView.Mode.KANA
            kb.shifted = false
            kb.capsLock = false
        }
        kb.enterLabel = enterLabelFor(info)
        if (!restarting) setSymbolPanel(false)
        refreshComposing()
        updateAutoCaps()
        updateEnglishSuggestions()
    }

    private fun isFieldEmpty(): Boolean {
        val ic = currentInputConnection ?: return false
        return ic.getTextBeforeCursor(1, 0).isNullOrEmpty() && ic.getTextAfterCursor(1, 0).isNullOrEmpty()
    }

    private fun applyPrefs() {
        val kb = keyboard ?: return
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        kb.rowHeightPx = dp(if (landscape) prefs.keyHeightLandscapeDp else prefs.keyHeightDp)
        kb.textScale = prefs.keyTextScalePercent / 100f
        kb.flickThresholdPx = dp(prefs.flickThresholdDp).toFloat()
        kb.flickMinDurationMs = prefs.flickMinDurationMs.toLong()
        kb.flickMap = prefs.flickMap
        kb.vibrate = prefs.vibrate
        kb.sound = prefs.sound
        kb.previewEnabled = prefs.keyPreview
        kb.spaceCursor = prefs.spaceCursor
        candidateBar?.let { bar ->
            // ライブ変換は候補が文節単位で入れ替わるので、表示を保留せずすぐ差し替える
            bar.holdMs = if (prefs.liveConversion) 0L else prefs.candidateHoldMs.toLong()
            bar.barHeightPx = dp(prefs.candidateHeightDp)
            bar.layoutParams?.let { lp ->
                if (lp.height != bar.barHeightPx) {
                    lp.height = bar.barHeightPx
                    bar.layoutParams = lp
                }
            }
            bar.setToolbarButtons(prefs.toolbarButtons)
        }
        // ライブ変換は表示が1回遅れるので、確かめ直しを始めるまでの待ちを短くする
        engine.rerankDelayMs = if (prefs.liveConversion) {
            prefs.rerankDelayMs.coerceAtMost(75).toLong()
        } else {
            prefs.rerankDelayMs.toLong()
        }
        engine.useDictionary = prefs.useDictionary
        engine.userWords = prefs.userWords
        engine.typoCorrection = prefs.typoCorrection
    }

    /** 英字入力で、入力欄が文頭の大文字を求めていれば Shift を入れる */
    private fun updateAutoCaps() {
        val kb = keyboard ?: return
        if (kb.mode != KeyboardView.Mode.ALPHA || kb.capsLock || !prefs.autoCaps) return
        val info = currentInputEditorInfo ?: return
        val caps = currentInputConnection?.getCursorCapsMode(info.inputType) ?: 0
        kb.shifted = caps != 0
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        taggerHandler.removeCallbacks(taggerIdleStop)
        if (!prefs.agentResident) taggerHandler.postDelayed(taggerIdleStop, TAGGER_IDLE_STOP_MS)
    }

    override fun onFinishInput() {
        super.onFinishInput()
        taggerHandler.removeCallbacks(taggerRunnable)
        taggerSerial++
        taggerTags = null
        agentPanel?.visibility = View.GONE
        clearComposer()
        tracker.onFinishInput()
        Log.d(LOG_CONTEXT, "finishInput")
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (agentEditing) {
            // パネルの欄に打っているあいだに、アプリの入力欄でカーソルが動いた（入力欄をタップした等）。入力先をアプリに戻す
            if (newSelStart != oldSelStart || newSelEnd != oldSelEnd) stopAgentEditing()
            return
        }
        if (agentPanel?.visibility == View.VISIBLE) refreshAgentTarget()
        if (composer.isEmpty) {
            updateAutoCaps()
            updateEnglishSuggestions()
            return
        }
        val length = shownComposingText().length
        var start = candidatesStart
        if (start < 0 && composingStart >= 0 && newSelStart >= composingStart && newSelEnd <= composingStart + length) {
            // 入力中の文字の中をタップしただけで入力中の状態を解く入力欄がある。同じ場所を入力中に戻す
            start = composingStart
            currentInputConnection?.setComposingRegion(start, start + length)
        }
        // 入力中にカーソルが入力中の文字の外へ動いたら（別の場所をタップした等）、入力中の状態を捨てる
        val end = if (candidatesStart >= 0) candidatesEnd else start + length
        if (start < 0 || newSelStart < start || newSelEnd > end) {
            clearComposer()
            currentInputConnection?.finishComposingText()
            refreshComposing(updateEditor = false)
            updateAutoCaps()
            return
        }
        composingStart = start
        // 入力中の文字の途中にカーソルが来たら、先頭からそこまでを変換する範囲にする。
        // 自分で書き換えた直後の知らせと、書き換える前の長さのままの古い知らせは使わない
        // ライブ表示中は、漢字の位置をかなの位置に対応付けられないので範囲選択に使わない
        val liveShown = prefs.liveConversion && liveSurface != null && activeRange() == null
        if (!liveShown && formPreview == null && SystemClock.uptimeMillis() >= ownSelectionUntil && end - start == length) {
            setRange(newSelEnd - start)
        }
    }

    private fun clearComposer() {
        composer.clear()
        rangeEnd = null
        composingStart = -1
        candidateReading = ""
        outerContext = null
        latinRun = false
        formPreview = null
        clearLive()
    }

    private fun clearLive() {
        liveSurface = null
        liveReading = ""
        liveProvisional = null
        liveProvisionalReading = ""
        liveCandidates = emptyList()
        liveIndex = 0
        liveManualSelection = false
        selectFirstPending = false
    }

    /** ライブ変換で、いま入力欄に出す文字列。文全体の仮表示があればそれを優先する */
    private fun liveDisplay(): String {
        if (!prefs.liveConversion || activeRange() != null) return composer.display
        val kana = composer.kana
        val provisional = liveProvisional
        if (provisional != null && kana.startsWith(liveProvisionalReading)) {
            return provisional + kana.substring(liveProvisionalReading.length) + composer.pendingText
        }
        val surface = liveSurface ?: return composer.display
        if (!kana.startsWith(liveReading)) return composer.display
        return surface + kana.substring(liveReading.length) + composer.pendingText
    }

    /** 表示の中で、いま確定対象にしている最初の文節の長さ（文字数） */
    private fun liveFocusLength(display: String): Int =
        LiveText.focusLength(display, liveSurface, liveProvisional != null)

    /** 最初の文節の候補をセットする。文全体の仮表示とは別に持つ */
    private fun applyLivePrefix(reading: String, candidates: List<String>) {
        if (!prefs.liveConversion || activeRange() != null || candidates.isEmpty()) {
            clearLive()
            return
        }
        val sameReading = liveReading == reading
        val previous = if (sameReading && liveManualSelection) liveCandidates.getOrNull(liveIndex) else null
        liveReading = reading
        liveCandidates = candidates
        val keptIndex = previous?.let { candidates.indexOf(it) } ?: -1
        liveIndex = if (keptIndex >= 0) keptIndex else 0
        liveSurface = candidates[liveIndex]
        liveManualSelection = keptIndex >= 0
        if (selectFirstPending) {
            // スペースの初回。候補が届いたら1位を明示的に選ぶ
            selectFirstPending = false
            liveIndex = 0
            liveSurface = candidates[0]
            liveManualSelection = true
        }
    }

    /** いま変換する範囲の文字数。範囲を決めていなければ null */
    private fun activeRange(): Int? = rangeEnd?.takeIf { it in 1 until composer.display.length && it <= composer.kanaLength }

    /** 変換の対象の読み（範囲を決めていればその部分だけ） */
    private fun targetReading(): String = activeRange()?.let { composer.readingPrefix(it) } ?: composer.reading

    /**
     * 変換に渡す読み。ライブ変換でローマ字を打ちかけているとき（「…かk」）は、打ちかけを除いたかなまでを変換する。
     * 打ちかけのまま止まっても（打ち間違いの子音が残っても）、そこまでは変換され続ける
     */
    private fun requestReading(): String =
        if (prefs.liveConversion && activeRange() == null && composer.hasPending) composer.kana else targetReading()

    /**
     * ライブ変換でエンジンに渡す読み。最初の文節だけを変換し、残りは入力中として表示する。
     * 文節の切れ目が分からなければ、これまで通り文全体。
     */
    private fun conversionReading(): String {
        val range = activeRange()
        if (range != null) return composer.readingPrefix(range)
        if (!prefs.liveConversion) return composer.reading
        val kana = composer.kana
        if (kana.isEmpty()) return composer.reading
        // 文節境界が取れないときは、最初の語の終わりまでを試す。
        // どちらも取れなければ、保留中のローマ字を含む reading ではなく、確定したかな全体を返す。
        val clause = engine.firstClauseEnd(kana)
        val end = if (clause in 1 until composer.kanaLength) clause else engine.firstWordEnd(kana)
        return if (end in 1 until composer.kanaLength) composer.readingPrefix(end) else kana
    }

    private fun targetRomaji(): String = activeRange()?.let { composer.romajiPrefix(it) } ?: composer.romaji

    /** 変換する範囲を、先頭から end 文字にする。端まで来たら範囲なし（すべて）に戻す */
    private fun setRange(end: Int) {
        val length = composer.display.length
        val next = when {
            end <= 0 || end >= length -> null
            // 打ちかけのローマ字の途中では区切れないので、その手前まで
            else -> end.coerceAtMost(composer.kanaLength).takeIf { it > 0 }
        }
        if (next == rangeEnd) return
        rangeEnd = next
        refreshComposing(resetCandidates = true)
    }

    /** 変換する範囲を左右に伸び縮みさせる */
    private fun moveRange(delta: Int) {
        val length = composer.display.length
        val kana = composer.kanaLength
        val current = activeRange() ?: if (kana < length) kana + 1 else length
        val next = current + delta
        setRange(if (next > kana) length else next.coerceAtLeast(1))
    }

    // ---- キー入力 ----

    /** 文字を書き込む先。エージェントパネルの入力欄に打っているあいだはその欄、それ以外はアプリの入力欄 */
    private fun editTarget(): InputConnection? = if (agentEditing) agentPanel?.connection else currentInputConnection

    /**
     * 削除・カーソル移動などのキーを送る。エージェントパネルの入力欄に打っているあいだは、その欄の中で行う
     * （キーイベントはアプリにしか届かないため）
     */
    private fun sendEditKey(code: Int) {
        if (!agentEditing) {
            sendDownUpKeyEvents(code)
            return
        }
        val ic = agentPanel?.connection ?: return
        val text = agentPanel?.ownText.orEmpty()
        val sel = ic.getTextBeforeCursor(text.length, 0)?.length ?: text.length
        when (code) {
            KeyEvent.KEYCODE_DEL -> if (!ic.getSelectedText(0).isNullOrEmpty()) ic.commitText("", 1) else ic.deleteSurroundingText(1, 0)
            KeyEvent.KEYCODE_DPAD_LEFT -> (sel - 1).coerceAtLeast(0).let { ic.setSelection(it, it) }
            KeyEvent.KEYCODE_DPAD_RIGHT -> (sel + 1).coerceAtMost(text.length).let { ic.setSelection(it, it) }
            else -> Unit
        }
    }

    /** 確定した文字を文脈として覚える。エージェントパネルの入力欄に打った文字は、アプリの文脈に入れない */
    private fun trackCommit(text: String) {
        if (!agentEditing) tracker.onCommit(text)
    }

    private fun trackDelete(count: Int) {
        if (!agentEditing) tracker.onDeleteBeforeCursor(count)
    }

    private fun onKey(action: KeyAction) {
        handleKey(action)
        if (agentPanel?.visibility == View.VISIBLE) {
            // 文字を変えるキーを打ったら、クリップボード等の固定対象ではなく現在の入力を対象にする
            when (action) {
                is KeyAction.Text, is KeyAction.Symbol, is KeyAction.Arrow, is KeyAction.CursorMove,
                KeyAction.Backspace, KeyAction.Space, KeyAction.Enter, KeyAction.ToggleMode ->
                    agentOverrideText = null
                else -> Unit
            }
            refreshAgentTarget()
        }
    }

    private fun handleKey(action: KeyAction) {
        val kb = keyboard ?: return
        deleted = false
        // 文字種ボタンで切り替えて見せている途中に Enter 以外を押したら、変換の表示に戻してから続ける
        if (formPreview != null && action != KeyAction.Enter && action != KeyAction.Shift) {
            formPreview = null
            updateComposingText()
        }
        when (action) {
            is KeyAction.Text -> {
                val c = if ((kb.shifted || kb.capsLock) && action.c.isLetter()) action.c.uppercaseChar() else action.c
                if (kb.mode == KeyboardView.Mode.ALPHA) {
                    commitText(c.toString())
                    // カーソルの知らせ（onUpdateSelection）を待たずに予測を出し直す。Chrome などは、日本語を確定したあと
                    // 入力をやり直すことがあり、知らせが来ないまま予測が出ないことがあった
                    updateEnglishSuggestions()
                } else if (c.isDigit()) {
                    rangeEnd = null
                    liveManualSelection = false
                    composer.typeLiteral(if (prefs.fullWidthDigits) CharForms.toFullWidthDigits(c.toString()) else c.toString())
                    refreshComposing()
                } else {
                    // 続きを打ったら、範囲は解いて末尾に足す
                    rangeEnd = null
                    liveManualSelection = false
                    if (c in 'A'..'Z') latinRun = true
                    if (latinRun) composer.typeLiteral(c.toString()) else composer.type(c)
                    refreshComposing()
                }
                if (kb.shifted && !kb.capsLock) kb.shifted = false
                updateAutoCaps()
            }
            is KeyAction.Symbol -> {
                // 入力中なら入力中の文字に足して一緒に変換する。入力中でなければそのまま入れる
                if (kb.mode == KeyboardView.Mode.KANA && !composer.isEmpty) {
                    rangeEnd = null
                    liveManualSelection = false
                    composer.typeLiteral(action.text)
                    refreshComposing()
                } else {
                    commitText(action.text)
                }
                if (kb.shifted && !kb.capsLock) kb.shifted = false
                updateAutoCaps()
            }
            KeyAction.Backspace -> {
                val range = activeRange()
                if (range != null) {
                    // 範囲を決めているときは、範囲の最後の文字を消す
                    clearLive()
                    composer.deleteCharAt(range - 1)
                    rangeEnd = (range - 1).takeIf { it > 0 }
                    deleted = true
                    refreshComposing(resetCandidates = true)
                } else if (!composer.isEmpty) {
                    // 削除の直後はひらがなを見せる。次の変換結果でまたライブ表示に戻る
                    clearLive()
                    composer.backspace()
                    deleted = true
                    refreshComposing()
                } else {
                    sendEditKey(KeyEvent.KEYCODE_DEL)
                    trackDelete(1)
                    updateAutoCaps()
                }
            }
            KeyAction.Shift -> {
                // 2回続けて押したら大文字を固定、固定中に押したら解除
                val now = SystemClock.uptimeMillis()
                when {
                    kb.capsLock -> { kb.capsLock = false; kb.shifted = false }
                    kb.shifted && now - lastShiftAt < DOUBLE_TAP_MS -> kb.capsLock = true
                    else -> kb.shifted = !kb.shifted
                }
                lastShiftAt = now
            }
            KeyAction.Space -> {
                // ライブ変換中はスペースで候補選択に入る。初回は1位を選び、2回目以降は次へ送る。
                // 確定は Enter（選択中の文節だけ確定する）。
                when {
                    // Shift で英字を打っている間は、空白も英字の続きとして入れる（確定は Enter）
                    !composer.isEmpty && latinRun -> {
                        composer.typeLiteral(" ")
                        refreshComposing()
                    }
                    !composer.isEmpty && prefs.liveConversion && activeRange() == null ->
                        if (!liveManualSelection) beginLiveSelection() else nextLiveCandidate()
                    !composer.isEmpty -> commitConversion(candidateFor(targetReading()) ?: targetReading())
                    kb.mode == KeyboardView.Mode.KANA && prefs.fullWidthSpace -> commitText("\u3000")
                    else -> commitText(" ")
                }
                updateAutoCaps()
            }
            is KeyAction.CursorMove -> {
                // 入力中のなぞりは、変換する範囲の伸び縮みに使う
                if (!composer.isEmpty) {
                    moveRange(action.delta)
                } else {
                    val code = if (action.delta > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                    repeat(kotlin.math.abs(action.delta)) { sendEditKey(code) }
                }
            }
            KeyAction.ImePicker -> getSystemService(InputMethodManager::class.java).showInputMethodPicker()
            is KeyAction.Arrow -> {
                // ライブ変換中は、左右で候補を前後に選ぶ
                if (!composer.isEmpty && prefs.liveConversion && activeRange() == null &&
                    (action.dir == FlickDirection.LEFT || action.dir == FlickDirection.RIGHT)
                ) {
                    if (action.dir == FlickDirection.LEFT) previousLiveCandidate() else nextLiveCandidate()
                    return
                }
                // ライブ変換でないときは、入力中の左右は変換する範囲の伸び縮み
                if (!composer.isEmpty && (action.dir == FlickDirection.LEFT || action.dir == FlickDirection.RIGHT)) {
                    moveRange(if (action.dir == FlickDirection.LEFT) -1 else 1)
                    return
                }
                if (!composer.isEmpty) commitText(flushText())
                sendEditKey(
                    when (action.dir) {
                        FlickDirection.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
                        FlickDirection.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
                        FlickDirection.UP -> KeyEvent.KEYCODE_DPAD_UP
                        FlickDirection.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
                    },
                )
            }
            KeyAction.Enter -> {
                val form = formText()
                if (composer.isEmpty) {
                    performEnter()
                } else if (form != null) {
                    // 文字種ボタンで選んだ文字種で確定する
                    formPreview = null
                    commitConversion(form)
                } else if (prefs.liveConversion && activeRange() == null) {
                    if (!liveManualSelection) {
                        // スペースを押していないときは、仮表示をすべて正解としてまとめて確定する
                        Log.d(LOG_CONTEXT, "enter commit all full=${composer.kana.length}")
                        commitText(liveDisplay())
                    } else {
                        // スペースで選んだ候補を確定する。全文候補を選んでいれば全文、
                        // 最初の文節を選んでいればその文節だけを確定する
                        val prefix = conversionReading()
                        val surface = liveSurface
                        Log.d(LOG_CONTEXT, "enter live=${liveReading.length} prefix=${prefix.length} full=${composer.kana.length}")
                        when {
                            surface != null && liveReading == composer.kana -> commitText(liveDisplay())
                            prefix.length in 1 until composer.kana.length -> {
                                val text = if (liveReading == prefix && surface != null) {
                                    surface
                                } else {
                                    composer.readingPrefix(prefix.length)
                                }
                                rangeEnd = prefix.length
                                commitConversion(text)
                            }
                            else -> commitConversion(flushText())
                        }
                    }
                } else {
                    commitConversion(flushText())
                }
            }
            KeyAction.ToggleMode -> {
                if (!composer.isEmpty) commitText(flushText())
                kb.mode = if (kb.mode == KeyboardView.Mode.KANA) KeyboardView.Mode.ALPHA else KeyboardView.Mode.KANA
                kb.capsLock = false
                kb.shifted = false
                updateAutoCaps()
                updateEnglishSuggestions()
            }
        }
    }

    private fun onToolbar(button: ToolbarButton) {
        val ic = currentInputConnection ?: return
        if (button != ToolbarButton.AGENT && agentPanel?.visibility == View.VISIBLE) {
            hideAgentPanel()
        }
        when (button) {
            ToolbarButton.SYMBOLS -> setSymbolPanel(symbolPanel?.visibility != View.VISIBLE)
            ToolbarButton.AGENT -> setAgentPanel(agentPanel?.visibility != View.VISIBLE)
            ToolbarButton.CURSOR_LEFT -> if (composer.isEmpty) sendEditKey(KeyEvent.KEYCODE_DPAD_LEFT) else moveRange(-1)
            ToolbarButton.CURSOR_RIGHT -> if (composer.isEmpty) sendEditKey(KeyEvent.KEYCODE_DPAD_RIGHT) else moveRange(1)
            ToolbarButton.SELECT_ALL -> ic.performContextMenuAction(android.R.id.selectAll)
            ToolbarButton.CUT -> ic.performContextMenuAction(android.R.id.cut)
            ToolbarButton.COPY -> ic.performContextMenuAction(android.R.id.copy)
            ToolbarButton.TYPE_CLIPBOARD -> {
                // 貼り付けではなく文字として打ち込むので、貼り付けを禁止している欄にも入る。
                // 打った文字ではないので変換の文脈には足さない
                val clip = getSystemService(ClipboardManager::class.java).primaryClip
                val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
                if (!text.isNullOrEmpty()) ic.commitText(text, 1)
            }
            ToolbarButton.SETTINGS -> startActivity(
                Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            ToolbarButton.HIDE -> requestHideSelf(0)
        }
    }

    /** 絵文字・記号の一覧を開く・閉じる。キーボードと同じ場所に重ねて出す */
    private fun setSymbolPanel(open: Boolean) {
        val panel = symbolPanel ?: return
        val kb = keyboard ?: return
        if (open) {
            if (!composer.isEmpty) commitText(flushText())
            panel.layoutParams = panel.layoutParams.apply { height = kb.height }
            panel.visibility = View.VISIBLE
            panel.open()
        } else {
            panel.visibility = View.GONE
        }
    }

    private fun commitSymbol(s: String) {
        commitText(s)
        prefs.addRecentSymbol(s)
    }

    /** エージェントパネルを開く・閉じる。キーボードは隠さず、上に入力欄を出す */
    private fun setAgentPanel(open: Boolean) {
        val panel = agentPanel ?: return
        if (!open) {
            hideAgentPanel()
            return
        }
        agentSerial++
        if (field?.isSecret == true) {
            hideAgentPanel()
            return
        }
        val ic = currentInputConnection ?: return
        // 変換中でも、選択テキストは確定より先に読む（確定で選択が消えるため）
        val selected = ic.getSelectedText(0)?.toString().orEmpty()
        if (!composer.isEmpty) commitText(flushText())
        setSymbolPanel(false)
        setExpanded(false)
        agentOverrideText = selected.ifBlank { null }
        pendingIntent = null
        // 前回パネルの欄に書いた文字は持ち越さない（対象を決める前に消す）
        panel.setOwnText("")
        val target = currentAgentText()
        lastAgentText = target
        panel.open(target)
        inputRoot?.requestLayout()
        // 固定アクションはモデル不要。コマンドに備えて、設定済みなら裏で読み込む
        if (prefs.agentEnabled && Lfm3Model.isDownloaded(this) && !tagger.isBound) tagger.start()
    }

    /** パネルの入力欄をタップした：キーボードの入力先をパネルの欄にする。アプリで入力中の文字は先に確定する */
    private fun startAgentEditing() {
        val panel = agentPanel ?: return
        if (agentEditing || panel.visibility != View.VISIBLE) return
        if (!composer.isEmpty) commitText(flushText())
        agentEditing = true
        panel.setEditing(true)
        clearComposer()
        refreshComposing(updateEditor = false)
        updateEnglishSuggestions()
    }

    /** キーボードの入力先をアプリの入力欄に戻す。パネルの欄で入力中の文字は、読みのまま欄に残す */
    private fun stopAgentEditing(refresh: Boolean = true) {
        if (!agentEditing) return
        agentPanel?.connection?.finishComposingText()
        clearComposer()
        agentEditing = false
        agentPanel?.setEditing(false)
        refreshComposing(updateEditor = false)
        if (refresh) refreshAgentTarget(force = true)
    }

    private fun hideAgentPanel() {
        val panel = agentPanel ?: return
        stopAgentEditing(refresh = false)
        panel.visibility = View.GONE
        panel.clearStatus()
        inputRoot?.requestLayout()
        agentSerial++
        agentRequestId?.let { tagger.cancel(it) }
        agentRequestId = null
        pendingIntent = null
        agentOverrideText = null
        lastAgentText = ""
    }

    /** カーソルより前の最後の行（改行がなければ直前の500文字） */
    private fun currentLineBeforeCursor(ic: android.view.inputmethod.InputConnection): String {
        val before = ic.getTextBeforeCursor(2000, 0)?.toString().orEmpty()
        if (before.isBlank()) return ""
        val line = before.substring(before.lastIndexOf('\n') + 1).trim()
        return (line.ifEmpty { before.trim() }).takeLast(500)
    }

    /** パネルの対象。パネルの欄に書いた文字 → 固定対象（選択テキスト）→ アプリの選択テキスト → カーソル前の1行 */
    private fun currentAgentText(): String {
        agentPanel?.ownText?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.take(4000) }
        agentOverrideText?.let { return it }
        val ic = currentInputConnection ?: return ""
        val selected = ic.getSelectedText(0)?.toString().orEmpty()
        return if (selected.isNotEmpty()) selected.take(4000) else currentLineBeforeCursor(ic)
    }

    /** 入力が変わったら、パネルの表示と使える操作を更新する */
    private fun refreshAgentTarget(force: Boolean = false) {
        val panel = agentPanel ?: return
        if (panel.visibility != View.VISIBLE) return
        val text = currentAgentText()
        if (!force && text == lastAgentText) return
        if (!force) {
            agentSerial++
            agentRequestId?.let { tagger.cancel(it) }
            agentRequestId = null
            pendingIntent = null
            panel.clearStatus()
        }
        lastAgentText = text
        panel.setTarget(text)
        inputRoot?.requestLayout()
    }

    private fun pasteAgentClipboard() {
        val panel = agentPanel ?: return
        if (panel.visibility != View.VISIBLE) return
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            panel.showError("クリップボードが空です。")
            return
        }
        val value = text.take(4000)
        // パネルの欄に入れて、続けて書き足せるよう入力先もパネルの欄にする
        startAgentEditing()
        clearComposer()
        panel.setOwnText(value)
        agentSerial++
        agentRequestId?.let { tagger.cancel(it) }
        agentRequestId = null
        pendingIntent = null
        lastAgentText = value
        panel.clearStatus()
        panel.setTarget(value)
        inputRoot?.requestLayout()
    }

    private fun runExternalAction(action: ExternalAction) {
        val panel = agentPanel ?: return
        if (panel.visibility != View.VISIBLE) return
        val text = currentAgentText()
        if (text.isBlank()) {
            panel.showError("文章がありません。入力するか「貼り付け」を押してください。")
            return
        }
        pendingIntent = null
        val intent = ExternalIntents.build(this, action, text)
        if (intent == null) {
            panel.showError("この操作に必要な情報が見つかりません。")
            return
        }
        if (ExternalIntents.needsConfirmation(action)) {
            pendingIntent = intent
            panel.showPreview("${action.label}を実行しますか？")
        } else {
            launchExternal(intent)
        }
    }

    private fun launchExternal(intent: Intent) {
        val panel = agentPanel ?: return
        if (ExternalIntents.launch(this, intent)) {
            hideAgentPanel()
        } else {
            panel.showError("対応するアプリが見つかりません。")
        }
    }

    /** 実行ボタン。プレビュー中はその操作、それ以外は自然文コマンドとして解釈する */
    private fun submitAgentPanel() {
        if (pendingIntent != null) {
            executePendingIntent()
        } else {
            runCommand()
        }
    }

    /** 自然文のコマンドを LFM3 に解釈させ、実行前にプレビューする */
    private fun runCommand() {
        val panel = agentPanel ?: return
        if (panel.visibility != View.VISIBLE) return
        val command = currentAgentText()
        if (command.isBlank()) {
            panel.showError("文章がありません。入力するか「貼り付け」を押してください。")
            return
        }
        if (command.length > IntentPrompt.MAX_COMMAND_CHARS) {
            panel.showError("コマンドが長すぎます（${IntentPrompt.MAX_COMMAND_CHARS}文字まで）")
            return
        }
        if (!prefs.agentEnabled) {
            panel.showError("設定の「エージェント」でオンにしてください。")
            return
        }
        if (!Lfm3Model.isDownloaded(this)) {
            panel.showError("LFM3 モデルがありません。設定の「エージェント」からダウンロードしてください。")
            return
        }
        if (!tagger.isReady()) {
            if (!tagger.isBound) tagger.start()
            panel.showError("モデルを準備中です。少し待ってからもう一度お試しください。")
            return
        }
        panel.showLoading("コマンドを解釈中…")
        val serial = ++agentSerial
        val fieldToken = taggerFieldToken
        agentRequestId = tagger.command(command, TaggerClient.DEFAULT_COMMAND_TIMEOUT_MS) { call ->
            if (serial != agentSerial || fieldToken != taggerFieldToken || panel.visibility != View.VISIBLE) {
                return@command
            }
            agentRequestId = null
            if (call == null) {
                panel.showError("コマンドを解釈できませんでした。")
                return@command
            }
            if (call is IntentCall.None) {
                pendingIntent = null
                panel.showStatus(call.message)
                return@command
            }
            val start = if (call is IntentCall.Calendar) parseDateTime(call.start) else null
            val end = if (call is IntentCall.Calendar) parseDateTime(call.end) else null
            if (call is IntentCall.Calendar &&
                (call.start != null && start == null || call.end != null && end == null)
            ) {
                panel.showError("日時の形式を解釈できませんでした。")
                return@command
            }
            val intent = when (call) {
                is IntentCall.External -> ExternalIntents.build(this, call.action, call.text)
                is IntentCall.Calendar -> ExternalIntents.calendar(this, call.title, start, end)
                is IntentCall.None -> null
            }
            if (intent == null) {
                panel.showError("この操作に必要な情報が見つかりません。")
                return@command
            }
            pendingIntent = intent
            panel.showPreview(IntentPrompt.describe(call) + "\n実行しますか？")
        }
    }

    private fun executePendingIntent() {
        val intent = pendingIntent ?: return
        pendingIntent = null
        launchExternal(intent)
    }

    private fun parseDateTime(value: String?): LocalDateTime? =
        value?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }

    /** 変換一覧を開く・閉じる。開くときは候補を多めに出し直す */
    private fun setExpanded(open: Boolean) {
        val panel = candidatePanel ?: return
        val kb = keyboard ?: return
        if (open && composer.isEmpty) return
        expanded = open
        candidateBar?.setExpanded(open)
        if (open) {
            panel.layoutParams = panel.layoutParams.apply { height = kb.height }
            panel.visibility = View.VISIBLE
            updatePanel()
            requestCandidates()
        } else {
            panel.visibility = View.GONE
        }
    }

    private fun updatePanel() {
        if (!expanded || composer.isEmpty) return
        val reading = targetReading()
        val romaji = targetRomaji()
        // 変換候補のあとに文字種の候補を並べる。変換候補と同じものは重ねて出さない
        val forms = listOf(
            CandidatePanel.Item(CharForms.toKatakana(reading), "カタカナ"),
            CandidatePanel.Item(reading, "ひらがな"),
            CandidatePanel.Item(CharForms.toHalfWidthAlnum(romaji), "英数"),
            CandidatePanel.Item(CharForms.toFullWidthAlnum(romaji), "全角英数"),
        ).filter { it.text !in currentCandidates }.distinctBy { it.text }
        candidatePanel?.setItems(
            currentCandidates.map { CandidatePanel.Item(it) } + forms,
        )
    }

    /**
     * 文字種ボタン。押すたびに入力中の文字の見せ方を切り替え、Enter で確定する。
     * カナは カナ → 元、EN は 半角英数 → 全角英数 → 元 の順
     */
    private fun commitCharForm(form: CandidateBar.CharForm) {
        if (composer.isEmpty) return
        formPreview = when (form) {
            CandidateBar.CharForm.KATAKANA -> if (formPreview == FormPreview.KATAKANA) null else FormPreview.KATAKANA
            CandidateBar.CharForm.ALPHANUMERIC -> when (formPreview) {
                FormPreview.HALF_WIDTH -> FormPreview.FULL_WIDTH
                FormPreview.FULL_WIDTH -> null
                else -> FormPreview.HALF_WIDTH
            }
        }
        updateComposingText()
    }

    /** 文字種ボタンで選んでいる文字種にした、変換の対象の文字列。選んでいなければ null */
    private fun formText(): String? = when (formPreview) {
        FormPreview.KATAKANA -> CharForms.toKatakana(targetReading())
        FormPreview.HALF_WIDTH -> CharForms.toHalfWidthAlnum(targetRomaji())
        FormPreview.FULL_WIDTH -> CharForms.toFullWidthAlnum(targetRomaji())
        null -> null
    }

    /** 入力欄にいま出している入力中の文字列 */
    private fun shownComposingText(): String {
        val form = formText()
        val range = activeRange()
        return when {
            form != null -> if (range == null) form else form + composer.display.substring(range)
            prefs.liveConversion && liveSurface != null && range == null -> liveDisplay()
            else -> composer.display
        }
    }

    /**
     * 英単語の予測を出し直す。英字入力で、入力中の文字がなく、カーソルの前が打ちかけの英単語のときだけ出す。
     * パスワード欄など・候補を出さないよう求めている欄・語の途中にカーソルがあるときは出さない
     */
    private fun updateEnglishSuggestions() {
        val bar = candidateBar ?: return
        val words = englishWords
        val f = field
        val ic = editTarget()
        // 候補を出さないよう求める欄では出さない。ただし Chrome などのアドレスバー（URL の欄）は、自分の候補を出すために
        // いつもこの指定をしているので、そこでは出す（辞書だけの予測で、打った語を覚えたりはしない）
        val noSuggestions = f?.noSuggestions == true && f.kind != FieldKind.URL
        if (words == null || ic == null || f == null || f.isSecret || noSuggestions || !prefs.englishPrediction ||
            keyboard?.mode != KeyboardView.Mode.ALPHA || !composer.isEmpty
        ) {
            bar.setSuggestions(emptyList())
            return
        }
        val after = ic.getTextAfterCursor(1, 0) ?: ""
        val word = EnglishWords.currentWord(ic.getTextBeforeCursor(MAX_ENGLISH_WORD, 0) ?: "")
        bar.setSuggestions(
            if (word.isEmpty() || EnglishWords.continuesWord(after)) emptyList() else words.complete(word, ENGLISH_SUGGESTIONS),
        )
    }

    /**
     * 英単語の予測を選んだ：打ちかけの語を置き換える。後ろに続く文字がないときだけ空白を足す
     * （日本語の文の途中や、句読点の前では足さない。メールアドレス・URL の欄でも足さない）
     */
    private fun commitSuggestion(word: String) {
        val ic = editTarget() ?: return
        val typed = EnglishWords.currentWord(ic.getTextBeforeCursor(MAX_ENGLISH_WORD, 0) ?: "")
        val kind = field?.kind
        val atEnd = ic.getTextAfterCursor(1, 0).isNullOrEmpty()
        val noSpace = !atEnd || kind == FieldKind.EMAIL || kind == FieldKind.URL
        val text = if (noSpace) word else "$word "
        ic.beginBatchEdit()
        if (typed.isNotEmpty()) ic.deleteSurroundingText(typed.length, 0)
        ic.commitText(text, 1)
        ic.endBatchEdit()
        if (typed.isNotEmpty()) trackDelete(typed.length)
        trackCommit(text)
    }

    /** 入力中の文字をすべて確定するときの文字列。範囲を決めていれば、範囲の先頭の候補と残りの読みをつなぐ */
    private fun flushText(): String {
        val range = activeRange()
        val reading = targetReading()
        val first = candidateFor(reading) ?: reading
        if (range == null) {
            if (prefs.liveConversion && liveSurface != null) return liveDisplay()
            return first
        }
        return first + composer.reading.drop(range)
    }

    /** 候補バーの1位が reading に対応しているときだけ返す。古い候補で確定しないため */
    private fun candidateFor(reading: String): String? =
        candidateBar?.first?.takeIf { candidateReading == reading }

    /** スペースの初回。候補があれば1位を明示的に選び、なければ届いたときに選ぶ */
    private fun beginLiveSelection() {
        if (liveCandidates.isNotEmpty() && composer.kana.startsWith(liveReading)) {
            liveIndex = 0
            selectLiveIndex()
            return
        }
        selectFirstPending = true
        requestCandidates()
    }

    /** スペースで次の候補へ。候補が少なければ変換一覧を開いて候補を増やす */
    private fun nextLiveCandidate() {
        Log.d(LOG_CONTEXT, "space live=${liveReading.length} full=${composer.kana.length}")
        if (liveCandidates.isNotEmpty() && !composer.kana.startsWith(liveReading)) {
            // 表示中の候補が古い読みのもの。今の文節で取り直す
            requestCandidates()
            return
        }
        if (liveCandidates.size <= 1) {
            // 文節候補がないときは、文全体の候補をスペースで送る
            if (currentCandidates.size > 1) {
                liveCandidates = currentCandidates
                liveReading = composer.kana
                liveIndex = currentCandidates.indexOf(liveSurface).coerceAtLeast(0)
            } else {
                // まだ文節候補がない。読みは候補バーに薄く出ているので、空の一覧は開かない
                if (currentCandidates.isEmpty()) return
                setExpanded(true)
                return
            }
        }
        liveIndex = (liveIndex + 1) % liveCandidates.size
        selectLiveIndex()
    }

    /** スペース/矢印で選んだ候補を、表示と候補バーに反映する */
    private fun selectLiveIndex() {
        liveSurface = liveCandidates.getOrNull(liveIndex)
        // 候補を選んだら、文全体の仮表示ではなく、選んだ文節＋残りのかなを見せる
        liveProvisional = null
        liveProvisionalReading = ""
        liveManualSelection = true
        // 候補そのものは変わっていないので、並べ直しの待ちを挟まず選択位置だけを動かす
        candidateBar?.setSelected(liveIndex)
        updatePanel()
        updateComposingText()
    }

    /** 左矢印：前の候補 */
    private fun previousLiveCandidate() {
        if (liveCandidates.isNotEmpty() && !composer.kana.startsWith(liveReading)) {
            requestCandidates()
            return
        }
        if (liveCandidates.size <= 1) return
        liveIndex = (liveIndex - 1 + liveCandidates.size) % liveCandidates.size
        selectLiveIndex()
    }

    /**
     * 候補バー・変換一覧から候補を選んだとき。
     * スペースは「候補を送るだけ」、タップは「その候補で確定」にする。
     * ただし変換結果が古い（末尾に未変換のかなやローマ字がある）ときは、確定せず表示だけ置き換える。
     */
    private fun selectCandidate(text: String) {
        formPreview = null
        val liveNow = prefs.liveConversion && activeRange() == null && !composer.isEmpty
        // 候補バーの候補は、出したときの読み（candidateReading）に対応している。その読みの部分だけを確定し、
        // 後ろは入力中のまま続ける。打ち続けて読みが伸びたあとに前の文節の候補を押しても、後ろを消さない
        val reading = candidateReading
        if (liveNow && text in currentCandidates && reading.isNotEmpty() && composer.kana.startsWith(reading)) {
            Log.d(LOG_CONTEXT, "select candidate reading=${reading.length} full=${composer.kana.length} pending=${composer.hasPending}")
            if (reading.length < composer.display.length) rangeEnd = reading.length
            commitConversion(text)
            return
        }
        if (liveNow) {
            // 辞書の文節境界を取り直す。辞書ロード前の全文結果が残っていても、全体確定しないようにする
            val prefixReading = conversionReading()
            val prefix = prefixReading.length
            Log.d(LOG_CONTEXT, "select live=${liveReading.length} prefix=$prefix full=${composer.kana.length} pending=${composer.hasPending}")
            if (liveReading.length > prefix) {
                // 古い全文候補。まず今の文節で候補を取り直す
                requestCandidates()
                return
            }
            if (!composer.hasPending && liveReading == prefixReading &&
                prefix in 1 until composer.kana.length && composer.kana.startsWith(prefixReading)
            ) {
                // 最初の文節だけを確定し、後ろは入力中として続ける（azooKey の prefixCandidateCommited と同じ）
                rangeEnd = prefix
                commitConversion(text)
                return
            }
            if (!composer.hasPending && composer.kana == prefixReading) {
                commitConversion(text)
                return
            }
        }
        if (liveNow && text in currentCandidates) {
            // どの読みに対する候補か分からなくなっている（打ち続けて候補を出し直している途中など）。入力中の文字全体を
            // この候補に置き換えると後ろが消えるので、何もせず候補を取り直す
            Log.d(LOG_CONTEXT, "select ignored reading=${candidateReading.length} full=${composer.kana.length}")
            requestCandidates()
            return
        }
        if (liveNow) {
            // 変換一覧の文字種（カタカナなど）は、入力中の読み全体に対するもの
            if (text !in liveCandidates) liveCandidates = liveCandidates + text
            liveIndex = liveCandidates.indexOf(text).coerceAtLeast(0)
            liveReading = composer.kana
            liveSurface = text
            liveManualSelection = true
            candidateBar?.setSelected(liveIndex)
            updateComposingText()
        } else {
            commitConversion(text)
        }
    }

    /**
     * 変換の結果で確定する。範囲を決めていれば、その部分だけを確定して、残りは入力中のまま続けて変換する
     */
    private fun commitConversion(text: String) {
        val range = activeRange()
        val ic = editTarget()
        if (range == null || ic == null) {
            commitText(text)
            return
        }
        composer.dropPrefix(range)
        rangeEnd = null
        // 確定した部分が左の文脈に入るので、読み直す
        outerContext = null
        latinRun = false
        clearLive()
        ic.beginBatchEdit()
        ic.commitText(text, 1)
        ic.setComposingText(composer.display, 1)
        ic.endBatchEdit()
        trackCommit(text)
        if (composingStart >= 0) composingStart += text.length
        ownSelectionUntil = SystemClock.uptimeMillis() + OWN_SELECTION_MS
        setExpanded(false)
        refreshComposing(updateEditor = false, resetCandidates = true)
    }

    private fun commitText(text: String) {
        val ic = editTarget() ?: return
        ic.commitText(text, 1)
        trackCommit(text)
        clearComposer()
        setExpanded(false)
        refreshComposing(updateEditor = false)
        refreshAgentTarget()
    }

    private fun refreshComposing(updateEditor: Boolean = true, resetCandidates: Boolean = false) {
        if (updateEditor) updateComposingText()
        val composing = !composer.isEmpty
        keyboard?.converting = composing
        candidateBar?.setComposing(composing)
        if (!composing) {
            latinRun = false
            formPreview = null
            clearLive()
            engine.cancel()
            showCandidates(emptyList(), reranked = false)
            setExpanded(false)
            return
        }
        val reading = targetReading()
        // パスワード欄など、または推論の準備ができていないときは、読みそのままと文字種ボタンで入力を続ける
        if (field?.isSecret == true || !engine.isReady) {
            clearLive()
            engine.cancel()
            showCandidates(listOf(reading), reranked = false)
            updateComposingText()
            return
        }
        // Shift で打ち始めた英字だけのとき（「Mac」）は変換せず、そのまま確定できるようにする
        if (latinOnly()) {
            clearLive()
            engine.cancel()
            showCandidates(listOf(reading), reranked = false)
            updateComposingText()
            return
        }
        // 範囲を変えた直後や一部を確定した直後に、前の候補で確定してしまわないよう、新しい候補が出るまでは読みだけにする。
        // ローマ字の途中でも先に消す（消さないと、確定した部分の候補が残ったままになる）
        if (resetCandidates) {
            if (prefs.liveConversion) {
                showCandidates(emptyList(), reranked = false, hint = reading)
            } else {
                showCandidates(listOf(reading), reranked = false)
            }
        }
        // ローマ字の途中（「かk」など）は、ライブ変換なら打ちかけを除いたかなまでを変換する（[requestReading]）。
        // ライブ変換でなければ変換しない。前の候補を出したままにして、候補がちらつかないようにする
        if (composer.hasPending && activeRange() == null && (!prefs.liveConversion || composer.kana.isEmpty())) {
            engine.cancel()
            return
        }
        requestCandidates()
    }

    /** 入力欄の入力中の文字を書き直す。範囲を決めていれば、その部分に色を付けてカーソルを範囲の終わりに置く */
    private fun updateComposingText() {
        val ic = editTarget() ?: return
        val range = activeRange()
        ownSelectionUntil = SystemClock.uptimeMillis() + OWN_SELECTION_MS
        val form = formText()
        if (form != null) {
            // 文字種ボタンで選んだ文字種で見せる。範囲を決めていれば、その部分に色を付ける
            val text = SpannableString(shownComposingText())
            text.setSpan(UnderlineSpan(), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (range != null) text.setSpan(BackgroundColorSpan(RANGE_COLOR), 0, form.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ic.beginBatchEdit()
            ic.setComposingText(text, 1)
            if (range != null && composingStart >= 0) ic.setSelection(composingStart + form.length, composingStart + form.length)
            ic.endBatchEdit()
            return
        }
        if (range == null) {
            val display = liveDisplay()
            val live = prefs.liveConversion && liveSurface != null && activeRange() == null
            if (!live) {
                ic.setComposingText(display, 1)
                return
            }
            // 全体に入力中の下線を付ける。スペースで候補を選び始めたら、確定対象の最初の文節に青い背景も付ける
            val text = SpannableString(display)
            text.setSpan(UnderlineSpan(), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val focus = if (liveManualSelection) liveFocusLength(display) else 0
            if (focus > 0) {
                text.setSpan(BackgroundColorSpan(RANGE_COLOR), 0, focus, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            ic.setComposingText(text, 1)
            return
        }
        val text = SpannableString(composer.display)
        text.setSpan(UnderlineSpan(), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(BackgroundColorSpan(RANGE_COLOR), 0, range, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        ic.beginBatchEdit()
        ic.setComposingText(text, 1)
        if (composingStart >= 0) ic.setSelection(composingStart + range, composingStart + range)
        ic.endBatchEdit()
    }

    /** Shift で打ち始めた英字だけを入力している（かなを含まない） */
    private fun latinOnly(): Boolean = latinRun && composer.reading.none { it in 'ぁ'..'ゖ' }

    private fun requestCandidates() {
        if (composer.isEmpty || field?.isSecret == true || !engine.isReady || latinOnly()) return
        if (composer.hasPending && activeRange() == null && (!prefs.liveConversion || composer.kana.isEmpty())) return
        scheduleTagger()
        val requestedAt = SystemClock.elapsedRealtime()
        val branches = if (expanded) ConversionEngine.BRANCHES_EXPANDED else ConversionEngine.BRANCHES
        val (left, right) = conversionContext()
        val reading = requestReading()
        val live = prefs.liveConversion && activeRange() == null
        val hasVerifier = prefs.engineConfig.verifier != null
        // ライブ変換では、最初の文節（辞書で見た切れ目まで）の候補も一緒に求める。辞書を引くのは推論のスレッド
        val immediate = deleted
        deleted = false
        engine.request(
            reading, left, right, branches, tags = taggerTags, clauseOf = if (live) composer.kana else null, immediate = immediate,
        ) { result ->
            if (composer.isEmpty || result.reading != requestReading()) return@request
            // ライブ表示は、下書きではなく確かめ直した結果だけを使う（途中で2回書き換えない）
            if (live && !result.reranked && hasVerifier) return@request
            // 文節の切れ目がまだ分からないときは、文全体の変換候補を出さず、読みのままにする。
            // 文全体の候補（「ニューラルネットワークは」など）を一度出してから文節候補に切り替えると、
            // 候補がくっついたり分かれたりして見えるため。
            val prefixReading = result.clause?.reading.orEmpty()
            // 読みで出す記号（「みぎ」→「→」）も混ぜる
            val prefixCandidates = result.clause?.candidates?.let { SymbolReadings.mixIn(it, prefixReading) }.orEmpty()
            Log.d(LOG_CONTEXT, "live result ${SystemClock.elapsedRealtime() - requestedAt}ms reranked=${result.reranked} full=${composer.kana.length} prefix=${prefixReading.length} candidates=${prefixCandidates.size}")
            // すでに出している文節のほうが長いなら、短い候補に戻さない（打鍵のたびにちらつかないように）
            val keepPrevious = live && LiveText.shouldKeepPrevious(
                liveReading = liveReading,
                kana = composer.kana,
                kanaLength = composer.kanaLength,
                prefixReading = prefixReading,
                hasLiveCandidates = liveCandidates.isNotEmpty(),
            )
            if (prefixCandidates.isNotEmpty() && !keepPrevious) applyLivePrefix(prefixReading, prefixCandidates)
            // 文全体の1位は、確定せず「仮表示」に使う。
            // モデルが勝手に足した末尾の句読点（「こんにちは。」の「。」）は、入力していなければ外す
            if (live && !liveManualSelection && result.candidates.isNotEmpty()) {
                liveProvisional = LiveText.provisional(result.candidates, result.reading)
                liveProvisionalReading = result.reading
            }
            val livePrefix = when {
                keepPrevious -> liveCandidates
                prefixCandidates.isNotEmpty() -> prefixCandidates
                else -> emptyList()
            }
            // ライブ中は、モデルが足した末尾の句読点を候補からも外す
            val fullCandidates = SymbolReadings.mixIn(
                if (live) {
                    result.candidates.map { LiveText.stripUnrequestedPunctuation(it, result.reading) }.distinct()
                } else {
                    result.candidates
                },
                result.reading,
            )
            val candidates = when {
                livePrefix.isNotEmpty() -> livePrefix
                // 文節がまだ決まらないときも、変換候補は出す（出さないと変換できない）。
                // 文節が決まったら、上の livePrefix に切り替える
                else -> withReading(fullCandidates, result.reading)
            }
            // 候補が本当にないときだけ、読みを薄い色で出す
            val hint = if (live && candidates.isEmpty()) composer.kana else null
            // スペースの初回で文節候補がまだ無いときは、文全体の1位を選んでおく。
            // 文節候補がある場合は上の applyLivePrefix が先に1位を選ぶので、ここには来ない
            if (live && selectFirstPending && candidates.isNotEmpty()) {
                selectFirstPending = false
                liveCandidates = candidates
                liveReading = composer.kana
                liveIndex = 0
                liveSurface = candidates[0]
                liveManualSelection = true
            }
            // 候補バーに出す候補が、いまの読みに対応しているかを覚えておく。
            // 打鍵直後に古い候補で確定して、新しいかなを消さないため
            candidateReading = when {
                live && livePrefix.isNotEmpty() -> if (keepPrevious) liveReading else prefixReading
                else -> result.reading
            }
            // 選んでいる候補の枠は、スペースなどで候補を選び始めてから出す
            val selected = if (live && !liveManualSelection) CandidateBar.NO_SELECTION else liveIndex
            showCandidates(candidates, result.reranked, selected = selected, hint = hint)
            updateComposingText()
        }
    }

    /**
     * 入力が止まってからタグを作る。打鍵のたびには動かさない。
     * タグは次の変換から使う（届くのが遅れて候補をちらつかせないため）。
     */
    private fun scheduleTagger() {
        taggerHandler.removeCallbacks(taggerRunnable)
        // 打ち続けているあいだはタグを作らない。作りかけなら止めて、変換に CPU を空ける
        taggerRequestId?.let { tagger.cancel(it) }
        taggerRequestId = null
        if (!prefs.agentEnabled || composer.isEmpty || field?.isSecret == true ||
            agentPanel?.visibility == View.VISIBLE
        ) return
        val sinceLast = SystemClock.elapsedRealtime() - taggerRequestedAt
        val wait = maxOf(TAGGER_IDLE_MS, TAGGER_MIN_INTERVAL_MS - sinceLast)
        taggerHandler.postDelayed(taggerRunnable, wait)
    }

    private fun requestTaggerTags() {
        if (!prefs.agentEnabled || composer.isEmpty || field?.isSecret == true ||
            agentPanel?.visibility == View.VISIBLE
        ) return
        if (!tagger.isReady()) return
        val (left, _) = conversionContext()
        val reading = composer.kana
        if (left.isEmpty() && reading.length < 2) return
        val fieldToken = taggerFieldToken
        val serial = ++taggerSerial
        taggerRequestedAt = SystemClock.elapsedRealtime()
        taggerRequestId = tagger.analyze(left, reading, TAGGER_TIMEOUT_MS) { tags ->
            // 入力欄が変わった、または新しい要求が始まったら古い結果は捨てる
            if (fieldToken != taggerFieldToken || serial != taggerSerial) return@analyze
            taggerRequestId = null
            taggerTags = tags
            Log.d(LOG_CONTEXT, "tagger result tags=${tags != null}")
        }
    }

    /**
     * 変換に渡す左右の文脈。
     * 末尾で打っているときは、このキーボードがいまの入力欄で打った文字だけを使う（仕様「文脈の使い方」）。
     * 入力欄の途中に戻って打っているときは、その位置の前後の文字を入力欄から読んで使う。
     * 読むのはいま入力している欄の中だけで、パスワード欄や文脈を使わないアプリでは読まない。
     */
    private fun conversionContext(): Pair<String, String> {
        if (agentEditing) {
            // エージェントパネルの入力欄に打っているときは、その欄の入力中の文字より前を文脈にする
            val own = agentPanel?.ownText.orEmpty()
            val composing = composer.display
            val before = if (own.endsWith(composing)) own.dropLast(composing.length) else own
            return before.takeLast(InputContextTracker.DEFAULT_MAX_CHARS) to ""
        }
        if (!tracker.isContextEnabled) return "" to ""
        outerContext?.let { return it }
        val context = readConversionContext()
        if (!composer.isEmpty) outerContext = context
        return context
    }

    private fun readConversionContext(): Pair<String, String> {
        val ic = currentInputConnection ?: return tracker.context to ""
        val composing = if (prefs.liveConversion && liveSurface != null && activeRange() == null) {
            liveDisplay()
        } else {
            composer.display
        }
        // 範囲を決めているときは、カーソルが入力中の文字の途中にある。カーソルの後ろに残っている入力中の文字は、
        // まだ変換していないかななので文脈には使わない（試したところ、足すとかなのままの候補が上がることがあった）
        val rest = activeRange()?.let { composing.drop(it) }.orEmpty()
        val afterAll = ic.getTextAfterCursor(MAX_RIGHT_CONTEXT + rest.length, 0)?.toString().orEmpty()
        val after = (if (afterAll.startsWith(rest)) afterAll.drop(rest.length) else afterAll).take(MAX_RIGHT_CONTEXT)
        if (after.isEmpty()) return tracker.context to ""
        // カーソルの前には入力中の文字も入っているので、その分を除く
        val before = ic.getTextBeforeCursor(InputContextTracker.DEFAULT_MAX_CHARS + composing.length, 0)?.toString().orEmpty()
        val typed = composing.dropLast(rest.length)
        val left = when {
            before.endsWith(composing) -> before.dropLast(composing.length)
            before.endsWith(typed) -> before.dropLast(typed.length)
            else -> before
        }
        return left.takeLast(InputContextTracker.DEFAULT_MAX_CHARS) to after
    }

    private fun showCandidates(
        list: List<String>,
        reranked: Boolean,
        selected: Int = 0,
        hint: String? = null,
    ) {
        if (list.isEmpty()) candidateReading = ""
        currentCandidates = list
        if (reranked) {
            candidateBar?.setReranked(list, selected, hint)
        } else {
            candidateBar?.setCandidates(list, selected = selected, hint = hint)
        }
        updatePanel()
    }

    /** 読みそのものが候補になければ最後に足す */
    private fun withReading(candidates: List<String>, reading: String): List<String> =
        if (reading in candidates) candidates else candidates + reading

    private fun performEnter() {
        // エージェントパネルの入力欄に打っているときの Enter は「実行」
        if (agentEditing) {
            submitAgentPanel()
            return
        }
        val info = currentInputEditorInfo
        val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
        val noEnterAction = (info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        if (!noEnterAction && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            currentInputConnection?.performEditorAction(action)
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            tracker.onCommit("\n")
        }
    }

    private fun enterLabelFor(info: EditorInfo): String {
        if ((info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) return "改行"
        return when (info.imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_GO -> "移動"
            EditorInfo.IME_ACTION_SEARCH -> "検索"
            EditorInfo.IME_ACTION_SEND -> "送信"
            EditorInfo.IME_ACTION_NEXT -> "次へ"
            EditorInfo.IME_ACTION_DONE -> "完了"
            else -> "改行"
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val LOG_CONTEXT = "JpKbd.Context"
        private const val DOUBLE_TAP_MS = 350L
        /** 途中に戻って打つときに読む、カーソルより後ろの文字数 */
        private const val MAX_RIGHT_CONTEXT = 50
        private const val ENGLISH_WORDS_ASSET = "en-words.txt"
        /** 英単語の予測の数と、打ちかけの語として見る文字数の上限 */
        private const val ENGLISH_SUGGESTIONS = 5
        private const val MAX_ENGLISH_WORD = 48
        /** 自分でカーソルを動かしたあと、その知らせが届ききるまで待つ時間 */
        private const val OWN_SELECTION_MS = 250L
        /** 変換する範囲に付ける色 */
        private const val RANGE_COLOR = 0x554C8DFF
        /** 入力が止まってからタグを作るまでの待ち時間 */
        private const val TAGGER_IDLE_MS = 700L
        /** タグ要求の最短間隔。連続でモデルを走らせない */
        private const val TAGGER_MIN_INTERVAL_MS = 2500L
        /** タグが返らなければタグなしで変換を続ける */
        private const val TAGGER_TIMEOUT_MS = 3500L
        /** キーボードを閉じてから、タガー（LFM3）を止めるまでの時間 */
        private const val TAGGER_IDLE_STOP_MS = 3 * 60_000L
    }
}
