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
failure. The workflow has now been corrected to reproduce the repository's
pinned native build/download steps. The corrected run must pass before the
parser is considered verified.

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

## Critical service integration finding

The existing `VpnServiceSessionGate.Start` currently carries only session
identity, start identity, origin, recovery identity and sticky-recovery state.
It does not carry a connection-engine discriminator. `MmkvManager.beginServiceSession()`
persists the numeric session identity but no engine metadata. The
`LauncherManager.startContextService()` path also requires a selected and
decodable V2Ray profile before it creates the VPN-service intent, and it
chooses VPN vs proxy/root from global settings. A Lantern entry point therefore
needs a dedicated VPN-only start path; it must not overwrite the selected
V2Ray profile or route Lantern through proxy/root modes.

`CoreVpnService.startSession` currently establishes the standard PARSCLOUD
TUN before calling `startService()`, and `startService()` unconditionally
starts `CoreServiceManager.startCoreLoop(mInterface)`. The ordinary setup
also starts HEV through `runTun2socks()`.

Therefore an eventual Lantern selection must be carried as part of the
session's durable identity/state, not as a transient UI-only flag. It must
survive:

- queued starts while an earlier session tears down;
- pending-session promotion;
- START_STICKY recovery;
- Android Always-on/system starts;
- subscription rejection and user stop;
- service recreation and stale-session protection.

Do not simply branch on a global preference at arbitrary points: a user
changing the selected tab while an old session is tearing down could cause
the old session to be restarted with a different engine. The mode must be
captured when the session is created and checked against the session ID.

## Safe next integration sequence

1. Finish and review parser unit-test CI.
2. Add durable per-session engine-mode storage and a strict intent/recovery
   resolver, with tests for null START_STICKY and Always-on starts.
3. Add a dedicated VPN-only LauncherManager entry point that does not require
   or overwrite a selected V2Ray profile.
4. Add a Lantern-only TUN Builder adapter that consumes the validated
   request and preserves PARSCLOUD app exclusions, metering, notification,
   license and routing policy.
5. Implement a bounded, cancellable LocalSocket handoff component with
   explicit descriptor ownership and generation checks.
6. Integrate the mutually exclusive Lantern lifecycle into CoreVpnService
   only after the above components have tests.
7. Verify V2Ray and WireGuard/Aether regression tests and device lifecycle
   scenarios before building an installable test APK.

No runtime connection mode or UI tab has been enabled by the parser work.
No Production, Worker, D1, Build 137 or Build 139 changes are included.
