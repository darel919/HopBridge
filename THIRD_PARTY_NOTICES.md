# Third-party notices

Original net2share source is licensed under AGPL-3.0-only. Third-party app and local-build dependencies are listed below; GitHub Actions are CI tools and are not packaged in the APK.

| Component | Version | Use | License |
|---|---:|---|---|
| Gradle Wrapper JAR | 9.9.4 | Project build launcher | Apache-2.0 |
| Gradle | 9.8.1 | Build system | Apache-2.0 |
| Android Gradle Plugin | 9.4.1 | Android build and packaging | Apache-2.0 |
| Kotlin Gradle and Compose plugins | 2.5.0 | Kotlin compilation and Compose compiler | Apache-2.0 |
| Kotlin Standard Library | 2.5.0 | Kotlin runtime | Apache-2.0 |
| Jetpack Compose BOM and Material 3 | 2026.06.01; Material 3 1.4.0 | Native UI | Apache-2.0 |
| Jetpack Compose runtime, UI, foundation, and animation modules | Selected by Compose BOM 2026.06.01 | Compose runtime dependencies | Apache-2.0 |
| AndroidX Activity Compose | 1.13.0 | Activity and Compose integration | Apache-2.0 |
| AndroidX WorkManager | 2.12.0 | Periodic and constrained GitHub release checks and downloads | Apache-2.0 |
| ZXing Core | 3.5.3 | On-device Wi-Fi and local help QR generation | Apache-2.0 |
| JUnit | 4.13.2 | Local unit test framework | EPL-1.0; test scope only |
| AndroidX Test Runner | 1.7.0 | API 31 release install and upgrade instrumentation | Apache-2.0; test scope only |
| AndroidX Test Ext JUnit | 1.3.0 | Android instrumentation test integration | Apache-2.0; test scope only |
| Shizuku API (`dev.rikka.shizuku:api`) | 13.1.5 | Optional Shizuku permission/UserService client API (experimental enhanced mode) | MIT |
| Shizuku Provider (`dev.rikka.shizuku:provider`) | 13.1.5 | Shizuku binder provider for net2share (experimental enhanced mode) | MIT |

The Apache-2.0 license text is in [licenses/Apache-2.0.txt](licenses/Apache-2.0.txt). The Shizuku MIT license text is in [licenses/MIT-Shizuku-API.txt](licenses/MIT-Shizuku-API.txt). The Gradle Wrapper JAR was obtained from the Gradle 9.9.4 source tag and its SHA-256 is 621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8. The wrapper distribution URL and SHA-256 are pinned in gradle/wrapper/gradle-wrapper.properties.

The Android SDK Platform 36 is a build-time SDK and is not redistributed by this repository. Its terms are presented by the Android SDK tooling.
