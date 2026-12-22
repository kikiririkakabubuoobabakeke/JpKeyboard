package dev.jpkeyboard.context

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputContextTrackerTest {

    private fun field(pkg: String = "jp.naver.line.android", id: Int = 1, kind: FieldKind = FieldKind.TEXT, noLearning: Boolean = false) =
        FieldInfo(pkg, id, kind, noLearning)

    @Test fun keepsTextTypedInSameField() {
        val t = InputContextTracker()
        t.onStartInput(field(), restarting = false)
        t.onCommit("今日は")
        t.onCommit("疲れた")
        // アプリが中身を書き換えただけの再開（restarting=true）は同じ欄として続ける
        t.onStartInput(field(), restarting = true)
        assertEquals("今日は疲れた", t.context)
    }

    @Test fun resetsOnNewField() {
        // LINE で別のトークを開くと入力欄が作り直される、という前提
        val t = InputContextTracker()
        t.onStartInput(field(id = 1), restarting = false)
        t.onCommit("こんにちは")
        t.onFinishInput()
        assertTrue(t.onStartInput(field(id = 2), restarting = false))
        assertEquals("", t.context)
    }

    @Test fun resetsEvenWhenFieldIdIsReused() {
        val t = InputContextTracker()
        t.onStartInput(field(), restarting = false)
        t.onCommit("こんにちは")
        assertTrue(t.onStartInput(field(), restarting = false))
        assertEquals("", t.context)
    }

    @Test fun resetsOnAppSwitch() {
        val t = InputContextTracker()
        t.onStartInput(field(), restarting = false)
        t.onCommit("あ")
        assertTrue(t.onStartInput(field(pkg = "com.slack"), restarting = true))
        assertEquals("", t.context)
    }

    @Test fun secretFieldsKeepNothing() {
        val t = InputContextTracker()
        t.onStartInput(field(kind = FieldKind.PASSWORD), restarting = false)
        t.onCommit("hunter2")
        assertFalse(t.isContextEnabled)
        assertEquals("", t.context)

        t.onStartInput(field(id = 9, noLearning = true), restarting = false)
        t.onCommit("ひみつ")
        assertEquals("", t.context)
    }

    @Test fun excludedAppsKeepNothing() {
        val t = InputContextTracker(excludedPackages = { setOf("com.android.chrome") })
        t.onStartInput(field(pkg = "com.android.chrome"), restarting = false)
        t.onCommit("けんさく")
        assertEquals("", t.context)
    }

    @Test fun capsLengthAndHandlesDelete() {
        val t = InputContextTracker(maxChars = 5)
        t.onStartInput(field(), restarting = false)
        t.onCommit("あいうえおかき")
        assertEquals("うえおかき", t.context)
        t.onDeleteBeforeCursor(2)
        assertEquals("うえお", t.context)
    }

    @Test fun leftContextComesFromTheFieldWithoutComposingText() {
        // もとからある文章の続きを書く：このキーボードが打っていない文字も文脈になる
        assertEquals(
            "熱が下がらないので、",
            InputContextTracker.leftFromField("熱が下がらないので、きょう", composing = "きょう", typed = "きょう", fallback = ""),
        )
    }

    @Test fun leftContextPrefersTheFieldOverTypedText() {
        // 貼り付けやカーソル移動のあとは、打った文字（fallback）ではなく入力欄の文字が隣り合っている
        assertEquals(
            "貼り付けた文",
            InputContextTracker.leftFromField("貼り付けた文か", composing = "か", typed = "か", fallback = "さっき打った文"),
        )
    }

    @Test fun leftContextStripsOnlyTheTypedPartWhenRangeIsSet() {
        // 範囲を決めているときは、カーソルの前にあるのは入力中の文字の前半だけ
        assertEquals(
            "前の文。",
            InputContextTracker.leftFromField("前の文。きょう", composing = "きょうはいしゃ", typed = "きょう", fallback = ""),
        )
    }

    @Test fun leftContextKeepsFieldTextWhenComposingIsNotThereYet() {
        assertEquals("前の文", InputContextTracker.leftFromField("前の文", composing = "か", typed = "か", fallback = ""))
    }

    @Test fun leftContextFallsBackWhenTheFieldCannotBeRead() {
        assertEquals("打った文", InputContextTracker.leftFromField(null, composing = "か", typed = "か", fallback = "打った文"))
    }

    @Test fun leftContextFallsBackWhenNothingIsBeforeTheCursor() {
        // 送信して空になった直後の入力欄：同じトークの中では、打った文字を文脈として続ける
        assertEquals("前の発言", InputContextTracker.leftFromField("か", composing = "か", typed = "か", fallback = "前の発言"))
        assertEquals("", InputContextTracker.leftFromField("か", composing = "か", typed = "か", fallback = ""))
    }

    @Test fun leftContextIsEmptyAtTheStartOfExistingText() {
        // 文頭に書き足すとき：打った文字はカーソルの後ろにあるので、前の文として渡さない
        assertEquals(
            "",
            InputContextTracker.leftFromField(
                "はし", composing = "はし", typed = "はし", fallback = "を渡って向こう岸へ行く", after = "を渡って向こう岸へ行く",
            ),
        )
        // 文の途中なら、後ろに文字があっても前の文字を使う
        assertEquals(
            "今日は",
            InputContextTracker.leftFromField("今日はか", composing = "か", typed = "か", fallback = "打った文", after = "を切る"),
        )
        // 入力欄から読めないときは、これまでどおり打った文字を使う
        assertEquals("打った文", InputContextTracker.leftFromField(null, composing = "か", typed = "か", fallback = "打った文", after = "後"))
    }

    @Test fun leftContextIsLimitedToTheLastChars() {
        val long = "あ".repeat(100)
        assertEquals(
            InputContextTracker.DEFAULT_MAX_CHARS,
            InputContextTracker.leftFromField(long + "か", composing = "か", typed = "か", fallback = "").length,
        )
    }
}
