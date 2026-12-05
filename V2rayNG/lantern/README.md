# PARSCLOUD Lantern engine source pin

This directory contains a clean upstream Radiance submodule plus the exact
GPL-3.0 vendor delta present in MSN-GUARD v3.4.5.

- Upstream Radiance commit: `0c920c73b969be7e2e9a70f6b9591bb892b7e754`
- Reference MSN-GUARD commit: `060ab68b1c9d695d49a5780dbc5c23a3c6fa42b4`
- Vendor override inventory: `RADIANCE_VENDOR_DELTA.md`
- Apply and verify: `./apply-radiance-overrides.sh`

Initialize with `git submodule update --init --recursive`, then run the
script from any working directory. It verifies the immutable upstream commit
and every overlay Git blob before and after applying the files.

The exact 12-file vendor overlay is now checked into
`radiance-overrides/`; the verification workflow applies it to the pinned
submodule and runs the changed Radiance package tests.

The engine is not yet wired into Gradle, an APK, or CoreVpnService. The
submodule and override layer are an isolated source-maintenance checkpoint.
