package dev.jpkeyboard.ime

import org.junit.Assert.assertEquals
import org.junit.Test

class TypingRecorderTest {

    @Test fun speedCountsIntervalsAndIgnoresEnterAndPicks() {
        // 4打を600msで打ち、考えてから候補を選んで Enter
        val s = TypingRecorder.speed(listOf("k" to 0L, "s" to 200L, "<BS>" to 400L, "a" to 600L, "<PICK:か>" to 3000L, "<ENTER>" to 4000L))
        assertEquals(4, s.keys)
        assertEquals(600L, s.ms)
        assertEquals(5.0, s.keysPerSecond, 0.001)
    }

    @Test fun speedIsZeroWhenItCannotBeMeasured() {
        assertEquals(0.0, TypingRecorder.speed(emptyList()).keysPerSecond, 0.0)
        assertEquals(0.0, TypingRecorder.speed(listOf("a" to 0L, "<ENTER>" to 500L)).keysPerSecond, 0.0)
    }
}
