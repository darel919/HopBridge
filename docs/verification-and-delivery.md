# Verification and delivery

## Current status

The Android updater and GitHub release workflow are implemented in this checkout. The guest setup page, host setup panels, and generated-PAC Node verifier are source changes only; they have not been built or run. There is no configured release keystore, manifest signing key, public verification key, pinned signer fingerprint, signed APK, GitHub Actions result, or published release. No hardware or client result is claimed.

The workflow writes to GitHub Releases only after the matching pushed SHA passes its release checks. The release-build job is restricted to pushes on the canonical repository and uses the `android-release` environment. Pull requests run unsigned verification without that environment. The publishing job alone receives `contents: write`.

The app keeps target SDK 31 for its baseline support and distributes signed APKs through GitHub Releases, outside Google Play. `ExpiredTargetSdkVersion` remains visible as a lint warning; other lint errors still fail the build.

## One-time GitHub provisioning

Protect `main` and changes to `.github/workflows/release.yml`. Add the `android-release` environment, limit it to the `main` branch, and leave required reviewers empty so a passing push can publish automatically. Put signing secrets in this environment. The two public verification values are repository or environment variables; they are not private material.

Configure these environment secrets:

| Name | Contents |
|---|---|
| `ANDROID_SIGNING_KEYSTORE_BASE64` | Single-line base64 of the long-lived Android JKS release keystore |
| `ANDROID_SIGNING_STORE_PASSWORD` | Keystore password |
| `ANDROID_SIGNING_KEY_ALIAS` | Stable release key alias |
| `ANDROID_SIGNING_KEY_PASSWORD` | Release key password |
| `UPDATE_SIGNING_PRIVATE_KEY_PEM_B64` | Base64 of the independent ECDSA P-256 manifest signing key in PEM form |

Configure these public repository variables:

| Name | Contents |
|---|---|
| `UPDATE_MANIFEST_PUBLIC_KEY_X509_B64` | Base64 of the matching EC public key in X.509 DER form |
| `ANDROID_SIGNER_CERT_SHA256` | SHA-256 fingerprint of the stable Android APK signing certificate; colons are optional |

Generate both key pairs once in a trusted environment and keep protected backups. Do not generate replacement keys when Actions secrets are absent, and do not rotate either identity without a separately designed migration. The workflow verifies that the manifest private key matches its public variable and that the APK certificate matches its pinned fingerprint. The source tree contains no key or credential.

## Release workflow

Every push to canonical `main` builds one universal APK for the pushed commit, even when only documentation changed. The version is `1.0.<github.run_number>` and the version code is `1000 + github.run_number`; the offset is above the current source default version code. `run_attempt` is not part of versioning, so reruns reuse the tag and version.

The release-build job validates the Gradle wrapper, installs JDK 17, Android SDK platform 36.1, and build-tools 37.0.0, then runs release lint and unit tests before checking signing provisioning. `PacScriptTest` writes a fixture from the production `PacScript.render` output and Node executes it with `scripts/verify-pac.mjs`. After provisioning succeeds, the job assembles and signs the release APK and instrumentation APK, checks package/SDK/version metadata and the certificate fingerprint, then smoke-tests install and launch on an API 31 emulator. The pull-request job runs the same PAC behavior check against a debug test fixture. If a lower signed stable release exists, the API 31 check installs it, seeds an app preference, upgrades without clearing app data, and checks the preference and app launch. Before upload, the release-build job validates the candidate APK, signed manifest, source archive, and checksums locally. Only the tested APK bytes are placed in release assets. The first release skips only the upgrade leg.

The build job creates a signed `update.json`, `update.json.sig`, `SHA256SUMS`, and an AGPL source archive from the event SHA. The publishing job creates or reuses a private draft titled `net2share v<versionName>`, adds generated release notes and the CI run link, uploads these five assets, downloads them back, and validates names, sizes, signatures and checksums before publication. Published assets and tags are never replaced or moved. A retry can repair an incomplete draft. An already published release succeeds only after its tag, signed manifest and assets validate. After publication, a separate API 31 emulator job installs the previous signed release and runs the Android WorkManager updater against the public latest-release endpoint, then checks the downloaded APK version and verification result. This public-endpoint check is postpublication and cannot prevent publication of the release it checks; the prepublication API 31 install/upgrade and signed-asset validation remain the candidate release gates. The first release has no lower version for this updater smoke test.

Before publication the job reads the signed version code from the current latest release. It sets `make_latest` true only for a higher version code. A late older run publishes with `make_latest` false and verifies that the public latest endpoint still points to the higher release. Workflow concurrency uses GitHub's 100-pending-run queue. Each workflow summary reports failed job outcomes and the run link. If GitHub cancels a run after the queue fills, rerun that canceled workflow run; it retains its run number and version tag.

