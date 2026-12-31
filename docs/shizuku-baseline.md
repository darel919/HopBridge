# HopBridge Shizuku baseline (M0 evidence)

Date: 2026-12-31. Scope: read-only study of Shizzi `c22f24f577755fb5dd0414d2b4adc3199d5ef84d`
in `/tmp/opencode/shizzi` (MIT, see section 3) against HopBridge branch
`shizuku-enhanced-tethering` HEAD `33a0142`. No device tests were performed; no
Shizzi source was copied into HopBridge by this document. Where a claim below
says “working tree”, it refers to uncommitted changes present in
`/workspace/hopbridge` at the time of writing (Shizuku Gradle dependency,
manifest provider, proguard keeps, `SharingMode`/`UpstreamPolicy` settings
fields, notices) — those are parallel work, not part of HEAD, and the parent
must reconcile them before treating any row as landed.

## 1. (a) Shizzi reference: exact paths, signatures, and flow

All paths below are relative to `/tmp/opencode/shizzi` unless stated.

### 1.1 Test-TUN creation and registration (hidden API)

File: `app/src/main/java/dev/shizzi/HiddenApi.kt`.

- `object HiddenApiCatalog { val paths: List<HiddenApiPath> }` (lines 23–128) —
  catalog of 12 reflective paths, each `HiddenApiPath(id, className,
  memberName, since, notes)`: `TestNetworkManager` class + `createTunInterface`
  + `setupTestNetwork` + `teardownTestNetwork` (since 29),
  `TestNetworkInterface.getFileDescriptor` / `getInterfaceName` (since 29),
  `TetheringManager.setPreferTestNetworks` (since 32, module-dependent),
  `WifiManager.startTetheredHotspot` (since 30), `TetheringManager.startTethering`
  / `stopTethering`, `LinkAddress.<init>(InetAddress,int)` package-private,
  `NetworkCapabilities.TRANSPORT_TEST` (value 7 on AOSP).
- `fun buildLinkAddress(address: InetAddress, prefixLength: Int): LinkAddress`
  (line 130) — reflective constructor, `isAccessible = true`.
- `fun resolveTransportTest(): Int` (line 137) — reflective field read, fallback
  `TRANSPORT_TEST_AOSP_FALLBACK = 7` (line 141).
- `class TestNetworkApi(context)` (line 148): `isAvailable` =
  `Class.forName("android.net.TestNetworkManager") != null &&
  context.getSystemService("test_network") != null` (lines 150–160);
  `resolveAll(): List<Resolution>` (line 162, `Resolution.Found`/`Missing`,
  lines 143–146) — read-only resolution, no invocation.
  - `fun createTunInterface(addresses: List<LinkAddress>): TunHandle`
    (line 191) — tries `Collection<LinkAddress>` overload
    (`invokeCollectionOverload`, line 202), then `[Landroid.net.LinkAddress;`
    array overload (`invokeArrayOverload`, line 211); errors if neither matches.
  - `fun setupTestNetwork(interfaceName: String, dnsServers: List<InetAddress>, binder: IBinder)`
    (line 225) — builds `LinkProperties` with interface name and DNS servers
    added reflectively (`addDnsServer`, line 231), calls
    `setupTestNetwork(LinkProperties, boolean=true, IBinder)`
    (`setupWithLinkProperties`, line 241); falls back to
    `setupTestNetwork(String, IBinder)` (line 237).
  - `fun teardownTestNetwork(network: Network)` (line 255) — reflective
    `teardownTestNetwork(Network)`, silent no-op if service/class absent.
- `class TunHandle(delegate)` (line 263): `interfaceName: String`,
  `fileDescriptor: ParcelFileDescriptor` — both reflective getters.
- `class TetheringPreferenceApi(context)` (line 278):
  `fun setPreferTestNetworks(prefer: Boolean)` (line 289) — reflective
  `TetheringManager.setPreferTestNetworks(boolean)` on the `"tethering"`
  system service; `fun resolutionFailure(): String?` (line 293) — resolution
  only, returns null on success. This is the read-only probe primitive for M2.
- `fun Context.connectivityManager()` (line 299).

File: `app/src/main/java/dev/shizzi/SessionResources.kt` (`class SessionResources(testNetworkApi, connectivityManager)`, line 11).

- `fun acquire(addresses: List<LinkAddress>, dnsServers: List<InetAddress>, availabilityTimeoutMs: Int): String`
  (line 27) — order: `createTunInterface(addresses)` → store `TunHandle` +
  `fileDescriptor` → `setupTestNetwork(name, dnsServers, lifetimeToken)` where
  `lifetimeToken = Binder()` (line 22) → `awaitAvailability(name, timeout)`
  → `requestKeepAlive()` → return interface name.
- `awaitAvailability` (line 85): polls every 200 ms (`POLL_INTERVAL_MS`, line
  133) until `connectivityManager.allNetworks.firstOrNull {
  getLinkProperties(it)?.interfaceName == name }`, else errors (line 92). It
  polls; it does not register a `NetworkCallback` for availability.
- `requestKeepAlive` (line 44): `requestNetwork` with empty capabilities +
  transport `resolveTransportTest()` and a no-op callback, solely so the test
  network is not lingered away. Failure is fatal (lines 53–61).
- `fun startDatapath(mtu: Int)` (line 64): `datapath.Datapath.start(fd.toLong(), mtu.toLong())`,
  wraps failure in `IllegalStateException`.
- `fun bindDatapathTo(handle: Long)` (line 78): `datapathSession.setNetwork(handle)`.
- `fun release(): List<String>` (line 100) — see teardown order in 1.5.

TUN parameters (`app/src/main/java/dev/shizzi/TetherSession.kt` lines 265–282):
`192.0.2.2/24`, `2001:db8::2/64`, MTU 1500, availability timeout 10 000 ms.

### 1.2 Test-network preference

`TetherSession.preferTestNetworks()` (lines 176–181): first
`setPreferTestNetworks(false)` inside `runCatching` (clears a stale preference
from a previous session, warning only on failure), then
`setPreferTestNetworks(true)` uncaught — failure aborts startup. Clearing is
repeated in teardown (1.5).

### 1.3 Native downstream start

Files: `app/src/main/java/dev/shizzi/DownstreamStarter.kt`,
`app/src/main/java/dev/shizzi/DownstreamControl.kt`,
`app/src/main/java/dev/shizzi/TetheringType.kt`.

- `enum class TetheringType(val code: Int, val label: String)` (TetheringType.kt
  line 4): `WIFI(0)`, `USB(1)`, `BLUETOOTH(2)`, `NCM(4)`, `ETHERNET(5)`.
- `fun DownstreamStarter.start(types: List<TetheringType>): Boolean` (line 14):
  1. `planFor(types)` observes current downstreams via `UpstreamInspector`
     (`dumpsys tethering`) and `DownstreamInspector`; `planDownstreamRestart`
     (TetheringType.kt) stops every already-up downstream (tethering picks its
     upstream when the first downstream comes up) and records non-owned ones
     in `toRestore`. On inspector timeout, others are left running (line 38).
  2. `control.stopTethering(restart.toStop)`.
  3. `types.associateWith(control::startTethering)`; successes recorded in
     `StartedDownstreams`; `restore()` restarts `toRestore` (owned by nobody).
  4. `check(succeeded.isNotEmpty())` else error `DOWNSTREAM_NOT_STARTED` (line 27).
  5. `awaitTethered(...)` polls `DownstreamInspector.findTetheredDownstream`
     every 500 ms up to 10 000 ms; timeout returns `false` but startup continues
     with a warning (lines 58–74).
