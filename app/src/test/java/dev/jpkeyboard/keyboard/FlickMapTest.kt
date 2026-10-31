package dev.jpkeyboard.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlickMapTest {

    @Test fun defaultFollowsUsLayout() {
        // 数字の上フリックは US 配列の Shift + 数字
        val shifted = "!@#$%^&*()"
        "1234567890".forEachIndexed { i, c ->
            assertEquals("$c", shifted[i].toString(), FlickMap.DEFAULT.get(c, FlickDirection.UP))
        }
        // 端の記号キーは、上が Shift 側、下がそのまま
        assertEquals("?", FlickMap.DEFAULT.get('m', FlickDirection.UP))
        assertEquals("/", FlickMap.DEFAULT.get('m', FlickDirection.DOWN))
        assertEquals(":", FlickMap.DEFAULT.get('k', FlickDirection.UP))
        assertEquals("\"", FlickMap.DEFAULT.get('l', FlickDirection.UP))
        // p が一番右なので、US 配列の一番右の「\ |」
        assertEquals("\\", FlickMap.DEFAULT.get('p', FlickDirection.DOWN))
        assertEquals("|", FlickMap.DEFAULT.get('p', FlickDirection.UP))
        // 数字の段の右にはみ出す「- =」は 9 と 0、左の「`」は 1
        assertEquals("-", FlickMap.DEFAULT.get('9', FlickDirection.DOWN))
        // 横フリックは画面の内側へ（右端の 9・0 は左、左端の 1 は右）
        assertEquals("+", FlickMap.DEFAULT.get('0', FlickDirection.LEFT))
        assertEquals("_", FlickMap.DEFAULT.get('9', FlickDirection.LEFT))
        assertEquals("~", FlickMap.DEFAULT.get('1', FlickDirection.RIGHT))
        assertEquals("`", FlickMap.DEFAULT.get('1', FlickDirection.DOWN))
        // 「ー」キーは記号を持たない
        for (d in FlickDirection.entries) assertNull(FlickMap.DEFAULT.get('-', d))
        assertEquals("<", FlickMap.DEFAULT.get(',', FlickDirection.UP))
    }

    @Test fun defaultHasOnlyEnglishKeyboardSymbols() {
        // US 配列の記号のうち、専用のキーがある , . 以外はすべて入っている
        val symbols = """!@#$%^&*()-_=+[]{}\|;:'"<>/?`~""".toSet()
        val all = "1234567890qwertyuiopasdfghjkl-zxcvbnm,.".flatMap { c ->
            FlickDirection.entries.mapNotNull { FlickMap.DEFAULT.get(c, it) }
        }
        for (s in all) assertTrue(s, s.length == 1 && s[0] in symbols)
        assertEquals(symbols, all.map { it[0] }.toSet())
    }

    @Test fun oldDefaultIsReplaced() {
        assertEquals(FlickMap.DEFAULT.serialize(), FlickMap.load(FlickMap.OLD_DEFAULT_TEXT).serialize())
        assertEquals(FlickMap.DEFAULT.serialize(), FlickMap.load(null).serialize())
        assertEquals(FlickMap.DEFAULT.serialize(), FlickMap.load(FlickMap.PREVIOUS_DEFAULT_TEXT).serialize())
        assertEquals(FlickMap.DEFAULT.serialize(), FlickMap.load(FlickMap.US_V1_DEFAULT_TEXT).serialize())
        assertEquals(FlickMap.DEFAULT.serialize(), FlickMap.load(FlickMap.US_V2_DEFAULT_TEXT).serialize())
        // 自分で変えた割り当てはそのまま
        assertEquals("q ↑#", FlickMap.load("q ↑#").serialize())
    }

    @Test fun parseIgnoresJunkAndRoundTrips() {
        val m = FlickMap.parse("# comment\nQ ↑!! ↓?\n\nxx ↑a\nw →→ ←")
        assertEquals("!!", m.get('q', FlickDirection.UP))
        assertEquals("→", m.get('w', FlickDirection.RIGHT))
        assertNull(m.get('w', FlickDirection.LEFT))
        assertNull(m.get('x', FlickDirection.UP))
        assertEquals(m.serialize(), FlickMap.parse(m.serialize()).serialize())
    }
}
