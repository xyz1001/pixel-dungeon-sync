#!/usr/bin/env bash
set -euo pipefail

# Never run the upstream integration fixture against a production deployment.
usage() {
  printf 'Usage: bash %s test | build /absolute/path/to/new/sftpgo-binary\n' "$0" >&2
  exit 2
}

mode=${1:-}
case "$mode" in
  test) [[ $# == 1 ]] || usage ;;
  build)
    [[ $# == 2 && $2 == /* && ! -e $2 && ! -L $2 ]] || usage
    output=$2
    [[ -d $(dirname -- "$output") ]] || usage
    ;;
  *) usage ;;
esac

patch_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
work=$(mktemp -d "${TMPDIR:-/tmp}/pdsync-sftpgo-quota.XXXXXXXX")
work=$(cd -- "$work" && pwd -P)
trap 'rm -rf -- "$work"' EXIT
export GOWORK=off
unset GOFLAGS

sftpgo_commit=62ae9ba3957e9ed52b44a4f885e805e2d7b35972
git -c advice.detachedHead=false clone --quiet --depth 1 --branch v2.7.6 https://github.com/drakkan/sftpgo.git "$work/sftpgo"
cd -- "$work/sftpgo"
[[ $(git rev-parse HEAD) == "$sftpgo_commit" ]] || { echo 'Unexpected SFTPGo source revision' >&2; exit 1; }

webdav_module=github.com/drakkan/webdav
webdav_version=v0.0.0-20260827120142-f3e211091328
webdav_sum=h1:muGIsnBxZW9XeZGF8OmDqSV2/2Ybl+wkNT2vT3fdnQU=
webdav_source=$(
  go mod download -json "$webdav_module@$webdav_version" |
    python3 -c 'import json, sys
info = json.load(sys.stdin)
if info.get("Version") != sys.argv[1] or info.get("Sum") != sys.argv[2] or not info.get("Dir"):
    sys.exit("Unexpected WebDAV module revision or checksum")
print(info["Dir"])' "$webdav_version" "$webdav_sum"
)
cp -R -- "$webdav_source" "$work/webdav"
chmod -R u+w -- "$work/webdav"
git -C "$work/webdav" apply --check "$patch_dir/webdav.patch"
git -C "$work/webdav" apply "$patch_dir/webdav.patch"
git apply --check "$patch_dir/sftpgo.patch"
git apply "$patch_dir/sftpgo.patch"
go mod edit "-replace=$webdav_module=../webdav"

if [[ $mode == test ]]; then
  # The SFTPGo fixture uses fixed loopback test-service ports and temporary files.
  mkdir -- "$work/test-data"
  export TMPDIR="$work/test-data"
  while IFS= read -r variable; do unset "$variable"; done < <(compgen -A variable SFTPGO_)
  go -C "$work/webdav" test -mod=readonly -count=1 -run '^TestPutInsufficientStorage' ./...
  CGO_ENABLED=1 go test -mod=readonly -tags unixcrypt -count=1 -run '^TestWebDAVStorageQuota507$' ./internal/webdavd
else
  CGO_ENABLED=1 go build -mod=readonly -tags unixcrypt -buildvcs=false -trimpath \
    -ldflags "-s -w -X github.com/drakkan/sftpgo/v2/internal/version.commit=62ae9ba3-quota507 -X github.com/drakkan/sftpgo/v2/internal/version.date=$(date -u +%FT%TZ)" \
    -o "$output" .
  "$output" --version
fi
