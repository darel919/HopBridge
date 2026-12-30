<img src="assets/icon.svg" width="64" height="64" alt="">

# net2share

net2share is an original Android app licensed under AGPL-3.0-only. It starts a protected Android LocalOnlyHotspot or a Wi-Fi Direct group-owner fallback and lets guests set up an HTTP proxy through Proxy Auto-Configuration (PAC) or manual settings. No separate proxy password is used. Guest approval is off by default; the owner can require approval in Settings before a session, with one guest network address allowed at a time. HTTPS CONNECT is the default; the owner can optionally enable limited public HTTP forwarding. Tailscale remains external to net2share.

## Build

Use JDK 17 and Android SDK Platform 36.1. The project pins Gradle, Android Gradle Plugin, Kotlin, and AndroidX versions in the wrapper and version catalog. The first build downloads those artifacts from their configured upstream repositories.

Run <code>./gradlew assembleDebug</code> to build the debug APK. Run <code>./gradlew installDebug</code> to install it on a connected Android 12 or newer device.

The app requests precise and approximate location together because Android requires precise location permission for LocalOnlyHotspot on the target API level. Android Location Services must also be enabled. The app does not read or store location data.

## Quick Settings tile

After installing net2share, open Android's Quick Settings tile editor and add **net2share**. Tap it while sharing is off to open the app's normal permission, consent, and update checks; tap again while starting, sharing, or paused to stop the session. Adding or displaying the tile does not start sharing.

## Sharing boundary

Join the protected hotspot, scan the setup QR code, and copy the PAC URL into the device’s automatic proxy settings. The offline setup page also shows manual host and port settings for clients that cannot use PAC. Leave proxy authentication off and clear old saved proxy credentials. PAC and client setup behavior still need device testing. net2share supports CONNECT to public HTTPS destinations on port 443 and does not inspect TLS. It does not support UDP, QUIC, raw IP forwarding, SOCKS, WPAD, or apps that ignore proxy settings. The app monitors the current Android network and pauses when it detects a change; it cannot prove or enforce a particular VPN exit.

The proxy is fail-closed if Android does not expose exactly one distinct local hotspot address. It accepts well-formed requests only from the verified guest interface and subnet and opens destinations through the selected Android network after destination checks. With **Require guest approval** off, any guest address on that protected network can use the proxy within the session limits. When approval is on, no outbound connection opens until the owner approves one pending guest address. That address is not a verified device or MAC identity. The proxy never creates a direct internet route. An optional owner setting can enable plain HTTP forwarding for bodyless GET and HEAD requests to public port 80 destinations; it is off by default and HTTP content is not encrypted. HTTPS CONNECT on port 443 remains available. An optional operator-controlled HTTPS probe can observe one source address and gate proxy traffic on a fresh response; it does not enforce a VPN exit or prevent changes between checks. Stop sharing from the app or ongoing notification. Client proxy settings can persist after disconnect; use the [client setup guide](docs/client-setup.md) and [rollback guide](docs/client-rollback.md).

Physical Android devices, client platforms, VPN exit behavior, and throughput still need validation. Android firmware must expose an unambiguous local hotspot interface through `NetworkInterface` before the proxy can start. See the [milestone-zero report](docs/milestone-zero-report.md) and [implementation handoff](docs/implementation-handoff.md).

## License and source

Original project files are licensed under AGPL-3.0-only. The complete license is in [LICENSE](LICENSE); third-party notices are in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). The repository source is at [github.com/darel919/net2share](https://github.com/darel919/net2share).

## Updates and releases

The app checks the latest stable GitHub Release with WorkManager, verifies a signed manifest and APK signer, and hands installation to Android only after the owner chooses Install now. Sharing can start while GitHub is unavailable, and updates wait until the hotspot session is Idle or Finished before installation.

Release builds require a stable Android keystore and an independent ECDSA manifest signing key configured in the protected `android-release` GitHub Actions environment. No signing keys or release APK are stored in this repository. The release workflow is implemented but has not run against the canonical GitHub repository; the updater is not provisioned until its public verification key and signer fingerprint are configured. See the [release and evidence report](docs/verification-and-delivery.md).
