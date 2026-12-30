package dev.jpkeyboard.settings

import android.content.SharedPreferences
import dev.jpkeyboard.engine.Drafter
import dev.jpkeyboard.engine.EngineConfig
import dev.jpkeyboard.keyboard.ToolbarButton
import dev.jpkeyboard.input.UserWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PrefsDefaultsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        Prefs.clearCachesForTest()
    }

    @Test fun retargetDistanceDefaultsToSeventy() {
        assertEquals(70, Prefs.DEFAULT_RETARGET_DISTANCE_DP)
    }

    @Test fun retargetDistanceDefaultStaysInTheSliderRange() {
        assertTrue(Prefs.DEFAULT_RETARGET_DISTANCE_DP in Prefs.MIN_RETARGET_DISTANCE_DP..Prefs.MAX_RETARGET_DISTANCE_DP)
        // 刻み（2dp）に乗る
        assertEquals(0, (Prefs.DEFAULT_RETARGET_DISTANCE_DP - Prefs.MIN_RETARGET_DISTANCE_DP) % 2)
    }

    @Test fun engineConfigDoesNotThrowWhenUnset() {
        val sp = FakeSharedPreferences()
        val prefs = Prefs(sp, tempFolder.newFolder("store_engine"))
        assertEquals(EngineConfig.Preset.LOOP_MATQUANT.config, prefs.engineConfig)
        // CUSTOM で drafter 未保存でも NPE にならない
        sp.edit().putString(Prefs.ENGINE_CONFIG, EngineConfig.Preset.CUSTOM.name).apply()
        assertEquals(Drafter.XSMALL, prefs.engineConfig.drafter)
    }

    @Test fun migratesLargeDataFromSharedPreferencesToFilesAndRemovesKeys() {
        val sp = FakeSharedPreferences()
        sp.edit()
            .putString(Prefs.CLIPBOARD_HISTORY, """["first","second"]""")
            .putString(Prefs.ENGLISH_LEARNED, """{"hello":3,"GitHub":2}""")
            .putString(Prefs.USER_WORDS, "にほんご　日本語\nてすと テスト")
            .putString(Prefs.SYMBOL_TAGS, """{"😀":["わらう","smile"]}""")
            .putString(Prefs.USER_KAOMOJI, "(^_^)\n(>_<)")
            .apply()

        val dir = tempFolder.newFolder("store_migrate")
        val prefs = Prefs(sp, dir)

        assertEquals(listOf("first", "second"), prefs.clipboardHistory)
        assertEquals(mapOf("hello" to 3, "GitHub" to 2), prefs.englishLearned)
        assertEquals(listOf(UserWord("にほんご", "日本語"), UserWord("てすと", "テスト")), prefs.userWords)
        assertEquals(mapOf("😀" to listOf("わらう", "smile")), prefs.symbolTags)
        assertEquals(listOf("(^_^)", "(>_<)"), prefs.userKaomoji)

        // 移行完了後に SharedPreferences から該当キーが削除されていること
        assertFalse(sp.contains(Prefs.CLIPBOARD_HISTORY))
        assertFalse(sp.contains(Prefs.ENGLISH_LEARNED))
        assertFalse(sp.contains(Prefs.USER_WORDS))
        assertFalse(sp.contains(Prefs.SYMBOL_TAGS))
        assertFalse(sp.contains(Prefs.USER_KAOMOJI))

        // 個別ファイルに書き出されていること
        assertTrue(File(dir, "clipboard_history.json").isFile)
        assertTrue(File(dir, "english_learned.json").isFile)
        assertTrue(File(dir, "user_words.txt").isFile)
        assertTrue(File(dir, "symbol_tags.json").isFile)
        assertTrue(File(dir, "user_kaomoji.txt").isFile)

        // プロセス内キャッシュをクリアしてもファイルから復元できること
        Prefs.clearCachesForTest()
        val reloaded = Prefs(sp, dir)
        assertEquals(listOf("first", "second"), reloaded.clipboardHistory)
        assertEquals(mapOf("hello" to 3, "GitHub" to 2), reloaded.englishLearned)
        assertEquals(listOf(UserWord("にほんご", "日本語"), UserWord("てすと", "テスト")), reloaded.userWords)
        assertEquals(mapOf("😀" to listOf("わらう", "smile")), reloaded.symbolTags)
        assertEquals(listOf("(^_^)", "(>_<)"), reloaded.userKaomoji)
    }

    @Test fun clipboardAddNoOpAndBatchRemove() {
        val sp = FakeSharedPreferences()
        val dir = tempFolder.newFolder("store_clip")
        val prefs = Prefs(sp, dir)

        prefs.addClipboardHistory("a")
        prefs.addClipboardHistory("b")
        prefs.addClipboardHistory("c")
        val before = prefs.clipboardHistory
        assertEquals(listOf("c", "b", "a"), before)
        // 先頭と同じ文字列は即リターン（同じキャッシュ参照のまま）
        prefs.addClipboardHistory("c")
        assertSame(before, prefs.clipboardHistory)

        // バッチ削除 API
        prefs.removeClipboardHistory(listOf("a", "c"))
        assertEquals(listOf("b"), prefs.clipboardHistory)
        prefs.flush()

        Prefs.clearCachesForTest()
        assertEquals(listOf("b"), Prefs(sp, dir).clipboardHistory)
    }

    @Test fun userWordsVersionAndCaching() {
        val sp = FakeSharedPreferences()
        val dir = tempFolder.newFolder("store_words")
        val prefs = Prefs(sp, dir)
        val v0 = prefs.userWordsVersion
        prefs.userWords = listOf(UserWord("あい", "愛"))
        val v1 = prefs.userWordsVersion
        assertTrue(v1 > v0)
        val cachedRef = prefs.userWords
        assertSame(cachedRef, prefs.userWords)
        // 同じ内容の設定ではバージョンが増えない
        prefs.userWords = listOf(UserWord("あい", "愛"))
        assertEquals(v1, prefs.userWordsVersion)
        prefs.flush()
    }

    @Test fun resetSettingsPreservesAllTenProtectedItems() {
        val sp = FakeSharedPreferences()
        val dir = tempFolder.newFolder("store_reset")
        // 5 項目は旧 SP に未移行のまま、残り 5 項目も SP に保存した状態で resetSettings() を呼ぶ
        sp.edit()
            .putInt(Prefs.KEY_HEIGHT, 64)
            .putString(Prefs.USER_WORDS, "てすと テスト")
            .putString(Prefs.SYMBOL_TAGS, """{"★":["ほし"]}""")
            .putString(Prefs.USER_KAOMOJI, "(・ω・)")
            .putString(Prefs.CLIPBOARD_HISTORY, """["clip1"]""")
            .putString(Prefs.ENGLISH_LEARNED, """{"kotlin":5}""")
            .putString(Prefs.RECENT_SYMBOLS, "😀\n🎉")
            .putString(Prefs.ENGLISH_USER_WORDS, "Antigravity")
            .putString(Prefs.USER_THEME_PRESETS, """[{"name":"custom"}]""")
            .putString(Prefs.GMAIL_ADDRESS, "user@example.com")
            .putString(Prefs.GMAIL_PASSWORD, "sealed-token")
            .apply()

        val prefs = Prefs(sp, dir)
        prefs.resetSettings()
        prefs.flush()

        // 一般設定は初期値に戻る
        assertEquals(52, prefs.keyHeightDp)
        // 保護対象の 10 項目はすべて残る
        assertEquals(listOf(UserWord("てすと", "テスト")), prefs.userWords)
        assertEquals(mapOf("★" to listOf("ほし")), prefs.symbolTags)
        assertEquals(listOf("(・ω・)"), prefs.userKaomoji)
        assertEquals(listOf("clip1"), prefs.clipboardHistory)
        assertEquals(mapOf("kotlin" to 5), prefs.englishLearned)
        assertEquals(listOf("😀", "🎉"), prefs.recentSymbols)
        assertEquals(listOf("Antigravity"), prefs.englishUserWords)
        assertEquals(1, prefs.userThemePresets.size)
        assertEquals("user@example.com", prefs.gmailAddress)
        assertEquals("sealed-token", sp.getString(Prefs.GMAIL_PASSWORD, null))
    }

    @Test fun cachesEnglishUserWordsKeyMapAndToolbarButtons() {
        val sp = FakeSharedPreferences()
        val prefs = Prefs(sp, tempFolder.newFolder("store_cache"))

        prefs.englishUserWords = listOf("Kotlin", "Android")
        assertSame(prefs.englishUserWords, prefs.englishUserWords)

        prefs.keyMap = mapOf('a' to 'b', 'b' to 'a')
        assertSame(prefs.keyMap, prefs.keyMap)

        sp.edit()
            .putBoolean(Prefs.TOOLBAR_UNDO_ADDED, true)
            .putBoolean(Prefs.TOOLBAR_CUT_REMOVED, true)
            .apply()
        prefs.toolbarButtons = listOf(ToolbarButton.SYMBOLS, ToolbarButton.UNDO)
        assertSame(prefs.toolbarButtons, prefs.toolbarButtons)
    }

    private class FakeSharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String, defValue: String?): String? = (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }

            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
                pending[key] = values?.toSet()
                removals.remove(key)
                return this
            }

            override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }

            override fun putLong(key: String, value: Long): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }

            override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }

            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                pending[key] = value
                removals.remove(key)
                return this
            }

            override fun remove(key: String): SharedPreferences.Editor {
                pending.remove(key)
                removals.add(key)
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                pending.clear()
                removals.clear()
                return this
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                for (k in removals) data.remove(k)
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }
}
