# Verification and delivery

## Release setup (one-time)

1. Protect `main` and `.github/workflows/release.yml`.
2. Create an `android-release` GitHub environment limited to `main` (no required reviewers for auto-publish).
3. Add these **environment secrets**:

| Name | Contents |
|---|---|
| `ANDROID_SIGNING_KEYSTORE_BASE64` | Base64 of the long-lived release JKS keystore |
| `ANDROID_SIGNING_STORE_PASSWORD` | Keystore password |
| `ANDROID_SIGNING_KEY_ALIAS` | Release key alias |
| `ANDROID_SIGNING_KEY_PASSWORD` | Release key password |
| `UPDATE_SIGNING_PRIVATE_KEY_PEM_B64` | Base64 of the ECDSA P-256 manifest signing key (PEM) |

4. Add these **repository variables**:

| Name | Contents |
|---|---|
| `UPDATE_MANIFEST_PUBLIC_KEY_X509_B64` | Base64 of the matching EC public key (X.509 DER) |
| `ANDROID_SIGNER_CERT_SHA256` | SHA-256 fingerprint of the APK signing cert |

Never rotate either key pair without a dedicated migration plan.

## How releases work

Each push to `main` runs `.github/workflows/release.yml`:

- **Version:** `1.0.<github.run_number>` (versionCode `1000 + github.run_number`).
- **Build & checks:** JDK 17, Android SDK 36.1, release lint, unit tests, `PacScriptTest` + `scripts/verify-pac.mjs`, R8 minify/shrink, and signing verification.
- **API 31 emulator gate:** Install, launch, and (when a lower signed release exists) upgrade while preserving app data.
- **Assets:** Signed APK, `update.json`, `update.json.sig`, `SHA256SUMS`, and AGPL source archive.
- **Publish & post-check:** Verifies assets before publishing, sets `make_latest` only for higher version codes, then runs an API 31 WorkManager updater smoke test against the public latest release.

Pull requests run unsigned checks without access to `android-release` secrets.

## Nightly physical-device job

`.github/workflows/physical-device-nightly.yml` runs at `02:23 UTC` on an isolated self-hosted runner labeled `self-hosted`, `linux`, `android`, `hopbridge-owned-lab`. It stays skipped until provisioned with:

- `HOPBRIDGE_PHYSICAL_RUNNER_ENABLED=true` and `HOPBRIDGE_OWNED_LAB_ENABLED=true`
- `HOPBRIDGE_LAB_DEVICE_SERIAL`, `HOPBRIDGE_LAB_EXPECTED_MODEL`, `HOPBRIDGE_LAB_CLIENT_INTERFACE`, `HOPBRIDGE_LAB_PROBE_URL`

The runner needs no release credentials. It verifies a single approved guest relay over a real `LocalOnlyHotspot` plus 10 start/stop cycles, and uploads sanitized metrics without credentials or raw public IPs.

## Android updater behavior

- Checks GitHub Releases every 24 hours (with ETag) via WorkManager.
- Rejects drafts, prereleases, downgrades, incompatible minSdk, bad signatures/hashes, wrong signers, and untrusted redirects.
- Auto-downloads on unmetered networks when Idle or Finished; metered downloads require confirmation.
- Hands installation to Android's `PackageInstaller` only after you tap **Install now**. Never installs silently.
- Debug/PR builds have no release verification key and cannot accept updates.

## Acceptance ledger status

`Not run` means no execution evidence is recorded here for that check.

- **A01–A35 (baseline):** Not run as a full matrix in this repo. CI covers build/lint/unit tests, API 31 emulator install/upgrade, signed publishing, and the updater smoke test.
- **A36–A55 (continuation):** `scripts/verify-pac.mjs` runs in CI against the generated PAC script. On-device multi-client, 8h/24h endurance, accessibility, and corporate/managed-device checks remain unverified.

## Delivery checklist

- Attach sanitized physical-device evidence keyed to the tested commit SHA before claiming device/client support.
- Ship the matching AGPL source archive and `SHA256SUMS` with every APK release.
- Link guests to [client setup](client-setup.md) and [client rollback](client-rollback.md).

## References

- [AndroidX WorkManager](https://developer.android.com/jetpack/androidx/releases/work)
- [PackageInstaller.SessionParams](https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams)
- [PackageManager](https://developer.android.com/reference/android/content/pm/PackageManager)
- [GitHub Actions concurrency](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/control-workflow-concurrency)
- [GitHub Releases API](https://docs.github.com/en/rest/releases/releases)
