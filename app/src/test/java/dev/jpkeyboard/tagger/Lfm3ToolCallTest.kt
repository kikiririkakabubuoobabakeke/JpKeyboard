package dev.jpkeyboard.tagger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Lfm3ToolCallTest {

    @Test
    fun parsesToolCallAfterThinking() {
        val raw = "<think>We need to rewrite the text.</think>" +
            "{\"tool\":\"replace_text\",\"args\":{\"text\":\"明日の会議には参加できません。\"}}"
        val call = Lfm3ToolCall.parse(raw)
        assertEquals(Lfm3ToolCall.REPLACE_TEXT, call?.tool)
        assertEquals("明日の会議には参加できません。", call?.text())
    }

    @Test
    fun parsesToolCallWithPreambleAndCodeFence() {
        val raw = "結果です。\n```json\n{\"tool\":\"insert_text\",\"args\":{\"text\":\"お世話になっております。\"}}\n```"
        val call = Lfm3ToolCall.parse(raw)
        assertEquals(Lfm3ToolCall.INSERT_TEXT, call?.tool)
        assertEquals("お世話になっております。", call?.text())
    }

    @Test
    fun rejectsUnclosedThinking() {
        val raw = "<think>We need to think forever and never output a tool call"
        assertNull(Lfm3ToolCall.parse(raw))
    }

    @Test
    fun rejectsUnknownTool() {
        assertNull(Lfm3ToolCall.parse("{\"tool\":\"delete_everything\",\"args\":{\"text\":\"x\"}}"))
    }

    @Test
    fun rejectsEmptyReplacementText() {
        assertNull(Lfm3ToolCall.parse("{\"tool\":\"replace_text\",\"args\":{\"text\":\"  \"}}"))
    }

    @Test
    fun acceptsFinishWithoutText() {
        val call = Lfm3ToolCall.parse("{\"tool\":\"finish\",\"args\":{\"message\":\"変更しません\"}}")
        assertEquals(Lfm3ToolCall.FINISH, call?.tool)
        assertEquals("", call?.text())
    }

    @Test
    fun rejectsBrokenJson() {
        assertNull(Lfm3ToolCall.parse("{\"tool\":\"replace_text\",\"args\":{\"text\":\"途中で切れた"))
    }

    @Test
    fun roundTripsCanonicalJson() {
        val call = Lfm3ToolCall.parse("{\"tool\":\"replace_text\",\"args\":{\"text\":\"a\\\"b\"}}")
        val again = Lfm3ToolCall.parse(call!!.toJson())
        assertEquals("a\"b", again?.text())
    }
}
