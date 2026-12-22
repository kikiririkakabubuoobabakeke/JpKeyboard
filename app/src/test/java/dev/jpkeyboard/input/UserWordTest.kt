package dev.jpkeyboard.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UserWordTest {
    private val rich = UserWord("みなと", "湊", "人名", listOf("友達", "同僚"), "湊と 帰った")

    @Test fun oldLinesAreReadAsBefore() {
        assertEquals(UserWord("にほんご", "日本語"), UserWord.parseLine("にほんご　日本語"))
        assertEquals(UserWord("てすと", "テスト"), UserWord.parseLine("てすと\tテスト"))
        assertEquals(UserWord("にゅーよーく", "New York"), UserWord.parseLine("にゅーよーく New York"))
        assertNull(UserWord.parseLine("よみだけ"))
        assertNull(UserWord.parseLine(""))
        // 詳しい情報がなければ、保存の形もこれまでと同じ
        assertEquals("にほんご 日本語", UserWord("にほんご", "日本語").toLine())
    }

    @Test fun detailsSurviveSavingAndLoading() {
        for (w in listOf(rich, rich.copy(cls = ""), rich.copy(related = emptyList()), rich.copy(example = ""),
            rich.copy(cls = "", related = emptyList()), rich.copy(word = "New York"))) {
            assertEquals(w, UserWord.parseLine(w.toLine()))
        }
    }

    @Test fun unknownClassIsDropped() {
        assertEquals("", UserWord.parseLine("みなと 湊\t知らない分類")!!.cls)
    }

    @Test fun mergeAddsNewWordsAndFillsDetails() {
        val now = listOf(UserWord("みなと", "湊"), UserWord("そら", "蒼空", "人名"))
        val merged = UserWord.merge(now, listOf(rich, UserWord("そら", "蒼空"), UserWord("うみ", "海"), UserWord("うみ", "海")))
        assertEquals(listOf(rich, UserWord("そら", "蒼空", "人名"), UserWord("うみ", "海")), merged)
    }
}