`physical-device-nightly.yml` runs at 02:23 UTC each night and can be dispatched on a reviewed commit. It requires both `NET2SHARE_PHYSICAL_RUNNER_ENABLED=true` and `NET2SHARE_OWNED_LAB_ENABLED=true`, plus explicit values for `NET2SHARE_LAB_DEVICE_SERIAL`, `NET2SHARE_LAB_EXPECTED_MODEL`, `NET2SHARE_LAB_CLIENT_INTERFACE`, and `NET2SHARE_LAB_PROBE_URL`. The physical job accepts only a self-hosted runner labeled `self-hosted`, `linux`, `android`, and `net2share-owned-lab`. If the gate is not provisioned, a hosted job records that physical acceptance did not run; it does not claim a pass.

The owned runner must be an isolated Android test workstation with JDK 17, Android SDK platform 36.1, build-tools 37.0.0, `adb`, Python 3, NetworkManager's `nmcli`, `iproute2`, one attached tablet, and one dedicated Wi-Fi client interface. It must have no release credentials. Configure the exact model string reported by `adb shell getprop ro.product.model`; the workflow verifies the model and records the observed API level, Android release, and firmware build fingerprint. Keep one stable debug-signing identity on the runner so `adb install -r` can update its own test build. Before installation, the workflow refuses an inaccessible existing app install or an active sharing/install operation. It never uninstalls the app or clears its data. Provision precise location permission, enabled Location Services, and net2share notifications on the tablet before the run. The test checks these prerequisites and does not grant permissions, enable settings, use cellular data, or change tablet networking. The client interface must be disconnected at start. Its lab runner account must be able to create and remove a uniquely named temporary NetworkManager Wi-Fi profile. The runner joins only the hotspot created for that run, verifies that the proxy route uses that interface, then removes the profile.

`NET2SHARE_LAB_PROBE_URL` must be an operator-controlled HTTPS endpoint on port 443. For each request it must return uncached JSON containing `requestId`, `sourceAddress`, `addressFamily`, and `timestampMillis`; `requestId` must echo the fresh `net2share_request_id` query parameter. The instrumentation starts the actual app service with this endpoint and guest approval enabled, then waits for a successful tablet-side observation. The Linux client joins the actual LocalOnlyHotspot and sends an unauthenticated CONNECT. That request must wait for owner approval without opening an outbound connection; the instrumentation approves the pending guest address. The client then makes a certificate-validated HTTPS request through the proxy without proxy credentials and checks the fresh ID, public source-address format, address family, and timestamp. The test checks actual relayed byte counters, stops the session, and runs ten additional physical hotspot start/stop cycles. A sanitized Actions artifact records the commit SHA, tablet model/build identity, request families, relay byte counts, and cycle durations. It contains no Wi-Fi or proxy credentials and no raw observed public address.

The harness records the ten-cycle start/stop portion of A02 when it has run on a provisioned tablet. It does not measure every A02 condition, such as stale approvals and leaked listeners, so A02 remains incomplete. Its controlled client request proves one real uncredentialed relay path after owner approval, but it is not a full A04 pass because it does not transfer and hash the specified 100 MiB file. It does not claim the following baseline cases: A01 denied-permission behavior; A03 rejection of a second unapproved guest address when approval mode is enabled; A04 certificate comparison and 100 MiB transfer; A06 30-minute screen-off transfer; A07 separate VPN-loss and exit-deselection observations; A08 complete IPv4/IPv6 matrix; A09 invalid/private destination suite; A10 saturation; A11 stop-during-transfer timing; A12 reboot recovery; A14 Windows rollback; A15 Windows join; A17 shared-hotspot behavior; A19 API 31 and 32 matrix; A20 eight-hour locked and unplugged endurance; A21 100 cycles; A22 24-hour mixed load; A23 cellular-only sharing; A24 Wi-Fi-loss consent; and A25–A55 client-family, setup, release, and accessibility acceptance. These require client families, controlled radio or power conditions, broader fixtures, or release credentials that this nightly harness does not provision. Keep them marked unverified until their stated evidence exists.

The continuation cases outside this harness remain A36 changing-address QR/page/PAC consistency; A37 offline guest-page loading; A38 script GET/HEAD semantics; A39 PAC behavior in each supported client; A40 malformed authority and port rejection; A41 script fetch without approval; A42 camera/clipboard/JavaScript-disabled recovery; A43 platform switching; A44 Android and iOS first use; A45 Windows and macOS setup and rollback; A46 Linux, ChromeOS, and limited clients; A47 saved-profile reconnect; A48 stale PAC recovery; A49 second-guest behavior in default and approval modes on hardware; A50 setup-port conflict; A51 pause, Stop, restart, rotation, listener, and QR consistency; A52 eight-hour locked PAC refresh; A53 Wi-Fi/cellular/VPN combinations; A54 English/Indonesian themes, large text, keyboard, TalkBack, and camera scans; and A55 ignored-proxy behavior or unavailable controlled origin. Focused host-side tests cover multiple guest addresses in default mode and approval gating, but none is represented by this hardware smoke.