- `fun DownstreamControl.startTethering(type): Pair<Boolean,String>` (line 68):
  primary `TetheringManager.startTethering(TetheringRequest, Executor,
  StartTetheringCallback)` built reflectively (`TetheringRequest.Builder(type.code)`,
  optional `setExemptFromEntitlementCheck(true)`, optional
  `setSoftApConfiguration(...)`; tried exempt-then-plain, 15 000 ms latch,
  callback via `java.lang.reflect.Proxy`); Wi-Fi-only fallbacks: saved-band
  fallback (`SavedHotspot.bandFallback()`), then
  `WifiManager.startTetheredHotspot(null)` (`startViaWifiManager`, line 99).
- `fun DownstreamControl.stopTethering(types): Boolean` (line 51): reflective
  `TetheringManager.stopTethering(int)` per type, then a fixed 3 000 ms sleep.

### 1.4 Native downstream start/stop order and upstream verification

Startup — `TetherSession.bringUp()` (lines 86–113), called by
`fun start(mode: VpnMode, sharing: SharingSetup, dnsServers: List<InetAddress>): String`
(line 45; any failure → `stop()` then `ERROR` state, lines 73–83):

1. `SessionResources(testNetworkApi, connectivityManager)`; `resources = group`.
2. `group.acquire(tunAddresses(), sessionDns().servers, 10_000)` → TUN created,
   registered, network available, keep-alive requested.
3. `group.startDatapath(1500)` — gVisor attached to the TUN fd. Datapath is
   started unbound; binding happens in step 4.
4. `followVpn(group)` (line 134): `VpnMode.NEVER` → logged “datapath left
   unbound” and returns; `VpnMode.ALWAYS` with no VPN present → error
   `VPN_REQUIRED`; otherwise `vpn.follow(group)` (1.6).
5. `preferTestNetworks()` (clear stale `false`, then `true`).
6. `starter.start(wired.typesToStart())` — downstream(s) started.
7. `if (isTethered || !wired.canStartUntethered) verifyUpstream(name)` (line 101)
   — **verification is skipped for a wired-only session whose downstream never
   reported tethered**. HopBridge must not copy this conditional (PRD §7/§8).
8. `state = ACTIVE`; `teardown.installShutdownHook(started)`; `startWatchdog(name)`.

Upstream verification — `verifyUpstream(name)` (lines 183–193): poll
`liveUpstreams(name)` every 500 ms up to 8 000 ms; success only when the list
is non-empty and every entry equals the owned interface; otherwise error
`UPSTREAM_NOT_VERIFIED`. `liveUpstreams` delegates to
`UpstreamInspector.observe().liveInterfaceNames(owned)`.

File: `app/src/main/java/dev/shizzi/UpstreamInspector.kt`.

- `fun observe(): UpstreamObservation` (line 27) = `dumpsys tethering` via
  `ProcessBuilder`, 3 000 ms deadline, forcible kill on timeout (lines 41–59);
  also `observeWifi/Usb/Ethernet`, `ip addr show`, `ip neigh show`.
- `parseUpstreamInterfaces` (line 70): keeps lines starting with
  `current upstream interface(s):`, `current upstream:`, `selected upstream:`,
  `upstream network:`, `mCurrentUpstream`, then regex
  `\b(testtun\d+|wlan\d+|rmnet[a-z_]*\d*|eth\d+|ap\d+|swlan\d+)\b`.
- `liveInterfaceNames(owned)` (line 13): drops names whose
  `/sys/class/net/<name>` does not exist (keeps owned name unconditionally).

Ongoing verification — `app/src/main/java/dev/shizzi/SessionWatchdog.kt` +
`app/src/main/java/dev/shizzi/UpstreamVerdict.kt`: 5 000 ms poll of
`dumpsys tethering`; `classifyUpstream` → `HEALTHY|ABSENT|TIMED_OUT|DRIFTED`;
`class UpstreamTolerance(expectedInterface, onStrike).judge(...)` ends the
session after 2 consecutive `DRIFTED`/`TIMED_OUT` readings or 12 consecutive
`ABSENT` readings (ABSENT waived while awaiting a wired downstream). On end:
`WatchdogEnd.Failed` → full teardown; `WatchdogEnd.Finished` → `stop()`.

### 1.5 Teardown order

`TetherSession.stop()` (lines 198–230):

1. `watchdog?.stop()`; `events?.unregister()`; `vpn.stop()`; shutdown hook removed.
2. `teardown.releaseDownstream(started.types)` — **downstream stopped first**;
   `releaseDownstreamWith` (`app/src/main/java/dev/shizzi/SessionTeardown.kt`
   lines 11–33) retries `stopTethering` up to `DOWNSTREAM_STOP_ATTEMPTS = 3`
   while `DownstreamInspector.findTetheredDownstream` still reports tethered;
   any remaining problem string makes the session end in `ERROR`, not `IDLE`.
3. `started.clear()`.
4. `teardown.releaseUpstreamSelection(interfaceName)` (SessionTeardown.kt line 61):
   `setPreferTestNetworks(false)`, then poll `dumpsys tethering` up to 4 000 ms
   until the owned name disappears; failure to clear is logged as an error and
   returns early (line 69) — upstream may stay selected.
5. `resources.release()` (SessionResources.kt lines 100–130), collecting
   problems instead of throwing: `unregisterNetworkCallback(keepAlive)` →
   `datapathSession.stop()` → `testNetworkApi.teardownTestNetwork(network)` →
   `fileDescriptor.close()`.

Helper-death path: `SessionTeardown.installShutdownHook(started)` (line 42)
registers a JVM shutdown hook that calls `DownstreamControl.stopTethering`
on process exit; `TetherService.destroy()` (see 1.7) also stops the session.

### 1.6 VPN following

Files: `app/src/main/java/dev/shizzi/VpnUpstream.kt`,
`app/src/main/java/dev/shizzi/VpnWatchdog.kt`,
`app/src/main/java/dev/shizzi/ConnectivityVpnLocator.kt`.

- `class ConnectivityVpnLocator(connectivityManager) : VpnLocator`:
  `currentVpnHandle()` = `selectVpnHandle(candidates)` where candidates are
  built from `allNetworks`, but only the **active** network can win
  (lines 12–17: `firstOrNull { it.isActive }`, must have `TRANSPORT_VPN`),
  handle from `network.networkHandle` (0 on failure, `UNBOUND = 0L`).
  `currentVpnDnsServers()` reads the active network’s link properties only.
  A split-tunnel/per-app-excluded VPN is therefore invisible (Shizzi README
  troubleshooting states this limitation explicitly).
- `class VpnWatchdog(locator: VpnLocator, onChange: (VpnBinding) -> Unit)`:
  `fun interface VpnLocator { fun currentVpnHandle(): Long }`;
  `VpnBinding.Adopted(handle)` / `VpnBinding.Lost(problem)`.
  `adoptCurrentVpn(): Long` seeds the bound handle; `start()` spawns a daemon
  thread polling every 5 000 ms; `evaluate()` (line 64): non-zero observed →
  `Adopted` only if different; zero while bound → strike counter, silent on
  strike 1, `Lost(VPN_LOST)` at strike 2 (`MISSES_BEFORE_TEARDOWN = 2`), i.e.
  up to ~10 s of undetected loss; zero while never bound → always null.
