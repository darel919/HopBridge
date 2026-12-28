package com.github.darel919.net2share.hotspot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HotspotSettingsTest {
    @Test
    fun emptySettingsUseAndroidGeneratedCredentials() {
        assertEquals(
            HotspotSettingsValidation.UseAndroidCredentials,
            HotspotSettingsValidator.validate(HotspotSettings()),
        )
    }

    @Test
    fun customCredentialsRequireBothValuesAndPlatformSupport() {
        assertEquals(
            HotspotSettingsValidation.Invalid("Enter both a Wi-Fi name and password, or clear both to use Android's credentials."),
            HotspotSettingsValidator.validate(HotspotSettings(ssid = "net2share")),
        )
        assertEquals(false, HotspotCustomizationAvailability.forPlatform(0).available)
        assertEquals(false, HotspotCustomizationAvailability.forPlatform(3_500_001).available)
        assertEquals(false, HotspotCustomizationAvailability.forPlatform(3_600_000).available)
        assertEquals(true, HotspotCustomizationAvailability.forPlatform(3_600_001).available)
    }

    @Test
    fun unavailableCustomCredentialsFallBackToAndroidGeneratedCredentials() {
        val settings = HotspotSettings("net2share", "12345678")

        assertEquals(
            HotspotSettingsValidation.UseAndroidCredentials,
            HotspotSettingsValidator.validateForStart(settings, customCredentialsAvailable = false),
        )
        assertEquals(
            HotspotSettingsValidation.Custom(HotspotCredentials("net2share", "12345678")),
            HotspotSettingsValidator.validateForStart(settings, customCredentialsAvailable = true),
        )
        assertEquals(
            true,
            HotspotSettingsValidator.validateForStart(
                HotspotSettings(ssid = "net2share"),
                customCredentialsAvailable = false,
            ) is HotspotSettingsValidation.Invalid,
        )
    }

    @Test
    fun customCredentialsRespectWifiByteAndPassphraseLimits() {
        assertEquals(
            HotspotSettingsValidation.Custom(HotspotCredentials("café", "12345678")),
            HotspotSettingsValidator.validate(HotspotSettings("café", "12345678")),
        )
        assertEquals(
            HotspotSettingsValidation.Custom(HotspotCredentials("é".repeat(16), "p".repeat(63))),
            HotspotSettingsValidator.validate(HotspotSettings("é".repeat(16), "p".repeat(63))),
        )
        assertEquals(
            true,
            HotspotSettingsValidator.validate(HotspotSettings("a".repeat(33), "12345678")) is HotspotSettingsValidation.Invalid,
        )
        assertEquals(
            true,
            HotspotSettingsValidator.validate(HotspotSettings("net2share", "1234567")) is HotspotSettingsValidation.Invalid,
        )
        assertEquals(
            true,
            HotspotSettingsValidator.validate(HotspotSettings("net2share", "12345678é")) is HotspotSettingsValidation.Invalid,
        )
        assertEquals(
            true,
            HotspotSettingsValidator.validate(HotspotSettings("net2share", "p".repeat(64))) is HotspotSettingsValidation.Invalid,
        )
        assertEquals(
            true,
            HotspotSettingsValidator.validate(HotspotSettings("\uD800", "12345678")) is HotspotSettingsValidation.Invalid,
        )
    }

    @Test
    fun wifiConcurrencyOnlyBlocksWhenAStationConnectionMustBePreserved() {
        assertNull(HotspotSettingsValidator.wifiConcurrencyFailure(false, false))
        assertEquals(
            true,
            HotspotSettingsValidator.wifiConcurrencyFailure(true, false)?.contains("concurrency support") == true,
        )
        assertNull(HotspotSettingsValidator.wifiConcurrencyFailure(true, true))
    }
}
