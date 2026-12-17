package com.wdtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OperatorDnsPresetTest {

    @Test
    fun operatorPresetIsAcceptedAndNotTreatedAsDoh() {
        assertEquals("operator", SettingsStore.normalizeGoDnsPreset("operator"))
        assertEquals("operator", SettingsStore.normalizeGoDnsPreset(" OPERATOR "))
        assertFalse(SettingsStore.isDohGoDnsPreset("operator"))

        val display = SettingsStore.goDnsDisplay("operator")
        assertEquals("operator", display.preset)
        assertEquals("Операторский DNS", display.title)
        assertTrue(display.servers.isEmpty())

        val fromArg = SettingsStore.goDnsDisplayFromArg("operator")
        assertEquals("operator", fromArg.preset)
        assertEquals("Операторский DNS", fromArg.title)
    }
}
