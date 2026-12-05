# Lantern upstream maintenance and update procedure

This document defines how PARSCLOUD should track future MSN-GUARD/Radiance changes without copying an entire application or coupling Lantern updates to V2Ray/WireGuard.

## Verified source snapshot

- Reference repository: `https://github.com/mbm110/MSN-GUARD`
- Reference tag: `v3.4.5`
- Reference commit: `060ab68b1c9d695d49a5780dbc5c23a3c6fa42b4`
- Supplied source archive: `MSN-GUARD-3.4.5.zip`
- SHA-256 of supplied archive: `9f54acbbb4bc41a99e74426f27f2a1cc5a4697a4b8bbcdbe59503ee64e4c3186`

The archive's key files were compared against GitHub's v3.4.5 tag using Git blob hashes. These match exactly:

| File | Git blob SHA |
|---|---|
| `app/src/main/java/com/msnguard/vpn/LanternEngine.kt` | `b56321e127a96a946925ede92664683526480239` |
| `app/src/main/java/com/msnguard/vpn/MsnGuardVpnService.kt` | `d0c4731ed4b9b5d9592d475ec4eb46150b65ff3a` |
| `app/build.gradle.kts` | `134d1b6cdf86b7a8c84b9bac9331dd92a9eccfc5` |
| `core/lanternbridge/build-android.sh` | `7606423135518c9f778f49de52884ea17209ad0f` |
| `core/lanternbridge/go.mod` | `9e8ea6ea19b3a4f6e297ad46a3dd4ad8b75566ac` |

This establishes provenance for the inspected snapshot. It does not mean every file in the archive has been independently audited.

## Radiance pin and local Android behavior

The bridge's `go.mod` declares:

- Go module: `github.com/getlantern/radiance`
- Upstream module version: `v0.0.0-20261121161923-0c920c73b969`
- Local source override: `replace github.com/getlantern/radiance => ./third_party/radiance`

The vendored Radiance tree is therefore the source actually compiled; changing only the Go module version will not update the vendored code.

The inspected Android-specific behavior in `third_party/radiance/vpn/boxoptions_default.go` forces the TUN stack to gVisor on Android and enables endpoint-independent NAT. The corresponding file SHA-256 in the supplied archive is:

`67cb6f32f57be14f328156092a37d7b8e178f709409c791ec480db7b4c09a45f`

Treat this as a locally maintained patch that must be reviewed on every upstream bump. Do not silently overwrite it with an upstream copy. The full vendored tree must be diffed against the newly selected upstream commit before declaring the update complete.

## Important stale-comment warning

The supplied source contains stale or contradictory comments. For example, the Gradle comment still describes the old `novpn`/SOCKS topology, while the active Android build script says the `novpn` tag is gone and builds the real TUN inbound. The Kotlin service/engine and Go handoff implementation must be treated as the behavior source of truth; comments and old notices must be reconciled before importing.

Do not base the PARSCLOUD architecture on a stale comment or on README prose alone. Re-check the active control API, TUN handoff, descriptor ownership, stop sequence, and data path at every upstream update.

## Recommended PARSCLOUD module boundary

Keep three layers separate:

1. **Radiance engine snapshot** — upstream Go engine and its required vendored dependencies, pinned to an exact commit/version and kept under a dedicated Lantern directory.
2. **PARSCLOUD-owned adapter** — process start/stop, private control channel, TUN handoff, generation/cancellation handling and Android descriptor ownership. Implement this adapter for PARSCLOUD rather than copying unrelated MSN-GUARD app/service code.
3. **PARSCLOUD VPN integration** — a mutually exclusive Lantern transport mode in the existing single `CoreVpnService`. It must not start the ordinary HEV/Xray/Aether data path for a Lantern session. V2Ray and WireGuard must retain their current route and teardown behavior.

Keep the upstream engine, the local Android patch, and PARSCLOUD adapter in separate directories. Do not scatter Radiance-specific changes through V2Ray/WireGuard classes.

## Repeatable update procedure

For each new MSN-GUARD or Radiance release:

1. Create a new update branch from the latest approved PARSCLOUD test baseline. Never update Production or overwrite a known-good APK.
2. Record the upstream tag, immutable commit SHA, archive SHA-256, Go module version, Go toolchain, NDK version, build tags, and all relevant source hashes.
3. Fetch the new upstream source into a temporary comparison directory. Do not replace the current pinned source in place.
4. Diff the complete old and new Radiance trees, including local modifications. Classify every local delta as still required, superseded upstream, or no longer applicable.
5. Re-apply local Android patches as explicit patch files or narrowly scoped documented changes. Avoid editing vendored files without a reproducible patch.
6. Review the Go bridge API and TUN handoff protocol separately from the Radiance engine. If the protocol changes, update the PARSCLOUD adapter in its own commit.
7. Update dependency locks and notices from the exact selected tree. Do not infer licenses from the repository's top-level license alone; inspect each vendored component and its license.
8. Build the arm64 sidecar and APK in CI. Preserve build logs and generated binary hashes.
9. Test Lantern connect/disconnect/reconnect, failed startup cleanup, sidecar death, session replacement, subscription rejection in background, and 24-hour offline-grace behavior.
10. Run V2Ray and WireGuard regression tests. An engine update is not accepted merely because the Lantern APK compiles.
11. Keep the update as a Draft PR until the source diff, licenses/notices, CI, and real-device tests are reviewed. Keep the previous pinned revision available for rollback.

## License and provenance handling

The supplied MSN-GUARD repository declares AGPL-3.0. The vendored Radiance source has its own GPL-3.0 license. Do not copy the MSN-GUARD Kotlin service or bridge wholesale into PARSCLOUD as if it were permissively licensed. Prefer a PARSCLOUD-owned adapter based on the documented protocol and keep Radiance's own license/copyright notices intact. Before distributing a combined APK, review the exact dependency graph, notices, corresponding-source obligations, and compatibility with PARSCLOUD's existing GPL-3.0 licensing. This is an engineering record, not legal advice.

## Current implementation status

This is an updateability/provenance plan only. It does not import binaries or runtime code, change Gradle, modify the VPN service, alter Worker/D1, or deploy anything. The next implementation phase should import and pin the engine source and build it in isolation before touching the active VPN lifecycle.
