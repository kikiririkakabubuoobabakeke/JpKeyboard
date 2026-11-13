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
        // 1 は US 配列左端の ` と ~ も持つ
        assertEquals("`", FlickMap.DEFAULT.get('1', FlickDirection.DOWN))
        assertEquals("~", FlickMap.DEFAULT.get('1', FlickDirection.RIGHT))
        // 最上段右端の - キーは - _ = + を1つにまとめる（画面右端なので横は内側＝左へ）
        // Shift なしで出るほうが上、Shift で出るほうが下
        assertEquals("=", FlickMap.DEFAULT.get('-', FlickDirection.UP))
        assertEquals("_", FlickMap.DEFAULT.get('-', FlickDirection.DOWN))
        assertEquals("+", FlickMap.DEFAULT.get('-', FlickDirection.LEFT))
        assertNull(FlickMap.DEFAULT.get('-', FlickDirection.RIGHT))
        // 9・0 は上フリックの ( ) のみで、下の文字キーと重ならないようすっきりさせる
        assertNull(FlickMap.DEFAULT.get('9', FlickDirection.DOWN))
        assertNull(FlickMap.DEFAULT.get('0', FlickDirection.DOWN))
        // 文字段の記号キーは、上が Shift なしで出るほう、下が Shift で出るほう（? だけは上）
        assertEquals("[", FlickMap.DEFAULT.get('i', FlickDirection.UP))
        assertEquals("{", FlickMap.DEFAULT.get('i', FlickDirection.DOWN))
        assertEquals("]", FlickMap.DEFAULT.get('o', FlickDirection.UP))
        assertEquals("}", FlickMap.DEFAULT.get('o', FlickDirection.DOWN))
        assertEquals("\\", FlickMap.DEFAULT.get('p', FlickDirection.UP))
        assertEquals("|", FlickMap.DEFAULT.get('p', FlickDirection.DOWN))
        assertEquals(";", FlickMap.DEFAULT.get('k', FlickDirection.UP))
        assertEquals(":", FlickMap.DEFAULT.get('k', FlickDirection.DOWN))
        assertEquals("'", FlickMap.DEFAULT.get('l', FlickDirection.UP))
        assertEquals("\"", FlickMap.DEFAULT.get('l', FlickDirection.DOWN))
        assertEquals("?", FlickMap.DEFAULT.get('m', FlickDirection.UP))
        assertEquals("/", FlickMap.DEFAULT.get('m', FlickDirection.DOWN))
        assertEquals(",", FlickMap.DEFAULT.get('b', FlickDirection.UP))
        assertEquals("<", FlickMap.DEFAULT.get('b', FlickDirection.DOWN))
        assertEquals(".", FlickMap.DEFAULT.get('n', FlickDirection.UP))
        assertEquals(">", FlickMap.DEFAULT.get('n', FlickDirection.DOWN))
        assertEquals("、", FlickMap.resolveSymbol(",", kanaMode = true))
        assertEquals("。", FlickMap.resolveSymbol(".", kanaMode = true))
    }

    @Test fun shiftSymbolFollowsUsLayout() {
        // 数字は Shift を押しても数字のまま
        assertNull(FlickMap.shiftSymbol('1'))
        assertNull(FlickMap.shiftSymbol('0'))
        // - キーは上フリックが = でも、Shift では US 配列どおり _
        assertNull(FlickMap.shiftSymbol('-'))
        assertEquals("<", FlickMap.shiftSymbol(','))
        assertNull(FlickMap.shiftSymbol('a'))
    }

    @Test fun resolveSymbolMatchesKanaAndAlphaModes() {
        assertEquals("「", FlickMap.resolveSymbol("[", kanaMode = true))
        assertEquals("[", FlickMap.resolveSymbol("[", kanaMode = false))
        assertEquals("」", FlickMap.resolveSymbol("]", kanaMode = true))
        assertEquals("]", FlickMap.resolveSymbol("]", kanaMode = false))
        assertEquals("？", FlickMap.resolveSymbol("?", kanaMode = true))
        assertEquals("!", FlickMap.resolveSymbol("!", kanaMode = false))
        assertEquals("！", FlickMap.resolveSymbol("!", kanaMode = true))
        assertEquals("〜", FlickMap.resolveSymbol("~", kanaMode = true))
        assertEquals("ー", FlickMap.resolveSymbol("-", kanaMode = true))
        // かな入力では、「/」は「・」、引用符は日本語の引用符、ほかの記号は全角（Google 日本語入力などと同じ）
        assertEquals("・", FlickMap.resolveSymbol("/", kanaMode = true))
        assertEquals("/", FlickMap.resolveSymbol("/", kanaMode = false))
        assertEquals("”", FlickMap.resolveSymbol("\"", kanaMode = true))
        assertEquals("’", FlickMap.resolveSymbol("'", kanaMode = true))
        assertEquals("＠", FlickMap.resolveSymbol("@", kanaMode = true))
        assertEquals("（", FlickMap.resolveSymbol("(", kanaMode = true))
        // 「\」は日本語の環境と同じく円記号
        assertEquals("￥", FlickMap.resolveSymbol("\\", kanaMode = true))
        assertEquals("¥", FlickMap.resolveSymbol("\\", kanaMode = false))
        assertEquals("@", FlickMap.resolveSymbol("@", kanaMode = false))
        // 自分で割り当てた語はそのまま
        assertEquals("abc", FlickMap.resolveSymbol("abc", kanaMode = true))
    }

    @Test fun defaultHasOnlyEnglishKeyboardSymbols() {
        // US 配列の記号のうち、専用のキーがある - ? 以外はすべてフリックに入っている（, . も b・n のフリック）
        val symbols = """!@#$%^&*()_=+[]{}\|;:'"<>/?`~,.""".toSet()
        val all = "1234567890-qwertyuiopasdfghjklzxcvbnm".flatMap { c ->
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
        assertEquals(FlickMap.DEFAULT.serialize(), FlickMap.load(FlickMap.US_V3_DEFAULT_TEXT).serialize())
        assertEquals(FlickMap.DEFAULT.serialize(), FlickMap.load(FlickMap.US_V4_DEFAULT_TEXT).serialize())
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
