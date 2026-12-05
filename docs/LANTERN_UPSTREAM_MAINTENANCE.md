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

## Radiance pin and complete v3.4.5 vendor overlay

The bridge's `go.mod` declares:

- Go module: `github.com/getlantern/radiance`
- Upstream module version: `v0.0.0-20261121161923-0c920c73b969`
- Local source override: `replace github.com/getlantern/radiance => ./third_party/radiance`

The actual v3.4.5 vendored tree was compared file-by-file with the exact
upstream Radiance commit `0c920c73b969be7e2e9a70f6b9591bb892b7e754`.
The upstream tree has 429 files; the vendor tree has 431. No upstream files
are missing, but **10 files differ and two files are added**. This is a
material fork delta, not just one Android patch.

The exact 12-file vendor snapshot is now preserved in PARSCLOUD at
`V2rayNG/lantern/radiance-overrides/`, with a Git submodule pin at
`V2rayNG/lantern/radiance`. The overlay script
`V2rayNG/lantern/apply-radiance-overrides.sh` verifies the upstream commit
and all vendor blob hashes before and after applying the files.

The differences include:

- `backend/radiance.go`, `servers/manager.go`, and `vpn/hostaccess.go`:
  fail-closed Iran-pool filtering, persisted manager filtering, and pool
  consistency between the server manager, picker and tunnel.
- `vpn/boxoptions.go`: Iran-pool pinning, rule-set downloads routed through
  the tunnel, and early IPv6 rejection behavior.
- `vpn/boxoptions_default.go`: force gVisor on Android and enable
  endpoint-independent NAT. This is required by the split-process TUN FD
  handoff; the vendor comment records the reported TCP failure with the
  system stack.
- `go.mod` and `go.sum`: dependency pins changed to lantern-box 0.0.243
  and outline-sdk/x 0.3.0-lantern.2.
- Three changed test files and one additional pool-pin test preserve the
  fork's regression coverage. The added `backend/probe_staging.go` is
  protected by the `probe` build tag and is not included in production
  builds.

The upstream Radiance `LICENSE` file is byte-identical to the vendor copy
(Git blob `f288702d2fa16d3cdf0035b15a9fcbc552cd88e7`). Preserve the GPL-3.0
license and all notices. See `V2rayNG/lantern/RADIANCE_VENDOR_DELTA.md`
for the complete file/hash inventory.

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
5. Rebase the explicit 12-file overlay against the newly selected upstream
   commit. Re-evaluate every file; do not blindly copy the old overlay onto a
   new upstream version. Update its manifest hashes only after review.
6. Review the Go bridge API and TUN handoff protocol separately from the Radiance engine. If the protocol changes, update the PARSCLOUD adapter in its own commit.
7. Update dependency locks and notices from the exact selected tree. Do not infer licenses from the repository's top-level license alone; inspect each vendored component and its license.
8. Build the arm64 sidecar and APK in CI. Preserve build logs and generated binary hashes.
9. Test Lantern connect/disconnect/reconnect, failed startup cleanup, sidecar death, session replacement, subscription rejection in background, and 24-hour offline-grace behavior.
10. Run V2Ray and WireGuard regression tests. An engine update is not accepted merely because the Lantern APK compiles.
11. Keep the update as a Draft PR until the source diff, licenses/notices, CI, and real-device tests are reviewed. Keep the previous pinned revision available for rollback.

## License and provenance handling

The supplied MSN-GUARD repository declares AGPL-3.0. The vendored Radiance source has its own GPL-3.0 license. Do not copy the MSN-GUARD Kotlin service or bridge wholesale into PARSCLOUD as if it were permissively licensed. Prefer a PARSCLOUD-owned adapter based on the documented protocol and keep Radiance's own license/copyright notices intact. Before distributing a combined APK, review the exact dependency graph, notices, corresponding-source obligations, and compatibility with PARSCLOUD's existing GPL-3.0 licensing. This is an engineering record, not legal advice.

## Current implementation status

The Radiance submodule pin and exact v3.4.5 vendor overlay are now present in
the Draft PR. A dedicated source-check workflow initializes all submodules,
applies the overlay and runs the changed Radiance package tests. This is
source maintenance groundwork only: no Lantern sidecar has been integrated
into the PARSCLOUD APK, no runtime service path or UI tab has been added, and
no Worker/D1 or Production resources have been changed. The next phase is to
complete the source-check workflow, then implement the PARSCLOUD-owned Go
sidecar adapter and Android TUN handoff without copying the AGPL bridge.
