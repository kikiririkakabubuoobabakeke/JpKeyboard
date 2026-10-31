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
}
