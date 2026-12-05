# Radiance v3.4.5 vendor overlay

Base repository: https://github.com/getlantern/radiance
Base commit: `0c920c73b969be7e2e9a70f6b9591bb892b7e754`
Reference MSN-GUARD commit: `060ab68b1c9d695d49a5780dbc5c23a3c6fa42b4`

A full Git-tree comparison found 429 upstream files and 431 files in the v3.4.5
vendored snapshot: no upstream files are missing, 10 existing files differ,
and two files are added. The added staging probe is build-tagged `probe` and
is not part of a production build; the pool-pin test is test-only.

This directory preserves the exact v3.4.5 vendor contents for every differing
or added path. `apply-radiance-overrides.sh` verifies the checked-out
Radiance commit, verifies each overlay's Git blob SHA-1, copies the overlay
onto the upstream tree, then verifies the resulting file hashes.

## Changed files and purpose

| Path | Vendor blob SHA | Reason |
|---|---|---|
| `backend/radiance.go` | `dbb842815011e1c39adf04cb68fd664925243291` | Iran-pool fail-closed filtering and backend pool pin |
| `servers/manager.go` | `65d9f11feaa19ca20f50bffdf2daffd74c05dd04` | Filter persisted server manager by selected pool |
| `vpn/boxoptions.go` | `21dc036874af81c2c2634c8783b980e9bce982e4` | Iran-pool outbound pin, rule-set download detour, early IPv6 rejection |
| `vpn/boxoptions_default.go` | `b3f9e25fa3e600f4a989c69c28f853dd86c47724` | Android gVisor TUN stack and endpoint-independent NAT |
| `vpn/hostaccess.go` | `f94e4d71ca8911a85dba352ee717e3392478d892` | Iran-pool filter and rejected-draw handling |
| `go.mod` | `e9863decdb366a66002f3e953570cb1590ca44cd` | Pin lantern-box 0.0.243 and outline-sdk x 0.3.0-lantern.2 |
| `go.sum` | `23c1456a3734e0b96717be2d0f2165084b76dd87` | Checksums for the dependency pins |
| `servers/manager_test.go` | `be9b22e1c6690c1262fdc7021a234a5d605514e6` | Regression tests for selected-pool load filtering |
| `vpn/boxoptions_test.go` | `555cac4880fcedd4f2a0217985a8513ef77c38ae` | Regression tests for IPv6 and routing policy |
| `vpn/boxoptions_tun_test.go` | `437a4d3f6d0c4adc0c693f01601db3c18ce47adc` | TUN IPv6 and route behavior tests |
| `backend/probe_staging.go` | `279bc0bae91272fbfbe3816049428a63c589fe14` | Test-only pool staging probe (`probe` build tag) |
| `vpn/pool_pin_test.go` | `d15c5077a451c88894ed94d13268aa30fdba9301` | Iran-pool rejection and selection tests |

The upstream Radiance `LICENSE` file is byte-identical to the v3.4.5 vendor
copy (Git blob `f288702d2fa16d3cdf0035b15a9fcbc552cd88e7`). Preserve that
GPL-3.0 license and all notices when building or distributing.

This overlay is a source snapshot, not yet wired into an Android APK or the
PARSCLOUD service lifecycle. Do not remove any patch without a deliberate
replacement and passing its regression tests.
