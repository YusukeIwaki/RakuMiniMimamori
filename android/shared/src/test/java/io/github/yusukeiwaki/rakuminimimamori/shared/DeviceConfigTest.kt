package io.github.yusukeiwaki.rakuminimimamori.shared

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class DeviceConfigTest {
    @Test fun legacyConfigKeepsSupportedSettingsWithoutPrivacyOverrides() {
        val previous = JSONObject("""
            {"version":3,"autoAnswerEnabled":true,"autoAnswerSeconds":0,
             "showLocationIndicator":false,"maintenanceMinutes":20,
             "parents":[{"id":"parent","name":"Parent","callOrder":2}]}
        """.trimIndent())

        val current = DeviceConfig.fromJson(previous).toJson()

        assertEquals(3, current.getInt("version"))
        assertFalse(current.has("showLocationIndicator"))
        assertFalse(current.has("ringerMode"))
        assertFalse(current.has("maintenanceMinutes"))
        assertFalse(current.has("parents"))
        assertFalse(current.has("autoAnswerEnabled"))
        assertFalse(current.has("autoAnswerSeconds"))
    }

    @Test fun ringerModeAcceptsOnlySupportedValues() {
        for (mode in RingerMode.entries) {
            val json = DeviceConfig(ringerMode = mode).toJson()
            assertEquals(mode.wireValue, json.getString("ringerMode"))
            assertEquals(mode, DeviceConfig.fromJson(json).ringerMode)
        }
        assertEquals(null, DeviceConfig.fromJson(JSONObject().put("ringerMode", "maximum")).ringerMode)
    }

    @Test fun schoolLockDistinguishesExplicitUnlockFromLegacyConfig() {
        assertEquals(null, DeviceConfig.fromJson(JSONObject()).schoolLocked)
        assertEquals(null, DeviceConfig.fromJson(JSONObject().put("schoolLocked", "false")).schoolLocked)
        for (locked in listOf(false, true)) {
            val config = DeviceConfig(schoolLocked = locked)
            assertEquals(config, DeviceConfig.fromJson(config.toJson()))
        }
    }
}
