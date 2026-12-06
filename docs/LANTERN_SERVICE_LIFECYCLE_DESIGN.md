# PARSCLOUD Lantern service lifecycle design

Status: design checkpoint only. No runtime integration is implemented by this document.

## Verified baseline

- The isolated workflow `.github/workflows/lantern-sidecar-build.yml` completed successfully for MSN-GUARD v3.4.5 / Radiance on `arm64-v8a`.
- The build artifact is `PARSCLOUD-Lantern-v3.4.5-arm64-sidecar-proof` (CI proof only; not an APK).
- PARSCLOUD has one Android `CoreVpnService` that owns the `VpnService` lifecycle and currently establishes a TUN in `setupVpnService()`, starts HEV through `runTun2socks()`, then starts Xray/Aether via `CoreServiceManager.startCoreLoop(mInterface)`.
- Lantern/Radiance follows a different contract: the sidecar requests a TUN with its own options, and the Android adapter establishes that TUN and passes the descriptor to the sidecar over the private Unix-socket handoff. Therefore the ordinary PARSCLOUD TUN + HEV + Xray/Aether startup path must not run for a Lantern session.

## Non-negotiable invariants

1. Keep one Android `VpnService`; do not add a second VPN service.
2. Keep the existing V2Ray and WireGuard/Aether paths behaviorally unchanged.
3. Keep the shared subscription/session gate, foreground notification, user stop, Android revoke, Always-on policy, and background subscription monitor.
4. Only one transport engine may own a session. A Lantern session must never start HEV, Xray, or Aether.
5. The Lantern sidecar must be stopped and confirmed exited before closing the TUN descriptor it received.
6. A failed Lantern startup must unwind only resources acquired by Lantern and must finish the same session gate teardown path.
7. Do not silently fall back from Lantern to V2Ray/WireGuard; report the correct startup failure.
8. Keep the current app's V2Ray/WireGuard defaults and selected profile behavior intact.

## Required service refactor before enabling Lantern

The existing service assumes `mInterface` is established before `startService()`, and its teardown unconditionally stops HEV and calls `CoreServiceManager.stopCoreLoopAndAwait()`. Those assumptions are incompatible with Radiance's engine-requested TUN flow.

Introduce an explicit per-session engine discriminator (for example `V2RAY`, `AETHER`, `LANTERN`) resolved from the selected source/profile before tunnel setup. Do not infer the mode from display labels.

Refactor startup into two mutually exclusive paths while retaining the shared session gate:

- V2Ray/Aether: current `setupVpnService()` -> HEV setup -> `CoreServiceManager.startCoreLoop(mInterface)` path, unchanged.
- Lantern: start the pinned sidecar and its local IPC listener; wait for its `OpenTun` request and validated `TunOptions`; build and establish the Android TUN from those options; transfer the FD using `SCM_RIGHTS`; then await the sidecar's explicit ready signal. Do not call `runTun2socks()` or `CoreServiceManager.startCoreLoop()`.

Use a session-scoped resource holder rather than a single `lateinit mInterface` as the implicit owner. It must track the TUN descriptor, sidecar process, IPC socket, and startup completion independently. Ownership transfer and close semantics must be explicit and idempotent.

Teardown must branch by the recorded engine type:

- V2Ray/Aether: preserve the current HEV stop, `CoreServiceManager.stopCoreLoopAndAwait()`, then close-TUN ordering.
- Lantern: request graceful sidecar shutdown; wait for sidecar exit with a bounded timeout; if needed terminate it; close the IPC channel; only then close the app-owned TUN descriptor. No HEV or CoreServiceManager stop calls for Lantern.
- Both: preserve subscription-monitor cancellation, LAN-sharing policy (unless explicitly unsupported for Lantern), session-gate completion/promotion, notification and UI state.

## Android and native integration checks

Before a device APK is considered:
- Package the executable as an executable PIE in `jniLibs/arm64-v8a` with executable permissions preserved; verify Android linker compatibility and required shared libraries.
- Verify sidecar process startup, private socket path permissions, stale socket cleanup, process death handling, and no duplicate sidecar on sticky service recovery.
- Validate all `TunOptions` before using them in `VpnService.Builder`; reject unsupported addresses/routes/DNS/MTU cleanly.
- Confirm the FD handoff works on Android API 29+ (current app minSdk 29) and that FD ownership is never duplicated/closed too early.
- Test screen-off, network handover, process death, service revoke, Always-on restart, user stop during startup, subscription revocation, offline grace, and rapid stop/start replacement.
- Run the existing session-gate, license, source-tab, and V2Ray/Aether regression suites.

## Next implementation slices

1. Pin/import only the Radiance engine and its required bridge source with license/notice inventory. Keep upstream source separate from PARSCLOUD-owned adapter code.
2. Connect Android as the persistent client to the sidecar-owned handoff socket; do not introduce a competing Android listener.
2. Build the sidecar as part of the Android build for the supported ABI and verify the produced APK contains the expected executable. Keep this build-only change isolated.
3. Implement and test the IPC/TUN adapter independently of `CoreVpnService`.
4. Add the engine discriminator and session-scoped resource holder, with unit tests for ownership/teardown ordering.
5. Wire the mutually exclusive Lantern lifecycle into `CoreVpnService` behind a test-only feature gate; run all existing regression tests before enabling the UI tab.
6. Add the Lantern UI/source selection only after lifecycle and device tests pass.

No merge, production deployment, or changes to Build 137/139 are authorized by this design checkpoint.
