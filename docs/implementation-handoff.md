# Implementation handoff

## Entry points and ownership

| Area | Entry point | Owns |
|---|---|---|
| Activity | app/src/main/java/com/github/darel919/net2share/MainActivity.kt | Visible user action, location permission request, location and notification prerequisites, settings recovery, service binding |
| Foreground session | app/src/main/java/com/github/darel919/net2share/hotspot/LocalOnlyHotspotService.kt | User-visible foreground service, stop notification action, lifecycle independent of Activity, Android prerequisite recheck |
| Session controller | app/src/main/java/com/github/darel919/net2share/hotspot/LocalOnlyHotspotSession.kt | Serialized startup, active, paused, retry and stop transitions; generation checks; one approved peer and metered policy |
| Local hotspot adapter | app/src/main/java/com/github/darel919/net2share/hotspot/LocalOnlyHotspotAdapter.kt | Single LocalOnlyHotspot request, OS callback generation, reservation ownership, protected SoftApConfiguration validation |
| Interface resolver | app/src/main/java/com/github/darel919/net2share/hotspot/HotspotInterfaceResolver.kt | Before/after interface comparison, private IPv4 selection, active-network exclusion and fail-closed ambiguity handling |
| Uplink monitor | app/src/main/java/com/github/darel919/net2share/hotspot/UplinkMonitor.kt | Android default Network selection and change or validation detection |
| Sharing runtime | app/src/main/java/com/github/darel919/net2share/hotspot/SharingRuntime.kt | Connects session state to the proxy, local help page and uplink monitor |
| Proxy parser and access | app/src/main/java/com/github/darel919/net2share/proxy/ConnectRequestParser.kt, PlainHttpForwarding.kt and PeerAccessController.kt | Bounded CONNECT and opt-in absolute-form GET/HEAD parsing, session token validation, one pending or approved source address and approval expiry |
| Proxy relay | app/src/main/java/com/github/darel919/net2share/proxy/HttpConnectProxy.kt, ProxyTunnelRelay.kt, ProxyHttpResponseRelay.kt and ProxyFlowScheduler.kt | One-address listener binding, public destination checks, selected-network connections, bounded streaming relays, per-direction flow scheduling and cancellation |
| Local guest setup | app/src/main/java/com/github/darel919/net2share/setup/LocalSetupServer.kt, SetupEndpoints.kt and GuestSetupPageRenderer.kt | Exact-host local routes, typed endpoint snapshot, English/Indonesian static guidance, platform hint from transient request headers, and independent page/PAC observations |
| Presentation | app/src/main/java/com/github/darel919/net2share/ui/HotspotHomeScreen.kt, SetupAndQrPanel.kt, SessionPanels.kt and Net2ShareTheme.kt | Adaptive Wi-Fi/setup QR panes, manual values and copy actions, persisted PAC and opt-in plain HTTP switches, independent setup/proxy observations, approval, metered consent and always-available stop action |
| Update discovery and verification | app/src/main/java/com/github/darel919/net2share/update/ReleaseUpdateWorker.kt and ReleaseManifest.kt | Conditional GitHub stable-release checks, trusted download hosts, signed manifest, APK checksum, package metadata and signer validation |
| Update installation | app/src/main/java/com/github/darel919/net2share/update/UpdateInstaller.kt and UpdateOperationGate.kt | App-private staging, PackageInstaller handoff, explicit owner confirmation, stopped-session gate and Start/install serialization |
| Release pipeline | .github/workflows/release.yml and scripts/release | Main-push versioning, signed universal APK, API 31 smoke and upgrade checks, draft upload validation, stable ordering and retry-safe publication |

The Activity never owns the Wi-Fi reservation. The foreground service owns one session controller, and the controller coordinates one adapter that owns at most one reservation. The service also owns one non-reference-counted partial wake lock with a renewed bounded lease. Stop invalidates the session and adapter generations, closes proxy and help listeners and relays, releases only this app's reservation and wake lock, clears in-memory session credentials, and publishes `Finished` for a completed session or `Idle` if startup had not completed. Late start callbacks close their reservation instead of reviving a stopped session. If Android refuses a reservation close, Stop stays available for another attempt. Android can keep a shared radio up if another application still owns a reservation.

## Integration boundary

Active means the protected local-only hotspot started, exactly one new private IPv4 interface address was found, the listener bound to that address, and the local help page started. It does not mean a peer is approved, a request has succeeded, or an external source address was observed. The proxy only opens a destination socket after an authenticated CONNECT request or an enabled safe HTTP request comes from the pending or approved local peer. The request must pass every resolved-address check and uses the captured Android `Network` for DNS and socket creation.

The interface resolver intentionally depends on a before/after `NetworkInterface` diff and rejects addresses already present in Android network link properties. It rechecks the interface index, address and prefix while running. Some firmware may not expose a unique hotspot interface; those devices stay blocked until controlled hardware evidence supports a safer resolver. A peer must also be within the selected hotspot subnet, but no client MAC or stable device name is available to this app. A random session password supplies an additional authentication factor.

Network changes close the listener and all active streams and move the session to Paused. Resuming requires fresh upstream checks and creates a new proxy password and peer approval. The local help server remains on the verified hotspot address while paused and is closed on Stop. An optional operator endpoint is checked over TLS on the selected Android `Network`; forwarding stays closed until a fresh response, pauses on failure or changed source, and expires after 60 seconds. The raw observed address stays in memory and the UI reports the address family and observation age. This monitoring does not enforce an exit route and can miss a change between 30-second checks.

Explicit Stop publishes a short-lived `Finished` snapshot with byte estimates and elapsed time, then stops the foreground service. `Finished` has no hotspot reservation, listener, relays, credentials or wake lock. A new start replaces it with `Starting`; a clean service recreation returns to `Idle`.