For a hotspot, power, or relay change, dispatch the workflow on the reviewed commit and attach its artifact before merging. The scheduled run is a nightly physical smoke and ten-cycle check; it is not a substitute for the baseline eight-hour and 24-hour endurance runs. Do not use the shared production VPS or an unowned device as a runner. Emulator results do not establish hotspot radio, screen-off, or firmware behavior.

## Android update behavior

WorkManager schedules one unique check every 24 hours with network connectivity required. Check now uses the same conditional GitHub API request and ETag. Drafts, prereleases, equal or lower version codes, incompatible minimum SDKs, invalid signatures, mismatched package metadata, bad hashes, wrong APK signers and untrusted redirects are rejected.

On an unmetered network, a verified update downloads automatically into app-private staging when the session is Idle or Finished. A metered download requires confirmation. Discovery and download do not block Start; if sharing begins during a download, installation remains gated until a later Idle or Finished state. The owner sees the version, size and release notes and chooses Install now or Later. Android's PackageInstaller handles the final confirmation. net2share requests per-source install permission only after Install now is chosen. The app never attempts silent installation.

The service and activity share a persisted operation gate. Start claims the session operation before launching the foreground service. Install claims the install operation only from the service's current Idle or Finished snapshot, verifies the staged APK again, then holds the gate while Android requests confirmation. After upgrade, Android preserves app preferences and the new process starts with no hotspot reservation or session credentials.

Debug and pull-request builds have no release public key or signer fingerprint and cannot accept an update. A release build fails closed until its public verification values and signing secrets are provisioned.

## A01–A35 evidence ledger

`Not run` means there is no execution evidence for this checkout. Source code, a workflow definition, and a future test job do not count as a pass.

| ID | Status | Evidence gap |
|---|---|---|
| A01 | Not run | No clean Android install or denied-permission device test. |
| A02 | Not run | No physical evidence yet. The gated nightly test performs ten real cycles when provisioned, but does not check all leak and stale-approval conditions in A02. |
| A03 | Not run | No second-device outbound-socket test. |
| A04 | Not run | No physical result yet. The gated test performs one controlled HTTPS relay when provisioned, but not the 100 MiB transfer, certificate comparison, or file hash. |
| A05 | Not run | No browser/app that ignores proxy settings was exercised. |
| A06 | Not run | No 30-minute Wi-Fi plus hotspot screen-off transfer was run. |
| A07 | Not run | No separate VPN-loss and exit-deselection source-observation tests. |
| A08 | Not run | No IPv4, IPv6 or dual-stack device results. |
| A09 | Not run | No invalid-request/private-destination suite was executed. |
| A10 | Not run | No 32-stream saturation or recovery measurement. |
| A11 | Not run | No transfer cancellation timing measurement. |
| A12 | Not run | No process-kill or reboot recovery test. |
| A13 | Not run | No diagnostic export was produced or inspected. |
| A14 | Not run | No Windows proxy rollback and connectivity check. |
| A15 | Not run | No Windows join with native tethering disabled. |
| A16 | Not run | No double-tap, rotation or stop-during-startup device run. |
| A17 | Not run | No shared LocalOnlyHotspot reservation test. |
| A18 | Not run | No published release source archive was checked for anonymous access. |
| A19 | Not run | Installation and sharing on physical Android 12 and 12L devices remain unverified. |
| A20 | Not run | No eight-hour locked, unplugged endurance or battery/temperature record. |
| A21 | Not run | No 100-cycle reservation, socket and wake-lock test. |
| A22 | Not run | No 24-hour mixed-load endurance result. |
| A23 | Not run | No SIM-equipped cellular-only transfer or usage-cap test. |
| A24 | Not run | No Wi-Fi-loss/mobile-data consent scenario was exercised. |
| A25 | Not run | No timed first-use/reconnect measurements across client families. |
| A26 | Not run | Verification code exists, but no corrupt, stale, incompatible or wrong-signer release fixture was run. |
| A27 | Not run | The install/Start gate and a focused instrumentation test exist, but no PackageInstaller update during a live session was executed. |
| A28 | Not run | No GitHub-offline, rate-limit or install-denial recovery test. |
| A29 | Not run | No real-device screenshot, contrast, TalkBack, large-text or motion review. |
| A30 | Not run | No display-sleep, keep-screen-on or CPU wake-lock exit test. |
| A31 | Not run | Workflow source is present; no main push produced and verified a stable five-asset release. |
| A32 | Not run | No PR, failed-check or missing-secret Actions run was observed. The workflow isolates PR verification and publishing permissions in source. |
| A33 | Not run | No three-push/rerun queue and latest-order test. |
| A34 | Not run | No interrupted asset upload and draft-reuse retry test. |
| A35 | Not run | No installed previous signed version discovered and updated from a public release. |

