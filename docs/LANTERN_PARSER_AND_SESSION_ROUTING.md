# Lantern parser implementation and session-routing notes

Date: 2026-12-05

## Implemented isolated component

`V2rayNG/app/src/main/java/com/v2ray/ang/service/lantern/LanternTunRequestParser.kt`
contains a side-effect-free parser for the Radiance `TunOptions` JSON payload.
It does not create a Builder, establish a TUN, start a process, or touch
`CoreVpnService`.

It maps the exact v3.4.5 field names:

- `mtu`, `auto_route`
- `inet4_address`, `inet6_address`
- `dns_servers`
- `routes4`, `routes6`
- `excludes4`, `excludes6`
- `route_ranges4`, `route_ranges6`

Validation currently enforces:

- non-empty JSON object and maximum 64 KiB payload;
- MTU 576–9000 and correctly typed boolean/integer fields;
- IPv4 interface address is present (the current PARSCLOUD private-address
  and split-routing integration requires it);
- strict IP-literal parsing without DNS resolution;
- CIDR family and prefix-length checks;
- at most 64 prefixes per field and 8 DNS addresses;
- DNS entries must be literal IP addresses, not hostnames or URI schemes.

Duplicate entries are de-duplicated while preserving their first occurrence.
This is validation only: route overlap and PARSCLOUD policy reconciliation
must still happen in the Builder adapter before establishing the interface.

## Unit-test coverage

`V2rayNG/app/src/test/java/com/v2ray/ang/service/lantern/LanternTunRequestParserTest.kt`
covers valid dual-stack options, defaults, disabled auto-route, IPv6 minimum MTU, missing IPv4,
invalid MTU, non-integer MTU, hostnames in DNS, wrong address family,
invalid CIDR prefix, malformed/oversized payloads and excessive route count.

A focused GitHub Actions workflow
`.github/workflows/lantern-adapter-tests.yml` initializes the exact native
submodules, reproduces the pinned HEV and libv2ray AAR prerequisites from the
repository build workflow, then runs
`:app:testPlaystoreDebugUnitTest` and
`:app:compilePlaystoreDebugKotlin`.

The first attempt used a clean Gradle checkout without generated native inputs
and failed before compiling the new parser: existing `CoreNativeManager` and
`CoreServiceManager` imports could not resolve the Go-generated
`libv2ray.aar` classes. This was a CI setup failure, not a parser test
failure. The workflow now reproduces the pinned HEV and libv2ray AAR inputs.
The current corrected run also includes the route-planner tests; it must pass
before these components are considered verified.


## Android route-plan translation

`LanternTunBuilderPlan.kt` is a second pure component. It translates the
validated engine request into the route fields supported by the device API:

- API 33 and newer: use `routes4/routes6` and explicit
  `excludes4/excludes6`.
- API 29–32: use the engine's `route_ranges4/route_ranges6` compatibility
  fields; explicit exclusions are not added through the unsupported API.
- If the engine supplies no route list for an address family, use the
  corresponding default route only when that family has a TUN address.
- Keep the engine's DNS list, or the reference engine's local fallback
  `172.19.0.2`, when auto-route is enabled.
- With `auto_route=false`, keep interface addresses but add no DNS or routes.
- Reject Android versions below the app's minSdk 29.

This is still an engine-only route translation. The separate PARSCLOUD policy
overlay described in `LANTERN_TUN_HANDOFF_PROTOCOL.md` is not implemented
yet. The helper is not called by `CoreVpnService` and cannot establish a TUN.

## Engine-mode session groundwork

A pure `VpnEngineMode` model now defines `STANDARD_CORE` and `LANTERN`.
Missing/empty mode values preserve the legacy standard path; unknown explicit
values are rejected. `VpnServiceSessionGate.Start` carries this mode with a
default of `STANDARD_CORE`, so its existing `copy(recoversSession = ...)`
queue/promotion operations retain the captured mode. A pure `VpnEngineModeResolver` also defines how internal starts reconcile
intent and stored-session values, how START_STICKY recovery reads the stored
mode, and how Android Always-on reads the durable preference. Conflicting
intent and session values are rejected. Regression tests cover missing legacy
values, Lantern resolution, mismatches, queue promotion and system recovery.

The mode contract is now wired through the existing standard start path:
`MmkvManager.beginServiceSession` can persist a per-session mode and update
the preferred mode atomically; retirement removes the per-session record;
`LauncherManager` currently writes `standard-core` for existing starts;
`ServiceSessionContract.EXTRA_ENGINE_MODE` carries the value; and
`CoreVpnService.onStartCommand` resolves internal, null START_STICKY and
Always-on/system starts before constructing the gate request. The gate retains
the mode across pending promotion. Legacy sessions with no stored mode resolve
to `STANDARD_CORE`.

`CoreVpnService.startSession` now explicitly refuses a mode whose runtime is
not implemented and tears down that rejected owner without passing it to HEV
or Xray; a queued supported start can still be promoted. This is a fail-closed
guard, not a Lantern connection implementation. There is still no
Lantern-specific LauncherManager entry point or runtime branch. All current
entry points write `standard-core`, so normal behavior remains unchanged.
The next safe step is to add the dedicated VPN-only Lantern entry point only
alongside the mutually exclusive Lantern lifecycle.

## Current service integration state

The engine discriminator is now carried by `VpnServiceSessionGate.Start`.
`MmkvManager` persists a mode per session and a durable preferred mode;
`LauncherManager` currently records `standard-core` for all existing
V2Ray/WireGuard entry points. `ServiceSessionContract.EXTRA_ENGINE_MODE`
carries the mode to the service. Internal, null START_STICKY and Always-on
starts resolve the mode before the gate accepts the request.

The standard start path still establishes the normal PARSCLOUD TUN, starts
HEV and then starts the Xray/Aether core. `CoreVpnService.startSession`
rejects `LANTERN` before any of those resources are created, because the
Lantern runtime is not yet implemented. This fail-closed guard ensures a
future Lantern intent cannot accidentally enter the standard path.

The existing `CoreVpnService.stopAllService()` still unconditionally stops
HEV and calls `CoreServiceManager.stopCoreLoopAndAwait()`. It must be
refactored into mode-specific teardown before Lantern can own a session.
Likewise, `mInterface` remains the standard-path `lateinit` descriptor;
Lantern needs a separate session-scoped descriptor owner and handoff socket.

## Safe next integration sequence

1. Finish and review the focused parser, route-plan, session-gate and
   restart-policy unit-test CI.
2. Implement and test the PARSCLOUD policy overlay for routes, IPv6,
   per-app exclusions and platform features.
3. Add the independent, cancellable LocalSocket handoff component with
   bounded OPEN payloads, SCM_RIGHTS transfer, generation checks and explicit
   descriptor ownership.
4. Add the dedicated VPN-only LauncherManager entry point without requiring
   or overwriting a selected V2Ray profile.
5. Refactor CoreVpnService startup and teardown into mutually exclusive
   standard and Lantern resource paths while preserving the shared session,
   license and notification lifecycle.
6. Verify V2Ray and WireGuard/Aether regression tests and device lifecycle
   scenarios before building an installable test APK.

No runtime connection mode or UI tab has been enabled by the parser work.
No Production, Worker, D1, Build 137 or Build 139 changes are included.