- `class VpnUpstream(context, onLost)`: `follow(group)` creates the watchdog,
  binds immediately if a VPN is already present (`group.bindDatapathTo(adopted)`),
  then starts polling; `apply` re-pins on `Adopted`, and on `Lost` sets
  `handle = UNBOUND` and calls `onLost` → `TetherSession.tearDownAfter` →
  `stop()`. **It never calls `SetNetwork(0)` on loss** — teardown closes flows
  via downstream stop + datapath stop. `isVpnPresent()`, `dnsServers()`,
  `isBound` expose state. The unbind-on-zero path exists only in Go
  `SetNetwork(0)` for `VpnMode.NEVER` (see 1.8), which HopBridge must prohibit
  in VPN-required mode (PRD §3/§8).

Unit evidence: `app/src/test/java/dev/shizzi/VpnWatchdogTest.kt` covers adopt
at start, adopt-after-start, re-pin on handle change, steady-state null,
single-miss tolerance, teardown at second miss, never-bound immunity.

### 1.7 Shizuku lifecycle, UserService, and recovery

- Manifest (`app/src/main/AndroidManifest.xml` lines 79–95): provider
  `rikka.shizuku.ShizukuProvider`, authorities `${applicationId}.shizuku`,
  `enabled=true`, `exported=true`, `multiprocess=false`,
  `permission="android.permission.INTERACT_ACROSS_USERS_FULL"`; permission
  `moe.shizuku.manager.permission.API` (line 5); also declares (app-process
  only, no-ops for a normal app) `MANAGE_TEST_NETWORKS` and `TETHER_PRIVILEGED`
  with `tools:ignore="ProtectedPermissions"` (lines 16–21). HopBridge’s
  working tree adds the same provider block and permission (parent to verify);
  HEAD has neither.
- `app/src/main/java/dev/shizzi/ShizukuGate.kt`: `sealed interface ShizukuState`
  = `NotInstalled | NotRunning | PermissionRequired | Ready(uid, isRoot)`;
  `object ShizukuGate.currentState()` — `pingBinder()`/`getUid()` liveness,
  `isPreV11()` → NotRunning, `checkSelfPermission()`, `uid == 2000` shell /
  `uid == 0` root (`describeUid`, line 84). Packages probed:
  `moe.shizuku.privileged.api`, `moe.shizuku.redirect` (line 107).
  `requestPermission()` uses request code 4001.
- `app/src/main/java/dev/shizzi/TetherClient.kt` (app-UID side):
  `Shizuku.UserServiceArgs(ComponentName(APPLICATION_ID, TetherService::class.java.name))
  .daemon(true).tag("shizzi-session").processNameSuffix("probe")
  .debuggable(BuildConfig.DEBUG).version(TetherService.CONTRACT_VERSION)`
  (lines 24–34); `Shizuku.bindUserService(args, connection)` with 35 000 ms
  bind timeout (line 71); `verifyContract` (line 178) requires exact
  `contractVersion` equality; `linkToDeath` → `onSessionLost` (line 85);
  `unbind()` / `unbindAndStopDaemon()` → `unbindUserService(args, conn, shouldTerminate)`
  (line 190).
- `app/src/main/java/dev/shizzi/TetherService.kt` (shell side,
  `class TetherService : ITetherService.Stub`): no-arg constructor used by
  Shizuku rebases onto `com.android.shell` context (`asShellContext`,
  line 168, plus `mAttributionSource`/`mOpPackageName` reflection);
  `CONTRACT_VERSION = BuildConfig.SERVICE_BUILD_ID`, a source fingerprint
  computed in `app/build.gradle.kts` lines 10–18 — any app-source change
  invalidates the running helper. `destroy()` (line 37) runs `session.stop()`
  if active, then `exitProcess(0)`. Methods mirror the AIDL
  (`app/src/main/aidl/dev/shizzi/ITetherService.aidl`):
  `start(logging, vpnMode, wiredTethering, isWifiHotspotOn, dnsServers): String`
  (JSON-encoded args/result), `stop()`, `releaseOrphanedDownstream(String[])`,
  `getStatus()`, `runProbes(attemptTethering, availabilityTimeoutMs)`,
  `checkCompatibility()`, `installTetheringApex(ParcelFileDescriptor)` and
  `rebootDevice()` — **the last two must not be ported** (PRD §6: no APEX
  install, no reboot in this release).
- Hidden-API lifting: `app/src/main/java/dev/shizzi/App.kt` line 36 —
  `HiddenApiBypass.addHiddenApiExemptions("Landroid/net/", "L")` at app start
  (requires `org.lsposed.hiddenapibypass:hiddenapibypass:4.3`,
  `app/build.gradle.kts` line 157). This is the broadest decision in the
  port: Shizzi exempts all of `Landroid/net/` in the app process; the shell
  helper process relies on shell-UID access. Parent must decide scope
  explicitly; do not widen beyond need, and note the exemption is in-process
  only (dependency itself carries its own license — section 3).
- Read-only compatibility entry point:
  `app/src/main/java/dev/shizzi/CompatibilityCheck.kt` —
  `CompatibilityCheck(context).run(): List<CapabilityResult>` for
  `Capability.TEST_NETWORK` (`TestNetworkApi.isAvailable`) and
  `Capability.PREFER_TEST_NETWORKS` (`resolutionFailure() == null`) only.
  `ProbeRunner.kt` (446 lines) is the disruptive probe: it acquires a TUN,
  sets preference, optionally starts tethering, and always tears down via
  `SessionTeardown` (lines 39–46, 355–372). M2 must use only the read-only
  half (PRD §6).
- Recovery (app-UID side): `app/src/main/java/dev/shizzi/SessionRecovery.kt` —
  pure state machine `SessionRecovery.next(event): RecoveryAction` over
  `RecoveryEvent.HelperLost(atMs, isShizukuReady, orphaned: Set<TetheringType>)`,
  `RestartFailed`, `RestartSucceeded`, `ShizukuReturned`, `WaitExpired`;
  delays `2_000 / 10_000 / 30_000` ms, restart window 5 min, Shizuku wait
  10 min; exhaustion → `End(RESTART_FAILED|SHIZUKU_STOPPED, orphaned)`.
  `SessionRecoveryRunner.kt` executes it (`ShizukuWatch` for rebind,
  `RecoveryHost.restartSession/endSession`). Tests:
  `app/src/test/java/dev/shizzi/SessionRecoveryTest.kt` (145 lines) covers
  backoff, window expiry, wait/resume, stale-event ignoring.

### 1.8 Go datapath (gomobile surface)

Module `datapath/` (own `go.mod`, see section 4). Package-level comments in
`datapath/datapath.go` lines 1–6 describe the design: tethering routes clients
into a TUN owned by the shell process; gVisor terminates TCP/UDP; each flow is
proxied onto an ordinary socket pinned to a network.

Exported API (the gomobile/JNI surface — keep this narrow, PRD §9):

- `func Start(tunFD int, mtu int) (*Session, error)` (`datapath.go` line 41) —
  ownership of the fd does **not** transfer; caller closes it after `Stop()`.
- `func (s *Session) SetNetwork(handle int64)` (line 74) — 0 unbinds.
  Sets the atomic binding, then `udp.retireAll()`. **TCP flows are not retired**
  on a route change (gap vs PRD §9); no generation/epoch is exposed.
- `func (s *Session) Stop()` (line 87) — fences ping writers first
  (`ping.close()`), then `udp.close()`, then `stack.Close()`; does not close
  the TUN fd. Idempotent-ish (nil-stack early return).

