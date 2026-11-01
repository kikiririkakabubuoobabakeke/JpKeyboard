package dev.jpkeyboard.tagger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Lfm3PromptTest {

    @Test
    fun chatEndsWithNonThinkingAssistantPrompt() {
        val prompt = Lfm3Prompt.chat(
            listOf(
                Lfm3Prompt.system("タグを JSON で返す"),
                Lfm3Prompt.user("読み: かくにん"),
            ),
        )
        assertEquals(
            "<|im_start|>system\nタグを JSON で返す<|im_end|>\n" +
                "<|im_start|>user\n読み: かくにん<|im_end|>\n" +
                "<|im_start|>assistant\n<think></think>",
            prompt,
        )
    }

    @Test
    fun stripThinkingRemovesCompleteBlock() {
        val raw = "<think>We need to understand the input.</think>{\"topic\":\"会議\"}"
        assertEquals("{\"topic\":\"会議\"}", Lfm3Prompt.stripThinking(raw))
    }

    @Test
    fun stripThinkingRemovesMultipleBlocksAndSpecialTokens() {
        val raw = "<think>a</think>{\"a\":1}<|im_end|><think>b</think>"
        assertEquals("{\"a\":1}", Lfm3Prompt.stripThinking(raw))
    }

    @Test
    fun stripThinkingDropsUnclosedBlock() {
        val raw = "前置き<think>We need to think and never finish"
        assertEquals("前置き", Lfm3Prompt.stripThinking(raw))
    }

    @Test
    fun stripThinkingUsesEarliestUnclosedBlock() {
        val raw = "前置き[Start thinking]a  thinkingb"
        assertEquals("前置き", Lfm3Prompt.stripThinking(raw))
    }

    @Test
    fun stripThinkingHandlesThinkingTag() {
        val raw = "<thinking>reasoning</thinking>\n{\"tool\":\"reply\"}"
        assertEquals("{\"tool\":\"reply\"}", Lfm3Prompt.stripThinking(raw))
    }

    @Test
    fun stripThinkingRemovesStrayClosingTag() {
        val raw = "明日の会議は行けません。</think>明日の会議は行けません。"
        assertEquals("明日の会議は行けません。明日の会議は行けません。", Lfm3Prompt.stripThinking(raw))
    }

    @Test
    fun stripThinkingHandlesBracketThinking() {
        val raw = "[start thinking]reasoning[end thinking]{\"a\":1}"
        assertEquals("{\"a\":1}", Lfm3Prompt.stripThinking(raw))
    }

    @Test
    fun stripThinkingRemovesNativeToolTokens() {
        val raw = "<|tool_call_start|>{\"tool\":\"finish\",\"args\":{}}<|tool_call_end|>"
        assertEquals("{\"tool\":\"finish\",\"args\":{}}", Lfm3Prompt.stripThinking(raw))
    }

    @Test
    fun stripThinkingDropsUnclosedBracketThinking() {
        val raw = "[start thinking]reasoning without end"
        assertEquals("", Lfm3Prompt.stripThinking(raw))
    }

    @Test
    fun stripThinkingLeavesPlainJsonUntouched() {
        val raw = "{\"topic\":\"請求書 経理\",\"style\":\"丁寧\"}"
        assertEquals(raw, Lfm3Prompt.stripThinking(raw))
    }

    @Test
    fun extractJsonObjectFindsObjectAfterPreamble() {
        val text = "結果はこちらです: {\"topic\":\"会議\",\"style\":\"丁寧\"} です"
        assertEquals("{\"topic\":\"会議\",\"style\":\"丁寧\"}", Lfm3Prompt.extractJsonObject(text))
    }

    @Test
    fun extractJsonObjectHandlesNestedAndBracesInStrings() {
        val text = "{\"tool\":\"replace\",\"args\":{\"text\":\"a{b}\\\"c\"}}"
        assertEquals(text, Lfm3Prompt.extractJsonObject(text))
    }

    @Test
    fun extractJsonObjectReturnsNullWhenIncomplete() {
        assertNull(Lfm3Prompt.extractJsonObject("{\"topic\":\"会議\""))
    }

    @Test
    fun extractJsonObjectIgnoresBracesBeforeObject() {
        assertEquals("{\"a\":1}", Lfm3Prompt.extractJsonObject("説明 } と { のあと {\"a\":1}"))
    }
}
