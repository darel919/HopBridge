<img src="assets/icon.svg" width="64" height="64" alt="">

# net2share

Share your Android device's internet over a local Wi-Fi network and explicit HTTP proxy — no root, no guest app, no proxy password.

net2share starts an Android **LocalOnlyHotspot** (with **Wi-Fi Direct** fallback when Wi-Fi and hotspot cannot run together) and serves a local setup page with a QR code, PAC URL, and manual proxy settings.

## What's included

- **Stable Wi-Fi Direct credentials:** Generated once per installation and stored encrypted so clients can remember the network.
- **Setup QR & PAC URL:** Guests join the Wi-Fi, scan the QR or open the setup page, and configure **Automatic** proxy (PAC) or **Manual** host/port.
- **Guest approval (optional):** Off by default. Enable **Require guest approval** in Settings to approve one guest IP per session before traffic flows.
- **Traffic history tree:** Expandable per-device usage across **Session**, **Week**, **Month**, and **All time**, stored locally in SQLite with optional device nicknames.
- **Live notification & tiles:** Shows total moved plus upload/download rates in both the app and ongoing notification.
- **Quick Settings tile:** Add **net2share** in Android's Quick Settings editor to open startup checks or stop an active session.

## Proxy limits

| Supported | Not supported |
|---|---|
| TCP `CONNECT` to public ports `443`, `5060`, `8080` (no TLS inspection) | UDP, QUIC, raw IP forwarding |
| Optional unencrypted `GET`/`HEAD` on port `80` (off by default) | WPAD |
| Optional SOCKS5 proxy with TCP `CONNECT` and UDP ASSOCIATE (off by default) | |
| Local setup page & PAC script over the guest Wi-Fi | Apps that ignore Wi-Fi proxy settings |

- Leave **Authentication** off on clients and clear any saved proxy username/password.
- net2share monitors Android's active network and pauses on route changes. It cannot prove or enforce a specific VPN exit node.
- See [client setup](docs/client-setup.md) and [client rollback](docs/client-rollback.md) for guest instructions.

## Build

Requires **JDK 17** and **Android SDK Platform 36.1**.

```bash
./gradlew assembleDebug
./gradlew installDebug
```

Android requires precise location permission and enabled **Location Services** to start a LocalOnlyHotspot or Wi-Fi Direct group. net2share does not read or store location data.

## Updates & releases

- Stable releases are built and signed by GitHub Actions (`.github/workflows/release.yml`) with R8 code and resource shrinking enabled.
- The app checks GitHub Releases daily via WorkManager, verifies the signed manifest and APK signer certificate, and installs only after you tap **Install now** while sharing is idle or finished.
- See [verification and delivery](docs/verification-and-delivery.md) for release provisioning and test status.

## License

Licensed under **AGPL-3.0-only**. See [LICENSE](LICENSE) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
Source: [github.com/darel919/net2share](https://github.com/darel919/net2share).
