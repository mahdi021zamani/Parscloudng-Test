# PARSCLOUD Lantern integration findings — 2026-12-05

## Source of truth

- Upstream repository: `mbm110/MSN-GUARD`
- Tag: `v3.4.5`
- Tag commit: `060ab68b1c9d695d49a5780dbc5c23a3c6fa42b4`
- This note is based on the v3.4.5 Kotlin service/engine and Gradle/native build files, not only README descriptions.

## Corrected data-path conclusion

Do not rely on the introductory comment at the top of `LanternEngine.kt` or older comments describing a `novpn` SOCKS bridge. The v3.4.5 build script explicitly says the `novpn` tag is gone and builds Radiance with its real TUN inbound. The actual service flow in `MsnGuardVpnService.startLanternTunnel()` is:

1. Arm a generation-scoped Lantern connection attempt.
2. Start the Radiance sidecar process and wait for its private control API.
3. Start the TUN handoff listener **before** issuing `POST /connect`.
4. Radiance requests a TUN by sending an `OPEN` message and serialized `TunOptions` through its private Unix socket.
5. Kotlin builds the Android `VpnService.Builder` from the engine-provided addresses, MTU, DNS, routes and exclusions; it calls `establish()`.
6. The resulting `ParcelFileDescriptor` is sent to the sidecar using `SCM_RIGHTS`.
7. Radiance owns the data plane. Lantern does not route through PARSCLOUD's HEV SOCKS bridge.

The source itself documents that this is a split-process equivalent of the reference app's `openTun(tunOptions)` callback. There is one Android `VpnService`; the native sidecar is not a second Android VPN service.

## Native build requirements found in v3.4.5

- Gradle task: `buildLanternSidecar`, attached to `preBuild`.
- Build script: `core/lanternbridge/build-android.sh`.
- Go toolchain pin: `go1.26.10`.
- Android NDK: `26.3.11579264`.
- CGO Android PIE executable, built as `./cmd/lanternsidecar`.
- Build tags: `with_gvisor,with_quic,with_wireguard,with_utls,with_grpc`.
- Radiance module pin in `go.mod`: `v0.0.0-20261121161923-0c920c73b969`, but a local `replace` points at `core/lanternbridge/third_party/radiance`.
- A full tree comparison against upstream commit `0c920c73b969be7e2e9a70f6b9591bb892b7e754` found 429 upstream files, 431 vendor files, 10 modified files and two added files. The fork delta includes Iran-pool fail-closed filtering, persisted manager filtering, IPv6/rule-set changes, dependency pins, and the Android gVisor + endpoint-independent NAT patch. It is not safe to treat this as a one-file patch.
- The script verifies Go modules and runs local Go tests before compiling Android sidecars.
- Upstream Gradle packages the sidecar as `liblantern.so` under `jniLibs` and uses legacy native-library packaging because it executes the PIE from `nativeLibraryDir`.

The script currently builds arm64-v8a, armeabi-v7a and x86_64. PARSCLOUD should initially target arm64-v8a only, matching the current test APK.

## PARSCLOUD integration boundary

Current PARSCLOUD flow in the combined test branch:

- `CoreVpnService.startSession()` calls `setupVpnService()`.
- `setupVpnService()` establishes the app's VPN interface and calls `runTun2socks()`.
- When HEV is enabled, `TProxyService` passes that descriptor to `hev-socks5-tunnel`.
- `startService()` then calls `CoreServiceManager.startCoreLoop(mInterface)`, which launches the current Xray/Aether path.

This path cannot be reused unchanged for Lantern. Lantern's engine must request its own TUN plan dynamically. If PARSCLOUD pre-establishes the regular TUN and starts HEV first, it creates the wrong ownership/data path for Radiance.

The implementation therefore needs a transport-specific service branch **inside the existing single `CoreVpnService`**, not a second `VpnService` and not a second parallel VPN. The Lantern branch must:
- skip the normal pre-established TUN + HEV startup;
- start the Radiance sidecar and TUN handoff listener;
- establish a fresh Android TUN only when Radiance sends `OPEN`;
- keep the returned descriptor owned by the active PARSCLOUD session;
- route stop/revoke/replacement through the existing session gate and teardown serialization;
- stop the sidecar and handoff thread before closing its TUN descriptor;
- never call `CoreServiceManager.startCoreLoop()` for a Lantern session;
- preserve the existing V2Ray/WireGuard path byte-for-byte where practical.