## Continuation A36–A55 evidence ledger

The Node verifier exercises the generated PAC rule in a JavaScript runtime. It does not count as a physical client result or prove that a client uses PAC. The workflow source and this ledger are not execution evidence.

| ID | Status | Evidence gap |
|---|---|---|
| A36 | Not run | No changing-address session confirmed that QR payloads, page URL, PAC URL, and manual values update together. |
| A37 | Not run | No offline guest-page load was performed on a connected client. |
| A38 | Not run | Existing local GET/HEAD tests and the new Node fixture path have not been executed. |
| A39 | Not run | The generated PAC has not been evaluated by the CI Node step; no supported client was tested. |
| A40 | Not run | Existing authority and port tests have not been run against this continuation. |
| A41 | Not run | No client PAC fetch was observed alongside an independent approval/traffic check. |
| A42 | Not run | No camera-free, denied-clipboard, JavaScript-disabled client pass has been performed. |
| A43 | Not run | The native radio selector and language-specific page have not been exercised in a browser. |
| A44 | Not run | Android and iOS first-use automatic and manual paths have not been measured. |
| A45 | Not run | Windows/macOS PAC configuration and rollback have not been tested on personal devices. |
| A46 | Not run | Linux, ChromeOS, and limited-device settings have not been checked. |
| A47 | Not run | No returning client rejoin test confirmed saved settings plus fresh host approval. |
| A48 | Not run | No stale PAC or changed-address client recovery run has been completed. |
| A49 | Not run | No physical multi-client session checked default access and optional approval isolation together. |
| A50 | Not run | No unavailable setup-port scenario was exercised on-device. |
| A51 | Not run | No pause, Stop, restart, rotation, listener, or QR consistency run was performed. |
| A52 | Not run | No eight-hour locked PAC refresh endurance test exists. |
| A53 | Not run | Wi-Fi/cellular and optional-VPN continuation cases remain untested. |
| A54 | Not run | No English/Indonesian, dark/light, 200% text, keyboard, TalkBack, or camera scan review was performed. |
| A55 | Not run | No ignored-proxy client test or controlled-origin availability test was performed. |

## Client compatibility tracking

The local page uses browser request headers only to select an initial language and platform suggestion. A guest can change platform guidance with native radio controls. Platform labels and client PAC/manual behavior without a proxy challenge remain unverified; browser hints are not compatibility evidence.

| Client family | PAC field guidance | Manual proxy setup | Evidence |
|---|---|---|---|
| Android | Wi-Fi network Auto-config/PAC, when present | Host and port with authentication off; client support unverified | No device, OS, or browser test |
| iPhone and iPad | Configure Proxy → Automatic, when present | Host and port with authentication off; client support unverified | No iOS/iPadOS test; desktop-mode hint remains heuristic |
| Windows | Use setup script, distinct from Automatically detect settings | Host and port with authentication off; client support unverified | No Windows client test |
| macOS | Active network service automatic proxy configuration, when present | Host and port with authentication off; client support unverified | No macOS test |
| Linux and ChromeOS | Desktop or network PAC field, when editable | Host and port with authentication off; client support unverified | No Linux/ChromeOS test |
| TVs, consoles, and other clients | PAC only if an existing field is available | Unverified | No limited-client test |
| FortiClient | No recommendation | Unverified | Exact build, topology, employer policy, and IT validation unavailable |

Use manual setup when PAC is missing or fails. Manual mode does not use a proxy challenge. Turn proxy authentication off and clear saved proxy credentials; clients that require proxy authentication cannot use this proxy.

## Delivery conditions

Before claiming Android or browser support, run the relevant acceptance cases on physical Android devices running the firmware under test, with controlled clients. Attach sanitized evidence keyed to the tested commit SHA. Before distributing an APK, publish its matching AGPL source archive and checksum with the release, and provide installation instructions from [client setup](client-setup.md) and restoration steps from the [client rollback guide](client-rollback.md).

Corporate readiness remains unverified and requires employer authorization plus independent IT validation. A successful browser test would establish browser behavior only; it would not establish support for FortiClient, managed devices, exit-only routing or other applications.

## References

- [AndroidX WorkManager release notes](https://developer.android.com/jetpack/androidx/releases/work)
- [PackageInstaller session parameters](https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams)
- [PackageManager APK archive and signing APIs](https://developer.android.com/reference/android/content/pm/PackageManager)
- [GitHub Actions concurrency queue](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/control-workflow-concurrency)
- [GitHub Releases API](https://docs.github.com/en/rest/releases/releases)
