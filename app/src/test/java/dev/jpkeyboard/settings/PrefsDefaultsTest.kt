package dev.jpkeyboard.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class PrefsDefaultsTest {

    @Test fun retargetDistanceDefaultsToTwoAndAHalfFlicks() {
        // 設定できるようにする前の動き（フリックの距離の2.5倍）と同じ
        assertEquals(60, Prefs.defaultRetargetDistanceDp(24))
        assertEquals(30, Prefs.defaultRetargetDistanceDp(12))
        assertEquals(65, Prefs.defaultRetargetDistanceDp(26))
    }

    @Test fun retargetDistanceDefaultStaysInTheSliderRange() {
        assertEquals(150, Prefs.defaultRetargetDistanceDp(60))
        assertEquals(Prefs.MAX_RETARGET_DISTANCE_DP, Prefs.defaultRetargetDistanceDp(80))
        assertEquals(Prefs.MIN_RETARGET_DISTANCE_DP, Prefs.defaultRetargetDistanceDp(4))
    }
}