Netstack construction (`newNetStack`, line 105): `fdbased.New` link endpoint
over the TUN fd with given MTU; protocols IPv4 + IPv6, transports TCP + UDP +
ICMPv4 + ICMPv6 (`icmp.NewProtocol4/6`); `SetPromiscuousMode(true)`,
`SetSpoofing(true)`, default routes `IPv4EmptySubnet`/`IPv6EmptySubnet` to the
single NIC (`nicID = 1`).

Socket binding (`datapath/network.go`, `datapath/bind.go`):

- `networkBinding{handle atomic.Uint64}`; `control(network, address, conn)`
  is wired as `net.Dialer.Control` (and reused as `ListenConfig.Control` for
  UDP in `udp_mapper.go` line 34). If `handle == 0` it returns nil — **unbound
  dial proceeds** (line 27–29). Otherwise `conn.Control` calls
  `bindToNetwork(handle, fd)` before connect; any error fails the dial.
- `bind.go` (`//go:build android`): cgo `-landroid`, `android_setsocknetwork`.
- `bind_stub.go` (`//go:build !android`): returns an error by design — host
  builds/tests fail closed instead of silently dialling unbound (line 15).
  HopBridge must keep this property.

Forwarding (`datapath/forward.go`):

- Constants (lines 17–32): `maxInFlightTCP = 512` half-open,
  `dialTimeout = 10s`, `udpFlowTimeout = 60s`, `maxDatagramSize = 65535`.
- TCP: `tcp.NewForwarder` handler dials upstream **before** creating the
  client endpoint (refusal → RST via `request.Complete(true)`), then
  `go relay(client, upstream)` (line 77). `relay` (line 85): two `io.Copy`
  goroutines, **first EOF closes both directions — half-close explicitly
  omitted** (comment lines 82–84). No active-flow cap (512 bounds half-open
  tracking only), no context/deadline on the relay copy itself, no stats.
- UDP (`datapath/udp_mapper.go`, `datapath/udp_binding.go`): endpoint-independent
  mapping keyed by client `netip.AddrPort` (one upstream socket per client
  source port, flows keyed by peer inside `udpBinding`), family from client
  address (`udp4`/`udp6`); socket opened outside the lock, then generation
  re-checked (`errNetworkChanged`, up to `maxRepinAttempts = 3`); first datagram
  is sent inline with a 5 ms wait (`firstDatagramWait`, `udp_binding.go`) so
  unroutable destinations yield ICMP port-unreachable; idle expiry measured
  from traffic in either direction (`udpFlowTimeout`); `retireAll()` on
  `SetNetwork` and on `close()` (which also refuses new flows).
- ICMP echo (`datapath/ping.go`, `ping_socket.go` linux-only): IPv4 echo only,
  `maxInFlightPings = 64`, `echoTimeout = 3s`, replies written directly to the
  TUN fd with a fence against fd reuse. There is no IPv6 echo forwarder and no
  general ICMP error/PMTU handling beyond gVisor’s own stack behaviour.

Host tests (CI-runnable because of `bind_stub.go`): `datapath/*_test.go`
(datapath, ping, ping_socket (linux), udp_mapping, udp_mapping_sockets,
udp_addresses, udp_mapping_helpers).

Build wiring (`app/build.gradle.kts` lines 20–52): Gradle `Exec` task
`gomobileBind` runs `gomobile bind -target=android/arm64,android/arm
-androidapi 24 -o app/build/gomobile/datapath.aar .` in `datapath/`, with
`ANDROID_NDK_HOME` from `android.ndkDirectory`; `preBuild` depends on it
(line 132); the AAR is added via `implementation(files(...))` (line 136).
ABI filters `arm64-v8a`, `armeabi-v7a` (line 69).

## 2. (b) HopBridge gaps vs PRD sections 5–10

Baseline below is HEAD `33a0142` unless marked “working tree”. HopBridge files
are under `app/src/main/java/com/github/darel919/HopBridge/`.

