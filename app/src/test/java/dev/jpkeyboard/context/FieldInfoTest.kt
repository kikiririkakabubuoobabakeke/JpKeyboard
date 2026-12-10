package dev.jpkeyboard.context

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FieldInfoTest {

    @Test fun incognitoFieldConvertsButDoesNotLearn() {
        val f = FieldInfo("com.android.chrome", 1, FieldKind.TEXT, noLearning = true)
        assertTrue(f.isSecret)
    }

    @Test fun noSuggestionsFieldIsNormal() {
        val f = FieldInfo("com.google.android.googlequicksearchbox", 1, FieldKind.TEXT, noLearning = false, noSuggestions = true)
        assertFalse(f.isSecret)
    }

    @Test fun passwordFieldLearnsNothing() {
        val f = FieldInfo("x", 1, FieldKind.PASSWORD, noLearning = false)
        assertTrue(f.isSecret)
    }
}
