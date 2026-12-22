package com.example.boostx

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyPrefsTest {
    @Test
    fun filesWrittenBy10AreRecognised() {
        assertTrue(LegacyPrefs.isFrom10(setOf("boost_value", "volume_value", "gradual_boost", "boot_start")))
    }

    @Test
    fun newerAndEmptyFilesAreLeftAlone() {
        assertFalse(LegacyPrefs.isFrom10(emptySet()))
        assertFalse(LegacyPrefs.isFrom10(setOf("boost_value", "boot_start")))
        assertFalse(LegacyPrefs.isFrom10(setOf("boost_value", "volume_value", "last_active_boost")))
        assertFalse(LegacyPrefs.isFrom10(setOf("boost_value", "volume_value", "battery_prompt_shown")))
    }
}
