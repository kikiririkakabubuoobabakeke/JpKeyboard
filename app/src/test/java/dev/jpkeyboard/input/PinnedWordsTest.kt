package dev.jpkeyboard.input

import org.junit.Assert.assertEquals
import org.junit.Test

class PinnedWordsTest {
    private val words = listOf(
        UserWord("ななしたろう", "名無し太郎"),
        UserWord("0901111111", "0901111111"),
        UserWord("なな", "七"),
        UserWord("gmail", "example@gmail.com"),
    )

    @Test fun prefixMatchesFromFirstChar() {
        assertEquals(listOf("名無し太郎", "七"), PinnedWords.match(words, "な"))
    }

    @Test fun exactReadingComesFirst() {
        assertEquals(listOf("七", "名無し太郎"), PinnedWords.match(words, "なな"))
    }

    @Test fun digitsMatchHalfAndFullWidth() {
        assertEquals(listOf("0901111111"), PinnedWords.match(words, "0"))
        assertEquals(listOf("0901111111"), PinnedWords.match(words, "０９"))
    }

    @Test fun katakanaAndCaseAreFolded() {
        assertEquals(listOf("名無し太郎"), PinnedWords.match(words, "ナナシ"))
        assertEquals(listOf("example@gmail.com"), PinnedWords.match(words, "GM"))
    }

    @Test fun noMatchOrEmpty() {
        assertEquals(emptyList<String>(), PinnedWords.match(words, "た"))
        assertEquals(emptyList<String>(), PinnedWords.match(words, ""))
        assertEquals(emptyList<String>(), PinnedWords.match(words, "ななしたろうです"))
    }

    @Test fun compiledIndexMatchesIdentically() {
        val index = PinnedWords.compile(words + UserWord("ななしたろう", "名無し太郎"))
        assertEquals(listOf("名無し太郎", "七"), index.match("な"))
        assertEquals(listOf("七", "名無し太郎"), index.match("なな"))
        assertEquals(listOf("0901111111"), index.match("０９"))
        assertEquals(listOf("名無し太郎"), index.match("ナナシ"))
        assertEquals(listOf("example@gmail.com"), index.match("GM"))
        assertEquals(listOf("七"), index.match("なな", max = 1))
        assertEquals(emptyList<String>(), index.match("た"))
        assertEquals(emptyList<String>(), index.match(""))
    }

    @Test fun normalizeFastPathReturnsSameInstanceWhenAlreadyNormalized() {
        val plain = "ななしたろう123abc"
        assertEquals(true, PinnedWords.normalize(plain) === plain)
    }
}
