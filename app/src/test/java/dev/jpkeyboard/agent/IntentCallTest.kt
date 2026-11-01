package dev.jpkeyboard.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentCallTest {

    @Test
    fun parsesMapCommand() {
        val call = IntentCall.parse("""{"action":"map","query":"東京都千代田区"}""")
        assertEquals(IntentCall.External(ExternalAction.MAP, "東京都千代田区"), call)
    }

    @Test
    fun parsesSearchAndTranslateAliases() {
        assertEquals(
            IntentCall.External(ExternalAction.SEARCH, "天気"),
            IntentCall.parse("""{"action":"search","text":"天気"}"""),
        )
        assertEquals(
            IntentCall.External(ExternalAction.TRANSLATE, "hello"),
            IntentCall.parse("""{"action":"translate","query":"hello"}"""),
        )
    }

    @Test
    fun parsesDialAndEmail() {
        assertEquals(
            IntentCall.External(ExternalAction.DIAL, "03-1234-5678"),
            IntentCall.parse("""{"action":"dial","number":"03-1234-5678"}"""),
        )
        assertEquals(
            IntentCall.External(ExternalAction.EMAIL, "a@example.com"),
            IntentCall.parse("""{"action":"email","address":"a@example.com"}"""),
        )
    }

    @Test
    fun parsesCalendar() {
        val call = IntentCall.parse(
            """{"action":"calendar","title":"田中さんと会議","start":"2026-11-02T15:00","end":"2026-11-02T16:00"}""",
        )
        assertEquals(
            IntentCall.Calendar("田中さんと会議", "2026-11-02T15:00", "2026-11-02T16:00"),
            call,
        )
    }

    @Test
    fun parsesNone() {
        val call = IntentCall.parse("""{"action":"none","message":"わかりません"}""")
        assertEquals(IntentCall.None("わかりません"), call)
    }

    @Test
    fun stripsThinkingAndToolTokens() {
        val raw = "thinking" + "説明" + "endthink" + "<|tool_call_start|>" +
            """{"action":"open_url","url":"https://example.com"}""" + "<|tool_call_end|>"
        assertTrue(IntentCall.parse(raw) is IntentCall.External)
    }

    @Test
    fun jsonRoundTripsEveryShape() {
        val calls = listOf(
            IntentCall.External(ExternalAction.MAP, "東京都千代田区"),
            IntentCall.Calendar("田中さんと会議", "2026-11-02T15:00", null),
            IntentCall.None("実行できる操作がありません"),
        )
        for (call in calls) assertEquals(call, IntentCall.parse(call.toJson()))
    }

    @Test
    fun rejectsUnknownActionAndMissingArguments() {
        assertNull(IntentCall.parse("""{"action":"delete_everything"}"""))
        assertNull(IntentCall.parse("""{"action":"map"}"""))
        assertNull(IntentCall.parse("""{"action":"calendar","title":""}"""))
        assertNull(IntentCall.parse("not json"))
    }
}
