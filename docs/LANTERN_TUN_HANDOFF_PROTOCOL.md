# Lantern TUN handoff protocol — PARSCLOUD adapter contract

Date: 2026-12-05

This is an implementation-neutral protocol note derived from inspection of the
verified MSN-GUARD v3.4.5 source at commit
`060ab68b1c9d695d49a5780dbc5c23a3c6fa42b4`. It is not copied adapter source.
The PARSCLOUD implementation must be independently authored and tested.

## Ownership and ordering

- Android's existing PARSCLOUD `VpnService` remains the only component that
  calls `VpnService.Builder.establish()`.
- Radiance owns the Lantern data plane and requests a TUN only when its
  `OpenTun` callback runs during connection.
- PARSCLOUD must start the sidecar and its local handoff listener before
  issuing the engine connect request.
- Do not pre-establish a generic PARSCLOUD TUN for Lantern.
- The Android adapter parses the engine's serialized TUN options, validates
  them, builds the Android TUN from those options plus PARSCLOUD policy, then
  returns the resulting file descriptor to the waiting engine request.
- The Lantern path must not start HEV or the Xray/Aether core loop.
- On stop, cancel/disconnect the engine, stop and confirm sidecar exit, and
  only then close the Android-owned TUN descriptor. Teardown must be
  idempotent and safe under cancellation/revoke races.

## Observed wire contract

The reference implementation uses a private Unix-domain stream socket:

1. Sidecar sends one line: `OPEN <json-payload>\n`.
2. Android parses the JSON payload as engine TUN options.
3. On success, Android sends `OK <fd-number>\n` with the established TUN
   descriptor attached to that same Unix-socket message using
   `SCM_RIGHTS`.
4. On failure, Android sends `ERR <short-reason>\n` without a descriptor.
5. The sidecar reads the response with ancillary-data-aware receive logic;
   a normal buffered line reader is not sufficient for the message carrying
   the descriptor.
6. Requests are sequential on the connection. Tunnel restarts can issue a
   fresh OPEN request; the app must replace/close the old TUN only at the
   correct point in the serialized lifecycle.

The text fd number is diagnostic/protocol text only; the actual cross-process
descriptor transfer is the SCM_RIGHTS ancillary message. Never treat the
numeric fd string as a usable descriptor in the other process.

## TUN options observed in v3.4.5

The Android adapter in the reference source reads these fields:

- `mtu` (default observed: 1500)
- `auto_route` (default observed: true)
- `inet4_address`, `inet6_address`
- `dns_servers`
- `routes4`, `routes6`
- `excludes4`, `excludes6`
- `route_ranges4`, `route_ranges6`

Prefix arrays are CIDR strings. Android API level affects route handling:
modern Android supports explicit excluded routes; older versions need the
compatible route-range behavior. PARSCLOUD policy (LAN access, Iran bypass
and split tunneling) must be applied deliberately on top of the engine plan,
not by silently replacing the engine's address or DNS plan.

## Required validation before Builder.establish()

The independent adapter must reject malformed or unsafe requests before
creating a TUN:

- enforce a maximum JSON line/payload size and a bounded read deadline;
- require a sensible MTU range and validate every CIDR/prefix;
- validate IP family and DNS address literals; do not resolve arbitrary
  hostnames while parsing a TUN request;
- cap address, route, exclusion and DNS entry counts;
- reject unsupported or contradictory route combinations;
- ensure the engine-requested TUN address plan is compatible with PARSCLOUD's
  private-address/LAN/bypass policy;
- reject duplicate, overlapping or otherwise ambiguous routes where policy
  requires it;
- do not expose the handoff or control socket beyond the app's private UID
  boundary; use private directories and restrictive socket permissions;
- authenticate any separate control endpoint with a fresh per-process secret;
- never log the control secret or sensitive device/account data.

These are requirements for PARSCLOUD; they are not claims that the reference
implementation already enforces every item.

## PARSCLOUD policy overlay (must be preserved)

The current PARSCLOUD `CoreVpnService.configureNetworkSettings()` applies
user settings in addition to the basic tunnel interface:

- The interface IPv4 address comes from
  `SettingsManager.getCurrentVpnInterfaceAddressConfig()` and the normal
  interface MTU from `SettingsManager.getVpnMtu()`.
