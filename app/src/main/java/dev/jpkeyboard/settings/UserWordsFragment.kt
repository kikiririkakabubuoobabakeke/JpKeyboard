package dev.jpkeyboard.settings

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import dev.jpkeyboard.engine.ConversionEngine
import dev.jpkeyboard.input.UserWord
import org.json.JSONArray
import org.json.JSONObject

/**
 * 単語の登録と管理。登録した語を1つずつ並べ、押すと直す・消す。1つずつの登録は右下の「＋」から。
 * テキストでまとめて登録・まとめて編集もでき、JSON のファイルで読み込み・書き出しができる。
 */
class UserWordsFragment : Fragment() {

    private lateinit var prefs: Prefs
    private var list: LinearLayout? = null

    /** ファイルから読み込む（JSON） */
    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(::importFrom) }

    /** ファイルに書き出す（JSON） */
    private val createFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri?.let(::exportTo)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        prefs = Prefs(ctx)
        val page = SettingsUi.pageScroll(ctx) {
            addView(
                SettingsUi.card(ctx) {
                    addView(SettingsUi.actionRow(ctx, title = "テキストで登録") { showAddTextDialog(ctx) }.root)
                    addView(SettingsUi.divider(ctx))
                    addView(SettingsUi.actionRow(ctx, title = "テキストで編集") { showTextDialog(ctx) }.root)
                    addView(SettingsUi.divider(ctx))
                    addView(SettingsUi.actionRow(ctx, title = "ファイルから読み込む") { openFile.launch(arrayOf("application/json", "text/*", "*/*")) }.root)
                    addView(SettingsUi.divider(ctx))
                    addView(SettingsUi.actionRow(ctx, title = "ファイルに書き出す") { createFile.launch("liconve-words.json") }.root)
                },
            )
            val box = SettingsUi.card(ctx) {}
            list = box.getChildAt(0) as? LinearLayout ?: LinearLayout(ctx).also { box.addView(it) }
            addView(box)
            // 右下の「＋」ボタンに一覧の終わりが隠れないよう、下に余白を足す
            addView(View(ctx), LinearLayout.LayoutParams(1, SettingsUi.dp(ctx, 72f)))
            refresh()
        }
        // 1つずつの登録は、右下の「＋」ボタンから
        return SettingsUi.withAddButton(ctx, page, "単語を登録") { showWordDialog(ctx, null) }
    }

    /** 登録した語の一覧を作り直す */
    private fun refresh() {
        val ctx = context ?: return
        val box = list ?: return
        box.removeAllViews()
        val words = prefs.userWords
        if (words.isEmpty()) {
            box.addView(TextView(ctx).apply {
                text = "まだ登録した単語はありません"
                setTextColor(SettingsUi.colorOnSurfaceVariant(ctx))
                gravity = Gravity.CENTER
                val p = SettingsUi.dp(ctx, 20f)
                setPadding(p, p, p, p)
            })
            return
        }
        words.forEachIndexed { i, w ->
            if (i > 0) box.addView(SettingsUi.divider(ctx))
            box.addView(SettingsUi.actionRow(ctx, title = w.word, summary = listOf(w.reading, w.cls).filter { it.isNotEmpty() }.joinToString("・")) { showWordDialog(ctx, i) }.root)
        }
    }

    /** 1つ登録する（index が null）か、index 番目を直す・消す */
    private fun showWordDialog(ctx: Context, index: Int?) {
        val words = prefs.userWords
        val current = index?.let { words.getOrNull(it) }
        val reading = field(ctx, "よみ・ひらがなで", current?.reading.orEmpty())
        val word = field(ctx, "単語", current?.word.orEmpty())
        // ここから下は省ける。変換モデルに、どんな語かを伝える手がかりになる
        var cls = current?.cls.orEmpty()
        val clsField = field(ctx, "分類", cls).apply {
            // 決まった分類から選ぶので、文字は打たせない
            inputType = InputType.TYPE_NULL
            isFocusable = false
            isCursorVisible = false
        }
        clsField.setOnClickListener {
            val labels = listOf("なし") + UserWord.CLASSES
            AppDialogBuilder(ctx)
                .setTitle("分類")
                .setSingleChoiceItems(labels.toTypedArray(), if (cls.isEmpty()) 0 else labels.indexOf(cls)) { d, which ->
                    cls = if (which == 0) "" else labels[which]
                    clsField.setText(cls)
                    d.dismiss()
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }
        val related = field(ctx, "関連語・、で区切る", current?.related?.joinToString("、").orEmpty())
        val example = field(ctx, "例文・40文字まで", current?.example.orEmpty()).apply {
            filters = arrayOf(InputFilter.LengthFilter(maxOf(ConversionEngine.LOOP_MAX_EXAMPLE_CHARS, current?.example?.length ?: 0)))
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = SettingsUi.dp(ctx, 20f)
            setPadding(pad, SettingsUi.dp(ctx, 8f), pad, 0)
            addView(reading)
            addView(word)
            addView(clsField)
            addView(related)
            addView(example)
        }
        val builder = AppDialogBuilder(ctx)
            .setTitle(if (current == null) "単語を登録" else "単語を直す")
            .setView(ScrollView(ctx).apply { addView(box) })
            .setNegativeButton("キャンセル", null)
        if (current != null) {
            builder.setNeutralButton("消す") { _, _ ->
                prefs.userWords = words.filterIndexed { i, _ -> i != index }
                refresh()
            }
        }
        val dialog = builder.setPositiveButton(if (current == null) "登録" else "保存", null).show()
        // 読みと単語がそろうまでは閉じない
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val r = reading.text.toString().trim().replace(Regex("[\\s　]+"), "")
            val w = word.text.toString().trim()
            if (r.isEmpty() || w.isEmpty()) {
                Toast.makeText(ctx, "よみと単語を入れてください", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val entry = UserWord(r, w, cls, UserWord.splitRelated(related.text.toString()), example.text.toString().trim())
            prefs.userWords = if (index == null) words + entry else words.mapIndexed { i, p -> if (i == index) entry else p }
            refresh()
            dialog.dismiss()
        }
    }

    private fun field(ctx: Context, hint: String, value: String) = EditText(ctx).apply {
        this.hint = hint
        setText(value)
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT
    }

    /** テキストでまとめて登録する（1行に「よみ 単語」。いまの一覧のあとに足す） */
    private fun showAddTextDialog(ctx: Context) {
        val editor = textEditor(ctx, "")
        AppDialogBuilder(ctx)
            .setTitle("テキストで登録")
            .setView(padded(ctx, editor))
            .setPositiveButton("登録") { _, _ ->
                val added = Prefs.parseUserWords(editor.text.toString())
                prefs.userWords = UserWord.merge(prefs.userWords, added)
                refresh()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    /** 登録した単語をすべてテキストで直す（1行に「よみ 単語」） */
    private fun showTextDialog(ctx: Context) {
        val editor = textEditor(ctx, prefs.userWordsText)
        AppDialogBuilder(ctx)
            .setTitle("テキストで編集")
            .setView(padded(ctx, editor))
            .setPositiveButton("保存") { _, _ ->
                prefs.userWordsText = editor.text.toString().trim()
                refresh()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun textEditor(ctx: Context, text: String) = EditText(ctx).apply {
        setText(text)
        minLines = 7
        gravity = Gravity.TOP or Gravity.START
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        hint = "ななしたろう 名無し太郎\n0901111111 0901111111"
    }

    private fun padded(ctx: Context, view: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val pad = SettingsUi.dp(ctx, 20f)
        setPadding(pad, SettingsUi.dp(ctx, 8f), pad, 0)
        addView(view)
    }

    /**
     * JSON のファイルから読み込み、いまの一覧に足す。形は {"words": [{"reading": "よみ", "word": "単語"}, …]}。
     * 配列だけのもの（[{"reading", "word"}, …] や [["よみ", "単語"], …]）も読む。
     * 分類（"class"）・関連語（"related"、配列か「、」区切り）・例文（"example"）は省ける
     */
    private fun importFrom(uri: Uri) {
        val ctx = context ?: return
        val added = runCatching {
            val text = ctx.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
            parseJson(text)
        }.getOrElse {
            Toast.makeText(ctx, "読み込めませんでした。JSON の形を確かめてください", Toast.LENGTH_LONG).show()
            return
        }
        val before = prefs.userWords
        val merged = UserWord.merge(before, added)
        prefs.userWords = merged
        refresh()
        Toast.makeText(ctx, "${merged.size - before.size} 語を足しました", Toast.LENGTH_SHORT).show()
    }

    private fun parseJson(text: String): List<UserWord> {
        val trimmed = text.trim()
        val array = if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed).getJSONArray("words")
        return List(array.length()) { i ->
            when (val e = array.get(i)) {
                is JSONObject -> UserWord(
                    e.optString("reading").trim(), e.optString("word").trim(),
                    cls = e.optString("class").trim().takeIf { it in UserWord.CLASSES }.orEmpty(),
                    related = e.optJSONArray("related")
                        ?.let { a -> UserWord.splitRelated(List(a.length()) { a.optString(it) }.joinToString("、")) }
                        ?: UserWord.splitRelated(e.optString("related")),
                    example = e.optString("example").trim(),
                )
                is JSONArray -> UserWord(e.optString(0).trim(), e.optString(1).trim())
                else -> UserWord("", "")
            }
        }.filter { w -> w.reading.isNotEmpty() && w.word.isNotEmpty() && w.reading.none { it.isWhitespace() } }
    }

    /** JSON のファイルに書き出す（読み込みと同じ形） */
    private fun exportTo(uri: Uri) {
        val ctx = context ?: return
        val words = JSONArray()
        for (w in prefs.userWords) {
            val o = JSONObject().put("reading", w.reading).put("word", w.word)
            if (w.cls.isNotEmpty()) o.put("class", w.cls)
            if (w.related.isNotEmpty()) o.put("related", JSONArray(w.related))
            if (w.example.isNotEmpty()) o.put("example", w.example)
            words.put(o)
        }
        val json = JSONObject().put("version", 1).put("words", words).toString(2)
        runCatching {
            ctx.contentResolver.openOutputStream(uri, "wt")!!.bufferedWriter().use { it.write(json) }
        }.onSuccess {
            Toast.makeText(ctx, "${prefs.userWords.size} 語を書き出しました", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(ctx, "書き出せませんでした", Toast.LENGTH_LONG).show()
        }
    }
}
