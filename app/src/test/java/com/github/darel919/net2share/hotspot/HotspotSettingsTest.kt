package com.github.darel919.net2share.hotspot

import com.github.darel919.net2share.proxy.ProxyDiagnosticSnapshot
import com.github.darel919.net2share.setup.SetupApprovalState
import com.github.darel919.net2share.setup.SetupObservationSnapshot
import com.github.darel919.net2share.setup.SetupServiceStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class HotspotSettingsTest {
    @Test
    fun credentialStringRepresentationsDoNotExposeWifiDetails() {
        val settings = HotspotSettings("private-network", "private-password")

        assertFalse(settings.toString().contains("private-network"))
        assertFalse(settings.toString().contains("private-password"))
        assertFalse(HotspotCredentials("private-network", "private-password").toString().contains("private-network"))
        assertFalse(HotspotCredentials("private-network", "private-password").toString().contains("private-password"))
    }

    @Test
    fun sessionStringRepresentationsDoNotExposeSessionCredentials() {
        val setup = SetupServiceStatus(
            generation = 1L,
            setupUrl = null,
            pacUrl = null,
            pacEnabled = false,
            setupListenerReady = false,
            proxyListenerReady = false,
            proxyTrafficReady = false,
            approvalState = SetupApprovalState.AwaitingRequest,
            unavailableReason = null,
            observations = SetupObservationSnapshot.empty(1L),
        )
        val active = HotspotSnapshot.Active(
            sessionId = 1L,
            ssid = "private-network",
            passphrase = "private-password",
            customCredentialsConfirmed = true,
            proxyHost = "127.0.0.1",
            proxyPort = 8080,
            proxyPassword = "proxy-password",
            helpUrl = "",
            byteLimit = null,
            proxyReady = false,
            verificationEnabled = false,
            externalObservation = null,
            approvalPending = false,
            approvalAgeMillis = null,
            peerApproved = false,
            activeStreams = 0,
            bytesToInternet = 0L,
            bytesFromInternet = 0L,
            downloadBytesPerSecond = 0.0,
            uploadBytesPerSecond = 0.0,
            elapsedMillis = 0L,
            uplinkLabel = "",
            metered = false,
            upstreamCostUnknown = false,
            diagnostics = ProxyDiagnosticSnapshot(emptyMap(), emptyList()),
            setup = setup,
        )
        val paused = HotspotSnapshot.Paused(
            sessionId = 1L,
            ssid = "private-network",
            passphrase = "private-password",
            customCredentialsConfirmed = true,
            proxyHost = "127.0.0.1",
            proxyPort = 8080,
            helpUrl = "",
            reason = "",
            uplinkLabel = "",
            metered = false,
            upstreamCostUnknown = false,
            bytesToInternet = 0L,
            bytesFromInternet = 0L,
            byteLimit = null,
            proxyReady = false,
            verificationEnabled = false,
            externalObservation = null,
            limitReached = false,
            elapsedMillis = 0L,
            diagnostics = ProxyDiagnosticSnapshot(emptyMap(), emptyList()),
            setup = setup,
        )

        listOf(active.toString(), paused.toString(), LocalHotspotEvent.Ready("private-network", "private-password").toString())
            .forEach { representation ->
                assertFalse(representation.contains("private-network"))
                assertFalse(representation.contains("private-password"))
                assertFalse(representation.contains("proxy-password"))
            }
    }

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