- When `SettingsManager.routingRulesetsBypassLan()` is true, IPv4 uses
  `AppConfig.ROUTED_IP_LIST` instead of a default route. Otherwise it uses
  `0.0.0.0/0`.
- IPv6 is only added when `PREF_IPV6_ENABLED` is enabled. In bypass-LAN mode
  the current route policy is `2000::/3` and `fc00::/18`; otherwise it is
  `::/0`.
- DNS comes from `SettingsManager.getVpnDnsServers()`.
- `configurePerAppProxy()` and `configurePlatformFeatures()` also apply
  selected-app rules, own-package exclusion, metering and optional HTTP proxy.

Lantern cannot blindly copy this setup because its interface addresses and
engine route plan are requested dynamically by Radiance. Before the Android
adapter calls `Builder.establish()`, it must compose the two sources
deliberately:

1. Keep the engine-requested interface addresses and MTU unless a documented,
   tested compatibility rule requires a constrained value.
2. Respect PARSCLOUD's IPv6 preference; do not install an IPv6 address or
   route when IPv6 is disabled in app settings.
3. When LAN bypass is enabled, preserve the current PARSCLOUD routed-IP
   allowlist rather than accepting an engine-provided IPv4 default route that
   would capture LAN/private destinations. When disabled, preserve the
   engine's requested routes (with the same safe default-route fallback as
   the reference adapter).
4. Apply the corresponding PARSCLOUD IPv6 bypass routes only when IPv6 is
   enabled.
5. Keep Radiance's requested DNS servers, or its documented local fallback
   `172.19.0.2` when none are supplied. Do not silently substitute the
   standard V2Ray DNS list; the Lantern engine's DNS routing/hijack behavior
   is different and must be device-tested.
6. Reuse PARSCLOUD's per-app proxy and platform feature configuration so
   the Lantern mode does not change which apps are included in the VPN.

The current `LanternTunBuilderPlan` only translates the engine's API-level
route fields; it does not yet apply this PARSCLOUD policy overlay and is not
wired to `CoreVpnService`. That is intentional: policy composition must be
implemented and unit-tested before the helper can establish a live TUN.

## Descriptor ownership and failure handling

- The Android process owns the original `ParcelFileDescriptor`.
- SCM_RIGHTS creates a descriptor in the sidecar process; that received fd
  must be validated and closed on every failed/stale path.
- Keep the Android descriptor alive until the send operation has completed.
- Handle partial writes, EOF, malformed replies, missing ancillary data,
  multiple received descriptors, timeout, app death and sidecar death.
- If more than one fd is received unexpectedly, close all extras.
- A failed OPEN must not leave a half-established interface or report
  CONNECTED.
- A stale connection attempt must never close or replace the TUN of a newer
  attempt; associate requests and teardown with a monotonically increasing
  session generation.
- On Android service revoke, always converge to a stopped state and close
  the correct descriptor exactly once.

## Test gates

### Protocol unit tests

- valid IPv4 and dual-stack option payloads;
- default and explicit MTU;
- empty DNS list and explicit DNS list;
- modern route/exclusion fields and legacy route-range fields;
- malformed JSON, oversized payload, invalid prefix, invalid IP, invalid MTU;
- missing fd, malformed ancillary data, extra fds, ERR reply, truncated line;
- timeout, EOF, reconnect and repeated OPEN requests.

### Android instrumentation/device tests

- Android Builder receives the engine's addresses, MTU, DNS and routes;
- establish failure leaves no active interface and reports a useful error;
- descriptor is transferred successfully and remains usable by Radiance;
- repeated connect/disconnect and engine-requested TUN replacement;
- stop during OPEN, stop during CONNECT, Android revoke and process death;
- Always-on VPN, notification, subscription rejection and offline-grace
  behavior remain correct;
- V2Ray and WireGuard/Aether startup and stop paths remain unchanged.

## Implementation boundary

Implement this as a dedicated Lantern adapter/service component. Do not copy
MSN-GUARD's AGPL-3.0 Kotlin/Go bridge files. Keep Radiance itself pinned and
separately licensed as documented in
`LANTERN_SOURCE_BOUNDARIES_AND_LICENSES.md`. This document does not authorize
a merge, release, Production change or modification of Build 137/139.
