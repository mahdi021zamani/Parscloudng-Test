#!/usr/bin/env bash
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RADIANCE="$HERE/radiance"
OVERRIDES="$HERE/radiance-overrides"
EXPECTED_COMMIT="0c920c73b969be7e2e9a70f6b9591bb892b7e754"

if [[ ! -d "$RADIANCE/.git" && ! -f "$RADIANCE/.git" ]]; then
  echo "Radiance submodule is missing; initialize submodules first" >&2
  exit 1
fi
actual_commit="$(git -C "$RADIANCE" rev-parse HEAD)"
if [[ "$actual_commit" != "$EXPECTED_COMMIT" ]]; then
  echo "Unexpected Radiance commit: $actual_commit (expected $EXPECTED_COMMIT)" >&2
  exit 1
fi
verify_blob() {
  local expected="$1" file="$2" actual
  actual="$(git hash-object "$OVERRIDES/$file")"
  [[ "$actual" == "$expected" ]] || {
    echo "Overlay hash mismatch for $file: $actual (expected $expected)" >&2
    exit 1
  }
}
while IFS=' ' read -r expected file; do
  [[ -z "$expected" ]] && continue
  verify_blob "$expected" "$file"
done <<'MANIFEST'
dbb842815011e1c39adf04cb68fd664925243291 backend/radiance.go
e9863decdb366a66002f3e953570cb1590ca44cd go.mod
23c1456a3734e0b96717be2d0f2165084b76dd87 go.sum
65d9f11feaa19ca20f50bffdf2daffd74c05dd04 servers/manager.go
be9b22e1c6690c1262fdc7021a234a5d605514e6 servers/manager_test.go
21dc036874af81c2c2634c8783b980e9bce982e4 vpn/boxoptions.go
b3f9e25fa3e600f4a989c69c28f853dd86c47724 vpn/boxoptions_default.go
290f032d99915a90763d63fdc6d928d35a095e7a vpn/boxoptions_test.go
915fbcd83517731327ab73c81354c7f119257440 vpn/boxoptions_tun_test.go
f94e4d71ca8911a85dba352ee717e3392478d892 vpn/hostaccess.go
279bc0bae91272fbfbe3816049428a63c589fe14 backend/probe_staging.go
d15c5077a451c88894ed94d13268aa30fdba9301 vpn/pool_pin_test.go
MANIFEST
# Both manifests intentionally carry identical blob IDs: the overlay is copied
# byte-for-byte, then verified again inside the pinned upstream worktree.
cp -a "$OVERRIDES/." "$RADIANCE/"
while IFS=' ' read -r expected file; do
  [[ -z "$expected" ]] && continue
  actual="$(git hash-object "$RADIANCE/$file")"
  [[ "$actual" == "$expected" ]] || {
    echo "Applied file mismatch for $file: $actual (expected $expected)" >&2
    exit 1
  }
done <<'MANIFEST'
dbb842815011e1c39adf04cb68fd664925243291 backend/radiance.go
e9863decdb366a66002f3e953570cb1590ca44cd go.mod
23c1456a3734e0b96717be2d0f2165084b76dd87 go.sum
65d9f11feaa19ca20f50bffdf2daffd74c05dd04 servers/manager.go
be9b22e1c6690c1262fdc7021a234a5d605514e6 servers/manager_test.go
21dc036874af81c2c2634c8783b980e9bce982e4 vpn/boxoptions.go
b3f9e25fa3e600f4a989c69c28f853dd86c47724 vpn/boxoptions_default.go
290f032d99915a90763d63fdc6d928d35a095e7a vpn/boxoptions_test.go
915fbcd83517731327ab73c81354c7f119257440 vpn/boxoptions_tun_test.go
f94e4d71ca8911a85dba352ee717e3392478d892 vpn/hostaccess.go
279bc0bae91272fbfbe3816049428a63c589fe14 backend/probe_staging.go
d15c5077a451c88894ed94d13268aa30fdba9301 vpn/pool_pin_test.go
MANIFEST
echo "Radiance $EXPECTED_COMMIT plus the exact MSN-GUARD v3.4.5 vendor overlay is ready."