| PRD § | Area | HopBridge at HEAD | Shizzi reference | Gap / required delta |
|---|---|---|---|---|
| §5 | Backend contract / coordinator | No `SharingBackend`/`SessionCoordinator`. `hotspot/SharingRuntime.kt` (415 lines) owns proxy + setup server + source monitor + approvals + counters in one class; `hotspot/LocalOnlyHotspotService.kt` (501 lines, FGS `connectedDevice`) and `hotspot/LocalOnlyHotspotSession.kt` (793 lines) own lifecycle. | `TetherSession` + `DownstreamStarter`/`SessionTeardown` inside the shell helper; app side `SessionService`/`TetherClient`. | M1 extraction (parent-owned) is prerequisite: one coordinator, one FGS entry point (`LocalOnlyHotspotService` kept initially per PRD §5), mode-specific runtimes. **Do not create a second service owner.** |
| §5 | Snapshot/settings/state | `hotspot/HotspotSnapshot.kt`: `Active`/`Paused` with ssid/passphrase/proxy fields, no backend or route-verification fields. `hotspot/HotspotSettings.kt` at HEAD: only ssid/passphrase. `hotspot/SessionEpoch.kt` (14 lines): counter + `isCurrent`, not wired to any enhanced flow. | `TetherSession.status()` JSON (state, interface, isVpnBound/isVpnBypassed, counters, clientCount). | Working tree already adds `SharingMode{AUTOMATIC,ENHANCED,STANDARD}`, `UpstreamPolicy{VPN_REQUIRED,DIRECT_ALLOWED}`, `ENHANCED_SHARING_UNAVAILABLE_MESSAGE`, and two snapshot fields — parent to verify completeness (no route-freshness/backend fields yet). Epoch exists but has no enhanced consumer. |
| §6 | Shizuku dependency/provider | HEAD: none (no `rikka.shizuku` in `gradle/libs.versions.toml`, `app/build.gradle.kts`, or manifest). | `dev.rikka.shizuku:api/provider:13.1.5` (`app/build.gradle.kts` lines 154–155); provider block (1.7). | Working tree adds exactly 13.1.5 + provider + permission + `aidl=true` + proguard keeps. Gap closes only when the UserService/probe code lands and is exercised; dependency alone qualifies nothing. |
| §6 | Permission lifecycle | No binder/death/permission handling (no Shizuku code at HEAD). | `ShizukuGate.currentState()` + `TetherClient` bind/death/timeout (1.7). | Port gate logic; must check server version + UID (2000 shell; root 0 is **not** acceptance evidence per PRD §6 — Shizzi accepts root with a warning string, line 86). No `newProcess`, no wireless-debugging automation. |
| §6 | Capability probe | None. | Read-only: `CompatibilityCheck` (2 capabilities) + `HiddenApiCatalog.resolveAll()`. Disruptive: `ProbeRunner` (TUN + preference + optional tethering). | M2 = read-only only: `isAvailable`, `resolutionFailure()`, `resolveAll()`, UID/version. PRD §6 requires probing more (downstream start, socket binding, VPN visibility, DNS/IPv6, offload, cleanup) but several are disruptive — split into consented stages; never call `createTunInterface`/`setupTestNetwork`/`startTethering`/`stopTethering` from a read-only probe. API 31/32: preference is module-dependent (Shizzi `docs/android-compatibility.md`: absent on 30/31 stock, present only with a new-enough tethering module on 32); HopBridge minSdk is 31, so expect Standard-only verdicts there without a module update — and PRD §6 forbids installing one in this release. |
| §6 | UserService versioning | n/a | `CONTRACT_VERSION = BuildConfig.SERVICE_BUILD_ID` = source fingerprint of `src/main/java` (any change forces helper reload); `verifyContract` equality check; `destroy()` stops session + exits. SHIZUKU `daemon(true)`, tag `shizzi-session`. | Adopt fingerprint-or-explicit-version scheme; typed versioned AIDL per PRD §5 (Shizzi’s `String`-in/`String`-out JSON AIDL is the thing to improve on, not copy). Explicit `destroy`/unbind/death handling mandatory. |
| §7 | State machine | `SessionEpoch` counter only; session states live implicitly in `HotspotSnapshot`. | `enum SessionState { IDLE, STARTING, ACTIVE, ERROR }` (TetherSession.kt line 11) — no CHECKING/PREPARING/VERIFYING/PAUSED/RECOVERING/STOPPING/CLEANUP_REQUIRED, no epoch fencing, start/stop not serialized in the helper (`TetherSession.start` guards only `isActive`). | HopBridge must implement the full PRD §7 machine around the Shizzi calls: single serialized actor, epoch increments, stale-callback rejection, cancel-at-every-stage, resource journaling. Shizzi’s watchdog threads call `stop()` concurrently with Binder calls — do not replicate unsynchronized. |
| §7 | Transactional startup | n/a (proxy start is in `SharingRuntime.startProxy`, SOCKS/HTTP only). | `bringUp()` order (1.4) is close to PRD §7 but: datapath starts **unbound** before VPN binding; `verifyUpstream` is conditional (skipped for untethered wired-only); no guest-egress check; failure unwind calls the same `stop()` used for normal stop. | Required deltas: start datapath blocked (bind-or-fail before preference/downstream), unconditional sole-upstream verification, reverse-order unwind with downstream stopped **before** preference/TUN removal (Shizzi stop order already satisfies this — keep it), persistent cleanup-required state/notification when verification of “downstream down” fails. The pre-verification routing window is a PRD §7 release blocker for strict mode. |
| §7 | Pre-existing tethering | `LocalOnlyHotspotSession` owns its LocalOnlyHotspot/Wi-Fi-Direct resources; nothing observes system tethering. | `DownstreamStarter` stops **all** running downstreams and restores non-owned ones after restart (1.3). | Direct conflict with PRD §7 (“never stop unrelated pre-existing tethering without consent; initially reject unless explicit takeover”). HopBridge M3 must reject-and-report first; Shizzi’s stop-and-restore logic is a later, explicitly-consented feature at most. |
| §8 | VPN selection | `hotspot/UplinkMonitor.kt`: `UplinkSelector.current()` picks `activeNetwork` requiring INTERNET+VALIDATED, labels VPN “underlying source unknown”, cost unknown; `DefaultUplinkMonitor` pauses the **proxy** on any change (default callback + Wi-Fi loss). `proxy/AndroidOutboundNetwork.kt`: `Network.getAllByName` + `network.socketFactory` (app-UID Network-object binding). | `ConnectivityVpnLocator.selectVpnHandle` (active-only, TRANSPORT_VPN, `networkHandle`), `VpnWatchdog` 5 s poll / 2-miss teardown, `bind.go` NDK `android_setsocknetwork` per-socket pinning. | Three signals must stay separate (PRD §8): selected VPN Network (locator), actual tether upstream (test TUN via inspector), observed egress (controlled probe). Gaps: active-network-only locator cannot see split-tunnel/per-app exclusion (must fail qualification, not silently proceed); no egress verification; no generation pinning per flow; ~10 s VPN-loss detection window vs PRD’s “block immediately”; `SetNetwork(0)` unbind path must be unreachable in VPN-required mode; shell UID may sit outside the VPN — binding success must be proven by an egress probe through the datapath, not assumed from `android_setsocknetwork` returning 0. `UplinkMonitor`’s pause-on-change semantics are reusable for Standard mode only. |
| §8 | Upstream observation | None (no `dumpsys tethering` parsing anywhere at HEAD). | `UpstreamInspector` text parsing + `SessionWatchdog`/`UpstreamTolerance` (1.4). | Text parsing is brittle (hint strings, interface regex `testtun\d+|wlan\d+|…`); timeouts are treated as unknown readings (good) but ABSENT is tolerated for 12 polls (~60 s) and a detached downstream forwards nothing — safe only while downstream is truly down. PRD §8: unknown/ambiguous/stale = failure. HopBridge watchdog must default-fail-closed and still cannot prevent bypass before detection — label best-effort unless a platform guard is proven. |
| §9 | Go datapath API | No `datapath/` module at HEAD or in working tree (an untracked `.github/workflows/datapath.yml` in the working tree references a future `datapath/core` layout — parent to reconcile ownership). | `Start(int,int)`, `SetNetwork(int64)`, `Stop()` (1.8). No `block(epoch)`, no `stats()`, no epoch parameter anywhere. | PRD §9 narrow JNI needs `start/block(epoch)/setRoute(epoch,handle)/stats()/stop()`. Minimal M4: keep Shizzi’s three signatures, add epoch-parameterised setRoute/block that (a) rejects handle 0 in VPN-required mode, (b) **retires TCP flows too** (track active conns; Shizzi retires UDP only), (c) fails dials while blocked. Thread-safety already modelled (`atomic.Uint64` binding, mapper lock discipline) — preserve it. |
| §9 | TCP relay | n/a | `relay` closes both sides on first EOF; half-close omitted by design (forward.go lines 82–84). 512 half-open bound; 10 s dial timeout; upstream dialed before endpoint creation. | Fix half-close (propagate `CloseWrite` per direction, wait for both), add 1024 active-flow bound (PRD initial tunable), cancellable dial context, deadlines. Historical note: PRD §3 already flags this (“improve that behavior rather than copying it blindly”). |
| §9 | UDP/DNS/QUIC | n/a (Standard mode has SOCKS5 UDP via `AndroidSocks5DatagramRoute` — different feature, must stay independent). | Endpoint-independent mapping per clientAddrPort, peer flows inside binding, 60 s idle, unroutable→port-unreachable, repin-on-change with 3 attempts. DNS is ordinary UDP (no special handling, no interception). | Mostly adoptable as-is. PRD §9/§10 additions: mapping key must include epoch (retire-on-change achieves this today via `retireAll` — keep, but make it explicit), 2048-mapping bound (Shizzi map is unbounded — add LRU/cap), stale-reply rejection (peer-keyed flows already do this), DNS over the selected route only (follows from binding; test UDP/TCP 53). |
| §9 | ICMP / IPv6 | n/a | ICMPv4/v6 registered in stack; IPv4 echo forwarder (64 in flight, 3 s); IPv6 PMTU relies on stack ICMPv6 Packet Too Big. | Verify on device; PRD §9: IPv6 either fully verified or disabled at the downstream with evidence of no direct IPv6 egress — dropping in Go is insufficient. Do not advertise ESP/GRE/multicast. |
| §10 | DNS provisioning | Proxy mode resolves via selected Network (`getAllByName`). | `SessionDns` (TetherSession.kt lines 115–132): custom DNS else VPN DNS; warns “no ipv6 server ⇒ IPv4-only provisioning”. DNS servers are baked into `setupTestNetwork` LinkProperties at acquire time — a later VPN/DNS change is **not** re-provisioned. | Inspect advertised DNS post-start; re-provision or restart on VPN DNS change; test DoT/DoH/private-DNS interactions (PRD §10). SessionDns/chooseDns logic is in `app/src/main/java/dev/shizzi/SessionDns.kt` (not line-cited here — parent to read before adapting). |
| §10 | Destination policy | `proxy/DestinationAddressPolicy.kt` (72 lines): rejects any/link-local/loopback/site-local/multicast, CGNAT 100.64/10, documentation ranges, etc., with IPv4-mapped-IPv6 unwrapping. Applied to proxy CONNECT destinations only; unreachable from Go. | None in datapath — any destination the client dials is forwarded. | Port the policy to Go (`netip.Addr` checks mirroring the Kotlin ranges exactly) and apply to raw TCP/UDP destinations including mapped v6, **before** dialling. Host-management/loopback/link-local/metadata blocking is a P0 for transparent mode (PRD §10). |
| §10 | Accounting/approvals/limits | `SharingRuntime` enforces peer approval, byte limit, per-peer traffic records for the proxy. | Aggregate interface counters only (`InterfaceCounters.read`, `TetherSession.status()` bytesUp/bytesDown, `clientCount` from neighbor tables). | Native NAT erases guest identity before the TUN (PRD §10): enhanced mode gets aggregate counters; byte-limit/approval features must be disabled in UI or block enhanced start when required. History schema additions (backend, attribution quality, session id, end reason) are parent/M1 territory. |

