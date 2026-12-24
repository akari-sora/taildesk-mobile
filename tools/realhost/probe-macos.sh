#!/usr/bin/env bash
# 在 GitHub 的 macOS 代管機器（Apple Silicon）上看 TailRemote 主機跑不跑得起來。
# 只在 CI 的拋棄式機器上跑；每一步有時間上限，token 印出來之前一律遮掉。
# 這一輪只看、不改系統的隱私權限設定。
set -uo pipefail

# 會改隱私權限資料庫、蓋掉已經裝好的 TailRemote：不是用完就丟的機器就停在這裡。
# GitHub 自己代管的機器跑完就丟，自架的（self-hosted）不算
if [ "${GITHUB_ACTIONS:-}" = true ] && [ "${RUNNER_ENVIRONMENT:-}" = github-hosted ]; then
  TAILDESK_DISPOSABLE_MACHINE=1
fi
if [ "${TAILDESK_DISPOSABLE_MACHINE:-}" != 1 ]; then
  echo "$(basename "$0"): this changes privacy permissions and replaces an installed TailRemote." >&2
  echo "Run it only on a machine that is thrown away afterwards, with TAILDESK_DISPOSABLE_MACHINE=1." >&2
  exit 2
fi

VERSION="${1:-v2.4.0}"
REPO="${2:-LewisOrton/tailremote}"
work="${RUNNER_TEMP:-/tmp}/realhost"
dl="$work/dl"; out="$work/out"
mkdir -p "$dl" "$out"

section() { printf '\n===== %s =====\n' "$1"; }
redact() { sed -E 's/(token=)[A-Za-z0-9_.~%+\/=-]+/\1<redacted>/g; s/("?(direct_?)?token"?[[:space:]]*[:=][[:space:]]*"?)[A-Za-z0-9_.~%+\/=-]{6,}/\1<redacted>/g'; }
# limited <秒> <指令…>：逾時就結束那個指令
limited() { local s="$1"; shift; perl -e 'alarm shift; exec @ARGV or exit 127' "$s" "$@" 2>&1 | head -c 8000 | redact; echo "[exit ${PIPESTATUS[0]}]"; }

section machine
sw_vers 2>&1 | tr '\n' ' '; echo
uname -m
csrutil status 2>&1 || true
system_profiler SPDisplaysDataType 2>/dev/null | grep -E 'Chipset|Resolution|Metal|Vendor|Virtual' | sed 's/^ *//' || true
ipconfig getifaddr en0 2>/dev/null | sed 's/^/en0: /' || true

section 'screen capture from this shell'
screencapture -x "$out/mac-desktop.png" 2>&1 && ls -l "$out/mac-desktop.png" | awk '{print "screencapture ok,", $5, "bytes"}' || echo 'screencapture failed'

section 'privacy database (read only)'
for db in "/Library/Application Support/com.apple.TCC/TCC.db" "$HOME/Library/Application Support/com.apple.TCC/TCC.db"; do
  echo "$db"
  sudo sqlite3 "$db" "select service, client, auth_value from access where service in ('kTCCServiceScreenCapture','kTCCServiceAccessibility','kTCCServicePostEvent','kTCCServiceListenEvent') limit 30" 2>&1 | head -30 || true
done

section 'release assets'
gh release view "$VERSION" -R "$REPO" --json tagName,publishedAt,assets --jq '.tagName, .publishedAt, (.assets[] | "  \(.name)  \(.size) bytes")' 2>&1 | head -40

