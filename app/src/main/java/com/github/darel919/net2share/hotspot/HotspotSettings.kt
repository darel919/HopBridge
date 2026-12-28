package com.github.darel919.net2share.hotspot

import android.os.Build
import android.os.ext.SdkExtensions
import java.nio.charset.StandardCharsets

internal data class HotspotSettings(
    val ssid: String = "",
    val passphrase: String = "",
) {
    val customCredentialsRequested: Boolean
        get() = ssid.isNotEmpty() || passphrase.isNotEmpty()

    override fun toString(): String = "HotspotSettings(ssid=$ssid, passphrase=<redacted>)"
}

internal data class HotspotCredentials(
    val ssid: String,
    val passphrase: String,
) {
    override fun toString(): String = "HotspotCredentials(ssid=$ssid, passphrase=<redacted>)"
}

internal sealed interface HotspotSettingsValidation {
    data object UseAndroidCredentials : HotspotSettingsValidation
    data class Custom(val credentials: HotspotCredentials) : HotspotSettingsValidation
    data class Invalid(val message: String) : HotspotSettingsValidation
}

internal data class HotspotCustomizationAvailability(
    val available: Boolean,
    val explanation: String,
) {
    companion object {
        private const val CUSTOM_CREDENTIALS_EXTENSION = 1

        fun current(): HotspotCustomizationAvailability = forPlatform(
            Build.VERSION.SDK_INT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                SdkExtensions.getExtensionVersion(Build.VERSION_CODES.BAKLAVA)
            } else {
                0
            },
        )

        fun forPlatform(apiLevel: Int, baklavaExtension: Int): HotspotCustomizationAvailability {
            val available = apiLevel >= Build.VERSION_CODES.BAKLAVA && baklavaExtension >= CUSTOM_CREDENTIALS_EXTENSION
            return HotspotCustomizationAvailability(
                available = available,
                explanation = if (available) {
                    ""
                } else {
                    "Custom Wi-Fi name and password are unavailable on this device. Android will create a protected network and provide its connection details."
                },
            )
        }
    }
}

internal object HotspotSettingsValidator {
    fun validate(settings: HotspotSettings): HotspotSettingsValidation {
        if (!settings.customCredentialsRequested) return HotspotSettingsValidation.UseAndroidCredentials
        if (settings.ssid.isEmpty() || settings.passphrase.isEmpty()) {
            return HotspotSettingsValidation.Invalid("Enter both a Wi-Fi name and password, or clear both to use Android's credentials.")
        }
        if (hasMalformedUtf16(settings.ssid)) {
            return HotspotSettingsValidation.Invalid("The Wi-Fi name contains invalid Unicode text.")
        }
        val ssidBytes = settings.ssid.toByteArray(StandardCharsets.UTF_8)
        if (ssidBytes.isEmpty() || ssidBytes.size > MAX_SSID_BYTES || settings.ssid.any { Character.isISOControl(it) }) {
            return HotspotSettingsValidation.Invalid("The Wi-Fi name must use 1 to 32 UTF-8 bytes and contain no control characters.")
        }
        if (settings.passphrase.length !in MIN_PASSPHRASE_BYTES..MAX_PASSPHRASE_BYTES ||
            settings.passphrase.any { it.code !in MIN_PRINTABLE_ASCII..MAX_PRINTABLE_ASCII }
        ) {
            return HotspotSettingsValidation.Invalid("The Wi-Fi password must use 8 to 63 printable ASCII characters.")
        }
        return HotspotSettingsValidation.Custom(HotspotCredentials(settings.ssid, settings.passphrase))
    }

    fun validateForStart(
        settings: HotspotSettings,
        customCredentialsAvailable: Boolean,
    ): HotspotSettingsValidation = when (val validation = validate(settings)) {
        is HotspotSettingsValidation.Custom ->
            if (customCredentialsAvailable) validation else HotspotSettingsValidation.UseAndroidCredentials
        else -> validation
    }

    private fun hasMalformedUtf16(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val current = value[index]
            if (Character.isHighSurrogate(current)) {
                if (index + 1 >= value.length || !Character.isLowSurrogate(value[index + 1])) return true
                index += 2
            } else {
                if (Character.isLowSurrogate(current)) return true
                index += 1
            }
        }
        return false
    }

    fun wifiConcurrencyFailure(hasWifiAssociation: Boolean, staApConcurrencySupported: Boolean): String? =
        if (hasWifiAssociation && !staApConcurrencySupported) {
            "This device does not report Wi-Fi and hotspot concurrency support. The existing Wi-Fi connection was left untouched."
        } else {
            null
        }

    private const val MAX_SSID_BYTES = 32
    private const val MIN_PASSPHRASE_BYTES = 8
    private const val MAX_PASSPHRASE_BYTES = 63
    private const val MIN_PRINTABLE_ASCII = 0x20
    private const val MAX_PRINTABLE_ASCII = 0x7e
}