## 3. (c) License inventory

HopBridge itself is **AGPL-3.0-only** (`LICENSE`; `NOTICE` line 3: “Original
project source … licensed under the SPDX identifier AGPL-3.0-only”).
Adapted Shizzi code keeps its MIT terms inside the AGPL distribution; the
copyright and permission notices must be preserved. This baseline copied no
code. **MIT attribution for Shizzi must be preserved if any code is adapted**
(parent handles `NOTICES`): “Copyright (c) 2026 Carlos Santos” plus the full
MIT permission text (`/tmp/opencode/shizzi/LICENSE` lines 1–21).

| Component | Version (pinned source) | License | Evidence in checkout | What must be preserved |
|---|---|---|---|---|
| Shizzi (reference implementation) | `c22f24f577755fb5dd0414d2b4adc3199d5ef84d` | MIT | `/tmp/opencode/shizzi/LICENSE` lines 1–21 | Copyright (c) 2026 Carlos Santos + MIT text in `THIRD_PARTY_NOTICES.md`/`licenses/` for every file adapted from it; per-file attribution note recommended. |
| gVisor (`gvisor.dev/gvisor`) | `v0.0.0-20260804180831-0f34e3556d62` (`datapath/go.mod` line 7; hashes `datapath/go.sum` lines 19–20) | Apache-2.0 (upstream; **not present in either checkout — parent must fetch and verify from the pinned module before vendoring**) | Module pin only; no LICENSE file in `/tmp/opencode/shizzi` or HopBridge. | Apache-2.0 text + NOTICE (if any) in third-party notices; mark “verify upstream” until fetched. Do not assert terms from memory in the release. |
| `golang.org/x/mobile` (gomobile runtime) | indirect `v0.0.0-20260803200217-62cee1672c8e` (`datapath/go.mod` line 13) | BSD-3-Clause (upstream Go project; verify from module) | Pin only. Note: Shizzi CI installs gomobile `@latest` (see §4) — the *tool* version is unpinned there. | BSD-3 notice for redistributed runtime code (transitive via AAR). Parent to verify exact text from the pinned module. |
| `golang.org/x/sys` | `v0.47.0` (`datapath/go.mod` line 6) | BSD-3-Clause (upstream Go project; verify) | Pin only. | As above. |
| Other Go indirects (`google/btree`, `x/exp`, `x/mod`, `x/sync`, `x/time`, `x/tools`) | `datapath/go.mod` lines 10–18 | BSD-3-Clause family (verify each from modules) | Pins only. | Inventory via `go mod download` license sweep in CI (parent); most are build/test-only but gomobile may link parts of x/mobile/x/sys. |
| Shizuku API + Provider (`dev.rikka.shizuku`) | `13.1.5` | MIT | Working tree: `licenses/MIT-Shizuku-API.txt`, `REUSE.toml` annotation (“Copyright (c) 2021 RikkaW”), `THIRD_PARTY_NOTICES.md` rows. HEAD: absent. | Keep the MIT text file and notices rows (already drafted in working tree — parent to confirm wording against upstream). |
| HiddenApiBypass (`org.lsposed.hiddenapibypass`) | `4.3` (Shizzi `app/build.gradle.kts` line 157) | **Unverified in either checkout** — no LICENSE file present. Do not assume. | Dependency declaration only. | Parent must obtain the upstream license text before adding the dependency, or avoid the dependency entirely (see §5/M2 decision point). |
| NDK `libandroid` (`android_setsocknetwork`, `datapath/bind.go`) | NDK `27.0.12077973` (build-time only) | Android NDK licence (not redistributed; linking only) | `bind.go` cgo `-landroid`. | Nothing to ship; toolchain pin only. |
| Existing HopBridge deps (AGP, Kotlin, Compose, WorkManager, ZXing, JUnit…) | `gradle/libs.versions.toml` at HEAD | Apache-2.0 (JUnit EPL-1.0, test scope) | `THIRD_PARTY_NOTICES.md` (existing rows). | Unchanged; append Shizuku/gVisor/Shizzi rows, keep SBOM generation per PRD §13. |

Explicit non-goals carried from PRD §3: VPNHotspot is a design reference
only — verify its license before copying anything (this baseline did not);
do not import Shizzi’s APEX installer (`ApexInstaller.kt`,
`ApexDownloader.kt`, `ITetherService.installTetheringApex`/`rebootDevice`).

## 4. (d) Pinned versions — evidence

| Thing | Pinned value | Found in |
|---|---|---|
| Go | `1.26.3` | `/tmp/opencode/shizzi/datapath/go.mod` line 3 (`go 1.26.3`); `.github/workflows/build.yml` line 39 and `release.yml` line 52 (`actions/setup-go@v6`, `go-version: '1.26.3'`, cache keyed on `datapath/go.sum`) |
| gVisor | `v0.0.0-20260804180831-0f34e3556d62` (pseudo-version, 2026-08-04) | `datapath/go.mod` line 7; `datapath/go.sum` lines 19–20 |
| `golang.org/x/sys` | `v0.47.0` | `datapath/go.mod` line 6 |
| `golang.org/x/mobile` | `v0.0.0-20260803200217-62cee1672c8e` (indirect) | `datapath/go.mod` line 13 |
| gomobile **tool** | **UNPINNED**: `go install golang.org/x/mobile/cmd/gomobile@latest && gomobile init` | `.github/workflows/build.yml` lines 51–56, `release.yml` lines 62–65; also the error string in `app/build.gradle.kts` lines 38–39. PRD §9/§13 require pinned (`@latest` is a reproducibility gap to fix in HopBridge, not copy). |
| NDK | `27.0.12077973` | `build.yml` line 49, `release.yml` line 60 (`sdkmanager --install "ndk;27.0.12077973"`); comment ties it to AGP 8.7.3’s default. HopBridge uses AGP 9.4.1 — parent must re-derive/verify the correct NDK pin rather than blind-copying 27.0.12077973. |
| Shizuku API/Provider (library) | `13.1.5` | Shizzi `app/build.gradle.kts` lines 154–155; HopBridge working tree `gradle/libs.versions.toml` (`shizuku = "13.1.5"`) |
| Shizuku app (runtime, on device) | `13.6.0+` required | Shizzi `README.md` line 17. Library 13.1.5 vs server 13.6.0+ mismatch is Shizzi’s own combination — verify the pair on device. |
| HiddenApiBypass | `4.3` | Shizzi `app/build.gradle.kts` line 157 |
| Shizzi Android config | compileSdk 35, minSdk 30, targetSdk 35, abiFilters `arm64-v8a` + `armeabi-v7a`, `aidl = true`, Java/Kotlin 17 | Shizzi `app/build.gradle.kts` lines 56–70, 108–121. Datapath built `-androidapi 24` (line 48) — below HopBridge minSdk 31; HopBridge should build with `-androidapi 31` (or keep 24 only if verified harmless). |
| Shizzi datapath CI checks | host `go test ./...`; cross `go vet` for arm64 + arm (GOARM=7) with NDK clang `aarch64-linux-android24-clang` / `armv7a-linux-androideabi24-clang`, `CGO_ENABLED=1 GOOS=android` | `.github/workflows/build.yml` lines 61–78 |
| HopBridge current pins | AGP `9.4.1`, Kotlin `2.5.0`, Compose BOM `2026.06.01`, Work `2.12.0`, ZXing `3.5.3`; compileSdk 36 (minor 1), minSdk 31, targetSdk 31; JDK 17 in release workflow; **no Go/NDK/gomobile anywhere at HEAD** | `gradle/libs.versions.toml`; `app/build.gradle.kts` lines 25–32; `.github/workflows/release.yml` |

