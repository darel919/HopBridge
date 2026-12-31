package com.github.darel919.hopbridge.hotspot

import android.os.Build
import java.nio.charset.StandardCharsets

internal enum class SharingMode {
    AUTOMATIC,
    ENHANCED,
    STANDARD,
}

internal enum class UpstreamPolicy {
    VPN_REQUIRED,
    DIRECT_ALLOWED,
}

internal const val ENHANCED_SHARING_UNAVAILABLE_MESSAGE =
    "Enhanced transparent tethering is not qualified or enabled in this build yet. No hotspot was started. Choose Automatic or Standard to share with the existing proxy, or wait for a qualified enhanced release."

internal data class HotspotSettings(
    val ssid: String = "",
    val passphrase: String = "",
    val sharingMode: SharingMode = SharingMode.AUTOMATIC,
    val upstreamPolicy: UpstreamPolicy = UpstreamPolicy.VPN_REQUIRED,
) {
    val customCredentialsRequested: Boolean
        get() = ssid.isNotEmpty() || passphrase.isNotEmpty()

    override fun toString(): String = "HotspotSettings(<redacted>)"
}

internal data class HotspotCredentials(
    val ssid: String,
    val passphrase: String,
) {
    override fun toString(): String = "HotspotCredentials(<redacted>)"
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
        fun current(): HotspotCustomizationAvailability = forPlatform(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) Build.VERSION.SDK_INT_FULL else 0,
        )

        fun forPlatform(fullSdkVersion: Int): HotspotCustomizationAvailability {
            val available = fullSdkVersion >= Build.VERSION_CODES_FULL.BAKLAVA_1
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
