#!/usr/bin/env bash
# 在 GitHub 的 Linux 代管機器上看 TailRemote 的 Linux 主機裝不裝得起來、缺什麼。
# 主機套件是 Arch 系的，所以放進 archlinux 容器裡裝；只看結果，不改這台機器。
set -uo pipefail

VERSION="${1:-v2.4.0}"
REPO="${2:-LewisOrton/tailremote}"
work="${RUNNER_TEMP:-/tmp}/realhost"
dl="$work/dl"
mkdir -p "$dl"
here="$(cd "$(dirname "$0")" && pwd)"

section() { printf '\n===== %s =====\n' "$1"; }

section machine
grep -m1 'model name' /proc/cpuinfo | sed 's/^.*: //'
ls -l /dev/dri 2>&1 | head -5
ls -l /dev/kvm 2>&1 | head -1
lspci 2>/dev/null | grep -Ei 'vga|display|3d' || echo 'no display adapter listed by lspci'
ip -4 -o addr show scope global | awk '{print "ipv4:", $2, $4}'

section 'release assets'
gh release view "$VERSION" -R "$REPO" --json tagName,publishedAt,assets --jq '.tagName, .publishedAt, (.assets[] | "  \(.name)  \(.size) bytes")' 2>&1 | head -40

section 'download and verify'
gh release download "$VERSION" -R "$REPO" -D "$dl" -p '*.pkg.tar.zst' -p '*SHA256*' -p '*.sha256' 2>&1 | head -5
ls -l "$dl" | awk 'NR>1 {print "  " $9, $5, "bytes"}'
pkg="$(ls "$dl"/*.pkg.tar.zst 2>/dev/null | head -1)"
if [ -z "$pkg" ]; then echo 'LINUX_RESULT: no Arch package in the release'; exit 0; fi
sum="$(sha256sum "$pkg" | awk '{print $1}')"
if cat "$dl"/*SHA256* "$dl"/*.sha256 2>/dev/null | grep -qi "$sum"; then
  echo "  $(basename "$pkg"): sha256 matches the published sum"
else
  echo "  $(basename "$pkg"): sha256 $sum NOT found in the published sums"
  if ls "$dl"/*SHA256* "$dl"/*.sha256 >/dev/null 2>&1; then echo 'LINUX_RESULT: stopped, the download does not match its published checksum'; exit 0; fi
fi

section 'install in an archlinux container and ask the host what it needs'
docker run --rm --network host \
  -v "$dl:/dl:ro" -v "$here/probe-linux-inner.sh:/probe.sh:ro" \
  $( [ -e /dev/dri ] && echo "--device /dev/dri" ) \
  archlinux:latest bash /probe.sh "/dl/$(basename "$pkg")" 2>&1 | tail -n 220
echo "[container exit ${PIPESTATUS[0]}]"
exit 0
