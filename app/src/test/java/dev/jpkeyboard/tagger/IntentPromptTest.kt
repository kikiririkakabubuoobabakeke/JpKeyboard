package dev.jpkeyboard.tagger

import dev.jpkeyboard.agent.ExternalAction
import dev.jpkeyboard.agent.IntentCall
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentPromptTest {

    @Test
    fun promptEndsWithNonThinkingSuffix() {
        val prompt = IntentPrompt.build("東京都千代田区を地図で開いて")
        assertTrue(prompt.endsWith("<|im_start|>assistant\n" + Lfm3Prompt.NO_THINK_SUFFIX))
    }

    @Test
    fun promptContainsAllActionNames() {
        val prompt = IntentPrompt.build("明日15時に会議")
        for (action in listOf("translate", "map", "search", "dial", "email", "open_url", "share", "calendar")) {
            assertTrue(action, prompt.contains(action))
        }
    }

    @Test
    fun describeShowsActionAndArgument() {
        val text = IntentPrompt.describe(IntentCall.External(ExternalAction.MAP, "東京都"))
        assertTrue(text.contains("地図"))
        assertTrue(text.contains("東京都"))
    }
}