## 5. (e) Recommended minimal file-level plan for M2/M3/M4

Names follow PRD §5 (illustrative). “Adapt” = rewrite against HopBridge
style/licence with Shizzi behaviour as reference, preserving MIT attribution
per section 3. Nothing below touches Standard-mode behaviour; the existing
`LocalOnlyHotspotService` entry point and its FGS stay the single service
owner (coordinator extraction is M1, parent-owned).

### M2 — Shizuku lifecycle + typed UserService + read-only probe (no side effects)

New files (package `com.github.darel919.hopbridge.enhanced`):

1. `enhanced/ShizukuGate.kt` — adapt Shizzi `ShizukuGate` (states
   NotInstalled/NotRunning/PermissionRequired/Ready(uid,isRoot)); **change**:
   root UID is reported but never accepted as qualification evidence.
2. `enhanced/HiddenApi.kt` — adapt `HiddenApiCatalog`, `Resolution`,
   `TestNetworkApi.isAvailable`/`resolveAll()`, `TetheringPreferenceApi.resolutionFailure()`,
   `buildLinkAddress`, `resolveTransportTest`. **M2 cut**: resolution and
   availability only — the invoking methods (`createTunInterface`,
   `setupTestNetwork`, `teardownTestNetwork`, `setPreferTestNetworks`) are
   written but not called by M2 paths (parent may defer them to M3 entirely;
   simpler and safer). No destructive hidden-API calls: no `stopTethering`,
   no preference writes, no TUN creation.
3. `enhanced/IShizukuTetherService.aidl` + `enhanced/PrivilegedTetherService.kt` —
   shell-side stub; M2 surface: `checkCompatibility(): String` (JSON of
   `CapabilityResult`s), `getContractVersion(): Int`, `destroy()` (stop
   nothing yet — no session exists — then exit). Explicitly **omit**
   Shizzi’s `installTetheringApex`/`rebootDevice`. Version via explicit
   constant (or Shizzi-style source fingerprint if parent prefers it — either
   way, contract-checked on bind).
4. `enhanced/CapabilityProbe.kt` — read-only verdicts: binder live, server
   version, UID==2000, permission granted, `TEST_NETWORK` available,
   `PREFER_TEST_NETWORKS` resolvable, catalog resolution summary, OS/build/
   ABI/module fingerprint (redacted identifiers). Output: typed verdict +
   error code (PRD §6). Disruptive checks (TUN create, downstream) are a
   separate consented M3 step.
5. App-side glue: `HopBridgeApplication.kt` — register Shizuku
   binder-received/dead + permission callbacks (working tree already touches
   this file — parent owns merging); hidden-API exemption decision:
   either (a) add HiddenApiBypass `4.3` with verified licence and the narrowest
   exemption that works, or (b) avoid it and resolve hidden APIs from the
   shell process only. **Decide before writing `HiddenApi.kt` callers**;
   Shizzi’s `"Landroid/net/", "L"` exemption in the app process is the wide
   option.
6. Build/manifest (largely present in working tree — verify, don’t redo):
   `gradle/libs.versions.toml` shizuku 13.1.5; `app/build.gradle.kts`
   `aidl = true`; manifest permission + `ShizukuProvider` block identical in
   shape to Shizzi lines 79–95; `app/proguard-rules.pro` keeps for
   `PrivilegedTetherService`, AIDL types, `rikka.shizuku.**` (present in
   working tree, referencing `IShizukuTetherService` — parent to align names).
7. Notices: `licenses/MIT-Shizuku-API.txt` + rows in `THIRD_PARTY_NOTICES.md`
   + `REUSE.toml` (drafted in working tree — parent verifies text).
8. Tests: unit tests for resolution-verdict mapping and gate state derivation
   (pure logic, host-runnable like Shizzi’s `VpnWatchdogTest` pattern).
   Acceptance: probe runs on a Shizuku-authorised device and reports verdicts
   with **zero** TUNs created, zero preference changes, zero tethering calls
   (verify via `dumpsys tethering` before/after).

### M3 — Test TUN + native Wi-Fi lifecycle, route verification, fault handling

New files (same package):

1. `enhanced/SessionResources.kt` — adapt Shizzi’s (acquire → startDatapath →
   bindDatapathTo → release, 1.1/1.5), with two changes: a **blocked start**
   (datapath must be bound-or-blocked before `setPreferTestNetworks(true)` in
   VPN-required mode; `SetNetwork(0)` unreachable) and availability via
   callback-with-timeout instead of blind polling (or keep polling but treat
   timeout as fatal — already the case — and document it).
2. `enhanced/DownstreamControl.kt` + `enhanced/DownstreamStarter.kt` —
   Wi-Fi only for M3 (USB/Ethernet are M6). Adapt `startTethering` fallback
   chain (TetheringManager → band → WifiManager) and `stopTethering(int ahead)`.
   **Change vs Shizzi**: if any downstream is already up, fail with a clear
   “system tethering already active” verdict (PRD §7 initial rejection);
   do not stop/restore others’ tethering. Record owned types in
   `StartedDownstreams` equivalent.
3. `enhanced/NativeTetherBackend.kt` (the PRD §5 backend) — serialized
   start/stop, full state machine (IDLE…CLEANUP_REQUIRED), epoch fencing via
   existing `SessionEpoch`, resource journal, unconditional
   `verifyUpstream` after downstream start (8 s/500 ms budget is a starting
   point, re-measure), reverse-order unwind = Shizzi `stop()` order (1.5),
   `ERROR` + persistent notification/“cleanup required” when downstream-down
   cannot be verified (retry-3 logic from `releaseDownstreamWith`).
4. `enhanced/UpstreamInspector.kt` + `enhanced/UpstreamVerdict.kt` +
   `enhanced/SessionWatchdog.kt` — adapt parsing/tolerance/watchdog, with
   PRD §8 changes: unknown/timeout = failure by default (no 12-strike ABSENT
   tolerance unless downstream provably down), every verdict generation-stamped,
   mismatch → block datapath first, then stop downstream (Shizzi teardown via
   `stop()` closes datapath last — reorder for leak safety: block flows before
   removing preference).
