package dev.jpkeyboard.settings

import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import dev.jpkeyboard.input.UserEnglishWords

/**
 * 英単語の登録と学習。登録した語を並べ、押すと消す。1つずつの登録は右下の「＋」から。
 * 打って覚えた語は、学習のオン・オフと、まとめて消す操作だけを置く
 */
class EnglishWordsFragment : Fragment() {

    private lateinit var prefs: Prefs
    private var list: LinearLayout? = null
    private var learnedRow: SettingsUi.RowHandles? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        prefs = Prefs(ctx)
        val page = SettingsUi.pageScroll(ctx) {
            addView(
                SettingsUi.card(ctx) {
                    addView(SettingsUi.switchRow(ctx, title = "打った英単語を覚える", checked = prefs.englishLearning) { prefs.englishLearning = it }.root)
                    addView(SettingsUi.divider(ctx))
                    val row = SettingsUi.actionRow(ctx, title = "覚えた英単語を消す", summary = learnedSummary()) { confirmClearLearned(ctx) }
                    learnedRow = row
                    addView(row.root)
                    addView(SettingsUi.divider(ctx))
                    addView(SettingsUi.actionRow(ctx, title = "テキストで編集") { showTextDialog(ctx) }.root)
                },
            )
            addView(SettingsUi.sectionHeader(ctx, "登録した英単語"))
            val box = SettingsUi.card(ctx) {}
            list = box.getChildAt(0) as LinearLayout
            addView(box)
            addView(View(ctx), LinearLayout.LayoutParams(1, SettingsUi.dp(ctx, 72f)))
            refresh()
        }
        return SettingsUi.withAddButton(ctx, page, "英単語を登録") { showAddDialog(ctx) }
    }

    private fun learnedSummary() = "${prefs.englishLearned.size} 語"

    private fun refresh() {
        val ctx = context ?: return
        val box = list ?: return
        box.removeAllViews()
        learnedRow?.summaryView?.text = learnedSummary()
        val words = prefs.englishUserWords
        if (words.isEmpty()) {
            box.addView(TextView(ctx).apply {
                text = "まだ登録した英単語はありません"
                setTextColor(SettingsUi.colorOnSurfaceVariant(ctx))
                gravity = Gravity.CENTER
                val p = SettingsUi.dp(ctx, 20f)
                setPadding(p, p, p, p)
            })
            return
        }
        words.forEachIndexed { i, w ->
            if (i > 0) box.addView(SettingsUi.divider(ctx))
            box.addView(SettingsUi.actionRow(ctx, title = w) { confirmRemove(ctx, w) }.root)
        }
    }

    private fun showAddDialog(ctx: Context) {
        val field = EditText(ctx).apply {
            hint = "英単語"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val dialog = AppDialogBuilder(ctx)
            .setTitle("英単語を登録")
            .setView(padded(ctx, field))
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("登録", null)
            .show()
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val w = field.text.toString().trim()
            if (!UserEnglishWords.learnable(w)) {
                Toast.makeText(ctx, "英字の単語を入れてください", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.englishUserWords = prefs.englishUserWords + w
            refresh()
            dialog.dismiss()
        }
    }

    private fun confirmRemove(ctx: Context, word: String) {
        AppDialogBuilder(ctx)
            .setTitle(word)
            .setPositiveButton("消す") { _, _ ->
                prefs.englishUserWords = prefs.englishUserWords.filter { it != word }
                refresh()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun confirmClearLearned(ctx: Context) {
        AppDialogBuilder(ctx)
            .setTitle("覚えた英単語を消す")
            .setMessage("打って覚えた英単語をすべて消します。")
            .setPositiveButton("消す") { _, _ ->
                prefs.englishLearned = emptyMap()
                refresh()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    /** 登録した英単語をテキストで直す（1行に1語） */
    private fun showTextDialog(ctx: Context) {
        val editor = EditText(ctx).apply {
            setText(prefs.englishUserWords.joinToString("\n"))
            minLines = 7
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            hint = "LiConve\nzenz"
        }
        AppDialogBuilder(ctx)
            .setTitle("テキストで編集")
            .setView(padded(ctx, editor))
            .setPositiveButton("保存") { _, _ ->
                prefs.englishUserWords = editor.text.lines().map { it.trim() }.filter { UserEnglishWords.learnable(it) }
                refresh()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun padded(ctx: Context, view: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val pad = SettingsUi.dp(ctx, 20f)
        setPadding(pad, SettingsUi.dp(ctx, 8f), pad, 0)
        addView(view)
    }
}
