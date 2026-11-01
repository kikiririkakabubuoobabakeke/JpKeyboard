package dev.jpkeyboard.tagger

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentPromptTest {

    @Test
    fun buildEndsWithNonThinkingSuffix() {
        val prompt = AgentPrompt.build("敬語にしてください", "明日の会議、行けません。")
        org.junit.Assert.assertTrue(prompt.endsWith("<|im_start|>assistant\n<think></think>"))
        org.junit.Assert.assertTrue(prompt.contains("指示: 敬語にしてください"))
        org.junit.Assert.assertTrue(prompt.contains("文章: 明日の会議、行けません。"))
    }

    @Test
    fun cleanOutputRemovesLabel() {
        assertEquals("お世話になっております。", AgentPrompt.cleanOutput("返信案: お世話になっております。"))
    }

    @Test
    fun cleanOutputRemovesCodeFence() {
        assertEquals("短い文章です。", AgentPrompt.cleanOutput("```text\n短い文章です。\n```"))
    }

    @Test
    fun cleanOutputRemovesWrappingQuotes() {
        assertEquals("明日の会議には参加できません。", AgentPrompt.cleanOutput("「明日の会議には参加できません。」"))
    }

    @Test
    fun cleanOutputRemovesStrayThinkTag() {
        assertEquals("明日の会議は行けません。", AgentPrompt.cleanOutput("明日の会議は行けません。</think>"))
    }

    @Test
    fun cleanOutputRemovesEchoedPrompt() {
        val raw = "指示: 敬語にしてください。\n文章: 明日の会議、行けません。\n書き換え後: 明日の会議には参加できません。"
        assertEquals("明日の会議には参加できません。", AgentPrompt.cleanOutput(raw))
    }

    @Test
    fun cleanOutputRemovesEchoedArticleWithoutMarker() {
        val raw = "指示: 敬語にしてください。\n文章: 明日の会議、行けません。"
        assertEquals("明日の会議、行けません。", AgentPrompt.cleanOutput(raw))
    }

    @Test
    fun isJapaneseDetectsKanaAndKanji() {
        org.junit.Assert.assertTrue(AgentPrompt.isJapanese("会議の資料"))
        org.junit.Assert.assertTrue(AgentPrompt.isJapanese("かくにん"))
        org.junit.Assert.assertFalse(AgentPrompt.isJapanese("test 123"))
    }

    @Test
    fun detectsRepeatingOutput() {
        val loop = "明日の会議、行けません。".repeat(6)
        org.junit.Assert.assertTrue(AgentPrompt.looksRepetitive(loop))
    }

    @Test
    fun outputGuardAcceptsPoliteRewrite() {
        val target = "明日の会議、行けません。"
        org.junit.Assert.assertEquals(56, AgentPrompt.maxOutputChars(target.length))
        org.junit.Assert.assertFalse(AgentPrompt.outputTooLong("明日の会議には参加できません。", target))
    }

    @Test
    fun outputGuardRejectsRambling() {
        val target = "明日の会議、行けません。"
        org.junit.Assert.assertTrue(AgentPrompt.outputTooLong("あ".repeat(200), target))
    }

    @Test
    fun acceptsNormalParagraph() {
        val text = "明日の会議には参加できません。代わりに資料を送りますので、ご確認ください。"
        org.junit.Assert.assertFalse(AgentPrompt.looksRepetitive(text))
    }

    @Test
    fun cleanOutputKeepsInnerQuotes() {
        assertEquals("彼は「行く」と言った。", AgentPrompt.cleanOutput("彼は「行く」と言った。"))
    }
}