5. `enhanced/VpnUpstream.kt` + `enhanced/VpnWatchdog.kt` +
   `enhanced/ConnectivityVpnLocator.kt` — adapt locator/watchdog with PRD §8
   changes: explicit selected-VPN handle (not “whatever is active” silently —
   surface split-tunnel/per-app exclusion as qualification failure where
   detectable), no unbound operation in VPN-required mode, generation-pinned
   rebind, egress probe through the datapath after binding (host + guest,
   v4 and v6 separately) before ACTIVE. Detection latency target ≤1 s (PRD §12)
   vs Shizzi’s ~10 s — use `NetworkCallback` on the VPN network **plus** the
   poll as backstop.
6. `enhanced/SessionRecovery.kt` + runner — adapt the pure state machine
   (2 s/10 s/30 s, 5 min window, 10 min Shizuku wait) and tests; parent decides
   whether auto-restart is offered in enhanced mode at all (PRD §11 bounded
   recovery 1/2/4/8/16 s cap 30 s with circuit breaker — reconcile numbers).
7. Glue (parent-owned): coordinator wiring in `LocalOnlyHotspotService`/
   session, `HotspotSnapshot` backend + route-freshness fields,
   `HotspotSettings` mode/policy (partially in working tree), QS tile and
   onboarding states, wake-lock discipline (existing `ensureWakeLease` in
   `LocalOnlyHotspotService` lines 372–408 is the pattern to reuse).
   Acceptance: on a physical API 33+ device, Wi-Fi guests route through the
   TUN with the datapath bound to the VPN, sole-upstream verified, clean
   start/stop cycles, and every fault in PRD §12 torn down with no orphan
   hotspot. API 31/32 devices must verdict Standard-only when the preference
   call is absent.

### M4 — Go datapath hardening (TCP/UDP/DNS/IPv6, generation fencing, limits)

New/changed files (`datapath/` module, adapted from Shizzi `datapath/*.go`
with MIT attribution):

1. `datapath/go.mod` — own module; pin Go 1.26.3, gVisor and x/mobile/x/sys
   to Shizzi’s pseudo-versions initially (section 4), then **pin the gomobile
   tool** to the x/mobile version in `go.mod` (fix Shizzi’s `@latest`).
   Keep `bind.go` (android) + `bind_stub.go` (fail-closed off-Android) as-is.
2. `datapath/datapath.go` — keep `Start`/`Stop`/netstack setup; change
   `SetNetwork` → epoch-aware `SetRoute(epoch, handle)` semantics:
   reject handle 0 when VPN-required, retire **TCP and UDP** flows on change,
   add `Block(epoch)` (all new dials fail, existing flows closed) and
   `Stats()` (counters) per PRD §9 narrow JNI. Keep fd ownership rule
   (caller closes after `Stop()`; ping fence order preserved).
3. `datapath/forward.go` — fix `relay` half-close (per-direction CloseWrite,
   wait both), add active-flow bound (1024) alongside the 512 half-open bound,
   cancellable dial (`DialContext` with the 10 s timeout), copy deadlines.
4. `datapath/udp_mapper.go` / `udp_binding.go` — keep mapping/repin design;
   add the 2048-mapping cap (LRU or reject-new), make epoch part of the
   binding identity explicitly.
5. `datapath/policy.go` (**new**) — Go port of HopBridge
   `proxy/DestinationAddressPolicy.kt` (exact ranges incl. mapped-v6),
   applied to TCP and UDP destinations before dialling.
6. `datapath/ping.go` — keep IPv4 echo forwarder limits; decide IPv6 echo
   explicitly (implement or document unsupported).
7. Build wiring: `gomobileBind` Gradle task adapted from Shizzi
   `app/build.gradle.kts` lines 20–52 with `-androidapi 31` (HopBridge
   minSdk), targets `android/arm64,android/arm`, output AAR consumed via
   `implementation(files(...))`, `preBuild` dependency — parent owns the
   `app/build.gradle.kts` edit and the NDK pin re-derivation for AGP 9.4.1.
   CI: adapt Shizzi `build.yml` lines 61–78 (host `go test ./...`, cross-vet
   arm64+arm) plus `go test -race` for the core package (note the untracked
   working-tree `.github/workflows/datapath.yml` already assumes a
   `datapath/core` layout with race tests — parent to pick one layout and
   delete the other).
8. Tests: keep Shizzi’s host test files (adapted), add half-close, TCP-retire
   on route change, policy-boundary, and blocked-dial tests; fuzz targets for
   UDP mapping per PRD §12. Benchmarks (packet sizes, concurrent streams)
   before tuning the §9 initial constants.

### Explicitly out of scope for M2–M4

APEX/module installer and reboot (Shizzi `ApexInstaller`/`installTetheringApex`),
USB/Ethernet/Bluetooth downstreams (M6), Tailscale-specific qualification and
dual-egress captures (M5), UI/onboarding/notification polish and history
schema (M7, parent-owned), any second foreground service, any silent fallback
from enhanced to direct internet or to ordinary Android hotspot.

## 6. Risks and open decisions for the parent

1. **Working-tree divergence**: HEAD `33a0142` has no Shizuku wiring at all;
   the working tree already contains dependency/manifest/proguard/settings/
   snapshot/notices changes plus an untracked datapath CI workflow assuming a
   `datapath/core` layout. This document describes HEAD as the baseline and
   flags working-tree items inline — reconcile before M2 planning locks file
   names (notably `IShizukuTetherService` in proguard vs any AIDL name chosen).
2. **Leak window is structural**: datapath starts before VPN binding and
   before downstream verification in Shizzi’s `bringUp()`; VPN-loss detection
   is ~10 s; upstream drift detection is 5 s polls over `dumpsys` text. None
   of this prevents packets bypassing the TUN before detection (PRD §8).
   Strict (“leak-proof”) labelling is not supported by this evidence.
3. **API 31/32 reality**: HopBridge minSdk 31 sits exactly where
   `setPreferTestNetworks` is usually absent (module-dependent on 32, absent
   on 31 stock per Shizzi’s compatibility doc). Expect most API 31/32 devices
   to be Standard-only; that is a correct outcome, not a bug.
4. **Hidden-API fragility**: every load-bearing call is `@TestApi`/`@hide`
   reflective (catalog in 1.1); OEM trims break individual paths. Resolution
   probing must stay in the read-only gate so failures degrade to Standard
   with a reason, never a crash loop.
5. **HiddenApiBypass scope/licence** (M2 decision, 1.7/3): app-process
   exemption `"Landroid/net/", "L"` is broad; dependency licence unverified.
   Shell-process-only resolution may avoid the dependency entirely.
6. **gomobile `@latest`** in Shizzi CI/build strings: pin it in HopBridge
   (PRD §9/§13) and re-derive the NDK pin for AGP 9.4.1 instead of copying
   `27.0.12077973` (tied to AGP 8.7.3).
7. **Shell UID vs VPN inclusion**: `android_setsocknetwork` success does not
   prove the socket egresses via the intended VPN node (per-app VPNs may
   exclude shell/app). M3 needs a datapath egress probe before ACTIVE.
8. **Shizuku death on Wi-Fi change** (wireless-debugging ADB drops when the
   hotspot changes Wi-Fi — Shizzi README troubleshooting): enhanced sessions
   must treat helper death as teardown-required, with the recovery machine
   (1.7) only re-binding after explicit re-verification.
