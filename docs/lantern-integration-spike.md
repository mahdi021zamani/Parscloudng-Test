# PARSCLOUD Lantern Integration Spike

Status: architecture-only preparation. No runtime code, UI, native binary, Worker, D1, or production configuration is changed in this branch.

Base: combined test branch commit 38f085fcb6279b8d34a4b96ef49be6c4770d6c73.
Reference inspected: mbm110/MSN-GUARD, tag v3.4.5.

## Findings from the reference source

- LanternEngine.kt launches a separate Android PIE sidecar executable named liblantern.so.
- lanternsidecar/main.go exposes a private loopback control API and a Unix-domain TUN handoff socket.
- Radiance/sing-tun requests TUN options during connect. Android VpnService builds the interface from those options and returns the descriptor using Unix SCM_RIGHTS.
- The current v3.4.5 build script no longer uses the old novpn proxy-only design. It compiles the full TUN inbound with gVisor. Some comments near the top of LanternEngine.kt still describe the earlier SOCKS/HEV design and are stale; implementation decisions must follow the Go source and build script, not those comments.
- The reference app has a separate TUN builder path for Lantern. It does not start a second Android VpnService.
- The reference Android bridge includes custom interface discovery because Android restricts unprivileged netlink access; this is platform-specific and must be validated on Android 16.

## PARSCLOUD architecture observed

- CoreVpnService is the single Android VpnService, currently running in :RunSoLibV2RayDaemon.
- It establishes mInterface, then calls runTun2socks(); depending on settings this starts HEV.
- CoreServiceManager.startCoreLoop(mInterface) starts the existing Xray/Aether path.
- HEV is controlled through Tun2SocksControl / TProxyService; native core shutdown and TUN descriptor closure are coordinated in stopAllService().
- Subscription background monitoring is already hosted in CoreVpnService; Lantern must remain inside this same service/session ownership model so cancellation and the 24-hour offline grace continue to work.

## Proposed isolated design

1. Add an explicit tunnel mode (V2RAY, WIREGUARD, LANTERN) without changing existing V2Ray or WireGuard source/feed behavior.
2. Keep exactly one Android VpnService. Lantern mode must not start HEV, Xray, or Aether for the same TUN session.
3. Launch a separately built Radiance sidecar in the existing daemon process/UID. Keep its data, logs, control socket, and device identity under the app-private files directory.
4. Implement a PARSCLOUD-owned Kotlin/Go adapter for the control API and TUN handoff. Do not copy the full MSN-GUARD application or its unrelated modules.
5. For each engine TUN request, parse and validate MTU, addresses, routes, DNS, and IPv6 options; establish the Android interface; transfer the fd with SCM_RIGHTS. Reject malformed or unsupported options safely.
6. Tie every connect/stop/reconnect operation to the existing service session ID/generation. A stale Lantern attempt must never close a newer session's TUN.
7. On stop, revoke, timeout, or process exit: stop Radiance first, wait for its shutdown, then close the descriptor and finalize the service session.
8. Keep the existing subscription validation loop and WorkManager fallback unchanged. A server rejection stops the exact active Lantern session; a transient network error respects the existing 24-hour offline grant.
9. Initially target ARM64 only (the user's current test device). Expand ABI coverage only after the ARM64 lifecycle is stable.

## Dependency and license checks

- PARSCLOUD repository root contains GPL-3.0.
- MSN-GUARD third-party notices identify Radiance as GPL-3.0. GPL-3.0 can be combined with AGPL-3.0 under GPLv3 section 13, but copied MSN-GUARD wrapper code carries its own source-license obligations. Prefer writing a PARSCLOUD adapter independently and preserving Radiance license/copyright notices.
- The reference Radiance pin needs reconciliation before vendoring: THIRD_PARTY_NOTICES.md names revision 0f837799e530773ac50e175d9924314e6964d764, while core/lanternbridge/go.mod requires upstream revision 0c920c73b969be7e2e9a70f6b9591bb892b7e754 and replaces it with third_party/radiance. GitHub's upstream compare confirms 0f837 is an ancestor of 0c920 with 36 commits between them. The vendored tree also contains an Android-specific gVisor adaptation. Do not assume the notice pin, module pin, and vendored tree are identical; establish the exact vendored source base and local patch before adopting it.
- The reference has a local Radiance fork/patch forcing gVisor for Android sidecar operation. Determine the exact patch and its license before adopting it.
- Generate a complete dependency/license inventory for the final APK and preserve required notices/source availability.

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

This branch is based on the combined test branch only. Do not merge it into the main feature branch, do not change Build 137 or Production, and do not deploy or modify the Cloudflare Worker/D1. The next code phase should begin only after the Radiance revision/patch and TUN handoff contract are pinned and reviewed.