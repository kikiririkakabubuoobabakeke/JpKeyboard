package dev.jpkeyboard.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefsDefaultsTest {

    @Test fun retargetDistanceDefaultsToSeventy() {
        assertEquals(70, Prefs.DEFAULT_RETARGET_DISTANCE_DP)
    }

    @Test fun retargetDistanceDefaultStaysInTheSliderRange() {
        assertTrue(Prefs.DEFAULT_RETARGET_DISTANCE_DP in Prefs.MIN_RETARGET_DISTANCE_DP..Prefs.MAX_RETARGET_DISTANCE_DP)
        // 刻み（2dp）に乗る
        assertEquals(0, (Prefs.DEFAULT_RETARGET_DISTANCE_DP - Prefs.MIN_RETARGET_DISTANCE_DP) % 2)
    }
}
