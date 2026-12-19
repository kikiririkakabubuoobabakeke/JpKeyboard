package dev.jpkeyboard.settings

import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import dev.jpkeyboard.keyboard.SymbolCatalog

/**
 * 顔文字の登録と、絵文字・顔文字・記号に付けるタグ。
 * [MODE_KAOMOJI] は登録した顔文字の一覧、[MODE_TAGS] はタグを付けた文字の一覧。どちらも右下の「＋」で足し、
 * 押すとタグを直し、長押しで消す。キーボードの絵文字の一覧で長押しすると、その文字のタグを直す画面がここで開く（[ARG_SYMBOL]）
 */
class SymbolTagsFragment : Fragment() {

    private lateinit var prefs: Prefs
    private var list: LinearLayout? = null
    private val kaomojiMode get() = arguments?.getString(ARG_MODE) == MODE_KAOMOJI

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        prefs = Prefs(ctx)
        // タグ辞書が未ロードなら裏で先読みしておき、ダイアログ表示時の UI ブロックを避ける
        SymbolCatalog.preloadTagsAsync(ctx)
        val page = SettingsUi.pageScroll(ctx) {
            val box = SettingsUi.card(ctx) {}
            list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }.also { box.addView(it) }
            addView(box)
            // 右下の「＋」ボタンに一覧の終わりが隠れないよう、下に余白を足す
            addView(View(ctx), LinearLayout.LayoutParams(1, SettingsUi.dp(ctx, 72f)))
        }
        refresh()
        // キーボードの長押しから開いたときは、その文字のタグをすぐ直す
        if (savedInstanceState == null) {
            arguments?.getString(ARG_SYMBOL)?.takeIf { it.isNotEmpty() }?.let { s ->
                page.post { if (isAdded) showTagDialog(ctx, s) }
            }
        }
        return if (kaomojiMode) {
            SettingsUi.withAddButton(ctx, page, "顔文字を登録") { showKaomojiDialog(ctx) }
        } else {
            SettingsUi.withAddButton(ctx, page, "タグを付ける") { showSymbolDialog(ctx) }
        }
    }

    private fun refresh() {
        val ctx = context ?: return
        val box = list ?: return
        box.removeAllViews()
        val tags = prefs.symbolTags
        val items = if (kaomojiMode) prefs.userKaomoji else tags.keys.toList()
        if (items.isEmpty()) {
            box.addView(TextView(ctx).apply {
                text = if (kaomojiMode) "まだ登録した顔文字はありません" else "まだタグを付けた文字はありません"
                setTextColor(SettingsUi.colorOnSurfaceVariant(ctx))
                gravity = Gravity.CENTER
                val p = SettingsUi.dp(ctx, 20f)
                setPadding(p, p, p, p)
            })
            return
        }
        items.forEachIndexed { i, s ->
            if (i > 0) box.addView(SettingsUi.divider(ctx))
            val summary = tags[s]?.joinToString(" ")?.takeIf { it.isNotEmpty() }
            val row = SettingsUi.actionRow(ctx, title = s, summary = summary) { showTagDialog(ctx, s) }
            row.root.setOnLongClickListener {
                confirmRemove(ctx, s)
                true
            }
            box.addView(row.root)
        }
    }

    /** 長押しで消す。顔文字の一覧なら顔文字ごと、タグの一覧ならその文字に付けたタグを消す */
    private fun confirmRemove(ctx: Context, s: String) {
        AppDialogBuilder(ctx)
            .setTitle("「$s」を消しますか？")
            .setPositiveButton("消す") { _, _ ->
                if (kaomojiMode) prefs.userKaomoji = prefs.userKaomoji - s
                prefs.symbolTags = prefs.symbolTags - s
                refresh()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    /** 顔文字を登録する。タグも一緒に付けられる */
    private fun showKaomojiDialog(ctx: Context) {
        val face = field(ctx, "顔文字", "")
        val tags = field(ctx, "タグ・空白で区切る", "")
        val dialog = AppDialogBuilder(ctx)
            .setTitle("顔文字を登録")
            .setView(padded(ctx, face, tags))
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("登録", null)
            .show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val s = face.text.toString().trim()
            if (s.isEmpty()) {
                Toast.makeText(ctx, "顔文字を入れてください", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.userKaomoji = prefs.userKaomoji + s
            saveTags(s, tags.text.toString())
            refresh()
            dialog.dismiss()
        }
    }

    /** 文字を選んでタグを付ける */
    private fun showSymbolDialog(ctx: Context) {
        val symbol = field(ctx, "文字・絵文字・顔文字", "")
        val tags = field(ctx, "タグ・空白で区切る", "")
        val dialog = AppDialogBuilder(ctx)
            .setTitle("タグを付ける")
            .setView(padded(ctx, symbol, tags))
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("保存", null)
            .show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val s = symbol.text.toString().trim()
            if (s.isEmpty() || splitTags(tags.text.toString()).isEmpty()) {
                Toast.makeText(ctx, "文字とタグを入れてください", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            saveTags(s, tags.text.toString())
            refresh()
            dialog.dismiss()
        }
    }

    /** 1つの文字のタグを直す。もとから付いているタグは下に薄く出す（消せない） */
    private fun showTagDialog(ctx: Context, s: String) {
        val tags = field(ctx, "タグ・空白で区切る", prefs.symbolTags[s].orEmpty().joinToString(" "))
        val box = padded(ctx, tags)
        val defaultsView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(SettingsUi.colorOnSurfaceVariant(ctx))
            setPadding(SettingsUi.dp(ctx, 4f), SettingsUi.dp(ctx, 8f), SettingsUi.dp(ctx, 4f), 0)
            visibility = View.GONE
        }
        val ready = SymbolCatalog.isTagsReady()
        if (ready) {
            val defaults = SymbolCatalog.defaultTags(ctx, s)
            if (defaults.isNotEmpty()) {
                defaultsView.text = defaults.take(MAX_SHOWN_DEFAULTS).joinToString(" ")
                defaultsView.visibility = View.VISIBLE
            }
        }
        box.addView(defaultsView)
        val dialog = AppDialogBuilder(ctx)
            .setTitle(s)
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                saveTags(s, tags.text.toString())
                refresh()
            }
            .setNegativeButton("キャンセル", null)
            .show()
        if (!ready) {
            SymbolCatalog.preloadTagsAsync(ctx) {
                if (!dialog.isShowing) return@preloadTagsAsync
                val defaults = SymbolCatalog.defaultTags(ctx, s)
                if (defaults.isNotEmpty()) {
                    defaultsView.text = defaults.take(MAX_SHOWN_DEFAULTS).joinToString(" ")
                    defaultsView.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun saveTags(s: String, text: String) {
        val tags = splitTags(text)
        prefs.symbolTags = if (tags.isEmpty()) prefs.symbolTags - s else prefs.symbolTags + (s to tags)
    }

    private fun splitTags(text: String) = text.split(TAG_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    private fun field(ctx: Context, hint: String, value: String) = EditText(ctx).apply {
        this.hint = hint
        setText(value)
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT
    }

    private fun padded(ctx: Context, vararg views: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val pad = SettingsUi.dp(ctx, 20f)
        setPadding(pad, SettingsUi.dp(ctx, 8f), pad, 0)
        views.forEach { addView(it) }
    }

    companion object {
        const val ARG_MODE = "mode"
        const val ARG_SYMBOL = "symbol"
        const val MODE_KAOMOJI = "kaomoji"
        const val MODE_TAGS = "tags"
        private const val MAX_SHOWN_DEFAULTS = 16
        private val TAG_SPLIT_REGEX = Regex("[\\s　、,，]+")

        fun create(mode: String, symbol: String? = null) = SymbolTagsFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_MODE, mode)
                if (symbol != null) putString(ARG_SYMBOL, symbol)
            }
        }
    }
}
