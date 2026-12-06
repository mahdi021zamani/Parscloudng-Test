# PARSCLOUD Lantern Integration Spike

Status: architecture-only preparation. No PARSCLOUD runtime code, UI, native binary, Worker, D1, or Production configuration is changed in this branch.

PARSCLOUD base: combined test branch commit 38f085fcb6279b8d34a4b96ef49be6c4770d6c73.
Reference: user-supplied source archive MSN-GUARD-3.4.5.zip (inspected locally). Archive SHA-256: 9f54acbbb4bc41a99e74426f27f2a1cc5a4697a4b8bbcdbe59503ee64e4c3186. The ZIP itself has no Git metadata, but the Git blob hashes of five key files (LanternEngine.kt, go.mod, README.md, THIRD_PARTY_NOTICES.md, app/build.gradle.kts) match the v3.4.5 tag exactly. Confirmed upstream tag commit: 060ab68b1c9d695d49a5780dbc5c23a3c6fa42b4.

## Important source-archive identity caveat

- app/build.gradle.kts declares versionName 3.4.5 and versionCode 538, consistent with the confirmed tag.
- The Kotlin source contains later internal change markers including 3.4.21, 3.4.29 and 3.4.30; these are implementation/change annotations inside the tagged source, not a reason to reject the confirmed tag identity.
- README.md still describes seven methods and does not list Lantern. THIRD_PARTY_NOTICES.md still describes the old novpn/SOCKS-only architecture and an older Radiance pin. Those documents are stale relative to the actual tagged implementation.
- The archive is therefore a verified v3.4.5 source snapshot, but its README and third-party notice text are not fully synchronized with the implementation. Use the actual build script and source code as architecture authority.

## Findings from the supplied source

- app/src/main/java/com/msnguard/vpn/LanternEngine.kt launches a separate Android PIE sidecar executable named liblantern.so. It does not load it as a JNI library.
- core/lanternbridge/cmd/lanternsidecar/main.go exposes a loopback control API protected by a random per-process bearer token, plus a private Unix-domain TUN handoff socket.
- core/lanternbridge/handoff.go relays engine TUN requests. Radiance serializes its TunOptions; the sidecar forwards OPEN to Kotlin; Kotlin builds Android VpnService.Builder from MTU, addresses, DNS, routes and exclusions; the app returns the established descriptor using SCM_RIGHTS.
- The engine drives TUN creation on demand. The handoff listener is armed before /connect; no TUN is pre-created. This avoids the earlier startup race.
- The sidecar build script uses tags with_gvisor,with_quic,with_wireguard,with_utls,with_grpc and does NOT include novpn. It builds the real TUN inbound. The SOCKS listener at 127.0.0.1:14986 is a local service/probe endpoint, not the main device traffic path.
- Android interface discovery is implemented using bionic getifaddrs via cgo because unprivileged netlink enumeration is restricted on Android.
- The current Android build task compiles the sidecar for arm64-v8a, armeabi-v7a and x86_64 using Go 1.26.10 and NDK 26.3.11579264, then packages liblantern.so under jniLibs. It is an executable PIE sidecar.
- Some comments and notices are stale and contradict the implementation: LanternEngine's opening comment and THIRD_PARTY_NOTICES still refer to novpn/SOCKS-to-HEV; the actual current build script and handoff implementation are full TUN. Do not copy stale comments as architecture.

## PARSCLOUD architecture observed

- CoreVpnService is the single Android VpnService, currently running in :RunSoLibV2RayDaemon.
- The existing V2Ray/Aether path establishes mInterface, then starts the current core and/or HEV TUN forwarding path.
- HEV is controlled through Tun2SocksControl / TProxyService; native core shutdown and TUN descriptor closure are coordinated in stopAllService().
- Subscription background monitoring is already hosted in CoreVpnService. Lantern must remain within this same service/session ownership model so cancellation and the 24-hour offline grace continue to work.

## Proposed isolated design

1. Add an explicit tunnel mode (V2RAY, WIREGUARD, LANTERN) without changing existing V2Ray or WireGuard source/feed behavior.
2. Keep exactly one Android VpnService. Lantern mode must not start HEV, Xray, or Aether for the same TUN session.
3. Build Radiance as a separately executed ARM64 PIE sidecar first. Keep its data, logs, control socket, and device identity under the app-private files directory.
4. Implement a PARSCLOUD-owned Kotlin/Go adapter for the control API and engine-driven TUN handoff. Do not copy the full MSN-GUARD application or unrelated modules.
5. For each engine OPEN request, parse and validate MTU, addresses, routes, DNS, exclusions and IPv6 options; establish the Android interface; transfer the fd with SCM_RIGHTS. Reject malformed or unsupported options safely.
6. Tie every connect/stop/reconnect operation to the existing service session ID/generation. A stale Lantern attempt must never close a newer session's TUN.
7. On stop, revoke, timeout, or process exit: cancel/stop Radiance, wait for its shutdown, then close the descriptor and finalize only the owning service session.
8. Keep the existing subscription validation loop and WorkManager fallback unchanged. A server rejection stops the exact active Lantern session; a transient network error respects the existing 24-hour offline grant.
9. Initially target ARM64 only for the first parallel test APK. Expand ABI coverage only after the ARM64 lifecycle is stable.

## Dependency and license checks

- PARSCLOUD repository root contains GPL-3.0.
- The supplied MSN-GUARD root LICENSE is AGPL-3.0; its vendored Radiance LICENSE is GPL-3.0. The archive's THIRD_PARTY_NOTICES.md states that combined-work compatibility, corresponding-source availability and notices need review. Separate process execution alone does not remove copyleft obligations.
- The archive's go.mod pins upstream Radiance v0.0.0-20261121161923-0c920c73b969 but replaces it with ./third_party/radiance. The notice file instead lists older revision 0f837799e530773ac50e175d9924314e6964d764. The source comments say the vendored fork is based on 0c920 and has an Android-specific gVisor change. Pin and diff the exact vendored tree before adoption.
- go.mod also replaces several dependencies with Lantern-maintained forks and a specific sagernet/gvisor revision. These replacements are part of the working build graph; copying only the Radiance folder is insufficient.
- Preserve GPL/AGPL texts, upstream copyright notices, dependency notices and source availability obligations. Generate a complete APK dependency/license inventory before any distribution.

## Required tests before any merge

- Gradle Kotlin compilation, Go unit tests, Android ARM64 sidecar build, APK signing and artifact inspection.
- Fresh install and parallel install; app startup with no Lantern selected.
- Connect/disconnect Lantern repeatedly; stop during connect; kill sidecar; restart after network handover.
- Verify DNS, IPv4, IPv6 policy, app allow/block lists, bypass LAN, and that no traffic escapes the TUN.
- Verify V2Ray and WireGuard still connect after Lantern has been used and after Lantern failure.
- Cancel subscription from the staging panel while Lantern is in background; confirm prompt stop.
- Offline test: no immediate stop while offline grant is valid; stop only after the grant expires.
- Verify stale-session protection and exact descriptor ownership.

## Safety boundary

This branch is based on the combined test branch only. Do not merge it into the main feature branch, do not change Build 137 or Production, and do not deploy or modify the Cloudflare Worker/D1. The next code phase should begin only after the source archive identity, Radiance vendored diff and dependency/license inventory are pinned and reviewed.