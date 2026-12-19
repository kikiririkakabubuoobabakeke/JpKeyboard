package dev.jpkeyboard.settings

import android.content.Context
import android.net.Uri
import android.os.Bundle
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
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import dev.jpkeyboard.BuildConfig
import dev.jpkeyboard.ime.TypingRecorder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 打鍵の記録（一時的な機能）。お題の文を1つずつ出し、打ったキーの並びと組にして JSON に書き出す。
 * 打ち間違いがあってもそのまま Enter で次に進む。途中でやめても、続きから始められる
 */
class TypingRecordFragment : Fragment() {

    /** お題（文 to 読み） */
    private var sentences: List<Pair<String, String>> = emptyList()
    /** 打った記録（お題の番号 → 記録） */
    private val records = sortedMapOf<Int, JSONObject>()
    private var index = 0

    private lateinit var progress: TextView
    private lateinit var sentence: TextView
    private lateinit var reading: TextView
    private lateinit var input: EditText

    private val createFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri?.let(::exportTo)
    }

    private fun store(ctx: Context) = File(ctx.noBackupFilesDir, "typing_records.json")

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        sentences = ctx.assets.open("typing_sentences.tsv").bufferedReader().useLines { lines ->
            lines.filter { '\t' in it }.map { it.substringBefore('\t') to it.substringAfter('\t') }.toList()
        }
        load(ctx)
        progress = label(ctx, 13f, SettingsUi.colorOnSurfaceVariant(ctx))
        sentence = label(ctx, 22f, SettingsUi.colorOnSurface(ctx))
        reading = label(ctx, 14f, SettingsUi.colorOnSurfaceVariant(ctx))
        input = EditText(ctx).apply {
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            // 学習・クリップボードの履歴・前の文の文脈に混ざらないようにする
            imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            privateImeOptions = TypingRecorder.FIELD
            setOnEditorActionListener { _, _, _ -> finishSentence(); true }
        }
        val page = SettingsUi.pageScroll(ctx) {
            addView(
                SettingsUi.card(ctx) {
                    addView(LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        val p = SettingsUi.dp(ctx, 16f)
                        setPadding(p, p, p, p)
                        addView(progress)
                        addView(sentence)
                        addView(reading)
                        addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                        addView(LinearLayout(ctx).apply {
                            addView(button(ctx, "前へ") { show(index - 1) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                            addView(button(ctx, "打ち直す") { show(index) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                            addView(button(ctx, "確定") { if (TypingRecorder.pressEnter?.invoke() != true) finishSentence() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        })
                    })
                },
            )
            addView(
                SettingsUi.card(ctx) {
                    addView(SettingsUi.actionRow(ctx, title = "ファイルに書き出す") { export() }.root)
                    addView(SettingsUi.divider(ctx))
                    addView(SettingsUi.actionRow(ctx, title = "記録を消す") { confirmClear() }.root)
                },
            )
        }
        show(index)
        return page
    }

    override fun onResume() {
        super.onResume()
        input.postDelayed({ if (isResumed && index < sentences.size) showKeyboard() }, 300)
    }

    override fun onDestroyView() {
        TypingRecorder.clear()
        super.onDestroyView()
    }

    private fun label(ctx: Context, sp: Float, color: Int) = TextView(ctx).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        setPadding(0, 0, 0, SettingsUi.dp(ctx, 8f))
    }

    private fun button(ctx: Context, title: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = title
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(SettingsUi.colorOnSurface(ctx))
        val v = SettingsUi.dp(ctx, 12f)
        setPadding(0, v, 0, v)
        setOnClickListener { onClick() }
    }

    private fun showKeyboard() {
        input.requestFocus()
        input.context.getSystemService(InputMethodManager::class.java).showSoftInput(input, 0)
    }

    /** お題を出す。打っていた途中のものは捨てる */
    private fun show(i: Int) {
        index = i.coerceIn(0, sentences.size)
        val done = index >= sentences.size
        progress.text = if (done) "${records.size} 文を記録しました" else "${index + 1} / ${sentences.size}"
        // 1つ前の文の速さも見せる
        records[index - 1]?.optJSONObject("speed")?.optDouble("keysPerSecond")?.takeIf { it > 0 }?.let { progress.append("　前の文 $it 打/秒") }
        sentence.text = if (done) "おわり" else sentences[index].first
        reading.text = if (done) "" else sentences[index].second
        input.isEnabled = !done
        if (input.text.isNotEmpty()) {
            input.setText("")
            // 入力中の文字がキーボードに残らないよう、入力をやり直す
            input.context.getSystemService(InputMethodManager::class.java).restartInput(input)
        }
        TypingRecorder.clear()
    }

    /** Enter：お題と違っていても、打ったとおりに記録して次へ進む */
    private fun finishSentence() {
        val result = input.text.toString()
        if (index >= sentences.size) return
        if (result.isBlank()) {
            // 「前へ」で戻った文は、打ち直さなければ前の記録のまま次へ進む
            if (index in records) show(index + 1)
            return
        }
        val (text, kana) = sentences[index]
        val typed = TypingRecorder.toJson()
        records[index] = JSONObject()
            .put("id", index + 1).put("text", text).put("reading", kana)
            .put("keys", typed.getString("keys")).put("result", result)
            .put("events", typed.getJSONArray("events"))
            .also(::addSpeed)
        show(index + 1)
        save(input.context)
    }

    /** 文ごとの打鍵速度を、1打ずつの時刻から求めて足す（速度を付ける前の記録にも、読み込んだときに付ける） */
    private fun addSpeed(record: JSONObject) {
        val events = record.getJSONArray("events")
        val speed = TypingRecorder.speed((0 until events.length()).map { i -> events.getJSONObject(i).let { it.getString("key") to it.getLong("ms") } })
        record.put("speed", JSONObject().put("keyCount", speed.keys).put("ms", speed.ms).put("keysPerSecond", speed.keysPerSecond))
    }

    private fun recordsJson() = JSONArray().apply { records.values.forEach { put(it) } }

    private fun save(ctx: Context) {
        runCatching { store(ctx).writeText(JSONObject().put("records", recordsJson()).toString()) }
            .onFailure { Toast.makeText(ctx, "記録を保存できませんでした", Toast.LENGTH_LONG).show() }
    }

    private fun load(ctx: Context) {
        records.clear()
        index = 0
        runCatching {
            val o = JSONObject(store(ctx).takeIf { it.isFile }?.readText() ?: return)
            val list = o.getJSONArray("records")
            // お題は足したり外したりするので、番号ではなく文で合わせる。外した文の記録は読まない
            val numbers = sentences.withIndex().associate { (i, s) -> s.first to i }
            for (i in 0 until list.length()) {
                val record = list.getJSONObject(i)
                val at = numbers[record.getString("text")] ?: continue
                addSpeed(TypingRecorder.withoutLastEnter(record))
                records[at] = record.put("id", at + 1).put("reading", sentences[at].second)
            }
            // 最後に打った文の次から続ける
            index = if (records.isEmpty()) 0 else records.lastKey() + 1
        }
    }

    private fun export() {
        if (records.isEmpty()) {
            Toast.makeText(requireContext(), "まだ記録がありません", Toast.LENGTH_SHORT).show()
        } else {
            createFile.launch("liconve-typing.json")
        }
    }

    private fun exportTo(uri: Uri) {
        val ctx = context ?: return
        val json = JSONObject().put("version", 1).put("app", BuildConfig.VERSION_NAME).put("items", recordsJson()).toString(1)
        runCatching {
            ctx.contentResolver.openOutputStream(uri, "wt")!!.bufferedWriter().use { it.write(json) }
        }.onSuccess {
            Toast.makeText(ctx, "${records.size} 文を書き出しました", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(ctx, "書き出せませんでした", Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmClear() {
        val ctx = requireContext()
        AppDialogBuilder(ctx)
            .setTitle("記録をすべて消しますか？")
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("消す") { _, _ ->
                records.clear()
                store(ctx).delete()
                show(0)
            }
            .show()
    }
}
