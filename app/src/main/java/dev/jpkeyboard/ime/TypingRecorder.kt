package dev.jpkeyboard.ime

import android.os.SystemClock
import dev.jpkeyboard.input.KeyAlt
import dev.jpkeyboard.keyboard.KeyAction
import org.json.JSONArray
import org.json.JSONObject

/**
 * 打鍵の記録（一時的な機能）。設定の「打鍵の記録」の入力欄（[FIELD] の印が付いた、自分のアプリの欄）に打ったキーだけを覚える。
 * キーボードと設定画面は同じプロセスなので、ここを通して渡す。画面のスレッドだけで触る
 */
object TypingRecorder {
    /** 記録する入力欄の印（EditorInfo.privateImeOptions） */
    const val FIELD = "dev.jpkeyboard.typing"

    private class Event(val key: String, val at: Long, val near: List<KeyAlt>) {
        /** このキーのあとの、入力中の読み */
        var reading = ""
    }

    private val events = ArrayList<Event>()

    fun clear() = events.clear()

    fun record(action: KeyAction, near: List<KeyAlt>) {
        val key = when (action) {
            is KeyAction.Text -> action.c.toString()
            is KeyAction.Symbol -> action.text
            KeyAction.Space -> " "
            KeyAction.Backspace -> "<BS>"
            KeyAction.Enter -> "<ENTER>"
            KeyAction.Shift -> "<SHIFT>"
            KeyAction.ToggleMode -> "<MODE>"
            is KeyAction.CursorMove -> "<CURSOR:${action.delta}>"
            is KeyAction.Arrow -> "<${action.dir}>"
            KeyAction.Emoji, KeyAction.ImePicker -> return
        }
        events += Event(key, SystemClock.uptimeMillis(), if (action is KeyAction.Text) near else emptyList())
    }

    /** 候補を押して選んだ */
    fun recordCandidate(text: String) {
        events += Event("<PICK:$text>", SystemClock.uptimeMillis(), emptyList())
    }

    fun afterKey(reading: String) {
        events.lastOrNull()?.reading = reading
    }

    /** 1文の打鍵速度。[ms] は最初の打鍵から最後の打鍵まで（Enter の前まで）、[keys] はその打鍵の数 */
    class Speed(val keys: Int, val ms: Long) {
        /** 1秒あたりの打鍵の数。間隔の数で割るので、最初の1打は数えない。測れないときは 0 */
        val keysPerSecond: Double get() = if (keys < 2 || ms <= 0) 0.0 else Math.round((keys - 1) * 100_000.0 / ms) / 100.0
    }

    /** 打鍵（キー to 時刻）から速度を求める。消したキーも1打に数え、Enter と候補を選ぶ操作は数えない */
    fun speed(events: List<Pair<String, Long>>): Speed {
        val typed = events.filter { (key, _) -> key != "<ENTER>" && !key.startsWith("<PICK:") }
        return Speed(typed.size, if (typed.isEmpty()) 0 else typed.last().second - typed.first().second)
    }

    /** いままでの打鍵。keys は打った順につないだもの、events は1打ずつの時刻（最初の打鍵から、ミリ秒）と隣のキーの候補 */
    fun toJson(): JSONObject {
        val start = events.firstOrNull()?.at ?: 0L
        val list = JSONArray()
        for (e in events) {
            val o = JSONObject().put("key", e.key).put("ms", e.at - start).put("reading", e.reading)
            if (e.near.isNotEmpty()) {
                val near = JSONObject()
                e.near.forEach { near.put(it.c.toString(), Math.round(it.cost * 100) / 100.0) }
                o.put("near", near)
            }
            list.put(o)
        }
        return JSONObject().put("keys", events.joinToString("") { it.key }).put("events", list)
    }
}
