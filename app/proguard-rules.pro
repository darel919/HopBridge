# Release R8 rules for net2share.
# Compose, WorkManager, and AndroidX ship their own consumer rules, and R8
# keeps manifest-declared components automatically. Add only targeted keeps
# here if a release build or smoke test surfaces a reflection requirement.

# Optional compile-only annotations referenced by androidx.test during
# releaseAndroidTest R8 shrinking.
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue
-dontwarn com.google.errorprone.annotations.MustBeClosed

# AndroidX Tracing is excluded from the androidTest APK classpath when present
# on the app classpath, so keep it available for AndroidJUnitRunner at runtime.
-keep class androidx.tracing.** { *; }
