package com.github.darel919.hopbridge.setup

internal enum class GuestSetupLanguage(val htmlLanguage: String) {
    English("en"),
    Indonesian("id"),
}

internal enum class GuestPlatform(val id: String) {
    Android("android"),
    Apple("apple"),
    Windows("windows"),
    MacOs("macos"),
    ChromeOs("chromeos"),
    Other("other"),
}

internal data class GuestClientHints(
    val language: GuestSetupLanguage,
    val suggestedPlatform: GuestPlatform,
) {
    companion object {
        fun from(acceptLanguage: String?, userAgent: String?): GuestClientHints {
            val language = acceptLanguage
                ?.substringBefore(',')
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
                ?.let { if (it == "id" || it.startsWith("id-")) GuestSetupLanguage.Indonesian else GuestSetupLanguage.English }
                ?: GuestSetupLanguage.English
            val agent = userAgent.orEmpty().lowercase()
            val platform = when {
                "iphone" in agent || "ipad" in agent -> GuestPlatform.Apple
                "android" in agent -> GuestPlatform.Android
                "windows" in agent -> GuestPlatform.Windows
                "cros" in agent -> GuestPlatform.ChromeOs
                "macintosh" in agent && "mobile" !in agent -> GuestPlatform.MacOs
                else -> GuestPlatform.Other
            }
            return GuestClientHints(language, platform)
        }
    }
}