The current PARSCLOUD `CoreVpnService` uses a non-null `lateinit mInterface`, always starts HEV when configured, and the shared stop path always stops HEV and the Xray/Aether core. These assumptions must be split carefully before a Lantern session can be safe.

## Proposed implementation sequence

1. **Engine source pin:** pin upstream Radiance as a Git submodule at
   `0c920c73b969be7e2e9a70f6b9591bb892b7e754` and preserve the exact 12-file
   GPL-3.0 v3.4.5 vendor overlay under `V2rayNG/lantern/radiance-overrides`.
   Do not copy the AGPL-3.0 `core/lanternbridge` adapter wholesale.
2. **Source verification:** run the overlay hash checks and Go regression tests
   for `vpn`, `servers` and `backend`. Keep the exact dependency pins and
   license notices.
3. **PARSCLOUD-owned sidecar:** implement the small Go bridge independently
   against Radiance's public backend/platform interfaces, then build only
   arm64-v8a. Use a private app data directory and private control channel;
   never expose a control listener beyond loopback.
4. **Android handoff adapter:** implement generation cancellation and the
   engine-driven TUN handoff protocol with explicit descriptor ownership.
4. **Service lifecycle:** add a mutually exclusive transport/session mode to the existing CoreVpnService. Lantern uses its engine-provided TUN options; V2Ray/WireGuard continue through the existing HEV/CoreServiceManager path.
5. **UI selection:** expose Lantern as a separate method only after the service path builds. Do not alter the V2Ray or WireGuard source tabs.
6. **Tests:** build, install as a parallel package, connect/disconnect/reconnect Lantern, cancel subscription in background, test 24-hour offline-grace logic, force-stop/kill sidecar, replace sessions during startup, then regression-test V2Ray and WireGuard.

## Current safety status

- The Draft PR now includes isolated Kotlin parser/route-plan/session groundwork, unit tests, a pinned Radiance submodule and the exact 12-file vendor overlay.
- The corrected Kotlin/Gradle CI passed at commit `ee74c9d2ac1d87f70491be0786545b35580ba3cf`.
- The dedicated Radiance source-overlay workflow is being validated. Its first attempts exposed and corrected two setup issues: preserving the pre-existing submodule entries and adding the overlay files to the Git tree.
- No Lantern runtime connection path, APK, UI tab, Worker, D1, Build 137, Production Worker, or existing test APK has been changed.
- Do not merge this PR or start a production deployment as part of the Lantern experiment.
- License notices and distribution obligations must be reviewed before publishing. Repository-level licenses do not by themselves determine the license of every vendored dependency; inspect each component and the exact local modifications.


## Additional source-integrity checks

A comparison of the vendored `vpn/boxoptions_default.go` against upstream Radiance commit `0c920c73b969` confirms a material Android-specific patch:

- Upstream checks the Android kernel version and uses the system TUN stack on kernels at or above 5.10, falling back to gvisor on older/unknown kernels.
- MSN-GUARD's vendored copy forces `tunOpts.Stack = "gvisor"` on Android and enables `EndpointIndependentNat`, because its split-process TUN-FD handoff reportedly loses app TCP when the system stack is selected.
- This is not a cosmetic change. Do not replace the vendored source with the Go proxy module without carrying and testing this patch.

There is also a stale-notice mismatch:
- `THIRD_PARTY_NOTICES.md` still reports Radiance revision `0f837799e530773ac50e175d9924314e6964d764`, Go module `v0.0.0-20261114050550-0f837799e530`, and the old `novpn` SOCKS bridge.
- The active `core/lanternbridge/go.mod` pins `v0.0.0-20261121161923-0c920c73b969` and replaces that module with `./third_party/radiance`.
- The active build script uses the real TUN inbound, not the old `novpn` build tag.

Before any binary is distributed, regenerate/reconcile third-party notices from the exact vendored tree and its transitive module graph. Treat the notices file as stale documentation, not as the authoritative source pin.