## Proxy flow scheduling

The proxy identifies a flow from its accepted client and upstream socket pair. It does not inspect payloads or application identity and does not set DSCP. HTTPS CONNECT chunks in both directions and opt-in HTTP request and response chunks use separate per-direction schedulers. Each scheduler admits up to eight writes at a time. A queued data write is one slice of at most 8 KiB. Normal relay reads reuse their existing 8 KiB buffer; HTTP headers are sliced in place. Each flow can have at most one waiting write per direction. A first chunk or a chunk after 100 ms without a completed write is preferred over continuously active flows; a queued continuously active flow is admitted after at most three sparse admissions. Each priority class is FIFO.

Socket writes run outside the scheduler lock. A blocked write occupies one of the eight lanes; other lanes remain available, but eight simultaneously blocked writes stop further admission until a write returns or socket cancellation takes effect. Stop, byte-cap closure, stream completion and disabling opt-in HTTP cancel queued writes. Disabling opt-in HTTP closes its active HTTP sockets without closing HTTPS CONNECT streams. Plain HTTP informational responses are skipped with one 10-second response-header deadline and a maximum of eight informational blocks; protocol switching (101) is rejected.

This is application-level ordering on the proxy's own writes. It cannot reorder bytes already queued in the operating system, guarantee a physical radio or upstream latency improvement, or claim network QoS. Deterministic scheduler tests are present but were not run on this VPS; no Android or physical-device evidence has been collected for the scheduling behavior.

## Custom Wi-Fi settings handoff

`HotspotHomeScreen` receives `hotspotSettings: HotspotSettings`, `customizationAvailability: HotspotCustomizationAvailability`, and `onHotspotSettingsChange: (HotspotSettings) -> Unit`. Its start callback is `(HotspotSettings, Long?, String?) -> Unit`. The Activity passes settings to the service for one session. Secret drafts are not written to preferences or Activity saved state. If the owner opts in through More → Settings, the Activity saves the actual custom reservation after the service confirms it became active. The credential record uses AES-GCM with an Android Keystore key and lives under `noBackupFilesDir`; reads fail closed and do not start sharing. Turning the option off deletes the stored record. The active reservation is not changed by this setting.

`HotspotSettingsValidator.validate` accepts both values empty for Android-generated credentials, or a UTF-8 SSID of at most 32 bytes and an 8–63 printable ASCII passphrase. Custom configuration is available on API 36.1 and later when the B SDK extension is at least 1. API 31 continues to use Android-generated protected credentials. `HotspotCustomizationAvailability.explanation` supplies the device-neutral copy when customization is unavailable.

The QR and visible Wi-Fi values still come from the actual `LocalOnlyHotspotReservation` configuration. Before a session starts over Wi-Fi, the service checks public STA+AP capability and records current Wi-Fi `Network` identities. A lost Wi-Fi identity aborts startup and releases the reservation. During sharing, the uplink monitor watches those identities, including a physical Wi-Fi network under a VPN when Android exposes it. Firmware can still reject concurrency or drop the association; the app does not toggle Wi-Fi or automatically switch the proxy to another network.

## Build pins

The project uses Gradle 9.8.1, Android Gradle Plugin 9.4.1, Kotlin 2.5.0, Compose BOM 2026.06.01, Activity Compose 1.13.0, WorkManager 2.12.0, and compile SDK 36.1. minSdk and targetSdk remain 31 as required by the product specification. JDK 17 is required by the selected Android Gradle Plugin.

## Milestone-three evidence gaps

No Android build, unit test, emulator or browser run was performed on this VPS. The API 31 release smoke and upgrade workflow, actual hotspot interface discovery, Wi-Fi plus hotspot concurrency, client proxy authentication support, local QR scanning, network-change timing, wake-lock behavior, Android 12L behavior, device-specific power management, updater network failures, PackageInstaller confirmation, and release publication remain unverified. Release signing credentials, manifest signing credentials, the matching public key and the signer fingerprint have not been supplied or configured. The app has a source link in its main header and on the local help page. The milestone-zero report remains Unknown; do not turn these unknowns into device or corporate compatibility claims.

## Milestone 3.3 continuation

The guest page is generated from `GuestSetupPageRenderer` as offline HTML/CSS with no JavaScript, cookies or remote assets. It chooses English or Indonesian from the first `Accept-Language` value and uses a short-lived User-Agent hint for the initial device selection. The raw User-Agent is not persisted. The host presents the protected Wi-Fi and setup QR payloads separately, offers an optional raw PAC QR, and keeps manual host/port and credentials visible. PAC reads do not change approval state; the existing proxy still requires its standard HTTP Basic challenge and fresh owner approval.

The release and pull-request workflow asks `PacScriptTest` to emit bytes returned by the production `PacScript.render` function and runs `scripts/verify-pac.mjs` with Node. That workflow has not run in this checkout. It checks PAC selection behavior only and does not establish that any browser or operating system accepts the script or its authentication challenge. See [A36–A55 and the client evidence ledger](verification-and-delivery.md#continuation-a36a55-evidence-ledger) and the [rollback guide](client-rollback.md).

## Release boundary

The update flow uses the service snapshot and a persistent operation gate; install is permitted only for `Idle` or `Finished`. The gate serializes installation with Start, remains held through Android's confirmation UI, and is recovered after process recreation. The workflow builds a signed APK, manifest, checksum and source archive, then validates a private draft before publishing. Provisioning and public Actions evidence are still required before a release can be claimed. The updater and release logic stay outside the proxy and interface resolver.

See [verification and delivery evidence](verification-and-delivery.md) for provisioning details and the A01–A35 status ledger.
