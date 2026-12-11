#!/usr/bin/env bash
set -euo pipefail

output="$(realpath -m "${1:?Usage: build-aar.sh OUTPUT.aar}")"
cd "$(dirname "$0")/.."
staging="$(mktemp -d)"
trap 'rm -rf "$staging"' EXIT

# Keep the verified Go module cache untouched and patch a temporary generator.
mobile_dir="$(go list -m -f '{{.Dir}}' golang.org/x/mobile)"
if [[ -z "$mobile_dir" ]]; then
    go mod download golang.org/x/mobile
    mobile_dir="$(go list -m -f '{{.Dir}}' golang.org/x/mobile)"
fi
cp -R "$mobile_dir" "$staging/mobile"
chmod -R u+w "$staging/mobile"
python3 scripts/isolate-bindings.py "$staging/mobile"

mkdir "$staging/bridge" "$staging/bin"
cp go.mod go.sum ./*.go "$staging/bridge/"
cd "$staging/bridge"
go mod edit -replace="golang.org/x/mobile=$staging/mobile"
export GOBIN="$staging/bin"
export PATH="$GOBIN:$PATH"
# gomobile builds from a generated module outside the project checkout.
export GOFLAGS="${GOFLAGS:+$GOFLAGS }-buildvcs=false"
go install -mod=readonly golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind

mkdir -p "$(dirname "$output")"
gomobile bind -target=android/arm64,android/arm -androidapi=24 \
    -javapkg=com.onetapvpn.mihomo -tags=cmfa,with_gvisor -trimpath -ldflags="-s -w" \
    -o "$staging/mihomo.aar" .
install -m 0644 "$staging/mihomo.aar" "$output"
