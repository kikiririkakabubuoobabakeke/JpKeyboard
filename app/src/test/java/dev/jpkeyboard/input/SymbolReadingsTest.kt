package dev.jpkeyboard.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SymbolReadingsTest {
    @Test fun findsSymbolsByReading() {
        assertTrue("→" in SymbolReadings.lookup("みぎ"))
        assertTrue("⇒" in SymbolReadings.lookup("みぎ"))
        assertTrue("↖" in SymbolReadings.lookup("ひだりうえ"))
        assertTrue("≒" in SymbolReadings.lookup("にあり"))
        assertEquals(emptyList<String>(), SymbolReadings.lookup("きょう"))
    }

    @Test fun mixesAfterTopCandidates() {
        val mixed = SymbolReadings.mixIn(listOf("右", "みぎ", "ミギ", "見ぎ"), "みぎ")
        assertEquals(listOf("右", "みぎ", "ミギ"), mixed.take(3))
        assertEquals("→", mixed[3])
        assertEquals("見ぎ", mixed.last())
        // 記号のない読みはそのまま
        assertEquals(listOf("今日"), SymbolReadings.mixIn(listOf("今日"), "きょう"))
    }
}
