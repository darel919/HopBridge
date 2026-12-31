# Release R8 rules for net2share.
# Compose, WorkManager, and AndroidX ship their own consumer rules, and R8
# keeps manifest-declared components automatically. Add only targeted keeps
# here if a release build or smoke test surfaces a reflection requirement.

# Keep class/member names unobfuscated while still shrinking unused code and
# resources. This keeps stack traces readable and keeps release instrumentation
# tests compatible when updater-smoke runs them against the previous release.
-dontobfuscate

# Optional compile-only annotations referenced by androidx.test during
# releaseAndroidTest R8 shrinking.
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue
-dontwarn com.google.errorprone.annotations.MustBeClosed

# Classes excluded from the androidTest APK classpath when present on the app
# classpath, kept so AndroidJUnitRunner can resolve them at runtime.
-keep class androidx.tracing.** { *; }
-keep class kotlin.Lazy { *; }
-keep class kotlin.LazyKt { *; }
-keep class kotlin.LazyKt__LazyJVMKt { *; }
-keep class kotlin.LazyThreadSafetyMode { *; }
-keep class kotlin.jvm.functions.** { *; }

# Keep app classes called directly by instrumentation tests (including
# updater-smoke running against the previous release).
-keep class com.github.darel919.net2share.update.** { *; }
-keep class com.github.darel919.net2share.hotspot.HotspotSnapshot** { *; }
-keep class com.github.darel919.net2share.enhanced.PrivilegedTetherService { *; }
-keep class com.github.darel919.net2share.enhanced.IShizukuTetherService { *; }
-keep class com.github.darel919.net2share.enhanced.IShizukuTetherService$* { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
