package dev.jpkeyboard.settings

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationManagerCompat
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jpkeyboard.BuildConfig
import dev.jpkeyboard.R
import dev.jpkeyboard.agent.ExternalAppSettings
import dev.jpkeyboard.engine.Drafter
import dev.jpkeyboard.engine.EngineConfig
import dev.jpkeyboard.engine.ZenzModel
import dev.jpkeyboard.keyboard.KeyboardPreview
import dev.jpkeyboard.keyboard.KeyboardTheme
import dev.jpkeyboard.keyboard.KeyboardView
import dev.jpkeyboard.keyboard.KeyboardFont
import dev.jpkeyboard.keyboard.ToolbarButton
import dev.jpkeyboard.otp.GmailImap
import dev.jpkeyboard.otp.OneTimeCodeListener
import dev.jpkeyboard.otp.SmsCodeReader
import dev.jpkeyboard.tagger.Lfm3Model
import java.util.concurrent.CancellationException

/**
 * Material 3 カード型デザインのカスタム設定画面。
 * ルート（ダッシュボード）と各詳細ページ（入力と変換 / キーの操作 / 見た目 / 認証コード / エージェント / 詳細）を
 * [ARG_PAGE] で切り替えて表示する。
 */
class SettingsFragment : Fragment() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private var page: String = PAGE_HOME

    // ホーム画面の動的更新対象
    private var setupCard: View? = null
    private var setupEnableRow: SettingsUi.RowHandles? = null
    private var setupSelectRow: SettingsUi.RowHandles? = null

    // 認証コード画面の動的更新対象
    private var otpNotifRow: SettingsUi.RowHandles? = null
    private var otpSmsRow: SettingsUi.RowHandles? = null
    private var otpGmailSwitch: SettingsUi.SwitchRowHandles? = null
    private var otpGmailAccountRow: SettingsUi.RowHandles? = null

    // エージェント / LFM3 ダウンロードの状態
    private var downloader: Lfm3Model.Downloader? = null
    private var progressDialog: AlertDialog? = null
    private var progressBar: ProgressBar? = null
    private var progressText: TextView? = null
    private var lastProgressAt = 0L
    private var agentModelRow: SettingsUi.RowHandles? = null

    private val smsPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            updateOneTimeCodeAccess()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page = arguments?.getString(ARG_PAGE) ?: PAGE_HOME
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        prefs = Prefs(ctx)
        return when (page) {
            PAGE_INPUT -> buildInputPage(ctx)
            PAGE_ENGINE -> buildEnginePage(ctx)
            PAGE_WORDS -> buildWordsPage(ctx)
            PAGE_CLIPBOARD -> buildClipboardPage(ctx)
            PAGE_KEYS -> buildKeysPage(ctx)
            PAGE_FLICK -> buildFlickPage(ctx)
            PAGE_LOOK -> buildLookPage(ctx)
            PAGE_FONTS -> buildFontsPage(ctx)
            PAGE_SIZES -> buildSizesPage(ctx)
            PAGE_EXTERNAL -> buildExternalPage(ctx)
            PAGE_LFM -> buildLfmPage(ctx)
            PAGE_AGENT_APPS -> buildAgentAppsPage(ctx)
            PAGE_OTP -> buildOtpPage(ctx)
            PAGE_ADVANCED -> buildAdvancedPage(ctx)
            else -> buildHomePage(ctx)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.viewTreeObserver.addOnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) updateSetupState()
        }
    }

    override fun onResume() {
        super.onResume()
        updateSetupState()
        updateAgentModelSummary()
        updateOneTimeCodeAccess()
    }

    override fun onDestroyView() {
        dismissProgressDialog()
        setupCard = null
        setupEnableRow = null
        setupSelectRow = null
        otpNotifRow = null
        otpSmsRow = null
        otpGmailSwitch = null
        otpGmailAccountRow = null
        agentModelRow = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        downloader?.cancel()
        downloader = null
        super.onDestroy()
    }

    // =========================================================================
    // 各画面。説明文は出さず、項目名と（必要なら）いまの値・状態だけを出す
    // =========================================================================

    private fun buildHomePage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        // アプリのロゴ。見出しの帯ではなく画面の中に、真ん中に置く（収まらないときは、まとまりと一緒に送れる）。
        // もとの絵（高さ 36dp）より少し大きく 44dp にする
        addView(
            android.widget.ImageView(ctx).apply {
                setImageResource(R.drawable.ic_title_logo)
                imageTintList = android.content.res.ColorStateList.valueOf(SettingsUi.colorOnSurface(ctx))
                adjustViewBounds = true
                contentDescription = getString(R.string.app_name)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, SettingsUi.dp(ctx, 44f)).apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                topMargin = SettingsUi.dp(ctx, 24f)
                bottomMargin = SettingsUi.dp(ctx, 20f)
            },
        )
        // キーボードを有効にする・切り替える（両方済んだら隠す）。いちばん上に出す
        val setup = SettingsUi.card(ctx) {
            val enableRow = SettingsUi.actionRow(ctx, title = "キーボードを有効にする", summary = "", showChevron = true) {
                startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            }
            val selectRow = SettingsUi.actionRow(ctx, title = "キーボードを切り替える", summary = "", showChevron = true) {
                requireContext().getSystemService(InputMethodManager::class.java).showInputMethodPicker()
            }
            for (row in listOf(enableRow, selectRow)) {
                row.titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, HOME_TITLE_SP)
                row.summaryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            }
            setupEnableRow = enableRow
            setupSelectRow = selectRow
            addView(enableRow.root)
            addView(SettingsUi.divider(ctx))
            addView(selectRow.root)
        }
        setupCard = setup
        addView(setup)

        // 似たものどうしでまとめる：打つ・変換する / キーボードの形と見た目 / ほかのアプリとそのほか
        val groups = listOf(
            listOf(
                Triple(PAGE_INPUT, "変換", R.drawable.ic_pref_input),
                Triple(PAGE_WORDS, "単語", R.drawable.ic_pref_words),
                Triple(PAGE_CLIPBOARD, "クリップボード", R.drawable.ic_paste),
            ),
            listOf(
                Triple(PAGE_KEYS, "キーとフリック", R.drawable.ic_pref_keyboard),
                Triple(PAGE_LOOK, "見た目", R.drawable.ic_pref_palette),
            ),
            listOf(
                Triple(PAGE_EXTERNAL, "外部連携", R.drawable.ic_pref_agent),
                Triple(PAGE_ADVANCED, "その他", R.drawable.ic_pref_tune),
            ),
        )
        for (items in groups) {
            addView(
                SettingsUi.card(ctx) {
                    items.forEachIndexed { idx, (targetPage, title, icon) ->
                        if (idx > 0) addView(SettingsUi.divider(ctx))
                        addView(
                            SettingsUi.actionRow(ctx, title = title, iconRes = icon, showChevron = true, iconSizeDp = 42f) {
                                openPage(targetPage, title)
                            }.also { it.titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, HOME_TITLE_SP) }.root,
                        )
                    }
                },
            )
        }
        // 画面の下まで空きを残さないよう、まとまりを画面の高さいっぱいに広げ、行の高さを等しく分ける
        // （画面より長いときは、行はふつうの高さのまま送れる）。下の余白も、ほかの画面より小さくする
        setPadding(paddingLeft, paddingTop, paddingRight, SettingsUi.dp(ctx, 12f))
        fillHeight(this)
    }

    /**
     * 最初の画面で、画面の下に空きが残るときは、その空きを少しだけ行に分けて行を高くし（1行 [HOME_ROW_GROW_DP] まで）、
     * それでも余る分は上と下に半分ずつ空けて、全体を画面の真ん中に置く（上に寄って下だけが空くことのないように）。
     * 画面より長いとき（キーボードの設定のまとまりが出ているときなど）は、ふつうの高さのまま、ロゴごと送れる
     */
    private fun fillHeight(page: LinearLayout) {
        val base = HashMap<View, Pair<Int, Int>>()
        page.post {
            val scroll = page.parent as? View ?: return@post
            val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> spreadRows(page, scroll, base) }
            scroll.addOnLayoutChangeListener(listener)
            spreadRows(page, scroll, base)
        }
    }

    private fun spreadRows(page: LinearLayout, scroll: View, base: HashMap<View, Pair<Int, Int>>) {
        val rows = ArrayList<View>()
        for (i in 0 until page.childCount) {
            val card = page.getChildAt(i) as? com.google.android.material.card.MaterialCardView ?: continue
            if (card.visibility != View.VISIBLE) continue
            val inner = card.getChildAt(0) as? LinearLayout ?: continue
            for (j in 0 until inner.childCount) {
                val row = inner.getChildAt(j)
                // 区切りの線は除く
                if (row.layoutParams?.height == SettingsUi.hairline(row.context)) continue
                rows += row
                base.getOrPut(row) { row.paddingTop to row.paddingBottom }
            }
        }
        if (rows.isEmpty() || scroll.height == 0 || page.height == 0) return
        // いちばん上（ロゴ）の上の空き。足した分は、真ん中に置くための空き
        val top = page.getChildAt(0)
        val topParams = top.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val topBase = base.getOrPut(top) { topParams.topMargin to 0 }.first
        // いま足している分を除いた、ふつうの高さ。画面より短いときも画面の高さに伸ばされているので、最後のまとまりの下端から求める
        val applied = rows.sumOf { row -> base[row]!!.let { (t, b) -> row.paddingTop + row.paddingBottom - t - b } } +
            (topParams.topMargin - topBase)
        val last = (page.childCount - 1 downTo 0).map { page.getChildAt(it) }.firstOrNull { it.visibility == View.VISIBLE } ?: return
        val lastMargin = (last.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
        val natural = last.bottom + lastMargin + page.paddingBottom - applied
        val extra = (scroll.height - natural).coerceAtLeast(0)
        val per = minOf(extra / rows.size, SettingsUi.dp(page.context, HOME_ROW_GROW_DP))
        val center = (extra - per * rows.size) / 2
        // 足す分が変わらなければ何もしない（ここで直すと配置し直しになり、またここに来るので）
        val same = topParams.topMargin == topBase + center &&
            rows.all { row -> base[row]!!.let { (t, b) -> row.paddingTop + row.paddingBottom - t - b == per } }
        if (same) return
        for (row in rows) base[row]?.let { (t, b) -> row.setPadding(row.paddingLeft, t + per / 2, row.paddingRight, b + per - per / 2) }
        topParams.topMargin = topBase + center
        top.layoutParams = topParams
    }

    /** 変換：ライブ変換・補正・変換の構成 */
    private fun buildInputPage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        addView(
            SettingsUi.card(ctx) {
                addView(SettingsUi.switchRow(ctx, title = "ライブ変換", checked = prefs.liveConversion) { prefs.liveConversion = it }.root)
                addView(SettingsUi.divider(ctx))
                addView(
                    SettingsUi.sliderRow(
                        ctx,
                        title = "自動確定する長さ",
                        value = prefs.liveAutoCommitChars,
                        min = 0,
                        max = 60,
                        step = 4,
                        unit = " 文字",
                    ) {
                        prefs.liveAutoCommitChars = it
                    }.root,
                )
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.switchRow(ctx, title = "打ち間違いを補正", checked = prefs.typoCorrection) { prefs.typoCorrection = it }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.switchRow(ctx, title = "辞書候補", checked = prefs.useDictionary) { prefs.useDictionary = it }.root)
            },
        )
        addView(
            SettingsUi.card(ctx) {
                val presetLabels = resources.getStringArray(R.array.engine_config_labels)
                val presetValues = resources.getStringArray(R.array.engine_config_values)
                val engineRow = SettingsUi.actionRow(
                    ctx,
                    title = "変換の構成",
                    summary = labelOf(presetLabels, presetValues, prefs.enginePresetName),
                    showChevron = true,
                )
                engineRow.root.setOnClickListener {
                    showSingleChoiceDialog(ctx, "変換の構成", presetLabels, presetValues, prefs.enginePresetName) { chosen, label ->
                        prefs.enginePresetName = chosen
                        engineRow.summaryView.text = label
                    }
                }
                addView(engineRow.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.actionRow(ctx, title = "変換の詳細設定", showChevron = true) { openPage(PAGE_ENGINE, "変換の詳細設定") }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.actionRow(ctx, title = "文脈を読まないアプリ", showChevron = true) { openFragment(ExcludedAppsFragment(), "文脈を読まないアプリ") }.root)
            },
        )
    }

    /** 変換の詳細設定：変換に使うモデルの組み合わせ（カスタムのときだけ）と、待ち時間 */
    private fun buildEnginePage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        // 変換の構成が「カスタム」のときだけ、個別のモデルを選ぶ
        if (prefs.enginePresetName == EngineConfig.Preset.CUSTOM.name) {
            addView(
                SettingsUi.card(ctx) {
                    val drafterLabels = resources.getStringArray(R.array.engine_drafter_labels)
                    val drafterValues = resources.getStringArray(R.array.engine_drafter_values)
                    val verifierLabels = resources.getStringArray(R.array.engine_verifier_labels)
                    val verifierValues = resources.getStringArray(R.array.engine_verifier_values)
                    val rewriterLabels = resources.getStringArray(R.array.engine_rewriter_labels)
                    val rewriterValues = resources.getStringArray(R.array.engine_rewriter_values)
                    val drafterRow = SettingsUi.actionRow(
                        ctx, title = "下書き", summary = labelOf(drafterLabels, drafterValues, prefs.engineDrafterName), showChevron = true,
                    )
                    val verifierRow = SettingsUi.actionRow(
                        ctx, title = "確かめ直し", summary = labelOf(verifierLabels, verifierValues, prefs.engineVerifierName), showChevron = true,
                    )
                    val rewriterRow = SettingsUi.actionRow(
                        ctx, title = "書き直し", summary = labelOf(rewriterLabels, rewriterValues, prefs.engineRewriterName), showChevron = true,
                    )
                    fun syncRewriter() {
                        val enabled = prefs.engineVerifierName != Prefs.NONE
                        rewriterRow.root.isEnabled = enabled
                        rewriterRow.root.alpha = if (enabled) 1f else 0.45f
                    }
                    drafterRow.root.setOnClickListener {
                        showSingleChoiceDialog(ctx, "下書き", drafterLabels, drafterValues, prefs.engineDrafterName) { chosen, label ->
                            prefs.engineDrafterName = chosen
                            drafterRow.summaryView.text = label
                        }
                    }
                    verifierRow.root.setOnClickListener {
                        showSingleChoiceDialog(ctx, "確かめ直し", verifierLabels, verifierValues, prefs.engineVerifierName) { chosen, label ->
                            prefs.engineVerifierName = chosen
                            verifierRow.summaryView.text = label
                            syncRewriter()
                        }
                    }
                    rewriterRow.root.setOnClickListener {
                        if (prefs.engineVerifierName == Prefs.NONE) return@setOnClickListener
                        showSingleChoiceDialog(ctx, "書き直し", rewriterLabels, rewriterValues, prefs.engineRewriterName) { chosen, label ->
                            prefs.engineRewriterName = chosen
                            rewriterRow.summaryView.text = label
                        }
                    }
                    addView(drafterRow.root)
                    addView(SettingsUi.divider(ctx))
                    addView(verifierRow.root)
                    addView(SettingsUi.divider(ctx))
                    addView(rewriterRow.root)
                    syncRewriter()
                },
            )
        }
        addView(
            SettingsUi.card(ctx) {
                addView(
                    SettingsUi.sliderRow(ctx, title = "確かめ直しまでの時間", value = prefs.rerankDelayMs, min = 0, max = 500, step = 10, unit = " ms") {
                        prefs.rerankDelayMs = it
                    }.root,
                )
                addView(SettingsUi.divider(ctx))
                addView(
                    SettingsUi.sliderRow(ctx, title = "候補を入れ替えない時間", value = prefs.candidateHoldMs, min = 0, max = 1000, step = 50, unit = " ms") {
                        prefs.candidateHoldMs = it
                    }.root,
                )
            },
        )
    }

    /** 単語：登録した単語と、英単語の予測と登録、顔文字の登録と絵文字・記号のタグ */
    private fun buildWordsPage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        addView(
            SettingsUi.card(ctx) {
                addView(SettingsUi.actionRow(ctx, title = "単語の登録", showChevron = true) { openFragment(UserWordsFragment(), "単語の登録") }.root)
            },
        )
        addView(
            SettingsUi.card(ctx) {
                addView(SettingsUi.switchRow(ctx, title = "英単語の予測", checked = prefs.englishPrediction) { prefs.englishPrediction = it }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.actionRow(ctx, title = "英単語の登録", showChevron = true) { openFragment(EnglishWordsFragment(), "英単語の登録") }.root)
            },
        )
        addView(
            SettingsUi.card(ctx) {
                addView(SettingsUi.actionRow(ctx, title = "顔文字の登録", showChevron = true) {
                    openFragment(SymbolTagsFragment.create(SymbolTagsFragment.MODE_KAOMOJI), "顔文字の登録")
                }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.actionRow(ctx, title = "タグ", showChevron = true) {
                    openFragment(SymbolTagsFragment.create(SymbolTagsFragment.MODE_TAGS), "タグ")
                }.root)
            },
        )
    }

    /** クリップボード：履歴を残すかと、初期化 */
    private fun buildClipboardPage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        addView(
            SettingsUi.card(ctx) {
                addView(
                    SettingsUi.switchRow(ctx, title = "クリップボードの履歴を残す", checked = prefs.clipboardHistoryEnabled) {
                        prefs.clipboardHistoryEnabled = it
                    }.root,
                )
                addView(SettingsUi.divider(ctx))
                addView(
                    SettingsUi.actionRow(ctx, title = "クリップボードを初期化") {
                        AppDialogBuilder(ctx)
                            .setTitle("クリップボードを初期化")
                            .setMessage("残している履歴をすべて消します。")
                            .setPositiveButton("消す") { _, _ ->
                                prefs.clipboardHistory = emptyList()
                                Toast.makeText(ctx, "クリップボードを初期化しました", Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton("キャンセル", null)
                            .show()
                    }.root,
                )
            },
        )
    }

    /** キーとフリック：キーを押したときの反応と、フリック */
    private fun buildKeysPage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        addView(
            SettingsUi.card(ctx) {
                addView(SettingsUi.switchRow(ctx, title = "振動", checked = prefs.vibrate) { prefs.vibrate = it }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.switchRow(ctx, title = "音", checked = prefs.sound) { prefs.sound = it }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.switchRow(ctx, title = "吹き出し", checked = prefs.keyPreview) { prefs.keyPreview = it }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.switchRow(ctx, title = "空白キーでカーソル移動", checked = prefs.spaceCursor) { prefs.spaceCursor = it }.root)
            },
        )
        addView(
            SettingsUi.card(ctx) {
                addView(SettingsUi.actionRow(ctx, title = "キーボードの割り当て", showChevron = true) { openFragment(FlickMapFragment(), "キーボードの割り当て") }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.actionRow(ctx, title = "フリックの詳細設定", showChevron = true) { openPage(PAGE_FLICK, "フリックの詳細設定") }.root)
            },
        )
    }

    /** フリックの詳細設定：判定の距離と時間 */
    private fun buildFlickPage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        addView(
            SettingsUi.card(ctx) {
                addView(
                    SettingsUi.sliderRow(ctx, title = "フリックの距離", value = prefs.flickThresholdDp, min = 12, max = 60, step = 2, unit = " dp") {
                        prefs.flickThresholdDp = it
                    }.root,
                )
                addView(SettingsUi.divider(ctx))
                addView(
                    SettingsUi.sliderRow(ctx, title = "フリックの時間", value = prefs.flickMinDurationMs, min = 0, max = 300, step = 10, unit = " ms") {
                        prefs.flickMinDurationMs = it
                    }.root,
                )
                addView(SettingsUi.divider(ctx))
                addView(
                    SettingsUi.sliderRow(
                        ctx,
                        title = "打ち直しに移る距離",
                        value = prefs.retargetDistanceDp,
                        min = Prefs.MIN_RETARGET_DISTANCE_DP,
                        max = Prefs.MAX_RETARGET_DISTANCE_DP,
                        step = 4,
                        unit = " dp",
                    ) {
                        prefs.retargetDistanceDp = it
                    }.root,
                )
            },
        )
    }

    /** 見た目：色・フォント・大きさ・ツールバー */
    private fun buildLookPage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        addView(
            SettingsUi.card(ctx) {
                addView(SettingsUi.actionRow(ctx, title = "キーボードの色", showChevron = true) { openFragment(ThemeFragment(), "キーボードの色") }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.actionRow(ctx, title = "フォント", showChevron = true) { openPage(PAGE_FONTS, "フォント") }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.actionRow(ctx, title = "大きさ", showChevron = true) { openPage(PAGE_SIZES, "大きさ") }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.actionRow(ctx, title = "ツールバー", showChevron = true) { openFragment(ToolbarFragment(), "ツールバー") }.root)
            },
        )
    }

    /** フォント：キーボードの英字と日本語のフォント（設定画面も同じフォントになる） */
    private fun buildFontsPage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        addView(
            SettingsUi.card(ctx) {
                val latinRow = SettingsUi.actionRow(ctx, title = "英字のフォント", summary = prefs.keyboardFontLatin.label, showChevron = true)
                latinRow.root.setOnClickListener {
                    showKeyboardFontDialog(ctx, "英字のフォント", prefs.keyboardFontLatin, { it.label }) {
                        prefs.keyboardFontLatin = it
                        latinRow.summaryView.text = it.label
                    }
                }
                addView(latinRow.root)
                addView(SettingsUi.divider(ctx))
                val jaRow = SettingsUi.actionRow(ctx, title = "日本語のフォント", summary = prefs.keyboardFontJapanese.label, showChevron = true)
                jaRow.root.setOnClickListener {
                    showKeyboardFontDialog(ctx, "日本語のフォント", prefs.keyboardFontJapanese, { it.label }) {
                        prefs.keyboardFontJapanese = it
                        jaRow.summaryView.text = it.label
                    }
                }
                addView(jaRow.root)
            },
        )
    }

    /** 大きさ：キーと、候補バー・ツールバー */
    private fun buildSizesPage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        addView(
            SettingsUi.card(ctx) {
                addView(
                    SettingsUi.sliderRow(ctx, title = "縦向きのキーの高さ", value = prefs.keyHeightDp, min = 36, max = 72, unit = " dp") {
                        prefs.keyHeightDp = it
                    }.root,
                )
                addView(SettingsUi.divider(ctx))
                addView(
                    SettingsUi.sliderRow(ctx, title = "横向きのキーの高さ", value = prefs.keyHeightLandscapeDp, min = 28, max = 60, unit = " dp") {
                        prefs.keyHeightLandscapeDp = it
                    }.root,
                )
                addView(SettingsUi.divider(ctx))
                addView(
                    SettingsUi.sliderRow(ctx, title = "キーの文字の大きさ", value = prefs.keyTextScalePercent, min = 60, max = 160, step = 5, unit = "%") {
                        prefs.keyTextScalePercent = it
                    }.root,
                )
            },
        )
        addView(
            SettingsUi.card(ctx) {
                addView(
                    SettingsUi.sliderRow(ctx, title = "候補バーの高さ", value = prefs.candidateHeightDp, min = 28, max = 52, unit = " dp") {
                        prefs.candidateHeightDp = it
                    }.root,
                )
                addView(SettingsUi.divider(ctx))
                addView(
                    SettingsUi.sliderRow(ctx, title = "候補の文字の大きさ", value = prefs.candidateTextScalePercent, min = 60, max = 160, step = 5, unit = "%") {
                        prefs.candidateTextScalePercent = it
                    }.root,
                )
                addView(SettingsUi.divider(ctx))
                addView(
                    SettingsUi.sliderRow(ctx, title = "ツールバーのボタンの大きさ", value = prefs.toolbarIconScalePercent, min = 60, max = 160, step = 5, unit = "%") {
                        prefs.toolbarIconScalePercent = it
                    }.root,
                )
            },
        )
    }

    /** 外部連携：LFM3・エージェントのアプリ・認証コードの入口 */
    private fun buildExternalPage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        addView(
            SettingsUi.card(ctx) {
                addView(SettingsUi.actionRow(ctx, title = "LFM3", showChevron = true) { openPage(PAGE_LFM, "LFM3") }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.actionRow(ctx, title = "エージェントのアプリ", showChevron = true) { openPage(PAGE_AGENT_APPS, "エージェントのアプリ") }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.actionRow(ctx, title = "認証コード", showChevron = true) { openPage(PAGE_OTP, "認証コード") }.root)
            },
        )
    }

    private fun buildLfmPage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        addView(
            SettingsUi.card(ctx) {
                // LFM3 の使い道は別々にオン・オフできる。どれも使わないなら常駐の設定は意味がないので押せなくする
                var residentSw: SettingsUi.SwitchRowHandles? = null
                fun syncResident() = residentSw?.setEnabledState(prefs.lfmNeeded)
                val taggingSw = SettingsUi.switchRow(ctx, title = "変換のタグ付け", checked = prefs.lfmTagging) {
                    prefs.lfmTagging = it
                    syncResident()
                }
                val enableSw = SettingsUi.switchRow(ctx, title = "エージェント", checked = prefs.agentEnabled) {
                    prefs.agentEnabled = it
                    syncResident()
                }
                val codeSw = SettingsUi.switchRow(ctx, title = "認証コードの読み取り", checked = prefs.lfmOneTimeCode) {
                    prefs.lfmOneTimeCode = it
                    syncResident()
                }
                residentSw = SettingsUi.switchRow(ctx, title = "LFM3 を常駐", checked = prefs.agentResident) { prefs.agentResident = it }
                syncResident()
                val modelRow = SettingsUi.actionRow(ctx, title = "LFM3 モデル", summary = "", showChevron = true) {
                    when {
                        downloader != null -> Toast.makeText(context, "ダウンロード中です", Toast.LENGTH_SHORT).show()
                        context?.let { Lfm3Model.isDownloaded(it) } == true -> confirmDeleteModel()
                        else -> startModelDownload()
                    }
                }
                agentModelRow = modelRow
                addView(taggingSw.root)
                addView(SettingsUi.divider(ctx))
                addView(enableSw.root)
                addView(SettingsUi.divider(ctx))
                addView(codeSw.root)
                addView(SettingsUi.divider(ctx))
                addView(residentSw.root)
                addView(SettingsUi.divider(ctx))
                addView(modelRow.root)
            },
        )

    }.also { updateAgentModelSummary() }

    private fun buildAgentAppsPage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        addView(
            SettingsUi.card(ctx) {
                // 旧「Google」は「Google（標準）」に移行
                if (prefs.externalSearchMode == ExternalAppSettings.SEARCH_GOOGLE) {
                    prefs.externalSearchMode = ExternalAppSettings.SEARCH_SYSTEM
                }
                addExternalAppBlock(
                    ctx, title = "翻訳", urlTitle = "翻訳の URL",
                    labelsRes = R.array.external_translate_mode_labels, valuesRes = R.array.external_translate_mode_values,
                    getMode = { prefs.externalTranslateMode }, setMode = { prefs.externalTranslateMode = it },
                    getUrl = { prefs.externalTranslateUrl }, setUrl = { prefs.externalTranslateUrl = it },
                )
                addView(SettingsUi.divider(ctx))
                addExternalAppBlock(
                    ctx, title = "地図", urlTitle = "地図の URI",
                    labelsRes = R.array.external_map_mode_labels, valuesRes = R.array.external_map_mode_values,
                    getMode = { prefs.externalMapMode }, setMode = { prefs.externalMapMode = it },
                    getUrl = { prefs.externalMapUri }, setUrl = { prefs.externalMapUri = it },
                )
                addView(SettingsUi.divider(ctx))
                addExternalAppBlock(
                    ctx, title = "検索", urlTitle = "検索の URL",
                    labelsRes = R.array.external_search_mode_labels, valuesRes = R.array.external_search_mode_values,
                    getMode = { prefs.externalSearchMode }, setMode = { prefs.externalSearchMode = it },
                    getUrl = { prefs.externalSearchUrl }, setUrl = { prefs.externalSearchUrl = it },
                )
            },
        )

    }

    private fun buildOtpPage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        addView(
            SettingsUi.card(ctx) {
                val mainSw = SettingsUi.switchRow(ctx, title = "認証コード", checked = prefs.oneTimeCode) { enabled ->
                    prefs.oneTimeCode = enabled
                    updateOneTimeCodeAccess()
                }
                val notifRow = SettingsUi.actionRow(ctx, title = "通知", summary = "", showChevron = true) {
                    if (!prefs.oneTimeCode) return@actionRow
                    startActivity(
                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                            Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                            ComponentName(requireContext(), OneTimeCodeListener::class.java).flattenToString(),
                        ),
                    )
                }
                val smsRow = SettingsUi.actionRow(ctx, title = "SMS", summary = "", showChevron = true) {
                    if (!prefs.oneTimeCode) return@actionRow
                    if (SmsCodeReader.hasPermission(requireContext())) {
                        startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                .setData(Uri.fromParts("package", requireContext().packageName, null)),
                        )
                    } else {
                        smsPermission.launch(android.Manifest.permission.READ_SMS)
                    }
                }
                val gmailSw = SettingsUi.switchRow(ctx, title = "Gmail", checked = prefs.gmailEnabled) { enabled ->
                    prefs.setGmailEnabled(enabled)
                    if (!enabled) GmailImap.stop()
                    updateOneTimeCodeAccess()
                }
                val gmailAccRow = SettingsUi.actionRow(ctx, title = "Gmail のアカウント", summary = "", showChevron = true) {
                    if (prefs.oneTimeCode && prefs.gmailEnabled) editGmailAccount()
                }
                otpNotifRow = notifRow
                otpSmsRow = smsRow
                otpGmailSwitch = gmailSw
                otpGmailAccountRow = gmailAccRow
                addView(mainSw.root)
                addView(SettingsUi.divider(ctx))
                addView(notifRow.root)
                addView(SettingsUi.divider(ctx))
                addView(smsRow.root)
                addView(SettingsUi.divider(ctx))
                addView(gmailSw.root)
                addView(SettingsUi.divider(ctx))
                addView(gmailAccRow.root)
            },
        )
    }.also { updateOneTimeCodeAccess() }

    /** その他：初期化・バージョン・ライセンス */
    private fun buildAdvancedPage(ctx: Context): View = SettingsUi.pageScroll(ctx) {
        addView(
            SettingsUi.card(ctx) {
                addView(SettingsUi.actionRow(ctx, title = "設定を初期化") { confirmResetSettings() }.root)
                addView(SettingsUi.divider(ctx))
                addView(SettingsUi.actionRow(ctx, title = "バージョン", summary = BuildConfig.VERSION_NAME).root)
                addView(SettingsUi.divider(ctx))
                addView(
                    SettingsUi.actionRow(ctx, title = "ライセンス", showChevron = true) {
                        openFragment(LicensesFragment(), "ライセンス")
                    }.root,
                )
            },
        )
    }

    /** キーボードの字を選ぶ。次にキーボードを出したときから変わる */
    private fun showKeyboardFontDialog(
        ctx: Context,
        title: String,
        current: KeyboardFont,
        label: (KeyboardFont) -> String,
        onChosen: (KeyboardFont) -> Unit,
    ) {
        val fonts = KeyboardFont.entries
        AppDialogBuilder(ctx)
            .setTitle(title)
            .setSingleChoiceItems(fonts.map(label).toTypedArray(), fonts.indexOf(current)) { dialog, which ->
                onChosen(fonts[which])
                dialog.dismiss()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun LinearLayout.addExternalAppBlock(
        ctx: Context,
        title: String,
        urlTitle: String,
        labelsRes: Int,
        valuesRes: Int,
        getMode: () -> String,
        setMode: (String) -> Unit,
        getUrl: () -> String,
        setUrl: (String) -> Unit,
    ) {
        val labels = resources.getStringArray(labelsRes)
        val values = resources.getStringArray(valuesRes)
        val urlRow = SettingsUi.actionRow(ctx, title = urlTitle, summary = getUrl().ifBlank { "未設定" }, showChevron = true)
        urlRow.root.setOnClickListener {
            showTextEditDialog(ctx, urlTitle, getUrl()) { next ->
                setUrl(next)
                urlRow.summaryView.text = next.ifBlank { "未設定" }
            }
        }
        urlRow.root.visibility = if (getMode() == CUSTOM_MODE) View.VISIBLE else View.GONE
        val modeRow = SettingsUi.actionRow(ctx, title = title, summary = labelOf(labels, values, getMode()), showChevron = true)
        modeRow.root.setOnClickListener {
            showSingleChoiceDialog(ctx, title, labels, values, getMode()) { chosen, label ->
                setMode(chosen)
                modeRow.summaryView.text = label
                urlRow.root.visibility = if (chosen == CUSTOM_MODE) View.VISIBLE else View.GONE
            }
        }
        addView(modeRow.root)
        addView(urlRow.root)
    }

    private fun labelOf(labels: Array<String>, values: Array<String>, v: String): String =
        labels.getOrElse(values.indexOf(v).coerceAtLeast(0)) { labels.first() }
    // =========================================================================
    // 画面遷移・ダイアログ・状態更新ヘルパー
    // =========================================================================

    private fun openPage(targetPage: String, title: String) {
        val frag = SettingsFragment().apply {
            arguments = Bundle().apply { putString(ARG_PAGE, targetPage) }
        }
        openFragment(frag, title)
    }

    private fun openFragment(fragment: Fragment, title: String) {
        parentFragmentManager.beginTransaction()
            // 標準の fade_in / fade_out は 500ms で遅いので、短いものを使う
            .setCustomAnimations(R.anim.settings_enter, R.anim.settings_exit, R.anim.settings_pop_enter, R.anim.settings_exit)
            .setReorderingAllowed(true)
            .replace(R.id.container, fragment)
            .addToBackStack(title)
            .commit()
    }

    private fun showSingleChoiceDialog(
        ctx: Context,
        title: String,
        labels: Array<String>,
        values: Array<String>,
        currentValue: String,
        onSelected: (value: String, label: String) -> Unit,
    ) {
        val checked = values.indexOf(currentValue).coerceAtLeast(0)
        AppDialogBuilder(ctx)
            .setTitle(title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                onSelected(values[which], labels[which])
                dialog.dismiss()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showTextEditDialog(ctx: Context, title: String, initial: String, onSave: (String) -> Unit) {
        val pad = SettingsUi.dp(ctx, 20f)
        val input = EditText(ctx).apply {
            setSingleLine()
            setText(initial)
            setSelection(text.length)
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, SettingsUi.dp(ctx, 8f), pad, 0)
            addView(input)
        }
        AppDialogBuilder(ctx)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("保存") { _, _ -> onSave(input.text.toString().trim()) }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun updateSetupState() {
        val ctx = context ?: return
        val imm = ctx.getSystemService(InputMethodManager::class.java)
        val enabled = imm.enabledInputMethodList.any { it.packageName == ctx.packageName }
        val selected = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.startsWith(ctx.packageName + "/") == true
        setupEnableRow?.summaryView?.text =
            if (enabled) "有効" else "未設定"
        setupSelectRow?.apply {
            root.isEnabled = enabled
            root.alpha = if (enabled) 1f else 0.5f
            summaryView.text = if (selected) "使用中" else "未選択"
        }
        setupCard?.visibility = if (enabled && selected) View.GONE else View.VISIBLE
    }

    private fun updateOneTimeCodeAccess() {
        val ctx = context ?: return
        val enabled = prefs.oneTimeCode
        val notifications = NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
        otpNotifRow?.apply {
            root.alpha = if (enabled) 1f else 0.45f
            summaryView.text = if (notifications) "許可済み" else "未許可"
        }
        otpSmsRow?.apply {
            root.alpha = if (enabled) 1f else 0.45f
            summaryView.text = if (SmsCodeReader.hasPermission(ctx)) "許可済み" else "未許可"
        }
        otpGmailSwitch?.setEnabledState(enabled)
        otpGmailAccountRow?.apply {
            val active = enabled && prefs.gmailEnabled
            root.isEnabled = active
            root.alpha = if (active) 1f else 0.45f
            summaryView.text = prefs.gmailAddress ?: "未設定"
        }
    }

    private fun editGmailAccount() {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        val address = EditText(ctx).apply {
            hint = "メールアドレス"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setText(prefs.gmailAddress ?: "")
        }
        val password = EditText(ctx).apply {
            hint = "16文字のアプリパスワード"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (24 * d).toInt()
            setPadding(pad, (8 * d).toInt(), pad, 0)
            addView(address)
            addView(password)
        }
        val builder = AppDialogBuilder(ctx)
            .setTitle("Gmail から読み取る")
            .setView(content)
            .setPositiveButton("確かめて保存", null)
            .setNegativeButton("キャンセル", null)
        if (prefs.gmailAddress != null) {
            builder.setNeutralButton("削除") { _, _ ->
                prefs.setGmailAccount(null)
                GmailImap.stop()
                updateOneTimeCodeAccess()
            }
        }
        val dialog = builder.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { button ->
            val account = GmailImap.Account(
                address.text.toString().trim(),
                password.text.toString().replace(" ", ""),
            )
            if (account.address.isEmpty() || account.password.isEmpty()) {
                Toast.makeText(ctx, "メールアドレスとアプリパスワードを入れてください", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            button.isEnabled = false
            dialog.setTitle("接続を確かめています…")
            Thread({
                val result = GmailImap.check(account)
                mainHandler.post {
                    if (!isAdded) return@post
                    button.isEnabled = true
                    dialog.setTitle("Gmail から読み取る")
                    when (result) {
                        // ログインが違うときだけ保存しない。つながらないだけなら、確かめるのは後にして保存する
                        is GmailImap.CheckResult.LoginFailed -> Toast.makeText(ctx, result.message, Toast.LENGTH_LONG).show()
                        else -> {
                            prefs.setGmailAccount(account)
                            val message = (result as? GmailImap.CheckResult.Unreachable)?.message ?: "保存しました"
                            Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                            dialog.dismiss()
                            updateOneTimeCodeAccess()
                        }
                    }
                }
            }, "JpKbd.ImapCheck").start()
        }
    }

    private fun updateAgentModelSummary() {
        val row = agentModelRow ?: return
        val ctx = context ?: return
        val file = Lfm3Model.find(ctx)
        row.summaryView.text = when {
            downloader != null -> "ダウンロード中…"
            file != null -> "ダウンロード済み"
            else -> "未ダウンロード（約1.1GB）"
        }
    }

    private fun confirmDeleteModel() {
        val ctx = context ?: return
        AppDialogBuilder(ctx)
            .setTitle("LFM3 モデルを削除")
            .setMessage("端末内のモデル（約1.1GB）を削除します。")
            .setPositiveButton("削除") { _, _ ->
                val c = context ?: return@setPositiveButton
                Lfm3Model.delete(c)
                Toast.makeText(c.applicationContext, "LFM3 モデルを削除しました", Toast.LENGTH_SHORT).show()
                updateAgentModelSummary()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun confirmResetSettings() {
        val ctx = context ?: return
        AppDialogBuilder(ctx)
            .setTitle("設定を初期化")
            .setMessage("登録した単語と顔文字・付けたタグ・最近使った記号・Gmail のアカウントは残ります。")
            .setPositiveButton("初期化") { _, _ ->
                prefs.resetSettings()
                // Gmail の読み取りはオフに戻るので、動いている見張りも止める
                GmailImap.stop()
                Toast.makeText(ctx.applicationContext, "設定を初期化しました", Toast.LENGTH_SHORT).show()
                activity?.recreate()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun startModelDownload() {
        val ctx = context ?: return
        if (downloader != null) return

        val pad = (20 * resources.displayMetrics.density).toInt()
        val bar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = PROGRESS_MAX
            progress = 0
        }
        val label = TextView(ctx).apply {
            text = "0%"
            setPadding(0, pad / 2, 0, 0)
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val model = Lfm3Model.Downloader(ctx.applicationContext)
        val dialog = AppDialogBuilder(ctx)
            .setTitle("LFM3 モデルをダウンロード")
            .setView(content)
            .setNegativeButton("キャンセル") { _, _ ->
                if (downloader === model) {
                    downloader = null
                    model.cancel()
                    Toast.makeText(ctx.applicationContext, "ダウンロードを中止しました。次回は続きから再開します", Toast.LENGTH_LONG).show()
                    updateAgentModelSummary()
                }
            }
            .setCancelable(false)
            .create()
        dialog.setOnDismissListener {
            if (progressDialog === dialog) {
                progressDialog = null
                progressBar = null
                progressText = null
            }
        }

        downloader = model
        progressDialog = dialog
        progressBar = bar
        progressText = label
        lastProgressAt = 0L
        dialog.show()
        updateAgentModelSummary()

        Thread({
            try {
                model.download { received, total -> reportProgress(model, bar, label, received, total) }
                mainHandler.post { finishDownload(model, null) }
            } catch (e: CancellationException) {
                mainHandler.post { finishDownload(model, e) }
            } catch (e: Exception) {
                mainHandler.post { finishDownload(model, e) }
            }
        }, "JpKbd.Lfm3Download").start()
    }

    private fun reportProgress(
        model: Lfm3Model.Downloader,
        bar: ProgressBar,
        label: TextView,
        received: Long,
        total: Long,
    ) {
        val percent = if (total > 0) ((received * PROGRESS_MAX) / total).toInt().coerceIn(0, PROGRESS_MAX) else 0
        val now = SystemClock.elapsedRealtime()
        if (percent < PROGRESS_MAX && now - lastProgressAt < PROGRESS_INTERVAL_MS) return
        lastProgressAt = now
        mainHandler.post {
            if (downloader !== model || progressBar !== bar || progressText !== label) return@post
            bar.progress = percent
            val mb = 1024L * 1024L
            label.text = "${percent / 10}%・${received / mb} / ${total / mb} MB"
        }
    }

    private fun finishDownload(model: Lfm3Model.Downloader, error: Throwable?) {
        if (downloader !== model) return
        downloader = null
        dismissProgressDialog()
        val ctx = context ?: return
        val message = when {
            error is CancellationException -> return
            error != null -> "ダウンロードに失敗しました。通信環境を確認してください"
            else -> "LFM3 モデルを保存しました"
        }
        Toast.makeText(ctx.applicationContext, message, Toast.LENGTH_LONG).show()
        updateAgentModelSummary()
    }

    private fun dismissProgressDialog() {
        val dialog = progressDialog
        progressDialog = null
        progressBar = null
        progressText = null
        if (dialog != null && dialog.isShowing) runCatching { dialog.dismiss() }
    }

    companion object {
        const val ARG_PAGE = "page"
        const val PAGE_HOME = "home"
        const val PAGE_INPUT = "input"
        const val PAGE_KEYS = "keys"
        const val PAGE_LOOK = "look"
        const val PAGE_EXTERNAL = "external"
        const val PAGE_ADVANCED = "advanced"
        const val PAGE_ENGINE = "engine"
        const val PAGE_WORDS = "words"
        const val PAGE_CLIPBOARD = "clipboard"
        /** 最初の画面の項目名の大きさ（ほかの画面は 16sp） */
        private const val HOME_TITLE_SP = 17f
        /** 最初の画面で、空きがあるときに1行を高くする分の上限（dp） */
        private const val HOME_ROW_GROW_DP = 12f
        const val PAGE_FLICK = "flick"
        const val PAGE_FONTS = "fonts"
        const val PAGE_SIZES = "sizes"
        const val PAGE_LFM = "lfm"
        const val PAGE_AGENT_APPS = "agent_apps"
        const val PAGE_OTP = "otp"

        private const val PROGRESS_MAX = 1000
        private const val PROGRESS_INTERVAL_MS = 200L
        private const val CUSTOM_MODE = "custom"
    }
}
