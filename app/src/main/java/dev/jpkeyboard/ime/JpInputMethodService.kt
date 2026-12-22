package dev.jpkeyboard.ime

import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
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
import android.widget.Toast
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
import dev.jpkeyboard.input.LatinRun
import dev.jpkeyboard.input.PinnedWords
import dev.jpkeyboard.input.UserWord
import dev.jpkeyboard.input.EnglishWords
import dev.jpkeyboard.input.UserEnglishWords
import dev.jpkeyboard.input.SymbolReadings
import dev.jpkeyboard.keyboard.AgentPanel
import dev.jpkeyboard.keyboard.CandidateBar
import dev.jpkeyboard.keyboard.CandidatePanel
import dev.jpkeyboard.keyboard.ClipboardPanel
import dev.jpkeyboard.keyboard.FlickDirection
import dev.jpkeyboard.keyboard.KeyAction
import dev.jpkeyboard.keyboard.KeyboardTheme
import dev.jpkeyboard.keyboard.KeyboardView
import dev.jpkeyboard.keyboard.SymbolPanel
import dev.jpkeyboard.keyboard.ToolbarButton
import dev.jpkeyboard.otp.GmailImap
import dev.jpkeyboard.otp.OneTimeCodeStore
import dev.jpkeyboard.otp.SmsCodeReader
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
    /** 認証コードが届いたとき・古くなったときに、候補バーを出し直す */
    private val codeListener: () -> Unit = { updateOneTimeCode() }
    private val codeExpiry = Runnable { updateOneTimeCode() }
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
    private var clipboardPanel: ClipboardPanel? = null
    private var agentPanel: AgentPanel? = null
    /** キーボードを含むIME全体のルート。パネルの表示で高さが変わったときに再配置する */
    private var inputRoot: View? = null
    /** キーボードと、キーボードの場所に重ねる一覧（変換一覧・絵文字・クリップボード）を入れる枠 */
    private var keyArea: FrameLayout? = null
    /**
     * キーボードの入力先にしている、キーボード自身の入力欄（エージェントの欄・絵文字の検索欄）。null ならアプリの入力欄。
     * 欄にしているあいだは、確定・入力中の文字・削除・カーソル移動をすべてその欄（[OwnField.connection]）に向ける
     */
    private var ownField: dev.jpkeyboard.keyboard.OwnField? = null
    private val ownEditing: Boolean get() = ownField != null
    /** 絵文字の検索欄に打っているか */
    private val searchEditing: Boolean get() = ownField != null && ownField === symbolPanel?.searchField
    /** 絵文字の検索の要求（LFM3 に言葉を考えさせている間） */
    private var symbolSearchRequest: Int? = null
    private var symbolSearchSerial = 0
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
    /** 登録した語（よみ to 語）と事前正規化済みの検索索引 */
    private var userWords: List<UserWord> = emptyList()
    private var userWordsVersion: Long = -1L
    private var pinnedIndex: PinnedWords.Index = PinnedWords.Index(emptyList())
    /** 文脈除外パッケージ集合のキャッシュ（毎回の Set 演算アロケーションを防ぐ） */
    private var cachedBrowsers: Set<String> = emptySet()
    private var cachedAllowedBrowsers: Set<String>? = null
    private var cachedExtraExcluded: Set<String>? = null
    private var cachedExcludedPackages: Set<String> = emptySet()
    /** 英字入力の handleKey 直後に届く onUpdateSelection での二重予測・IPC を抑止する時刻 */
    private var alphaJustUpdatedAt: Long = 0L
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
    /**
     * 文全体の変換のうち、最初の文節（liveReading）より後ろの部分の表記と読み。分からなければ null。
     * 文節を選んでいる間と、文節だけを確定した直後に、残りをかなに戻さずに見せ続ける
     */
    private var liveTail: String? = null
    private var liveTailReading: String = ""
    /** 次の変換は、指が止まるのを待たずにすぐ確かめ直す（文節だけを確定した直後。続けて打っているわけではない） */
    private var refineNow = false
    /** 最後にキーを押した時刻（uptimeMillis） */
    private var lastKeyAt = 0L
    /**
     * 入力中の文字を消したあと、ライブ変換の表示を止めているか。止めている間は、かなのまま見せる
     * （変換した表示のままだと、消した直後にまた変換されて、どこまで消したのかが分かりにくい）。
     * 続けて文字を打ったら、またライブ変換の表示に戻す。候補は止めている間も求めておき、空白で選べる
     */
    private var liveSuspended = false
    /**
     * 最後に押したキーが、文字を打つキーだったか。長い入力の自動確定は、打っている間だけ行う
     * （消したあとや、空白で表示を戻して見直しているときに、先頭が勝手に確定されないように）
     */
    private var lastKeyTyped = false
    /** 文節の候補を、前後の文脈つきで並べ直してもらった（頼んだ）文節の読み。同じ文節で2回頼まない */
    private var liveRankedFor: String? = null
    /** [liveRankedFor] の読みについて、並べ直してもらった候補の並び。次の変換結果が届いても、この順を保つ */
    private var liveRanked: List<String> = emptyList()
    /** 打ちかけの「n」を「ん」として変換した結果の、反映を待たせているもの。なければ null */
    private var heldFinalN: Runnable? = null
    /** 候補バーに出している候補が対応している読み。打鍵で読みが変わったら古い候補を使わない */
    private var candidateReading: String = ""
    private var lastShiftAt = 0L
    /** 英単語の予測に使う単語の一覧。読み込みは別のスレッドで行い、終わるまでは null */
    @Volatile private var englishWords: EnglishWords? = null

    /**
     * 変換する範囲の終わり（入力中の文字の先頭から数えた文字数）。null なら入力中の文字すべて。
     * 入力欄で入力中の文字の途中をタップするか、入力中に左右の矢印を押すと決まる
     */
    /**
     * 入力中に空白キーをなぞって範囲を動かした直後か。この直後に文字を打つと、末尾ではなくその位置に入れる（挿入）。
     * 挿入は空白か改行でやめる
     */
    private var insertArmed = false

    private var rangeEnd: Int? = null
        set(value) {
            // 範囲が変わったら、前の範囲で選んでいた候補は使えない
            if (field != value) rangeChoice = null
            field = value
        }
    /**
     * 範囲を決めているときに、空白で選んでいる候補。null なら、まだ選んでいない（範囲はかなのまま見せている）。
     * 選んでいる間は、範囲の部分をこの候補で見せ、改行でこの候補を確定する
     */
    private var rangeChoice: String? = null
    private var rangeChoiceIndex = 0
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
     * 全角（かな）入力で Shift を使って大文字を打ったら、確定するまで英字のまま入れる
     * （「Mac」と打ちたいのが「Mあc」にならないように）。打ち始めの大文字まで消したら、かな入力に戻す
     */
    private val latinRun = LatinRun()

    /** 全選択して上書き・貼り付けてしまったときに、上書きする前の中身へ戻す（ツールバーの「元に戻す」） */
    private val fieldUndo = FieldUndo()
    /** 自分で戻した直後の選択の知らせで、戻した中身を覚え直さない */
    private var undoQuietUntil = 0L
    /** 選択していたか（選択が始まったときに中身を覚える） */
    private var hadSelection = false

    /** 文字種ボタンで切り替えて見せている文字種。null なら変換のまま。Enter で確定する */
    private enum class FormPreview { KATAKANA, HALF_WIDTH, FULL_WIDTH }
    private var formPreview: FormPreview? = null

    /** コピー・切り取りされたら、クリップボードの履歴に残す */
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { recordClipboard() }

    /**
     * いまのクリップボードの中身を履歴に足す。パスワードなど「見せない」印の付いたもの、パスワード欄でのコピーは残さない。
     * 既定のキーボードはクリップボードを読めるので、ほかのアプリでコピーしたものも残る
     */
    private fun recordClipboard() {
        if (!prefs.clipboardHistoryEnabled || field?.isSecret == true) return
        val clip = runCatching { getSystemService(ClipboardManager::class.java).primaryClip }.getOrNull() ?: return
        if (clip.description?.extras?.getBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE) == true) return
        val text = clip.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() ?: return
        prefs.addClipboardHistory(text)
    }

    private fun excludedPackages(): Set<String> {
        val allowed = prefs.contextAllowedBrowsers
        val extra = prefs.extraContextExcludedPackages
        if (allowed == cachedAllowedBrowsers && extra == cachedExtraExcluded) return cachedExcludedPackages
        val result = (cachedBrowsers - allowed) + extra
        cachedAllowedBrowsers = allowed
        cachedExtraExcluded = extra
        cachedExcludedPackages = result
        return result
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        getSystemService(ClipboardManager::class.java).addPrimaryClipChangedListener(clipListener)
        cachedBrowsers = BrowserPackages.query(this)
        // ブラウザは初めは文脈を使わない（設定で使うようにしたものは除く）
        tracker = InputContextTracker(excludedPackages = ::excludedPackages)
        engine = ConversionEngine(this)
        engine.prepare(prefs.engineConfig)
        tagger = TaggerClient(this)
        if (prefs.lfmNeeded && Lfm3Model.isDownloaded(this)) tagger.start()
        // 16万語ほどあるので、画面のスレッドでは読まない
        Thread({
            englishWords = runCatching { assets.open(ENGLISH_WORDS_ASSET).use { EnglishWords.load(it) } }
                .onFailure { Log.w(LOG_CONTEXT, "english words not loaded", it) }
                .getOrNull()
        }, "JpKbd.EnglishWords").start()
        // 絵文字・顔文字・記号タグ一覧を裏で先に構築しておき、初回オープン時の UI ブロックを防ぐ
        dev.jpkeyboard.keyboard.SymbolCatalog.preloadAsync(applicationContext)
        OneTimeCodeStore.addListener(codeListener)
        TypingRecorder.pressEnter = {
            recordingTyping.also { if (it) {
                // 挿入中や英字の途中では1回の Enter で確定しきらないので、入力中の文字がなくなるまで押す
                var n = 0
                do onKey(KeyAction.Enter) while (!composer.isEmpty && ++n < 4)
            } }
        }
        // LFM3 が読み込まれているときだけ、認証コードを LFM3 にも聞く（英字まじりのコードを拾うため）。
        // 読み込まれていなければ読み込ませず、ルールの結果だけを使う
        OneTimeCodeStore.refiner = { text, done ->
            // エージェントのコマンドを解釈している間は聞かない（LFM3 は1本しか動かせず、コマンドが取り消されるため）
            if (prefs.lfmOneTimeCode && agentRequestId == null && tagger.isReady()) {
                tagger.oneTimeCode(text, onResult = done)
            } else {
                done(null)
            }
        }
    }

    override fun onDestroy() {
        getSystemService(ClipboardManager::class.java).removePrimaryClipChangedListener(clipListener)
        OneTimeCodeStore.removeListener(codeListener)
        OneTimeCodeStore.refiner = null
        taggerHandler.removeCallbacks(codeExpiry)
        taggerHandler.removeCallbacks(taggerRunnable)
        taggerHandler.removeCallbacks(taggerIdleStop)
        taggerHandler.removeCallbacks(smsUnwatch)
        SmsCodeReader.unwatch(this, smsObserver)
        smsObserver = null
        GmailImap.stop()
        fieldUndo.clear()
        TypingRecorder.pressEnter = null
        dropHeldFinalN()
        tagger.stop()
        engine.release()
        super.onDestroy()
    }

    /**
     * いまのキーボードのビューを作ったときの、作り直さないと変わらない設定（字の種類、エージェントパネルの大きさを
     * 決める候補バーの高さ・文字の大きさ）。設定で変わっていたら作り直す
     */
    private var builtLook: List<Any>? = null

    private fun currentLook(): List<Any> = listOf(
        prefs.keyboardFontLatin, prefs.keyboardFontJapanese, prefs.candidateHeightDp, prefs.candidateTextScalePercent,
    )

    override fun onCreateInputView(): View {
        builtLook = currentLook()
        val bar = CandidateBar(
            this, onCandidate = ::selectCandidate, onSuggestion = ::commitSuggestion, onCharForm = ::commitCharForm,
            onToolbar = ::onToolbar, onExpand = { setExpanded(!expanded) }, onCode = ::onOneTimeCode,
            onPinned = ::commitPinned,
            onForget = ::forgetEnglishCandidate,
        )
        val kb = KeyboardView(this, ::onKey).apply {
            canMoveCursor = ::canMoveCursor
            halfWidthRun = latinRun.active
        }
        // Shift で英字を打ち始めたら、確定するまで記号も半角にする
        latinRun.onChange = { active -> keyboard?.halfWidthRun = active }
        val panel = CandidatePanel(this, onCandidate = ::selectCandidate).apply { visibility = View.GONE }
        val symbols = SymbolPanel(
            this,
            onSymbol = ::commitSymbol,
            onBackspace = { onKey(KeyAction.Backspace) },
            onClose = { setSymbolPanel(false) },
            recent = { prefs.recentSymbols },
            userKaomoji = { prefs.userKaomoji },
            onLongPress = ::openSymbolTags,
            onSearchTap = ::startSymbolSearch,
            onBlankTap = { if (searchEditing) stopOwnEditing() },
        ).apply { visibility = View.GONE }
        val clips = ClipboardPanel(
            this,
            onPick = ::commitClipboardHistory,
            onRemove = { items -> prefs.removeClipboardHistory(items) },
            confirm = { title, ok -> showKeyboardConfirm(title, onOk = ok) },
            onBackspace = { onKey(KeyAction.Backspace) },
            onClose = { setClipboardPanel(false) },
            history = { prefs.clipboardHistory },
        ).apply { visibility = View.GONE }
        val (agentSize, agentText) = AgentPanel.scalesFor(
            prefs.candidateHeightDp, prefs.candidateTextScalePercent / 100f * Prefs.TEXT_SCALE_BASE,
        )
        val agent = AgentPanel(
            this,
            onAction = ::runExternalAction,
            onExecute = ::submitAgentPanel,
            onPaste = ::pasteAgentClipboard,
            onClose = { setAgentPanel(false) },
            onInputTap = ::startAgentEditing,
            sizeScale = agentSize,
            textScale = agentText,
        ).apply { visibility = View.GONE }
        symbolPanel = symbols
        clipboardPanel = clips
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
            addView(clips, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 0))
        }
        this.keyArea = keyArea
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // エージェントはキーボードの上に出す。キーボードは隠さないので、開いたまま入力できる
            addView(agent, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(prefs.candidateHeightDp)))
            addView(keyArea, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            // Android 15 以降はキーボードも画面の下端まで描かれる。3ボタンのナビゲーションバーに重ならないよう、その分だけ持ち上げる
            background = KeyboardTheme.current(this@JpInputMethodService).paper(this@JpInputMethodService)
            // キーボードを出す途中は、ナビゲーションバーが一時的に「隠れている」扱いで 0 が届くことがある。
            // そのまま使うと下の段がバーの裏に入り、次に配置し直されるまで下にずれて見えるので、見え方に関係なく高さを取る
            setOnApplyWindowInsetsListener { v, insets ->
                // 最初に出したときは、それでも 0 が届くことがある。そのときは画面のほうから高さを取る
                val nav = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).takeIf { it != android.graphics.Insets.NONE }
                    ?: getSystemService(android.view.WindowManager::class.java).currentWindowMetrics.windowInsets
                        .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
                val cutout = insets.getInsets(WindowInsets.Type.displayCutout())
                v.setPadding(maxOf(nav.left, cutout.left), 0, maxOf(nav.right, cutout.right), maxOf(nav.bottom, cutout.bottom))
                insets
            }
        }
        inputRoot = root
        watchOutsideTouch()
        return root
    }

    /**
     * 絵文字の検索欄に打っているあいだは、キーボードの外（アプリの画面）をタップしたら絵文字の一覧に戻る。
     * キーボードの窓はキーボードの高さしかないので、外のタップは「外を触った」知らせ（ACTION_OUTSIDE）で受ける
     * （[setFullWindow] でそのあいだだけ知らせを受ける。タップそのものはアプリに届く）
     */
    private fun watchOutsideTouch() {
        val w = window.window ?: return
        val base = w.callback ?: return
        if (base is OutsideWatcher) return
        w.callback = OutsideWatcher(base)
    }

    private inner class OutsideWatcher(private val base: android.view.Window.Callback) : android.view.Window.Callback by base {
        override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
            if (event.actionMasked == android.view.MotionEvent.ACTION_OUTSIDE) {
                if (searchEditing) inputRoot?.post { if (searchEditing) stopOwnEditing() }
                return true
            }
            return base.dispatchTouchEvent(event)
        }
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
        // 同じ入力欄の作り直し（通知が来たときにアプリが入力欄を作り直すなど）でも、入力中の文字は捨てずに確定する
        if (restarting) keepComposing("restart")
        clearComposer()
        // 別の入力欄に移ったら、前の欄の中身は戻さない
        if (!restarting) fieldUndo.clear()
        hadSelection = false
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
        // キーボードを閉じているあいだにコピーされたものも、出したときに履歴に入れる
        recordClipboard()
        // 設定画面で色や字を変えていたら、新しい色と字でビューを作り直す
        val lookChanged = builtLook != null && builtLook != currentLook()
        if ((KeyboardTheme.reload(this, prefs) || lookChanged) && inputRoot != null) {
            val root = onCreateInputView()
            setInputView(root)
            // 差し替えたビューにはナビゲーションバーの高さが届かないので、取り直してもらう
            root.post { root.requestApplyInsets() }
        }
        val kb = keyboard ?: return
        // 設定画面で変えた値を反映する。変換の構成も、変わっていれば読み込み直す
        applyPrefs()
        // 認証コード：キーボードを出す 30 秒前までに届いたものを見て、そこから 3 分は新着を見続ける
        if (prefs.oneTimeCode) OneTimeCodeStore.open()
        taggerHandler.removeCallbacks(smsUnwatch)
        // 通知が見えないときのために、最近の SMS も見る（見つかれば OneTimeCodeStore から知らせが来る）
        if (prefs.oneTimeCode && SmsCodeReader.hasPermission(this)) {
            SmsCodeReader.scanAsync(applicationContext)
            // キーボードを出してから 3 分のあいだに届いた SMS も、すぐ読む
            if (smsObserver == null) smsObserver = SmsCodeReader.watch(this)
        }
        // 前に出したコードは、出し直したときにも自動で入れる欄なら入れる
        updateOneTimeCode()
        // Gmail も SMS と同じく、キーボードを出したら見に行く。
        // 初回の Keystore 復号 IPC で UI スレッドを止めないようバックグラウンドで取得してから watch する
        if (prefs.gmailActive) {
            val p = prefs
            Thread({ p.gmailAccount?.let { GmailImap.watch(it) } }, "JpKbd.GmailInit").start()
        }
        engine.prepare(prefs.engineConfig)
        // モデルをダウンロードした直後や、しばらく閉じていて止めたあとでも、キーボードを出したときに読み込み直す
        if (prefs.lfmNeeded && Lfm3Model.isDownloaded(this)) {
            if (!tagger.isBound) tagger.start() else tagger.preload()
        } else if (tagger.isBound) {
            tagger.stop()
        }
        // 新しい入力欄では、欄の種類に合ったモードから始める。
        // 同じ欄の作り直し（LINE の送信後など）でも、欄が空になっていれば最初のモードに戻す。
        // ただし、ホームやアプリの一覧を見て同じ欄に戻ってきたときは、閉じる前のモード（英字など）のまま
        val returning = awayFrom?.let { a ->
            val f = field
            f != null && a.pkg == f.packageName &&
                (a.fieldId == f.fieldId || (a.kind == f.kind && SystemClock.uptimeMillis() - a.at < RETURN_KEEP_MODE_MS))
        } == true
        val keptMode = awayFrom?.mode
        awayFrom = null
        if (returning && keptMode != null) {
            kb.mode = keptMode
        } else if (!restarting || isFieldEmpty()) {
            kb.mode = if (field?.startsInAlphanumeric == true) KeyboardView.Mode.ALPHA else KeyboardView.Mode.KANA
            kb.shifted = false
            kb.capsLock = false
        }
        kb.enterLabel = enterLabelFor(info)
        if (!restarting) {
            setSymbolPanel(false)
            setClipboardPanel(false)
        }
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
        kb.textScale = prefs.keyTextScalePercent / 100f * Prefs.TEXT_SCALE_BASE
        kb.flickThresholdPx = dp(prefs.flickThresholdDp).toFloat()
        kb.flickMinDurationMs = prefs.flickMinDurationMs.toLong()
        kb.retargetDistancePx = dp(prefs.retargetDistanceDp).toFloat()
        kb.flickMap = prefs.flickMap
        kb.vibrate = prefs.vibrate
        kb.sound = prefs.sound
        kb.previewEnabled = prefs.keyPreview
        kb.spaceCursor = prefs.spaceCursor
        kb.keyMap = prefs.keyMap
        candidatePanel?.textScale = prefs.candidateTextScalePercent / 100f * Prefs.TEXT_SCALE_BASE
        candidateBar?.let { bar ->
            // ライブ変換は候補が文節単位で入れ替わるので、表示を保留せずすぐ差し替える
            bar.holdMs = if (prefs.liveConversion) 0L else prefs.candidateHoldMs.toLong()
            bar.barHeightPx = dp(prefs.candidateHeightDp)
            bar.textScale = prefs.candidateTextScalePercent / 100f * Prefs.TEXT_SCALE_BASE
            bar.iconScale = prefs.toolbarIconScalePercent / 100f * Prefs.TEXT_SCALE_BASE
            bar.layoutParams?.let { lp ->
                if (lp.height != bar.barHeightPx) {
                    lp.height = bar.barHeightPx
                    bar.layoutParams = lp
                }
            }
            bar.setToolbarButtons(toolbarButtons())
        }
        // ライブ変換は表示が1回遅れるので、確かめ直しを始めるまでの待ちを短くする
        engine.rerankDelayMs = if (prefs.liveConversion) {
            prefs.rerankDelayMs.coerceAtMost(75).toLong()
        } else {
            prefs.rerankDelayMs.toLong()
        }
        engine.useDictionary = prefs.useDictionary
        val words = prefs.userWords
        val ver = prefs.userWordsVersion
        if (ver != userWordsVersion) {
            userWordsVersion = ver
            userWords = words
            pinnedIndex = PinnedWords.compile(words)
            // 変換の辞書には、ひらがなの読みのものだけを渡す（数字などの読みは先頭に出すだけ）
            engine.userWords = words.filter { w -> w.reading.all { it in 'ぁ'..'ゖ' || it == 'ー' } }
        }
        engine.typoCorrection = prefs.typoCorrection
    }

    /** 英字入力で、入力欄が文頭の大文字を求めていれば Shift を入れる */
    private fun updateAutoCaps() {
        val kb = keyboard ?: return
        if (kb.mode != KeyboardView.Mode.ALPHA || kb.capsLock || !prefs.autoCaps) return
        val info = currentInputEditorInfo ?: return
        val caps = currentInputConnection?.getCursorCapsMode(info.inputType) ?: 0
        kb.autoShifted = caps != 0
        kb.shifted = caps != 0
    }

    override fun onWindowShown() {
        super.onWindowShown()
        // 出すたびにナビゲーションバーの高さを取り直す（前の値のまま下にずれて出ないように）
        inputRoot?.requestApplyInsets()
    }

    /** キーボードを閉じたときの欄とモード。ホームやアプリの一覧から同じ欄に戻ったら、このモードのまま始める */
    private class AwayFrom(val pkg: String, val fieldId: Int, val kind: FieldKind, val mode: KeyboardView.Mode, val at: Long)
    private var awayFrom: AwayFrom? = null

    /** キーボードが画面から消えた（ホーム・アプリの一覧へ移った、閉じた）。そのときの欄とモードを覚える */
    override fun onWindowHidden() {
        super.onWindowHidden()
        val f = field
        val kb = keyboard
        awayFrom = if (f != null && kb != null) AwayFrom(f.packageName, f.fieldId, f.kind, kb.mode, SystemClock.uptimeMillis()) else null
    }

    /** キーボードを出している間だけ、SMS の受信箱を見る */
    private var smsObserver: android.database.ContentObserver? = null
    private val smsUnwatch = Runnable {
        SmsCodeReader.unwatch(this, smsObserver)
        smsObserver = null
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        // キーボードを閉じる（閉じられる）ときは、入力中の文字を見えているとおりに確定しておく
        keepComposing("hide")
        latinRun.end()
        // 絵文字の検索欄に打っていたら、欄を一覧に戻す
        if (searchEditing) stopOwnEditing(reopen = false)
        cancelSymbolSearch()
        // SMS は、キーボードを出してから 3 分たつまで見続ける（閉じても）
        taggerHandler.removeCallbacks(smsUnwatch)
        val left = OneTimeCodeStore.watchUntil - System.currentTimeMillis()
        if (left > 0) taggerHandler.postDelayed(smsUnwatch, left) else smsUnwatch.run()
        super.onFinishInputView(finishingInput)
        taggerHandler.removeCallbacks(taggerIdleStop)
        if (!prefs.agentResident || !prefs.lfmNeeded) taggerHandler.postDelayed(taggerIdleStop, TAGGER_IDLE_STOP_MS)
    }

    override fun onFinishInput() {
        // 入力欄を離れるとき（通知などで入力が切られたときも）、入力中の文字を確定してから片付ける
        keepComposing("finish")
        super.onFinishInput()
        taggerHandler.removeCallbacks(taggerRunnable)
        taggerSerial++
        taggerTags = null
        agentPanel?.visibility = View.GONE
        fieldUndo.clear()
        clearComposer()
        tracker.onFinishInput()
        Log.d(LOG_CONTEXT, "finishInput")
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (ownEditing) {
            // パネルの欄に打っているあいだに、アプリの入力欄でカーソルが動いた（入力欄をタップした等）。入力先をアプリに戻す
            if (newSelStart != oldSelStart || newSelEnd != oldSelEnd) stopOwnEditing()
            return
        }
        if (agentPanel?.visibility == View.VISIBLE) refreshAgentTarget()
        // 選択が始まったら、上書きされる前の中身を覚えておく（全選択して打つ・貼り付けたあとで戻せるように）
        val selecting = newSelStart != newSelEnd
        if (selecting && !hadSelection && composer.isEmpty) rememberForUndo()
        hadSelection = selecting
        if (composer.isEmpty) {
            // 英字モードで handleKey が直前に予測・自動大文字を更新した直後の通知はスキップし、2重 IPC・2重検索を防ぐ
            if (!selecting && SystemClock.uptimeMillis() - alphaJustUpdatedAt < 120L) {
                alphaJustUpdatedAt = 0L
                return
            }
            // Shift からの直接半角入力中に別の位置をタップ・選択したらかな入力へ戻す
            if (latinRun.active && SystemClock.uptimeMillis() >= ownSelectionUntil) {
                latinRun.end()
            }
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
        // 範囲の候補を選んでいる間も、見せているのは変換した文字なので、位置をかなに対応付けられない
        val liveShown = showsConvertedText() || rangeChoice != null
        if (!liveShown && formPreview == null && !composer.isInserting &&
            SystemClock.uptimeMillis() >= ownSelectionUntil && end - start == length
        ) {
            setRange(newSelEnd - start)
        }
    }

    /**
     * キーボードを閉じる・入力が終わる・入力欄が作り直されるときに、入力中の文字を捨てずに、
     * いま入力欄に見えているとおり（ライブ変換の仮表示など）で確定する。入力欄にはもう見えているので、
     * 入力中の状態を解くだけにする（書き直すと、アプリが中身を変えていたときに2重に入るおそれがある）
     */
    private fun keepComposing(reason: String) {
        if (composer.isEmpty || ownEditing) return
        // 入力欄に出しているのと同じ文字（スペースを押す前のライブ変換の仮表示も含む）
        val text = shownComposingText()
        currentInputConnection?.finishComposingText()
        trackCommit(text)
        Log.d(LOG_CONTEXT, "keep composing on $reason len=${text.length}")
        clearComposer()
        refreshComposing(updateEditor = false)
    }

    private fun clearComposer() {
        composer.clear()
        insertArmed = false
        rangeEnd = null
        composingStart = -1
        candidateReading = ""
        outerContext = null
        latinRun.end()
        formPreview = null
        liveSuspended = false
        dropHeldFinalN()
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
        liveTail = null
        liveTailReading = ""
        liveRankedFor = null
        liveRanked = emptyList()
    }

    /**
     * ライブ変換で、いま入力欄に出す文字列。文全体の仮表示があればそれを優先する。
     * finalize は確定するときに使う：打ちかけの「n」がまだ変換に入っていなくても、「n」ではなく「ん」にする
     */
    private fun liveDisplay(finalize: Boolean = false): String {
        if (!prefs.liveConversion || activeRange() != null) return composer.display
        // 文字を消したあとは、続けて打つか候補を選ぶまで、かなのまま見せる
        if (liveSuspended && !liveManualSelection) return if (finalize) composer.reading else composer.display
        val kana = composer.kana
        val pending = composer.pendingText
        liveProvisional?.let { provisional ->
            LiveText.unconvertedTail(liveProvisionalReading, kana, pending, finalize)?.let { return provisional + it }
        }
        liveSurface?.let { surface ->
            // 文節を選んでいる間：選んだ候補のあとに、文全体の変換の残りの部分を続ける（かなに戻さない）
            liveTail?.let { tail ->
                LiveText.unconvertedTail(liveReading + liveTailReading, kana, pending, finalize)?.let { return surface + tail + it }
            }
            LiveText.unconvertedTail(liveReading, kana, pending, finalize)?.let { return surface + it }
        }
        return if (finalize) composer.reading else composer.display
    }

    /**
     * ライブ変換で変換の対象にするかな。打ちかけが「n」だけのときは「ん」として数える（「nihon」→「にほん」）。
     * 数えないと、最後の n が変換に入らず、確定したときに「n」のまま残る
     */
    private fun liveKana(): String = composer.kanaWithFinalN

    /** 表示の中で、いま確定対象にしている最初の文節の長さ（文字数） */
    private fun liveFocusLength(display: String): Int =
        LiveText.focusLength(display, liveSurface, liveProvisional != null)

    /** 最初の文節の候補をセットする。文全体の仮表示とは別に持つ */
    private fun applyLivePrefix(reading: String, candidates: List<String>) {
        if (!prefs.liveConversion || activeRange() != null || candidates.isEmpty()) {
            clearLive()
            return
        }
        if (liveReading == reading && liveManualSelection && liveCandidates.isNotEmpty()) {
            // 候補を選んでいる最中は、並びを変えない（文脈つきで並べ直した順も保つ）。増えた候補だけ後ろに足す
            liveCandidates = liveCandidates + candidates.filter { it !in liveCandidates }
            liveIndex = liveIndex.coerceIn(0, liveCandidates.lastIndex)
            liveSurface = liveCandidates[liveIndex]
            return
        }
        liveReading = reading
        liveCandidates = candidates
        liveIndex = 0
        liveSurface = candidates[0]
        liveManualSelection = false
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
        if (prefs.liveConversion && activeRange() == null && composer.hasPending) liveKana() else targetReading()

    /**
     * ライブ変換でエンジンに渡す読み。最初の文節だけを変換し、残りは入力中として表示する。
     * 文節の切れ目が分からなければ、これまで通り文全体。
     */
    private fun conversionReading(): String {
        val range = activeRange()
        if (range != null) return composer.readingPrefix(range)
        if (!prefs.liveConversion) return composer.reading
        val kana = liveKana()
        if (kana.isEmpty()) return composer.reading
        // 既にワーカーが求めた先頭文節の読みがそのまま使えるなら、UI スレッドから辞書ロックを取らない
        if (liveReading.length in 1 until kana.length && kana.startsWith(liveReading)) {
            return composer.readingPrefix(liveReading.length)
        }
        // 文節境界が取れないときは、最初の語の終わりまでを試す。
        // どちらも取れなければ、保留中のローマ字を含む reading ではなく、確定したかな全体を返す。
        val clause = engine.firstClauseEnd(kana)
        val end = if (clause in 1 until kana.length) clause else engine.firstWordEnd(kana)
        return if (end in 1 until kana.length) composer.readingPrefix(end) else kana
    }

    private fun targetRomaji(): String = activeRange()?.let { composer.romajiPrefix(it) } ?: composer.romaji

    /** 変換する範囲を、先頭から end 文字にする。端まで来たら範囲なし（すべて）に戻す */
    /** 範囲の終わりを end にしたときの範囲。全体なら null */
    private fun normalizedRange(end: Int): Int? {
        val length = composer.display.length
        return when {
            end <= 0 || end >= length -> null
            // 打ちかけのローマ字の途中では区切れないので、その手前まで
            else -> end.coerceAtMost(composer.kanaLength).takeIf { it > 0 }
        }
    }

    private fun setRange(end: Int) {
        val next = normalizedRange(end)
        if (next == rangeEnd) return
        rangeEnd = next
        refreshComposing(resetCandidates = true)
    }

    /** 変換する範囲を左右に伸び縮みさせる */
    private fun moveRange(delta: Int, first: Boolean = false) = setRange(rangeTarget(delta, first))

    /**
     * 範囲を delta 文字動かしたときの終わり（[setRange] に渡す値）。
     * 範囲を決めていない（全体）ときに、なぞり始めを右へ動かしたら、左端から右へ伸ばしていく
     */
    private fun rangeTarget(delta: Int, first: Boolean = false): Int {
        val length = composer.display.length
        val kana = composer.kanaLength
        val fromLeft = first && delta > 0 && activeRange() == null
        val current = when {
            fromLeft -> 0
            else -> activeRange() ?: if (kana < length) kana + 1 else length
        }
        val next = current + delta
        return if (next > kana) length else next.coerceAtLeast(1)
    }

    /**
     * 空白キーのなぞりで、その向きに動けるか。入力中なら範囲が変わるか、入力中でなければカーソルの先に文字があるか
     */
    private fun canMoveCursor(delta: Int, first: Boolean): Boolean {
        if (composer.isInserting) {
            val at = composer.insertPoint
            return if (delta < 0) at > 0 else at < composer.display.length
        }
        if (!composer.isEmpty) return normalizedRange(rangeTarget(delta, first)) != rangeEnd
        val ic = editTarget() ?: return false
        return if (delta < 0) !ic.getTextBeforeCursor(1, 0).isNullOrEmpty() else !ic.getTextAfterCursor(1, 0).isNullOrEmpty()
    }

    // ---- キー入力 ----

    /** 文字を書き込む先。エージェントパネルの入力欄に打っているあいだはその欄、それ以外はアプリの入力欄 */
    private fun editTarget(): InputConnection? = ownField?.connection ?: currentInputConnection

    /**
     * 削除・カーソル移動などのキーを送る。エージェントパネルの入力欄に打っているあいだは、その欄の中で行う
     * （キーイベントはアプリにしか届かないため）
     */
    private fun sendEditKey(code: Int) {
        if (!ownEditing) {
            sendDownUpKeyEvents(code)
            return
        }
        val ic = ownField?.connection ?: return
        val text = ownField?.ownText.orEmpty()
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
        if (!ownEditing) tracker.onCommit(text)
    }

    private fun trackDelete(count: Int) {
        if (!ownEditing) tracker.onDeleteBeforeCursor(count)
    }

    /** 設定の「打鍵の記録」の入力欄に打っている（一時的な機能） */
    private val recordingTyping: Boolean
        get() = !ownEditing && !searchEditing && currentInputEditorInfo?.let {
            it.privateImeOptions == TypingRecorder.FIELD && it.packageName == packageName
        } == true

    private fun onKey(action: KeyAction) {
        val recording = recordingTyping
        val composing = !composer.isEmpty
        if (recording) TypingRecorder.record(action, keyboard?.lastTapAlternatives.orEmpty())
        handleKey(action)
        if (recording) {
            TypingRecorder.afterKey(composer.display)
            // 記録中は、1回の Enter で確定して次の文に進む
            if (action == KeyAction.Enter && composing && composer.isEmpty) performEnter()
        }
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

    /**
     * 入力中の文字に続きを打つ前の準備。範囲は解き、消したあとで止めていたライブ変換の表示にも戻す。
     * 空白キーで範囲を動かした直後（armed）なら、範囲の終わりから挿入を始める。挿入中は、かなのまま見せる
     */
    private fun prepareTyping(armed: Boolean) {
        val range = activeRange()
        if (armed && range != null && !composer.isInserting) {
            composer.beginInsert(range)
            clearLive()
        }
        rangeEnd = null
        liveManualSelection = false
        liveSuspended = composer.isInserting
    }

    /** 挿入をやめて末尾に足す状態に戻し、入力中の文字全体をライブ変換の表示に戻す */
    private fun endInsertMode() {
        composer.endInsert()
        clearLive()
        liveSuspended = false
        refineNow = true
        refreshComposing(resetCandidates = true)
    }

    /** 挿入中に空白キーをなぞったら、入れる位置を左右に動かす */
    private fun moveInsertPoint(delta: Int) {
        val at = composer.insertPoint + delta
        composer.beginInsert(at.coerceIn(0, composer.display.length))
        liveSuspended = true
        updateComposingText()
    }

    /**
     * 全角（かな）入力中に Shift / CapsLock / Shift 始まりの英字続きで入力された文字を、
     * 変換（[composer]）に入れず完全に半角として直接確定する。
     * 未確定のかなが入力中なら先に確定してから半角文字を入れる。
     */
    private fun commitDirectHalfWidth(text: String, startLatinRun: Boolean = false, learnBoundary: Boolean = false) {
        val wasLatinRun = latinRun.active
        if (!composer.isEmpty) {
            commitText(flushText())
        }
        if (learnBoundary) learnWordBeforeCursor()
        if (wasLatinRun || startLatinRun) {
            if (!latinRun.active) latinRun.beginDirect()
            latinRun.onDirectTyped(text.length)
        }
        val ic = editTarget() ?: return
        ownSelectionUntil = SystemClock.uptimeMillis() + OWN_SELECTION_MS
        ic.commitText(text, 1)
        trackCommit(text)
        setExpanded(false)
        updateEnglishSuggestions()
        alphaJustUpdatedAt = SystemClock.uptimeMillis()
        refreshAgentTarget()
    }

    /** 現在、英字モードまたは全角入力中の Shift 半角状態か */
    private fun isHalfWidthTyping(kb: KeyboardView?): Boolean =
        kb != null && (kb.mode == KeyboardView.Mode.ALPHA || kb.shifted || kb.capsLock || latinRun.active)

    private fun handleKey(action: KeyAction) {
        val kb = keyboard ?: return
        deleted = false
        refineNow = false
        val armed = insertArmed
        if (action != KeyAction.Shift) insertArmed = false
        if (composer.isInserting) {
            // 挿入中の空白・改行は、挿入をやめるだけ（変換も確定もしない）
            if (action == KeyAction.Space || action == KeyAction.Enter) {
                endInsertMode()
                return
            }
            // 文字を打つ・消す・なぞる以外のキーは、挿入をやめてからいつもどおりに扱う
            if (action !is KeyAction.Text && action !is KeyAction.Symbol && action !is KeyAction.CursorMove &&
                action != KeyAction.Backspace && action != KeyAction.Shift
            ) {
                endInsertMode()
            }
        }
        // 「n」で終わる読みの変換を待たせているときに空白・改行が来たら、先に反映する（その変換を選ぶ・確定する）
        if (action == KeyAction.Enter || action == KeyAction.Space) useHeldFinalN()
        lastKeyAt = SystemClock.uptimeMillis()
        // Shift は文字を打つ途中のキーなので、前の状態のままにする
        if (action != KeyAction.Shift) lastKeyTyped = action is KeyAction.Text || action is KeyAction.Symbol
        // 文字種ボタン（カナ・EN）で切り替えて見せている途中に次の文字を打ったら、その文字種で確定してから打つ
        if (formPreview != null && (action is KeyAction.Text || action is KeyAction.Symbol)) {
            val form = formText()
            formPreview = null
            if (form != null) {
                val start = composingStart
                commitConversion(form)
                // 確定の知らせ（カーソルの移動）は、次の文字を打ったあとに届く。そのとき入力中の文字の位置が分からないと、
                // 入力欄の外にカーソルが動いたと見て、打ったばかりの文字まで確定してしまう。次の入力中の文字の位置を覚えておく
                if (start >= 0 && composer.isEmpty) composingStart = start + form.length
            }
        }
        // それ以外（削除など）で Enter 以外を押したら、変換の表示に戻してから続ける
        if (formPreview != null && action != KeyAction.Enter && action != KeyAction.Shift) {
            formPreview = null
            updateComposingText()
        }
        when (action) {
            is KeyAction.Text -> {
                val c = if ((kb.shifted || kb.capsLock) && action.c.isLetter()) action.c.uppercaseChar() else action.c
                if (kb.mode == KeyboardView.Mode.ALPHA) {
                    if (!c.isLetter() && c != '\'') learnWordBeforeCursor()
                    commitText(c.toString())
                    // カーソルの知らせ（onUpdateSelection）を待たずに予測を出し直す。Chrome などは、日本語を確定したあと
                    // 入力をやり直すことがあり、知らせが来ないまま予測が出ないことがあった
                    updateEnglishSuggestions()
                    alphaJustUpdatedAt = SystemClock.uptimeMillis()
                } else if (kb.shifted || kb.capsLock || latinRun.active) {
                    // 全角入力中に Shift / CapsLock が有効、または Shift で始めた英字の続きは、
                    // 変換に入れず完全に半角として直接確定する（数字・記号・ハイフンも半角のまま）
                    val startRun = kb.shifted && !kb.capsLock && c in 'A'..'Z'
                    commitDirectHalfWidth(
                        text = c.toString(),
                        startLatinRun = startRun,
                        learnBoundary = !c.isLetter() && c != '\'',
                    )
                } else if (c.isDigit()) {
                    prepareTyping(armed)
                    composer.typeLiteral(if (prefs.fullWidthDigits) CharForms.toFullWidthDigits(c.toString()) else c.toString())
                    refreshComposing()
                } else {
                    // 続きを打ったら、範囲は解いて末尾に足す（空白キーで範囲を動かした直後なら、その位置に入れる）。
                    // 消したあとで止めていたライブ変換の表示にも戻す
                    prepareTyping(armed)
                    // 隣のキーの候補も覚えておき、打ち間違いの補正に使う
                    composer.type(c, kb.lastTapAlternatives)
                    refreshComposing()
                }
                if (kb.shifted && !kb.capsLock) kb.shifted = false
                updateAutoCaps()
            }
            is KeyAction.Symbol -> {
                // 全角入力でも Shift / CapsLock / Shift 英字続き中は変換に入れず半角記号として直接確定する
                if (kb.mode == KeyboardView.Mode.KANA && (kb.shifted || kb.capsLock || latinRun.active)) {
                    commitDirectHalfWidth(action.text, startLatinRun = false, learnBoundary = true)
                } else if (kb.mode == KeyboardView.Mode.KANA && !composer.isEmpty) {
                    prepareTyping(armed)
                    composer.typeLiteral(action.text)
                    refreshComposing()
                } else {
                    learnWordBeforeCursor()
                    commitText(action.text)
                }
                if (kb.shifted && !kb.capsLock) kb.shifted = false
                updateAutoCaps()
            }
            KeyAction.Backspace -> {
                val range = activeRange()
                if (armed && range != null && !composer.isInserting) {
                    // 空白キーで範囲を動かした直後の削除は、その位置の前を消して挿入を始める（続けて消す・打つも同じ位置で）
                    composer.beginInsert(range)
                    rangeEnd = null
                    liveManualSelection = false
                    clearLive()
                    composer.backspace()
                    deleted = true
                    liveSuspended = true
                    refreshComposing()
                } else if (range != null) {
                    // 範囲を決めているときは、範囲の最後の文字を消す
                    clearLive()
                    composer.deleteCharAt(range - 1)
                    latinRun.onDeleted(range - 1, composer.display.length)
                    rangeEnd = (range - 1).takeIf { it > 0 }
                    deleted = true
                    liveSuspended = !composer.isEmpty
                    refreshComposing(resetCandidates = true)
                } else if (!composer.isEmpty) {
                    // 消したあとは、かなのまま見せる。続けて文字を打つまで、ライブ変換の表示には戻さない
                    // （すぐ変換し直すと、どこまで消したのかが分かりにくい）
                    clearLive()
                    composer.backspace()
                    // 間違えて Shift で打った大文字まで消したら、かな入力に戻す
                    latinRun.onDeleted(composer.display.length, composer.display.length)
                    deleted = true
                    liveSuspended = !composer.isEmpty
                    refreshComposing()
                } else {
                    ownSelectionUntil = SystemClock.uptimeMillis() + OWN_SELECTION_MS
                    sendEditKey(KeyEvent.KEYCODE_DEL)
                    trackDelete(1)
                    if (latinRun.active) {
                        latinRun.onDirectDeleted(1)
                        if (!latinRun.active) updateEnglishSuggestions()
                    }
                    updateAutoCaps()
                }
            }
            KeyAction.Shift -> {
                // 2回続けて押したら大文字を固定、固定中に押したら解除
                val now = SystemClock.uptimeMillis()
                kb.autoShifted = false
                when {
                    kb.capsLock -> { kb.capsLock = false; kb.shifted = false; updateEnglishSuggestions() }
                    kb.shifted && now - lastShiftAt < DOUBLE_TAP_MS -> kb.capsLock = true
                    else -> kb.shifted = !kb.shifted
                }
                lastShiftAt = now
            }
            KeyAction.Space -> {
                // ライブ変換中はスペースで候補選択に入る。初回は1位を選び、2回目以降は次へ送る。
                // 確定は Enter（選択中の文節だけ確定する）。
                when {
                    // 全角入力でも Shift / CapsLock / Shift 英字続き中は半角スペースを直接入れる
                    kb.mode == KeyboardView.Mode.KANA && (kb.shifted || kb.capsLock || latinRun.active) -> {
                        commitDirectHalfWidth(" ", startLatinRun = false, learnBoundary = true)
                        if (kb.shifted && !kb.capsLock) kb.shifted = false
                    }
                    // 文字を消したあと（かなのまま止めている）の空白は、まずライブ変換の表示に戻すだけ。
                    // もう一度押すと、いつもどおり最初の文節から候補を選び始める
                    !composer.isEmpty && prefs.liveConversion && activeRange() == null && liveSuspended && !liveManualSelection ->
                        resumeLiveDisplay()
                    !composer.isEmpty && prefs.liveConversion && activeRange() == null ->
                        if (!liveManualSelection) beginLiveSelection() else nextLiveCandidate()
                    // 範囲を決めているときも、空白は候補を選ぶだけ（1回目で1番目、押すたびに次へ）。確定は改行
                    !composer.isEmpty && activeRange() != null -> nextRangeCandidate()
                    !composer.isEmpty -> commitConversion(candidateFor(targetReading()) ?: targetReading())
                    kb.mode == KeyboardView.Mode.KANA && prefs.fullWidthSpace -> commitText("\u3000")
                    else -> {
                        learnWordBeforeCursor()
                        commitText(" ")
                    }
                }
                updateAutoCaps()
            }
            is KeyAction.CursorMove -> {
                // 入力中のなぞりは、変換する範囲の伸び縮みに使う。挿入中は、入れる位置を動かす
                if (composer.isInserting) {
                    moveInsertPoint(action.delta)
                } else if (!composer.isEmpty) {
                    moveRange(action.delta, action.first)
                    insertArmed = activeRange() != null
                } else {
                    latinRun.end()
                    val code = if (action.delta > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                    repeat(kotlin.math.abs(action.delta)) { sendEditKey(code) }
                }
            }
            KeyAction.ImePicker -> getSystemService(InputMethodManager::class.java).showInputMethodPicker()
            KeyAction.Emoji -> setSymbolPanel(symbolPanel?.visibility != View.VISIBLE)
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
                latinRun.end()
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
                    if (latinRun.active) {
                        // 全角入力中に Shift で始めた半角英字の続きを終えてかな入力へ戻す（改行は入れない）
                        learnWordBeforeCursor()
                        latinRun.end()
                        updateEnglishSuggestions()
                    } else {
                        learnWordBeforeCursor()
                        performEnter()
                    }
                } else if (latinRun.active && !latinOnly() && form == null) {
                    // 日本語のあとに Shift で打った英字の途中の Enter は、英字の部分だけを決めて、かな入力に戻す
                    // （全体は入力中のまま。もう一度 Enter で全体を確定する）。英字だけなら、いつもどおり確定する
                    latinRun.end()
                    latinCandidates = emptyList()
                    liveSuspended = false
                    refreshComposing(resetCandidates = true)
                } else if (form != null) {
                    // 文字種ボタンで選んだ文字種で確定する
                    formPreview = null
                    commitConversion(form)
                } else if (prefs.liveConversion && activeRange() == null) {
                    if (!liveManualSelection) {
                        // スペースを押していないときは、仮表示をすべて正解としてまとめて確定する
                        Log.d(LOG_CONTEXT, "enter commit all full=${liveKana().length}")
                        commitText(liveDisplay(finalize = true))
                    } else {
                        // スペースで選んだ候補を確定する。全文候補を選んでいれば全文、
                        // 最初の文節を選んでいればその文節だけを確定する
                        val surface = liveSurface
                        val selected = liveReading
                        val kana = liveKana()
                        Log.d(LOG_CONTEXT, "enter live=${selected.length} full=${kana.length}")
                        when {
                            surface != null && selected == kana -> commitText(liveDisplay(finalize = true))
                            // 選んでいる候補は、その候補を出したときの読み（liveReading）に対するもの。その読みの部分だけを確定する。
                            // ここで文節の切れ目を引き直すと、出している文節と長さが違うことがあり
                            // （短い文節に戻さずに残している、切れ目を表示中の変換から決めている）、選んだ候補が確定されない
                            surface != null && selected.isNotEmpty() && selected.length < kana.length && kana.startsWith(selected) -> {
                                rangeEnd = selected.length
                                commitConversion(surface)
                            }
                            else -> {
                                // 選んだ候補がいまの読みに対応していない（打ち続けて読みが変わった直後など）。文節の切れ目を引き直す
                                val prefix = conversionReading()
                                Log.d(LOG_CONTEXT, "enter stale prefix=${prefix.length}")
                                if (prefix.length in 1 until kana.length) {
                                    rangeEnd = prefix.length
                                    commitConversion(composer.readingPrefix(prefix.length))
                                } else {
                                    commitConversion(flushText())
                                }
                            }
                        }
                    }
                } else if (activeRange() != null) {
                    // 範囲を決めているときは、範囲の候補だけを確定し、残りは入力中のまま続ける。
                    // flushText() は残りの読みまで含むので、ここで渡すと残りが2重に入る。
                    // 空白で候補を選んでいれば、その候補で確定する
                    commitConversion(rangeChoice ?: candidateFor(targetReading()) ?: targetReading())
                } else {
                    commitConversion(flushText())
                }
            }
            KeyAction.ToggleMode -> {
                if (!composer.isEmpty) commitText(flushText())
                latinRun.end()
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
            ToolbarButton.SELECT_ALL -> {
                rememberForUndo()
                hadSelection = true
                ic.performContextMenuAction(android.R.id.selectAll)
            }
            ToolbarButton.CUT -> { rememberForUndo(); ic.performContextMenuAction(android.R.id.cut) }
            ToolbarButton.UNDO -> {
                if (!composer.isEmpty) commitText(flushText())
                undoQuietUntil = SystemClock.uptimeMillis() + 500
                if (fieldUndo.toggle(ic)) hadSelection = true
            }
            ToolbarButton.COPY -> ic.performContextMenuAction(android.R.id.copy)
            ToolbarButton.CLIPBOARD_HISTORY -> setClipboardPanel(clipboardPanel?.visibility != View.VISIBLE)
            ToolbarButton.TYPE_CLIPBOARD -> {
                // 貼り付けではなく文字として打ち込むので、貼り付けを禁止している欄にも入る。
                // 打った文字ではないので変換の文脈には足さない
                val clip = getSystemService(ClipboardManager::class.java).primaryClip
                val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
                if (!text.isNullOrEmpty()) {
                    rememberForUndo()
                    ic.commitText(text, 1)
                }
            }
            ToolbarButton.SETTINGS -> startActivity(
                Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /** 入力欄のいまの中身を、戻す先として覚える。パスワードの欄と、自分で戻した直後は覚えない */
    private fun rememberForUndo() {
        if (field?.isSecret == true || ownEditing || SystemClock.uptimeMillis() < undoQuietUntil) return
        currentInputConnection?.let { fieldUndo.remember(it) }
    }

    /** 設定で選んだボタン */
    private fun toolbarButtons(): List<ToolbarButton> = prefs.toolbarButtons

    /** 数字だけを打つ欄（暗証番号の欄も含む）。日付・電話番号の欄は含めない */
    private fun isNumberOnly(info: EditorInfo): Boolean =
        info.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_NUMBER

    /** 絵文字・記号の一覧を開く・閉じる。キーボードと同じ場所に重ねて出す */
    private fun setSymbolPanel(open: Boolean) {
        val panel = symbolPanel ?: return
        val kb = keyboard ?: return
        // 検索欄に打っている途中なら、欄を一覧に戻す（開き直すので、ここでは出さない）
        if (searchEditing) stopOwnEditing(reopen = false)
        if (!open) cancelSymbolSearch()
        if (open) {
            if (!composer.isEmpty) commitText(flushText())
            clipboardPanel?.visibility = View.GONE
            showSymbolBrowse(panel, kb)
            panel.open()
        } else {
            panel.visibility = View.GONE
            candidateBar?.visibility = View.VISIBLE
        }
        updateBackDisposition()
    }

    /**
     * 絵文字の一覧をキーボードの場所に重ねて出す。上の候補バー（ツールバー）は隠し、その分だけ一覧を高くする
     * （キーボード全体の高さは変えない）
     */
    private fun showSymbolBrowse(panel: SymbolPanel, kb: KeyboardView) {
        val bar = candidateBar
        val barHeight = if (bar != null && bar.visibility == View.VISIBLE) bar.height else 0
        bar?.visibility = View.GONE
        panel.layoutParams = panel.layoutParams.apply { height = kb.height + barHeight }
        panel.visibility = View.VISIBLE
        matchBottomBar(panel.bottomBar, kb)
    }

    /** 重ねて出す一覧の下の段を、キーボードのいちばん下の段（「あ→A」・改行）と同じ大きさ・文字にする */
    private fun matchBottomBar(bar: dev.jpkeyboard.keyboard.KeyboardPanels.BottomBar, kb: KeyboardView) {
        val bottom = dev.jpkeyboard.keyboard.KeyboardLayout.rows.last()
        val keyW = kb.width * bottom.first().weight / bottom.sumOf { it.weight.toDouble() }.toFloat()
        bar.match(kb.mode == KeyboardView.Mode.ALPHA, kb.rowHeightPx, kb.textScale, keyW)
    }

    /** クリップボードの履歴を開く・閉じる。キーボードと同じ場所に重ねて出す（絵文字の一覧とは同時に出さない） */
    private fun setClipboardPanel(open: Boolean) {
        val panel = clipboardPanel ?: return
        val kb = keyboard ?: return
        if (open) {
            if (!composer.isEmpty) commitText(flushText())
            setSymbolPanel(false)
            panel.layoutParams = panel.layoutParams.apply { height = kb.height }
            panel.visibility = View.VISIBLE
            matchBottomBar(panel.bottomBar, kb)
            panel.open()
        } else {
            panel.visibility = View.GONE
        }
        updateBackDisposition()
    }

    /**
     * 履歴から選んだものを打ち込んで、一覧を閉じる。ツールバーの「貼り付け」と同じく、打った文字ではないので
     * 変換の文脈には足さない
     */
    private fun commitClipboardHistory(text: String) {
        rememberForUndo()
        editTarget()?.commitText(text, 1)
        setClipboardPanel(false)
    }

    private fun commitSymbol(s: String) {
        // 検索欄に打っている途中に選んだら、入力先をアプリに戻してから打つ
        if (searchEditing) stopOwnEditing()
        commitText(s)
        prefs.addRecentSymbol(s)
    }

    /** 絵文字の一覧で長押しした文字のタグを、設定の画面で直す */
    private fun openSymbolTags(s: String) {
        setSymbolPanel(false)
        val intent = Intent(this, dev.jpkeyboard.settings.SettingsActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(dev.jpkeyboard.settings.SettingsActivity.EXTRA_SYMBOL_TAGS, s)
        runCatching { startActivity(intent) }
    }

    /**
     * 絵文字の検索欄をタップした：一覧を閉じてキーボードを出し、検索欄をキーボードの上に移して入力先にする。
     * 改行で探す（[submitSymbolSearch]）
     */
    private fun startSymbolSearch() {
        val panel = symbolPanel ?: return
        val root = inputRoot as? LinearLayout ?: return
        if (searchEditing) return
        stopOwnEditing(refresh = false)
        if (!composer.isEmpty) commitText(flushText())
        cancelSymbolSearch()
        // 一覧をキーボードの場所から外し、キーボードの上に移す。キーボードと、変換の候補を出す候補バーを下に出す
        (panel.parent as? android.view.ViewGroup)?.removeView(panel)
        panel.setSearchMode(true)
        root.addView(panel, 0, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, panel.searchModeHeight))
        panel.visibility = View.VISIBLE
        candidateBar?.visibility = View.VISIBLE
        ownField = panel.searchField
        panel.searchField.setEditing(true)
        watchOutside(true)
        updateBackDisposition()
        clearComposer()
        refreshComposing(updateEditor = false)
        updateEnglishSuggestions()
        // LFM3 が読み込まれていなければ、打っているあいだに読み込んでおく
        if (Lfm3Model.isDownloaded(this) && !tagger.isBound) tagger.start()
        root.requestLayout()
    }

    /**
     * 戻る（ボタン・ジェスチャー）。キーボードを閉じずに1つ前に戻る：絵文字の検索欄に打っているあいだは絵文字の一覧に、
     * 絵文字の一覧・クリップボードを出しているときはキーボードに（クリップボードで選んでいる途中なら、選ぶのをやめる）
     */
    private val backReturns: Boolean
        get() = searchEditing || symbolPanel?.visibility == View.VISIBLE || clipboardPanel?.visibility == View.VISIBLE

    /**
     * 3ボタンのナビゲーションバーの戻るの絵を合わせる。戻るでキーボードを閉じないあいだ（絵文字の一覧・検索）は
     * ふつうの戻る（←）、それ以外はキーボードを閉じる（∨）
     */
    private fun updateBackDisposition() {
        backDisposition = if (backReturns) BACK_DISPOSITION_WILL_NOT_DISMISS else BACK_DISPOSITION_DEFAULT
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && isInputViewShown && backReturns) {
            event.startTracking()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && isInputViewShown && backReturns) {
            when {
                searchEditing -> stopOwnEditing()
                clipboardPanel?.visibility == View.VISIBLE -> if (clipboardPanel?.cancelSelection() != true) setClipboardPanel(false)
                else -> setSymbolPanel(false)
            }
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    /** 検索欄に打っているあいだだけ、キーボードの外を触った知らせを受ける（[watchOutsideTouch]） */
    private fun watchOutside(on: Boolean) {
        val w = window.window ?: return
        if (on) {
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
        } else {
            w.clearFlags(android.view.WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
        }
    }

    /** 一覧をキーボードの場所に戻す。reopen なら一覧を出し直す（検索の結果はそのまま） */
    private fun endSymbolSearchEditing(reopen: Boolean) {
        watchOutside(false)
        val panel = symbolPanel ?: return
        val kb = keyboard ?: return
        val area = keyArea ?: return
        (panel.parent as? android.view.ViewGroup)?.removeView(panel)
        panel.setSearchMode(false)
        // 変換一覧のすぐ上（もとの重なり順）に戻す
        val at = (candidatePanel?.let { area.indexOfChild(it) + 1 } ?: area.childCount).coerceIn(0, area.childCount)
        area.addView(panel, at, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, kb.height))
        if (reopen) {
            showSymbolBrowse(panel, kb)
        } else {
            panel.visibility = View.GONE
            candidateBar?.visibility = View.VISIBLE
        }
        updateBackDisposition()
        inputRoot?.requestLayout()
    }

    /**
     * 検索欄の言葉で探す。打った言葉でタグをすぐ探して出し、LFM3 が使えれば、言葉から考えた言葉でも探して足す
     */
    private fun submitSymbolSearch() {
        val panel = symbolPanel ?: return
        if (!composer.isEmpty) commitText(flushText())
        val query = panel.searchField.ownText.trim()
        stopOwnEditing()
        if (query.isEmpty()) return
        cancelSymbolSearch()
        val serial = ++symbolSearchSerial
        val ctx = applicationContext
        val items = panel.allItems()
        val userTags = prefs.symbolTags
        val strong = listOf(query) + query.split(Regex("[\\s　、,，]+"))
        fun run(weak: List<String>, done: Boolean) {
            Thread {
                val found = dev.jpkeyboard.keyboard.SymbolSearch.search(ctx, items, userTags, strong, weak)
                taggerHandler.post {
                    if (serial != symbolSearchSerial) return@post
                    panel.showResults(found)
                    if (done) panel.setSearching(false)
                }
            }.start()
        }
        run(emptyList(), done = false)
        if (!Lfm3Model.isDownloaded(this)) {
            panel.setSearching(false)
            return
        }
        if (!tagger.isBound) tagger.start()
        panel.setSearching(true)
        symbolSearchRequest = tagger.symbolWords(query) { words ->
            symbolSearchRequest = null
            if (serial != symbolSearchSerial) return@symbolWords
            if (words.isNullOrEmpty()) panel.setSearching(false) else run(words, done = true)
        }
        if (symbolSearchRequest == null && serial == symbolSearchSerial) panel.setSearching(false)
    }

    private fun cancelSymbolSearch() {
        symbolSearchSerial++
        symbolSearchRequest?.let { tagger.cancel(it) }
        symbolSearchRequest = null
        symbolPanel?.setSearching(false)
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
        setClipboardPanel(false)
        setExpanded(false)
        agentOverrideText = selected.ifBlank { null }
        pendingIntent = null
        // 前回パネルの欄に書いた文字は持ち越さない（対象を決める前に消す）
        panel.setOwnText("")
        val target = currentAgentText()
        lastAgentText = target
        panel.open(target)
        inputRoot?.requestLayout()
        // 開いたらすぐ打てるよう、キーボードの入力先をパネルの欄にする
        startAgentEditing()
        // 固定アクションはモデル不要。コマンドに備えて、設定済みなら裏で読み込む
        if (prefs.agentEnabled && Lfm3Model.isDownloaded(this) && !tagger.isBound) tagger.start()
    }

    /** パネルの入力欄をタップした：キーボードの入力先をパネルの欄にする。アプリで入力中の文字は先に確定する */
    private fun startAgentEditing() {
        val panel = agentPanel ?: return
        if (ownField === panel || panel.visibility != View.VISIBLE) return
        stopOwnEditing(refresh = false)
        if (!composer.isEmpty) commitText(flushText())
        ownField = panel
        panel.setEditing(true)
        clearComposer()
        refreshComposing(updateEditor = false)
        updateEnglishSuggestions()
    }

    /**
     * キーボードの入力先をアプリの入力欄に戻す。欄で入力中の文字は、読みのまま欄に残す。
     * 絵文字の検索欄なら、欄を一覧に戻して一覧を出し直す（reopen が false なら出さない）
     */
    private fun stopOwnEditing(refresh: Boolean = true, reopen: Boolean = true) {
        val f = ownField ?: return
        val search = searchEditing
        f.connection.finishComposingText()
        clearComposer()
        ownField = null
        f.setEditing(false)
        refreshComposing(updateEditor = false)
        if (search) {
            endSymbolSearchEditing(reopen)
        } else if (refresh) {
            refreshAgentTarget(force = true)
        }
    }

    /** エージェントパネルの欄に打っていれば、入力先をアプリに戻す */
    private fun stopAgentEditing(refresh: Boolean = true) {
        if (ownField != null && ownField === agentPanel) stopOwnEditing(refresh)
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
        // 変換候補のあとに文字種の候補を並べる。変換候補と同じものは重ねて出さない
        val forms = charFormItems().filter { it.text !in currentCandidates }.distinctBy { it.text }
        candidatePanel?.setItems(
            currentCandidates.map { CandidatePanel.Item(it) } + forms,
        )
    }

    /** 変換一覧に並べる文字種の候補。変換の対象の読み全体（範囲を決めていればその範囲）に対するもの */
    private fun charFormItems(): List<CandidatePanel.Item> {
        val reading = targetReading()
        val romaji = targetRomaji()
        return listOf(
            CandidatePanel.Item(CharForms.toKatakana(reading), "カタカナ"),
            CandidatePanel.Item(reading, "ひらがな"),
            CandidatePanel.Item(CharForms.toHalfWidthAlnum(romaji), "英数"),
            CandidatePanel.Item(CharForms.toFullWidthAlnum(romaji), "全角英数"),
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

    /**
     * 入力欄にいま出している入力中の文字列。[updateComposingText] が書くのはこの文字列で、長さを数えるとき・
     * 見えているとおりに確定するときも、必ずこれを使う（別々に決めると、文節の候補がまだなく文全体の仮表示だけが
     * 出ているときに、入力欄の中身（変換後）と数えた長さ（かな）が食い違う）
     */
    private fun shownComposingText(): String {
        val form = formText()
        val range = activeRange()
        return when {
            form != null -> if (range == null) form else form + composer.display.substring(range)
            // 範囲の候補を選んでいる間は、範囲の部分をその候補で見せる
            range != null && rangeChoice != null -> rangeChoice + composer.display.substring(range)
            // 範囲を決めているとき・ライブ変換でないときは、liveDisplay がかなのまま（composer.display）を返す
            else -> liveDisplay()
        }
    }

    /**
     * 入力欄に、かなではなく変換した文字（ライブ変換の仮表示や選んだ候補）を出しているか。
     * 出しているあいだは、入力欄の文字の位置をかなの位置に対応付けられない
     */
    private fun showsConvertedText(): Boolean =
        formText() == null && activeRange() == null && liveDisplay() != composer.display

    /**
     * 英単語の予測を出し直す。英字入力で、入力中の文字がなく、カーソルの前が打ちかけの英単語のときだけ出す。
     * パスワード欄など・候補を出さないよう求めている欄・語の途中にカーソルがあるときは出さない
     */
    private fun updateEnglishSuggestions() {
        val bar = candidateBar ?: return
        val words = englishWords
        val f = field
        val ic = editTarget()
        // 候補を出さないよう求める欄（TYPE_TEXT_FLAG_NO_SUGGESTIONS）でも出す。検索欄（Google の AI モードなど）や
        // アドレスバーは自分の候補を出すためにいつもこの指定をしていて、従うと予測がまったく出なくなるため。
        // シークレットモードやパスワードの欄でも出す（打った語は覚えない）。メールや名前の欄がパスワードの欄として
        // 渡されることがあり、止めると打てなくなるため
        latinPinned = emptyList()
        if (ic == null || f == null || !isHalfWidthTyping(keyboard) || !composer.isEmpty) {
            bar.setSuggestions(emptyList())
            return
        }
        val after = ic.getTextAfterCursor(1, 0) ?: ""
        val before = ic.getTextBeforeCursor(MAX_ENGLISH_WORD, 0)?.toString() ?: ""
        if (EnglishWords.continuesWord(after)) {
            bar.setSuggestions(emptyList())
            return
        }
        // 登録した語（読みが英字のもの。「s2k」など数字まじりも）を、英単語の予測より先に出す
        val token = before.takeLastWhile { !it.isWhitespace() }
        latinPinned = if (token.isEmpty() || pinnedIndex.isEmpty) emptyList() else pinnedIndex.match(token)
        val word = EnglishWords.currentWord(before)
        val english = if (words == null || !prefs.englishPrediction || word.isEmpty()) emptyList() else completeEnglish(word)
        bar.setSuggestions((latinPinned + english).distinct())
    }

    /** 英字入力で、予測の先頭に出している登録した語（選んだら、打った文字のかたまりごと置き換える） */
    private var latinPinned: List<String> = emptyList()

    /** 英単語の予測。登録した語・覚えた語を辞書の語より先に出す */
    private fun completeEnglish(prefix: String): List<String> = UserEnglishWords.complete(
        prefix,
        prefs.englishUserWords,
        if (prefs.englishLearning) prefs.englishLearned else emptyMap(),
        englishWords?.complete(prefix, ENGLISH_SUGGESTIONS + 4).orEmpty(),
        ENGLISH_SUGGESTIONS,
    )

    /**
     * 候補の長押し：覚えた英単語なら忘れて、予測を出し直す。それ以外（辞書の語・変換の候補）は何もしない
     */
    private fun forgetEnglishCandidate(word: String): Boolean {
        val english = isHalfWidthTyping(keyboard) || word in latinCandidates
        if (!english || prefs.englishLearned.keys.none { it.equals(word, ignoreCase = true) }) return false
        return showKeyboardConfirm("「$word」を消しますか？") {
            if (!prefs.forgetEnglish(word)) return@showKeyboardConfirm
            if (latinRun.active && !composer.isEmpty) refreshComposing() else updateEnglishSuggestions()
        }
    }

    /**
     * キーボードの上（候補バーとキーボードを合わせた場所の真ん中）に「消す・キャンセル」の確認を出す。
     * 出す前に高さを測って位置を決め、動かさずにその場所に出す（上に出てから下りてこないように）
     * @return 出せたか
     */
    private fun showKeyboardConfirm(title: String, positive: String = "消す", onOk: () -> Unit): Boolean {
        val anchor = inputRoot ?: return false
        // ダイアログの明るさはキーボードの地の色に合わせる（端末の暗い表示には合わせない）
        val bg = KeyboardTheme.current(this).background
        val dark = 0.299 * android.graphics.Color.red(bg) + 0.587 * android.graphics.Color.green(bg) + 0.114 * android.graphics.Color.blue(bg) < 128
        val config = android.content.res.Configuration(resources.configuration).apply {
            uiMode = (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (dark) android.content.res.Configuration.UI_MODE_NIGHT_YES else android.content.res.Configuration.UI_MODE_NIGHT_NO
        }
        // 設定画面のダイアログと同じテーマ・字（AppDialogBuilder が字を付ける）
        val dialogContext = android.view.ContextThemeWrapper(createConfigurationContext(config), dev.jpkeyboard.R.style.Theme_JpKeyboard)
        val dialog = dev.jpkeyboard.settings.AppDialogBuilder(dialogContext)
            .setTitle(title)
            .setPositiveButton(positive) { _, _ -> onOk() }
            .setNegativeButton("キャンセル", null)
            .create()
        // 設定画面の外なので、色はキーボードの色から直接付ける（地・文字・ボタン）
        val theme = KeyboardTheme.current(this)
        // 設定画面のダイアログと同じく、左右 24dp 空けて置く（上下はキーボードの真ん中に合わせるので空けない）
        val h = dp(24)
        val face = android.graphics.drawable.GradientDrawable().apply {
            setColor(
                if (dark) KeyboardTheme.mix(theme.background, theme.text, 0.08f)
                else KeyboardTheme.mix(theme.background, android.graphics.Color.WHITE, 0.85f),
            )
            cornerRadius = dp(28).toFloat()
        }
        // 手元で押せるよう、候補バーとキーボードを合わせた場所の真ん中に置く
        val target = keyboard?.takeIf { it.isShown } ?: anchor
        fun centerY(dialogHeight: Int): Int {
            val loc = IntArray(2)
            target.getLocationOnScreen(loc)
            val barTop = candidateBar?.takeIf { it.isShown }?.let { b -> IntArray(2).also { b.getLocationOnScreen(it) }[1] } ?: loc[1]
            val top = minOf(barTop, loc[1])
            val center = (top + loc[1] + target.height) / 2
            return (center - dialogHeight / 2).coerceAtLeast(0)
        }
        val window = dialog.window ?: return false
        window.setBackgroundDrawable(android.graphics.drawable.InsetDrawable(face, h, 0, h, 0))
        window.addFlags(
            android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
                android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        )
        // 出す前に、画面の幅で中身の高さを測って位置を決める。出たあとに動かす動きもなくす
        val screenW = resources.displayMetrics.widthPixels
        val decor = window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(screenW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        window.attributes = window.attributes.apply {
            token = anchor.windowToken
            type = android.view.WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
            gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
            y = centerY(decor.measuredHeight)
            windowAnimations = 0
        }
        runCatching { dialog.show() }.onFailure { return false }
        // 測った高さと実際の高さが違ったときだけ、少し直す
        decor.post {
            val w = dialog.window ?: return@post
            val y = centerY(decor.height)
            if (kotlin.math.abs(w.attributes.y - y) > dp(4)) w.attributes = w.attributes.apply { this.y = y }
        }
        fun paint(v: View) {
            if (v is android.widget.TextView) v.setTextColor(theme.text)
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) paint(v.getChildAt(i))
        }
        paint(decor)
        return true
    }

    /** 英単語を使ったことを覚える。覚える設定でないとき・パスワード欄など学習しない欄では覚えない */
    private fun learnEnglishWord(word: String) {
        if (!prefs.englishLearning || field?.isSecret != false || ownEditing) return
        prefs.learnEnglish(word)
    }

    /** 英字入力で語の区切り（空白・記号・改行）を打つ直前に呼ぶ。カーソルの前の打ち終えた語を覚える */
    private fun learnWordBeforeCursor() {
        if (!isHalfWidthTyping(keyboard) || !composer.isEmpty) return
        val ic = editTarget() ?: return
        val word = EnglishWords.currentWord(ic.getTextBeforeCursor(MAX_ENGLISH_WORD, 0) ?: "")
        if (word.isNotEmpty() && !EnglishWords.continuesWord(ic.getTextAfterCursor(1, 0) ?: "")) learnEnglishWord(word)
    }

    /** 届いてまもない認証コードがあれば、入力中でないときに候補バーに出す */
    private fun updateOneTimeCode() {
        val bar = candidateBar ?: return
        val code = if (prefs.oneTimeCode) OneTimeCodeStore.current() else null
        bar.setOneTimeCode(code?.code)
        if (code != null) autoInsertCode(code)
        taggerHandler.removeCallbacks(codeExpiry)
        if (code != null) {
            val left = OneTimeCodeStore.LIFETIME_MS - (SystemClock.elapsedRealtime() - code.receivedAt)
            taggerHandler.postDelayed(codeExpiry, left.coerceAtLeast(0) + 100)
        }
    }

    /** 自動で入れたコードの知らせ（同じコードを2度入れない） */
    private var autoInsertedKey: String? = null

    /**
     * 認証コードを入れる欄（数字だけの欄・ヒントに「コード」「認証」などとある欄）が空なら、選ばなくても自動で入れる。
     * うまく入らなかったときのために、候補バーにはコードを残したままにする（閉じるか、時間がたつまで）
     */
    private fun autoInsertCode(code: OneTimeCodeStore.Code) {
        if (code.key == autoInsertedKey || !isInputViewShown || !composer.isEmpty || ownEditing) return
        val info = currentInputEditorInfo ?: return
        val hint = info.hintText?.toString().orEmpty()
        val codeField = isNumberOnly(info) || CODE_FIELD_HINT.containsMatchIn(hint)
        if (!codeField || field?.kind == FieldKind.PASSWORD && !CODE_FIELD_HINT.containsMatchIn(hint)) return
        val ic = currentInputConnection ?: return
        if (!isFieldEmpty()) return
        autoInsertedKey = code.key
        ic.commitText(code.code, 1)
    }

    /** 認証コードを押した（use）・閉じた。押したら入れる。コードは覚えない（文脈にも学習にも残さない） */
    private fun onOneTimeCode(use: Boolean) {
        val code = OneTimeCodeStore.current()?.code
        if (use && code != null) editTarget()?.commitText(code, 1)
        OneTimeCodeStore.dismiss()
        updateOneTimeCode()
    }

    /**
     * 英単語の予測を選んだ：打ちかけの語を置き換える。後ろに続く文字がないときだけ空白を足す
     * （日本語の文の途中や、句読点の前では足さない。メールアドレス・URL の欄でも足さない）
     */
    private fun commitSuggestion(word: String) {
        val ic = editTarget() ?: return
        val wasKanaLatin = keyboard?.mode == KeyboardView.Mode.KANA && latinRun.active
        val before = ic.getTextBeforeCursor(MAX_ENGLISH_WORD, 0)?.toString() ?: ""
        val pinned = word in latinPinned
        // 登録した語は、読みとして打った文字のかたまり（「s2k」）ごと置き換える
        val typed = if (pinned) before.takeLastWhile { !it.isWhitespace() } else EnglishWords.currentWord(before)
        val kind = field?.kind
        val atEnd = ic.getTextAfterCursor(1, 0).isNullOrEmpty()
        // かな入力中の Shift 英字では、選んだあとにすぐ日本語を続けられるよう後ろに空白を足さない。
        // 登録した語が英字だけでなければ（日本語の語など）、後ろに空白は入れない
        val noSpace = !atEnd || wasKanaLatin || kind == FieldKind.EMAIL || kind == FieldKind.URL || (pinned && word.any { it.code > 0x7F })
        val text = if (noSpace) word else "$word "
        ownSelectionUntil = SystemClock.uptimeMillis() + OWN_SELECTION_MS
        ic.beginBatchEdit()
        if (typed.isNotEmpty()) ic.deleteSurroundingText(typed.length, 0)
        ic.commitText(text, 1)
        ic.endBatchEdit()
        if (typed.isNotEmpty()) trackDelete(typed.length)
        trackCommit(text)
        if (!pinned) learnEnglishWord(word)
        if (wasKanaLatin) {
            latinRun.end()
            updateEnglishSuggestions()
        }
    }

    /** Shift で打ち始めた英字の途中に出している英単語の予測（先頭は打ったままの語） */
    private var latinCandidates: List<String> = emptyList()

    /** Shift で打ち始めた英字のうち、いま打っている語（最後の空白より後ろ） */
    private fun latinWord(): String {
        val display = composer.display
        val start = latinRun.startIndex.coerceIn(0, display.length)
        return display.substring(start).substringAfterLast(' ')
    }

    /** 打っている英語の語と、その続きの英単語の予測。予測を出さない設定・欄なら空 */
    private fun latinPredictions(): List<String> {
        val f = field
        if (!prefs.englishPrediction || f == null) return emptyList()
        val word = latinWord()
        if (word.isEmpty() || word.any { !it.isLetter() && it != '\'' }) return emptyList()
        if (englishWords == null) return emptyList()
        return listOf(word) + completeEnglish(word)
    }

    /**
     * 英単語の予測を選んだ：打っている語をその語に置き換えて、英字の続きを終える（次に打つ字はかなに戻る）。
     * 入力中の文字が英字だけなら、そのまま確定する
     */
    private fun pickLatinWord(word: String) {
        val typed = latinWord()
        learnEnglishWord(word)
        repeat(typed.length) { composer.backspace() }
        composer.typeLiteral(word)
        latinRun.end()
        latinCandidates = emptyList()
        if (composer.reading.none { it in 'ぁ'..'ゖ' }) {
            commitText(composer.reading)
            return
        }
        liveSuspended = false
        refreshComposing(resetCandidates = true)
    }

    /** 入力中の文字をすべて確定するときの文字列。範囲を決めていれば、範囲の先頭の候補と残りの読みをつなぐ */
    private fun flushText(): String {
        val range = activeRange()
        val reading = targetReading()
        val first = candidateFor(reading) ?: reading
        if (range == null) {
            if (prefs.liveConversion && liveSurface != null) return liveDisplay(finalize = true)
            return first
        }
        return first + composer.reading.drop(range)
    }

    /** 候補バーの1位が reading に対応しているときだけ返す。古い候補で確定しないため */
    private fun candidateFor(reading: String): String? =
        candidateBar?.first?.takeIf { candidateReading == reading }

    /**
     * 文字を消したあとで止めていたライブ変換の表示に戻す。入力中の文字全体が、打っているときと同じ仮の変換になる
     * （確定も選択もしていない状態）。変換結果がまだなければ、届いたときに表示が変わる
     */
    private fun resumeLiveDisplay() {
        liveSuspended = false
        Log.d(LOG_CONTEXT, "resume live full=${liveKana().length} ready=${liveProvisional != null || liveSurface != null}")
        if (liveProvisional == null && liveSurface == null) {
            // 消した直後で、まだ結果が届いていない（または頼んでいない）
            requestCandidates()
            return
        }
        updateComposingText()
    }

    /** スペースの初回。候補があれば1位を明示的に選び、なければ届いたときに選ぶ */
    private fun beginLiveSelection() {
        if (liveCandidates.isNotEmpty() && liveKana().startsWith(liveReading)) {
            liveIndex = 0
            selectLiveIndex()
            rankShownCandidates()
            return
        }
        selectFirstPending = true
        requestCandidates()
    }

    /**
     * いま出している候補の2番目以降を、前後の文脈つきで確かめ役に並べ直してもらう。先頭（表示していた表記）は動かさない。
     * 候補を選び始めたときと、変換一覧を開いたときに呼ぶ。
     *
     * 文節の候補は辞書だけで作るので、辞書の順のままだと、文脈に合う語（「隣の客はよく｜かき」の「柿」）が
     * 下のほうに埋もれて、空白を何度も押さないと届かない。
     * 読み全体の候補を出しているとき（文節に分かれていない短い読み）は、辞書の候補も足して並べてもらう
     * （「隣の客はよく」と確定したあとに「かき」とだけ打ったとき、「柿」は足さないと候補に入らない）
     */
    private fun rankShownCandidates() {
        val reading = candidateReading
        val list = currentCandidates
        val ranged = activeRange() != null
        if ((!prefs.liveConversion && !ranged) || reading.isEmpty() || list.isEmpty()) return
        if (liveRankedFor == reading || !composer.reading.startsWith(reading)) return
        // 範囲を決めているときの候補も、その範囲の読み全体に対するもの（モデルの結果＋辞書）
        val whole = ranged || reading.length >= liveKana().length
        if (!whole && list.size < 3) return
        liveRankedFor = reading
        // 結果が届くまでは、前の読みで並べ直した順を使わない
        liveRanked = emptyList()
        val (left, right) = conversionContext()
        // 読みの後ろの文字：文全体の変換のうち、この文節より後ろの部分（分かっていれば）と、入力欄のカーソルの後ろ
        val after = if (whole) right else liveTail.orEmpty() + right
        engine.rankCandidates(reading, left, after, list.drop(1), addDictionary = whole) { ranked ->
            if (candidateReading != reading || currentCandidates != list) return@rankCandidates
            val next = listOf(list[0]) + ranked
            liveRanked = next
            // 選んでいる候補は、並べ直したあとも同じものを選んだままにする
            if (liveManualSelection && liveReading == reading && liveCandidates == list) {
                val selected = list.getOrNull(liveIndex)
                liveCandidates = next
                liveIndex = next.indexOf(selected).coerceAtLeast(0)
            }
            // 範囲の候補を選んでいれば、同じ候補を選んだままにする
            rangeChoice?.let { rangeChoiceIndex = next.indexOf(it).coerceAtLeast(0) }
            val selected = when {
                rangeChoice != null -> rangeChoiceIndex
                liveManualSelection && liveReading == reading -> liveIndex
                else -> CandidateBar.NO_SELECTION
            }
            Log.d(LOG_CONTEXT, "candidates ranked n=${next.size} added=${next.size - list.size} whole=$whole")
            showCandidates(next, reranked = true, selected = selected)
        }
    }

    /**
     * 範囲を決めているときの空白：範囲の候補を選ぶ。1回目で1番目、押すたびに次の候補。
     * 範囲の部分を選んだ候補で見せ、改行でその候補を確定する（残りは入力中のまま続ける）
     */
    private fun nextRangeCandidate() {
        val reading = targetReading()
        val list = currentCandidates
        if (candidateReading != reading || list.isEmpty()) {
            // 範囲を変えた直後で、まだ候補が届いていない
            Log.d(LOG_CONTEXT, "range space: no candidates yet")
            requestCandidates()
            return
        }
        rangeChoiceIndex = if (rangeChoice == null) 0 else (rangeChoiceIndex + 1) % list.size
        rangeChoice = list[rangeChoiceIndex]
        Log.d(LOG_CONTEXT, "range space index=$rangeChoiceIndex of ${list.size} range=${reading.length}")
        candidateBar?.setSelected(rangeChoiceIndex)
        updatePanel()
        updateComposingText()
        // 2番目以降を、前後の文脈つきで並べ直してもらう
        rankShownCandidates()
    }

    /** スペースで次の候補へ。候補が少なければ変換一覧を開いて候補を増やす */
    private fun nextLiveCandidate() {
        Log.d(LOG_CONTEXT, "space live=${liveReading.length} full=${liveKana().length}")
        if (liveCandidates.isNotEmpty() && !liveKana().startsWith(liveReading)) {
            // 表示中の候補が古い読みのもの。今の文節で取り直す
            requestCandidates()
            return
        }
        if (liveCandidates.size <= 1) {
            // 文節候補がないときは、文全体の候補をスペースで送る
            if (currentCandidates.size > 1) {
                liveCandidates = currentCandidates
                liveReading = liveKana()
                liveTail = null
                liveIndex = currentCandidates.indexOf(liveSurface).coerceAtLeast(0)
                rankShownCandidates()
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
        if (liveCandidates.isNotEmpty() && !liveKana().startsWith(liveReading)) {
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
     * 候補は出したときの読みの部分だけを確定し、後ろは入力中のまま続ける。変換一覧の文字種は読み全体を確定する。
     * どの読みに対する候補か分からなくなっているときは、確定せずに候補を取り直す。
     */
    private fun selectCandidate(text: String) {
        if (recordingTyping) TypingRecorder.recordCandidate(text)
        if (latinRun.active && text in latinCandidates) {
            pickLatinWord(text)
            return
        }
        formPreview = null
        val liveNow = prefs.liveConversion && activeRange() == null && !composer.isEmpty
        // 候補バーの候補は、出したときの読み（candidateReading）に対応している。その読みの部分だけを確定し、
        // 後ろは入力中のまま続ける。打ち続けて読みが伸びたあとに前の文節の候補を押しても、後ろを消さない
        val reading = candidateReading
        if (liveNow && text in currentCandidates && reading.isNotEmpty() && liveKana().startsWith(reading)) {
            Log.d(LOG_CONTEXT, "select candidate reading=${reading.length} full=${liveKana().length} pending=${composer.hasPending}")
            if (reading.length < composer.display.length) rangeEnd = reading.length
            commitConversion(text)
            return
        }
        if (liveNow && expanded && text !in currentCandidates && charFormItems().any { it.text == text }) {
            // 変換一覧の文字種（カタカナなど）は、入力中の読み全体に対するもの。読み全体をその文字種で確定する。
            // 文節の候補と同じ扱いにすると、文節ぶんの読みだけが消えて、読み全体の文字種のあとに後ろのかなが残る
            Log.d(LOG_CONTEXT, "select form full=${composer.kana.length} pending=${composer.hasPending}")
            commitText(text)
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
        if (liveNow) {
            // どの読みに対する候補か分からなくなっている（打ち続けて候補を出し直している途中など）。入力中の文字全体を
            // この候補に置き換えると後ろが消えるので、何もせず候補を取り直す
            Log.d(LOG_CONTEXT, "select ignored reading=${candidateReading.length} full=${composer.kana.length}")
            requestCandidates()
            return
        }
        commitConversion(text)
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
        // 最初の文節だけを確定するときは、残りの部分の変換（確定する前に見せていたもの）を覚えておく
        val tail = liveTail?.takeIf {
            prefs.liveConversion && range == liveReading.length && liveKana().startsWith(liveReading)
        }
        val tailReading = liveTailReading
        composer.dropPrefix(range)
        rangeEnd = null
        // 確定した部分が左の文脈に入るので、読み直す
        outerContext = null
        latinRun.end()
        clearLive()
        if (tail != null) {
            // 残りは、新しい変換結果が出るまで、いままでの変換のまま見せる（一度かなに戻すと、確定のたびにちらつく）
            liveProvisional = tail
            liveProvisionalReading = tailReading
        }
        ic.beginBatchEdit()
        ic.commitText(text, 1)
        ic.setComposingText(shownComposingText(), 1)
        ic.endBatchEdit()
        // 続けて打っているわけではないので、残りは待たずにすぐ確かめ直す
        refineNow = true
        liveSuspended = false
        trackCommit(text)
        if (composingStart >= 0) composingStart += text.length
        ownSelectionUntil = SystemClock.uptimeMillis() + OWN_SELECTION_MS
        setExpanded(false)
        refreshComposing(updateEditor = false, resetCandidates = true)
    }

    /**
     * 登録した語のうち、入力中の読み全体で前方一致するものを候補の先頭に出す。
     * ローマ字の打ちかけ（「なk」の「k」）は除いて比べる。範囲を決めているときやパスワード欄では出さない
     */
    private fun updatePinned() {
        val bar = candidateBar ?: return
        if (composer.isEmpty || activeRange() != null || pinnedIndex.isEmpty) {
            bar.setPinned(emptyList())
            return
        }
        val input = if (composer.hasPending) composer.kanaWithFinalN else composer.reading
        // 英字の読み（「s2k」など）は、ローマ字の打ちかけ（「s」）のうちから出す。打ったままの文字でも比べる
        val asTyped = composer.display
        val pinned = pinnedIndex.match(input) +
            (if (asTyped != input) pinnedIndex.match(asTyped) else emptyList())
        bar.setPinned(pinned.distinct().take(PinnedWords.MAX))
    }

    /** 登録した語を押したら、入力中の文字全体をその語で確定する */
    private fun commitPinned(word: String) {
        if (composer.isEmpty) return
        formPreview = null
        rangeEnd = null
        Log.d(LOG_CONTEXT, "commit pinned len=${word.length}")
        commitText(word)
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
        updatePinned()
        val composing = !composer.isEmpty
        keyboard?.converting = composing
        keyboard?.inserting = composer.isInserting
        candidateBar?.setComposing(composing)
        if (!composing) {
            latinRun.end()
            formPreview = null
            clearLive()
            engine.cancel()
            showCandidates(emptyList(), reranked = false)
            setExpanded(false)
            return
        }
        val reading = targetReading()
        // 推論の準備ができていないときは、読みそのままと文字種ボタンで入力を続ける。
        // シークレットモードやパスワードの欄（覚えない欄）でも変換はする（メールや名前の欄がパスワード扱いのことがあるため）
        if (!engine.isReady) {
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
        // 日本語のあとに Shift で英字を打っているときも、英単語の予測は変換を待たずにすぐ出す（変換の候補は出さない）
        if (latinRun.active) showCandidates(emptyList(), reranked = false)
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
        if (composer.isInserting) {
            // 挿入中は、かなのまま見せて、文字を入れる位置にカーソルを置く
            val text = SpannableString(composer.display)
            text.setSpan(UnderlineSpan(), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            ic.beginBatchEdit()
            ic.setComposingText(text, 1)
            if (composingStart >= 0) (composingStart + composer.insertPoint).let { ic.setSelection(it, it) }
            ic.endBatchEdit()
            return
        }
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
            val display = shownComposingText()
            val live = prefs.liveConversion && liveSurface != null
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
        // 範囲の候補を選んでいれば、範囲の部分をその候補で見せる。色を付けるのは範囲（候補）の部分
        val text = SpannableString(shownComposingText())
        val focus = (rangeChoice?.length ?: range).coerceAtMost(text.length)
        text.setSpan(UnderlineSpan(), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(BackgroundColorSpan(RANGE_COLOR), 0, focus, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        ic.beginBatchEdit()
        ic.setComposingText(text, 1)
        if (composingStart >= 0) ic.setSelection(composingStart + focus, composingStart + focus)
        ic.endBatchEdit()
    }

    /** Shift で打ち始めた英字だけを入力している（かなを含まない） */
    private fun latinOnly(): Boolean = latinRun.active && composer.reading.none { it in 'ぁ'..'ゖ' }

    private fun requestCandidates() {
        // 新しく変換を頼むので、待たせていた結果はもう使わない
        dropHeldFinalN()
        if (composer.isEmpty || !engine.isReady || latinOnly()) return
        if (composer.hasPending && activeRange() == null && (!prefs.liveConversion || composer.kana.isEmpty())) return
        scheduleTagger()
        val requestedAt = SystemClock.elapsedRealtime()
        val branches = if (expanded) ConversionEngine.BRANCHES_EXPANDED else ConversionEngine.BRANCHES
        val (left, right) = conversionContext()
        val reading = requestReading()
        val live = prefs.liveConversion && activeRange() == null
        val hasVerifier = prefs.engineConfig.verifier != null || prefs.engineConfig.useLoopModel
        // ライブ変換では、最初の文節（辞書で見た切れ目まで）の候補も一緒に求める。辞書を引くのは推論のスレッド
        val immediate = deleted || refineNow
        deleted = false
        refineNow = false
        val keyTypos = if (prefs.typoCorrection) composer.keyTypos(reading.length) else null
        // 変換結果を表示と候補に反映する。held は、待たせておいた結果をあとから反映するとき
        fun deliver(result: ConversionEngine.Result, held: Boolean) {
            if (result.partial) {
                applyPartial(result)
                return
            }
            if (composer.isEmpty || result.reading != requestReading()) return
            // ライブ表示は、下書きではなく確かめ直した結果だけを使う（途中で2回書き換えない）
            if (live && !result.reranked && hasVerifier) return
            // 打ちかけの「n」を「ん」として変換した結果は、続けて母音を打つと使えなくなる（「の」「に」「な」）。
            // すぐ表示に使うと、「…ん」の変換が一瞬出たあと全体がかなに戻り、また変換されて、な行を打つたびにちらつく。
            // 指が止まったと分かるまで反映を待つ（それまでは、いままでの変換のあとに n を見せる）。
            // 待っている間に空白か改行が来たら、その場で反映する（[useHeldFinalN]）。
            // 待つのは打っている間だけ。空白などを押したあとに届いた結果はすぐ使う（待つと、候補を選び始めるのが遅れる）
            if (!held && live && composer.pendingIsFinalN && lastKeyTyped) {
                val wait = FINAL_N_SHOW_MS - (SystemClock.uptimeMillis() - lastKeyAt)
                if (wait > 0) {
                    dropHeldFinalN()
                    val run = Runnable {
                        heldFinalN = null
                        deliver(result, held = true)
                    }
                    heldFinalN = run
                    taggerHandler.postDelayed(run, wait)
                    return
                }
            }
            // 文節の切れ目がまだ分からないときは、文全体の変換候補を出さず、読みのままにする。
            // 文全体の候補（「ニューラルネットワークは」など）を一度出してから文節候補に切り替えると、
            // 候補がくっついたり分かれたりして見えるため。
            val prefixReading = result.clause?.reading.orEmpty()
            // 文節の候補の先頭は、文全体の変換（仮表示）のうちこの文節に当たる部分にする。辞書だけの候補はその後ろ。
            // 読みで出す記号（「みぎ」→「→」）も混ぜる
            val prefixCandidates = result.clause?.let { clause ->
                // 文節の読みのカタカナも、候補になければ最後に足す
                LiveText.withKatakana(
                    SymbolReadings.mixIn(
                        LiveText.clauseCandidates(result.candidates, result.reading, clause.modelSurfaces, clause.candidates),
                        prefixReading,
                    ),
                    prefixReading,
                )
            }.orEmpty()
            Log.d(LOG_CONTEXT, "live result ${SystemClock.elapsedRealtime() - requestedAt}ms reranked=${result.reranked} full=${composer.kana.length} prefix=${prefixReading.length} candidates=${prefixCandidates.size}")
            // すでに出している文節のほうが長いなら、短い候補に戻さない（打鍵のたびにちらつかないように）
            val keepPrevious = live && LiveText.shouldKeepPrevious(
                liveReading = liveReading,
                kana = liveKana(),
                kanaLength = liveKana().length,
                prefixReading = prefixReading,
                hasLiveCandidates = liveCandidates.isNotEmpty(),
            )
            if (prefixCandidates.isNotEmpty() && !keepPrevious) {
                applyLivePrefix(prefixReading, prefixCandidates)
                // 文全体の変換のうち、この文節より後ろの部分。文節を選んだあとも見せ続ける
                val tail = result.clause?.takeIf { liveReading == prefixReading }?.let {
                    LiveText.tailAfterClause(result.candidates, result.reading, it.modelSurfaces, prefixReading)
                }
                liveTail = tail?.first
                liveTailReading = tail?.second.orEmpty()
            } else if (keepPrevious) {
                // 残した文節は前の結果のもの。後ろの部分は、いまの文全体の変換とは合わないので使わない
                liveTail = null
                liveTailReading = ""
            } else if (live && !liveManualSelection) {
                // 文節の切れ目がない（読み全体で1つの文節）。前に出した文節は、いまの変換では語の途中で切れるので捨てる。
                // 選んでいる最中は変えない
                liveSurface = null
                liveReading = ""
                liveCandidates = emptyList()
                liveIndex = 0
                liveTail = null
                liveTailReading = ""
            } else if (result.clause == null) {
                liveTail = null
                liveTailReading = ""
            }
            // 文全体の1位は、確定せず「仮表示」に使う。
            // モデルが勝手に足した末尾の句読点（「こんにちは。」の「。」）は、入力していなければ外す
            if (live && !liveManualSelection && result.candidates.isNotEmpty()) {
                liveProvisional = LiveText.provisional(result.candidates, result.reading)
                liveProvisionalReading = result.reading
            }
            val livePrefix = when {
                keepPrevious -> liveCandidates
                // 選んでいる最中は、選んでいる並び（[applyLivePrefix] が保ったもの）のまま出す
                prefixCandidates.isNotEmpty() -> if (liveReading == prefixReading && liveCandidates.isNotEmpty()) liveCandidates else prefixCandidates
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
                // 読み全体の候補を選んでいる最中は、選んでいる並び（文脈つきで並べ直して、辞書の候補を足したもの）を保つ
                live && liveManualSelection && liveReading == result.reading && liveCandidates.isNotEmpty() -> {
                    liveCandidates = liveCandidates + withReading(fullCandidates, result.reading).filter { it !in liveCandidates }
                    liveCandidates
                }
                // 文節がまだ決まらないときも、変換候補は出す（出さないと変換できない）。
                // 文節が決まったら、上の livePrefix に切り替える
                else -> withReading(fullCandidates, result.reading)
            }
            // 候補が本当にないときだけ、読みを薄い色で出す
            val hint = if (live && candidates.isEmpty()) liveKana() else null
            // スペースの初回で文節候補がまだ無いときは、文全体の1位を選んでおく。
            // 文節候補がある場合は上の applyLivePrefix が先に1位を選ぶので、ここには来ない
            if (live && selectFirstPending && candidates.isNotEmpty()) {
                selectFirstPending = false
                liveCandidates = candidates
                liveReading = liveKana()
                liveTail = null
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
            // 同じ読みの候補を、前に文脈つきで並べ直してあれば、その順を保つ（届くたびに辞書の順へ戻さない）
            val ranked = liveRanked.takeIf { liveRankedFor == candidateReading }.orEmpty()
            val shown = LiveText.mergeRanked(candidates, ranked)
            if (ranked.isNotEmpty() && liveReading == candidateReading && liveCandidates.isNotEmpty()) {
                val selectedText = if (liveManualSelection) liveCandidates.getOrNull(liveIndex) else null
                liveCandidates = shown
                liveIndex = selectedText?.let { shown.indexOf(it) }?.coerceAtLeast(0) ?: 0
                liveSurface = shown[liveIndex]
            }
            // 選んでいる候補の枠は、スペースなどで候補を選び始めてから出す
            // 範囲の候補を選んでいる途中に結果が届いたら（下書きのあとの確かめ直しなど）、同じ候補を選んだままにする
            rangeChoice?.let { rangeChoiceIndex = shown.indexOf(it).coerceAtLeast(0) }
            val selected = when {
                rangeChoice != null && activeRange() != null -> rangeChoiceIndex
                live && !liveManualSelection -> CandidateBar.NO_SELECTION
                else -> liveIndex
            }
            showCandidates(shown, result.reranked, selected = selected, hint = hint)
            updateComposingText()
            // 空白を押してから候補が届いた場合も、選び始めた文節の候補を並べ直してもらう
            if (live && (liveManualSelection || expanded)) rankShownCandidates()
            // 入力中の読みが長くなっていたら、先頭の文節を確定して、変換する範囲を短く保つ
            if (live) autoCommitHead()
        }
        engine.request(
            reading, left, right, branches, tags = taggerTags, clauseOf = if (live) liveKana() else null, immediate = immediate,
            keyTypos = keyTypos,
            // ライブ変換は確かめ直した結果だけを表示するので、下書きは確かめ直しのためだけに要る。
            // 変換一覧を開いているときは候補を多く見せたいので、モデルの下書き（枝分かれ多め）を使う
            draftForVerifierOnly = live && hasVerifier && !expanded,
            // 打っている途中は、打鍵のすき間に遠い部分から確かめ直す（文全体は指が止まってから）
            chunked = live && hasVerifier && !expanded && lastKeyTyped && !liveManualSelection,
        ) { result -> deliver(result, held = false) }
    }

    /**
     * 打鍵のすき間に確かめ直した、読みの先頭の部分の結果を表示に使う。前に出していた変換（文全体の確かめ直しの結果）より
     * 長い部分を確かめ直せたときだけ置き換え、残りはかなのまま見せる（短い部分で置き換えると、出ていた変換がかなに戻る）
     */
    private fun applyPartial(result: ConversionEngine.Result) {
        if (composer.isEmpty || !prefs.liveConversion || activeRange() != null || liveManualSelection || liveSuspended) return
        val kana = liveKana()
        val surface = result.candidates.firstOrNull() ?: return
        if (!kana.startsWith(result.reading)) return
        val current = liveProvisionalReading
        if (liveProvisional != null && kana.startsWith(current) && current.length > result.reading.length) return
        Log.d(LOG_CONTEXT, "live partial ${result.reading.length}/${kana.length}")
        liveProvisional = surface
        liveProvisionalReading = result.reading
        updateComposingText()
    }

    /**
     * 入力中の読みが長くなったら、先頭の文節を、いま表示している変換のまま自動で確定する。確定したら true。
     *
     * 打つたびに入力中の読み全体を変換し直すので、確定せずに長く打つと、確かめ直しが次の打鍵までに終わらなくなる
     * （実機で、読みが20文字までなら打鍵の95%で終わるが、21〜40文字で36%、41文字以上で11%。終わらない間は表示が
     * 変わらず、空白を押してからも数秒かかることがあった）。先頭から確定していけば、変換する範囲は長くならない。
     * 確定した部分は左の文脈として残るので、後ろの変換の手がかりは減らない。
     * 候補を選んでいる最中・文字を消したあと・変換一覧を開いている間は、確定しない。
     * 打っている間だけ行う（最後に押したキーが文字のとき）
     */
    private fun autoCommitHead(): Boolean {
        val limit = prefs.liveAutoCommitChars
        if (limit <= 0 || !prefs.liveConversion || activeRange() != null || formPreview != null) return false
        if (liveManualSelection || liveSuspended || expanded || selectFirstPending || !lastKeyTyped) return false
        val kana = liveKana()
        if (kana.length <= limit) return false
        val reading = liveReading
        val surface = liveSurface ?: return false
        // 先頭の文節の表記が「表示している変換のその部分」だと分かっているときだけ（確定で表示が変わらないように）
        if (liveIndex != 0 || liveTail == null || reading.isEmpty() || reading.length >= kana.length || !kana.startsWith(reading)) return false
        Log.d(LOG_CONTEXT, "auto commit head=${reading.length} full=${kana.length} limit=$limit")
        rangeEnd = reading.length
        commitConversion(surface)
        return true
    }

    /** 待たせている「ん」まで変換した結果を捨てる */
    private fun dropHeldFinalN() {
        heldFinalN?.let { taggerHandler.removeCallbacks(it) }
        heldFinalN = null
    }

    /** 待たせている「ん」まで変換した結果を、いま反映する（空白・改行を押したとき。その変換を選ぶ・確定するため） */
    private fun useHeldFinalN() {
        val run = heldFinalN ?: return
        taggerHandler.removeCallbacks(run)
        run.run()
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
        if (!prefs.lfmTagging || composer.isEmpty || field?.isSecret == true ||
            agentPanel?.visibility == View.VISIBLE
        ) return
        val sinceLast = SystemClock.elapsedRealtime() - taggerRequestedAt
        val wait = maxOf(TAGGER_IDLE_MS, TAGGER_MIN_INTERVAL_MS - sinceLast)
        taggerHandler.postDelayed(taggerRunnable, wait)
    }

    private fun requestTaggerTags() {
        if (!prefs.lfmTagging || composer.isEmpty || field?.isSecret == true ||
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
     * 変換に渡す左右の文脈。カーソルの前後の文字を入力欄から読んで使う（仕様「文脈の使い方」）。
     * 入力欄から読めないとき・入力欄が空のときは、このキーボードがいまの入力欄で打った文字を使う。
     * 読むのはいま入力している欄の中だけで、パスワード欄や文脈を使わないアプリでは読まない。
     * 読むのは入力を始めたときの1回だけ（[outerContext]）
     */
    private fun conversionContext(): Pair<String, String> {
        if (ownEditing) {
            // エージェントパネルの入力欄に打っているときは、その欄の入力中の文字より前を文脈にする
            val own = ownField?.ownText.orEmpty()
            // 欄に出している入力中の文字（ライブ変換の表示のことがある）を除く
            val composing = shownComposingText()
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
        // 入力欄に出している入力中の文字（[updateComposingText] と同じ。ライブ変換の仮表示だけが出ているときも含む）
        val composing = liveDisplay()
        // 範囲を決めているときは、カーソルが入力中の文字の途中にある。カーソルの後ろに残っている入力中の文字は、
        // まだ変換していないかななので文脈には使わない（試したところ、足すとかなのままの候補が上がることがあった）
        val rest = activeRange()?.let { composing.drop(it) }.orEmpty()
        val afterAll = ic.getTextAfterCursor(MAX_RIGHT_CONTEXT + rest.length, 0)?.toString().orEmpty()
        val after = (if (afterAll.startsWith(rest)) afterAll.drop(rest.length) else afterAll).take(MAX_RIGHT_CONTEXT)
        // 末尾で打っているときも、カーソルの前は入力欄から読む（もとからある文章の続きや、貼り付けたあとでも文脈が合う）。
        // カーソルの前には入力中の文字も入っているので、その分を除く
        val before = ic.getTextBeforeCursor(InputContextTracker.DEFAULT_MAX_CHARS + composing.length, 0)
        val left = InputContextTracker.leftFromField(before, composing, composing.dropLast(rest.length), tracker.context, after)
        Log.d(LOG_CONTEXT, "context left=${left.length} right=${after.length} fromField=${before != null && before.length > composing.length}")
        return left to after
    }

    private fun showCandidates(
        list: List<String>,
        reranked: Boolean,
        selected: Int = 0,
        hint: String? = null,
    ) {
        // Shift で打ち始めた英字の途中は、変換の候補の代わりに英単語の予測を出す
        if (latinRun.active && !composer.isEmpty) {
            latinCandidates = latinPredictions()
            if (latinCandidates.isNotEmpty()) {
                currentCandidates = latinCandidates
                candidateBar?.setCandidates(latinCandidates, selected = 0, hint = null)
                updatePanel()
                return
            }
        } else {
            latinCandidates = emptyList()
        }
        if (list.isEmpty()) candidateReading = ""
        currentCandidates = list
        if (reranked) {
            candidateBar?.setReranked(list, selected, hint)
        } else {
            candidateBar?.setCandidates(list, selected = selected, hint = hint)
        }
        updatePanel()
    }

    /** 読みそのもの（ひらがな）と、そのカタカナが候補になければ最後に足す */
    private fun withReading(candidates: List<String>, reading: String): List<String> =
        LiveText.withKatakana(if (reading in candidates) candidates else candidates + reading, reading)

    private fun performEnter() {
        // 絵文字の検索欄に打っているときの Enter は「検索」、エージェントパネルの入力欄では「実行」
        if (searchEditing) {
            submitSymbolSearch()
            return
        }
        if (ownEditing) {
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
        /** 認証コードを入れる欄らしいヒントの文字 */
        private val CODE_FIELD_HINT = Regex("(?i)コード|認証|確認番号|ワンタイム|暗証|code|otp|verification|pin")
        /** 欄が作り直されて番号が変わっても、同じアプリの同じ種類の欄に、この時間内に戻ったら閉じる前のモードのまま */
        private const val RETURN_KEEP_MODE_MS = 10 * 60 * 1000L
        private const val MAX_ENGLISH_WORD = 48
        /** 自分でカーソルを動かしたあと、その知らせが届ききるまで待つ時間 */
        private const val OWN_SELECTION_MS = 250L
        /** 変換する範囲に付ける色 */
        private const val RANGE_COLOR = 0x554C8DFF
        /** 入力が止まってからタグを作るまでの待ち時間 */
        /**
         * 打ちかけの「n」を「ん」として変換した結果を、表示に反映するまで待つ時間（最後の打鍵から）。
         * 「の」「に」などの n と母音の間はこれより短いので、打っている途中には反映されない
         */
        private const val FINAL_N_SHOW_MS = 300L
        private const val TAGGER_IDLE_MS = 700L
        /** タグ要求の最短間隔。連続でモデルを走らせない */
        private const val TAGGER_MIN_INTERVAL_MS = 2500L
        /** タグが返らなければタグなしで変換を続ける */
        private const val TAGGER_TIMEOUT_MS = 3500L
        /** キーボードを閉じてから、タガー（LFM3）を止めるまでの時間 */
        private const val TAGGER_IDLE_STOP_MS = 3 * 60_000L
    }
}
