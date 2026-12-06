# Lantern source boundaries and license inventory

Date: 2026-12-05

## Scope

This document records the source and licensing boundary for the proposed
PARSCLOUD Lantern mode. It is an engineering inventory, not legal advice.
No runtime integration or APK change is made by this document.

## Verified upstream source

- Repository: https://github.com/mbm110/MSN-GUARD
- Tag: `v3.4.5`
- Exact commit: `060ab68b1c9d695d49a5780dbc5c23a3c6fa42b4`
- The supplied source archive was previously verified against this commit.
- Current `core/lanternbridge/go.mod` declares Go 1.26.10 and requires
  Radiance at `v0.0.0-20261121161923-0c920c73b969`.
- That module is replaced by `./third_party/radiance`; therefore the actual
  engine source compiled by the upstream bridge is the vendored Radiance tree,
  not a fresh download of the module at build time.
- The vendored tree contains an Android-specific change in
  `vpn/boxoptions_default.go` that forces the gVisor TUN stack. This is a
  functional patch and must not be silently lost during an engine update.
- The upstream Android build uses Go 1.26.10, NDK 26.3.11579264 and the tags
  `with_gvisor,with_quic,with_wireguard,with_utls,with_grpc`.

## License boundary

- MSN-GUARD repository root: AGPL-3.0 (root `LICENSE`).
- `core/lanternbridge`: AGPL-3.0 (the source tree also carries
  `core/LICENSE`).
- Vendored Radiance engine: GPL-3.0
  (`core/lanternbridge/third_party/radiance/LICENSE`).
- The repository includes additional third-party license material and a
  `THIRD_PARTY_NOTICES.md`; the complete dependency/license inventory still
  needs to be generated and reviewed before any distributable APK is produced.

The fact that the sidecar runs as a separate process does not, by itself,
settle whether the combined Android distribution is an aggregate or a
combined/derivative work. Do not rely on process separation as a blanket
license exemption. Confirm the final distribution and corresponding-source
obligations before release.

## Recommended PARSCLOUD boundary

1. Keep the Radiance engine isolated in a dedicated directory or pinned
   upstream source snapshot. Record its exact commit/module version, source
   hashes, Go toolchain, NDK and build tags.
2. Preserve the upstream GPL-3.0 license and all copyright/notices for the
   engine and its transitive dependencies.
3. Do not copy MSN-GUARD's AGPL-3.0 Kotlin or Go adapter files wholesale into
   PARSCLOUD. Implement a PARSCLOUD-owned adapter independently against the
   documented engine/platform contract. Keep its code, tests and lifecycle
   separate from the existing V2Ray/WireGuard paths.
4. Keep any local Radiance patch as a small, explicit patch with a test that
   proves the Android TUN stack selection. During an engine bump, rebase or
   re-evaluate that patch rather than overwriting the vendor tree blindly.
5. Generate a complete dependency notice/SBOM inventory for the exact APK
   build, preserve required license texts, and make the corresponding source
   and build instructions available as required by the applicable licenses.

## Stale upstream notice to avoid copying

At the verified v3.4.5 commit, `THIRD_PARTY_NOTICES.md` still describes an
older Radiance module pin and the old `novpn`/loopback SOCKS topology. The
current `core/lanternbridge/go.mod` and `build-android.sh` instead describe
a local vendored Radiance replacement and the real TUN handoff path.

There are also contradictory historical comments in the source:
`LanternEngine.kt` contains an older pre-staged-fd comment saying the TUN
must be sent before `/connect`, while its later 3.4.4 implementation comment
and actual `startTunHandoffService` code describe engine-driven OPEN requests.
Similarly, `cmd/lanternsidecar/main.go` has an old startup comment claiming
the app sends the fd before `/connect`, while the actual
`serveTunHandoff`/ `relayOneTunRequest` implementation waits for Radiance's
OPEN request and relays it to Android. The implementation and current
3.4.4+ protocol comments agree: Android connects the handoff socket, waits,
then establishes and transfers a TUN only after Radiance sends OPEN during
`ConnectVPN`.

Treat those old comments and the notice's architecture/version statements as
stale for v3.4.5; do not copy them into PARSCLOUD documentation without
correcting them.

## Release gate

Before producing or distributing an APK containing Lantern:

- review GPL-3.0 compatibility and the exact boundary between the independent
  PARSCLOUD adapter and Radiance;
- verify all transitive dependency licenses and notices;
- confirm source-offer/corresponding-source and build-script obligations;
- provide appropriate user-facing legal notices where required;
- obtain a qualified legal review if the distribution model or proprietary
  elements make the copyleft boundary uncertain.

No Production, Worker, D1, Build 137 or Build 139 changes are authorized by
this work.