section 'download and verify'
gh release download "$VERSION" -R "$REPO" -D "$dl" -p '*.dmg' -p '*SHA256*' -p '*.sha256' 2>&1 | head -5
ls -l "$dl" | awk 'NR>1 {print "  " $9, $5, "bytes"}'
dmg="$(ls "$dl"/*.dmg 2>/dev/null | head -1)"
if [ -z "$dmg" ]; then echo 'MAC_RESULT: no dmg in the release'; exit 0; fi
sum="$(shasum -a 256 "$dmg" | awk '{print $1}')"
if cat "$dl"/*SHA256* "$dl"/*.sha256 2>/dev/null | grep -qi "$sum"; then
  echo "  $(basename "$dmg"): sha256 matches the published sum"
else
  echo "  $(basename "$dmg"): sha256 $sum NOT found in the published sums"
  if ls "$dl"/*SHA256* "$dl"/*.sha256 >/dev/null 2>&1; then echo 'MAC_RESULT: stopped, the download does not match its published checksum'; exit 0; fi
fi

section 'mount and install into /Applications'
mnt="$work/mnt"; mkdir -p "$mnt"
hdiutil attach "$dmg" -nobrowse -readonly -mountpoint "$mnt" 2>&1 | tail -2
ls "$mnt" | head -10
appsrc="$(ls -d "$mnt"/*.app 2>/dev/null | head -1)"
if [ -z "$appsrc" ]; then echo 'MAC_RESULT: no .app in the dmg'; exit 0; fi
appdst="/Applications/$(basename "$appsrc")"
cp -R "$appsrc" "$appdst"
hdiutil detach "$mnt" >/dev/null 2>&1 || true
codesign -dv "$appdst" 2>&1 | grep -E 'Identifier|TeamIdentifier|Authority|flags' | head -6
spctl --assess --type execute -v "$appdst" 2>&1 | head -3 || true
/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' -c 'Print :CFBundleShortVersionString' -c 'Print :LSMinimumSystemVersion' "$appdst/Contents/Info.plist" 2>&1 | head -4
echo 'executables in the bundle:'
find "$appdst/Contents" -type f -perm +111 -size +20k 2>/dev/null | head -25 | sed "s|$appdst/||; s/^/  /"

cli=""
for c in "$appdst/Contents/MacOS/tailremote" "$appdst/Contents/Resources/tailremote" "$appdst/Contents/Helpers/tailremote" "$appdst/Contents/SharedSupport/tailremote" /usr/local/bin/tailremote; do
  [ -x "$c" ] && { cli="$c"; break; }
done
if [ -z "$cli" ]; then
  cli="$(find "$appdst/Contents" -type f -perm +111 -iname '*tailremote*' 2>/dev/null | head -1)"
fi
echo "command-line candidate: ${cli#"$appdst"/}"
if [ -z "$cli" ]; then echo 'MAC_RESULT: no command-line tool found in the app'; exit 0; fi

section '--help'
limited 20 "$cli" --help
section 'status (before start)'
limited 25 "$cli" status
section start
( perl -e 'alarm shift; exec @ARGV' 60 "$cli" start > "$out/start.txt" 2>&1 & )
for _ in 1 2 3 4 5 6 7 8; do lsof -nP -iTCP:7443 -iTCP:7444 -sTCP:LISTEN >/dev/null 2>&1 && break; sleep 3; done
redact < "$out/start.txt" | head -40
section 'direct on'
limited 30 "$cli" direct on > "$work/direct.txt"; cat "$work/direct.txt"
sleep 4
section status
limited 25 "$cli" status
section url
limited 20 "$cli" url
section listening
lsof -nP -iTCP:7443 -iTCP:7444 -sTCP:LISTEN 2>/dev/null | awk '{print "  " $1, $2, $9}' || true
section 'privacy database after start (read only)'
sudo sqlite3 "/Library/Application Support/com.apple.TCC/TCC.db" "select service, client, auth_value from access where client like '%ailremote%' or client like '%ailRemote%'" 2>&1 | head -10 || true
sqlite3 "$HOME/Library/Application Support/com.apple.TCC/TCC.db" "select service, client, auth_value from access where client like '%ailremote%' or client like '%ailRemote%'" 2>&1 | head -10 || true
section 'data folders'
for d in "$HOME/Library/Application Support" "$HOME/Library/Logs" "$HOME/.config"; do
  find "$d" -maxdepth 2 -iname '*tailremote*' 2>/dev/null | head -5 | while read -r p; do
    echo "$p"; find "$p" -type f 2>/dev/null | head -20 | sed 's/^/  /'
    find "$p" -type f \( -name '*.log' -o -name '*.txt' \) 2>/dev/null | head -3 | while read -r f; do echo "--- tail of $f"; tail -30 "$f" | redact; done
  done
done
section result
if lsof -nP -iTCP:7444 -sTCP:LISTEN >/dev/null 2>&1; then echo 'MAC_RESULT: listening on 7444'
elif lsof -nP -iTCP:7443 -sTCP:LISTEN >/dev/null 2>&1; then echo 'MAC_RESULT: listening on 7443 only'
else echo 'MAC_RESULT: nothing is listening on 7443 or 7444'; fi
rm -f "$work/direct.txt"
exit 0
