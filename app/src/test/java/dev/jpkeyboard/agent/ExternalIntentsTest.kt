package dev.jpkeyboard.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalIntentsTest {

    @Test
    fun onlyPhoneEmailAndCalendarNeedConfirmation() {
        assertTrue(ExternalIntents.needsConfirmation(ExternalAction.DIAL))
        assertTrue(ExternalIntents.needsConfirmation(ExternalAction.EMAIL))
        assertTrue(ExternalIntents.needsConfirmation(ExternalAction.CALENDAR))
        for (action in listOf(
            ExternalAction.TRANSLATE,
            ExternalAction.MAP,
            ExternalAction.SEARCH,
            ExternalAction.OPEN_URL,
            ExternalAction.SHARE,
        )) {
            assertFalse(action.name, ExternalIntents.needsConfirmation(action))
        }
    }
}
