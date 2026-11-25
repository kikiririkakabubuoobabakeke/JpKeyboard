package dev.jpkeyboard.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UserEnglishWordsTest {
    @Test fun registeredThenLearnedThenDictionary() {
        val out = UserEnglishWords.complete(
            "li",
            registered = listOf("LiConve"),
            learned = mapOf("lisp" to 1, "linux" to 5),
            dictionary = listOf("like", "linux", "line"),
            max = 5,
        )
        assertEquals(listOf("LiConve", "linux", "lisp", "like", "line"), out)
    }

    @Test fun matchesTypedCase() {
        val out = UserEnglishWords.complete("Wo", emptyList(), mapOf("world" to 2), listOf("Work"), 5)
        assertEquals(listOf("World", "Work"), out)
    }

    @Test fun skipsTheTypedWordAndDuplicates() {
        val out = UserEnglishWords.complete("and", emptyList(), mapOf("and" to 9, "Android" to 1), listOf("android", "andy"), 5)
        assertEquals(listOf("Android", "andy"), out)   // 覚えた形が先に出て、辞書の同じ語は重ねない
    }

    @Test fun learnableWords() {
        assertTrue(UserEnglishWords.learnable("don't"))
        assertFalse(UserEnglishWords.learnable("a"))
        assertFalse(UserEnglishWords.learnable("abc1"))
        assertFalse(UserEnglishWords.learnable("日本"))
    }
}
