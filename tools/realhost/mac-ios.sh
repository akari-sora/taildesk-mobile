#!/usr/bin/env bash
# 在 GitHub 的 macOS 代管機器上跑一台真的 TailRemote 主機，再讓 iOS 模擬器裡的 TailDesk 連上去。
# 只在 CI 的拋棄式機器上跑。分兩段，中間由工作流程建置 App：
#   mac-ios.sh host   給主機程式螢幕錄製和輔助使用的權限、下載並驗證、啟動、開 Direct、擺好桌面
#   mac-ios.sh run    開模擬器、裝 App，跑 UI 測試（ios/TailDeskUITests）：App 用 Direct 位址連上主機，
#                     測試在遠端畫面上做真的觸控；主機上開一個事件監看視窗（hostwatch.swift）記下收到的
#                     游標、按鍵、滾輪和打字，最後拿它的記錄去對每個手勢，印出 IOS_TOUCH: 開頭的結果
#
# 權限那一步會直接改這台機器的隱私權限資料庫（TCC）。這只適用於這種用完就丟、
# 已經關掉系統完整性保護的 CI 機器（GitHub 的映像檔也是這樣幫自己的工具開權限）；
# 不要拿去對任何人自己的電腦做。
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

PHASE="${1:-host}"
VERSION="${TAILREMOTE_VERSION:-v2.4.0}"
REPO="${TAILREMOTE_REPO:-LewisOrton/tailremote}"
BUNDLE_HOST="com.reddawn.tailremote"
BUNDLE_APP="com.example.taildesk"
work="${RUNNER_TEMP:-/tmp}/realhost"
dl="$work/dl"; out="$work/out"
mkdir -p "$dl" "$out"
urlfile="$work/direct-url.txt"
clifile="$work/cli-path.txt"

section() { printf '\n===== %s =====\n' "$1"; }
redact() { sed -E 's/(token=)[A-Za-z0-9_.~%+\/=-]+/\1<redacted>/g; s/("?(direct_?)?token"?[[:space:]]*[:=][[:space:]]*"?)[A-Za-z0-9_.~%+\/=-]{6,}/\1<redacted>/g'; }
# limited <秒> <指令…>：逾時就結束那個指令
limited() { local s="$1"; shift; perl -e 'alarm shift; exec @ARGV or exit 127' "$s" "$@" 2>&1 | head -c 8000 | redact; echo "[exit ${PIPESTATUS[0]}]"; }
quiet() { local s="$1"; shift; perl -e 'alarm shift; exec @ARGV or exit 127' "$s" "$@" 2>/dev/null; }
emit() {
  # 把圖印進紀錄（base64），沒有下載產物的地方也看得到
  local f="$1"
  [ -f "$f" ] || { echo "no file to emit: $f"; return 0; }
  echo "-----BEGIN SHOT $(basename "$f")-----"
  base64 < "$f" | fold -w 1000
  echo "-----END SHOT-----"
}
hostshot() {
  # 主機自己的螢幕（縮到長邊 1400）
  local f="$out/$1"
  screencapture -x "$f" 2>/dev/null && sips -Z 1400 "$f" >/dev/null 2>&1
  [ -f "$f" ] && echo "host screenshot: $1" || echo "host screenshot failed: $1"
}

grant() {
  # 在兩份隱私權限資料庫各放一筆「允許」：照抄一筆現成的允許紀錄，只換服務和對象
  local db="$1" svc="$2" pre="$3"
  local sql="CREATE TEMP TABLE t AS SELECT * FROM access WHERE auth_value=2 LIMIT 1;
UPDATE t SET service='$svc', client='$BUNDLE_HOST', client_type=0, auth_value=2, csreq=NULL, indirect_object_identifier='UNUSED', last_modified=CAST(strftime('%s','now') AS INTEGER);
INSERT OR REPLACE INTO access SELECT * FROM t;"
  if $pre sqlite3 "$db" "$sql" 2>&1 | head -3; then :; fi
}

if [ "$PHASE" = "host" ]; then
  section machine
  sw_vers 2>&1 | tr '\n' ' '; echo
  csrutil status 2>&1 || true
  system_profiler SPDisplaysDataType 2>/dev/null | grep -E 'Resolution|Virtual' | sed 's/^ *//' || true
  ip="$(ipconfig getifaddr en0 2>/dev/null || true)"
  echo "en0: $ip"

  section 'privacy database: allow the host app (CI machine only)'
  sysdb="/Library/Application Support/com.apple.TCC/TCC.db"
  usrdb="$HOME/Library/Application Support/com.apple.TCC/TCC.db"
  sudo sqlite3 "$sysdb" '.schema access' 2>&1 | head -c 1200; echo
  for svc in kTCCServiceScreenCapture kTCCServiceAccessibility kTCCServicePostEvent kTCCServiceListenEvent; do
    grant "$sysdb" "$svc" sudo
    grant "$usrdb" "$svc" ""
  done
  sudo sqlite3 "$sysdb" "select service, client, client_type, auth_value from access where client='$BUNDLE_HOST'" 2>&1 | head -8
  sqlite3 "$usrdb" "select service, client, client_type, auth_value from access where client='$BUNDLE_HOST'" 2>&1 | head -8
  # macOS 15 另外有一份「可以略過系統視窗選擇器」的核可清單
  appr="$HOME/Library/Group Containers/group.com.apple.replayd/ScreenCaptureApprovals.plist"
  for key in "/Applications/TailRemote.app/Contents/MacOS/TailRemote" "/Applications/TailRemote.app/Contents/MacOS/tailremote" "$BUNDLE_HOST"; do
    defaults write "$appr" "$key" -date "2099-01-01 00:00:00 +0000" 2>&1 | head -2 || true
  done
  defaults read "$appr" 2>/dev/null | sed -E 's/^/  /' | head -12 || true
  sudo killall -9 replayd 2>/dev/null || true
  sudo killall tccd 2>/dev/null || true
  killall tccd 2>/dev/null || true

  section 'download and verify'
  # 下載偶爾會不完整（2026-12-16 有一次對不上校驗碼，同一份腳本二十分鐘前是對的）。
  # 最多抓三次；三次都對不上就停，絕不安裝沒驗過的檔案
  verified=''
  for attempt in 1 2 3; do
    rm -rf "${dl:?}"; mkdir -p "$dl"
    rc=0
    gh release download "$VERSION" -R "$REPO" -D "$dl" -p '*.dmg' -p '*SHA256*' -p '*.sha256' > "$work/download.log" 2>&1 || rc=$?
    head -5 "$work/download.log"
    echo "  attempt $attempt: gh exit $rc, files: $(ls "$dl" 2>/dev/null | wc -l | tr -d ' ')"
    for f in "$dl"/*; do [ -f "$f" ] && echo "    $(basename "$f") $(stat -f %z "$f") bytes"; done
    dmg="$(ls "$dl"/*.dmg 2>/dev/null | head -1)"
    if [ -n "$dmg" ]; then
      sum="$(shasum -a 256 "$dmg" | awk '{print $1}')"
      if cat "$dl"/*SHA256* "$dl"/*.sha256 2>/dev/null | grep -qi "$sum"; then
        echo "  $(basename "$dmg"): sha256 matches the published sum"
        verified=1
        break
      fi
      echo "  attempt $attempt: sha256 of the download is not in the published sums"
    else
      echo "  attempt $attempt: no dmg downloaded"
    fi
    sleep $((attempt * 10))
  done
  if [ -z "$verified" ]; then
    echo 'MAC_RESULT: stopped, the download does not match its published checksum (3 attempts)'; exit 1
  fi

  section install
  mnt="$work/mnt"; mkdir -p "$mnt"
  hdiutil attach "$dmg" -nobrowse -readonly -mountpoint "$mnt" 2>&1 | tail -1
  appsrc="$(ls -d "$mnt"/*.app 2>/dev/null | head -1)"
  if [ -z "$appsrc" ]; then echo 'MAC_RESULT: no .app in the dmg'; exit 1; fi
  appdst="/Applications/$(basename "$appsrc")"
  cp -R "$appsrc" "$appdst"
  hdiutil detach "$mnt" >/dev/null 2>&1 || true
  /usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' -c 'Print :CFBundleShortVersionString' "$appdst/Contents/Info.plist" 2>&1 | head -2
  ls "$appdst/Contents/MacOS" | sed 's/^/  /'
  cli="$appdst/Contents/MacOS/tailremote"
  [ -x "$cli" ] || cli="$(find "$appdst/Contents" -type f -perm +111 -iname '*tailremote*' 2>/dev/null | head -1)"
  if [ -z "$cli" ] || [ ! -x "$cli" ]; then echo 'MAC_RESULT: no command-line tool found in the app'; exit 1; fi
  printf '%s' "$cli" > "$clifile"

  section 'desktop: wallpaper'
  # 這台機器的桌面預設是全黑。換成系統內建的桌布，畫面才看得出是桌面
  wall=''
  for f in '/System/Library/Desktop Pictures/Sequoia.heic' '/System/Library/Desktop Pictures/Sonoma.heic' '/System/Library/Desktop Pictures/Ventura Graphic.heic' '/System/Library/Desktop Pictures/Monterey Graphic.heic'; do
    [ -f "$f" ] && { wall="$f"; break; }
  done
  if [ -z "$wall" ]; then
    wall="$(find '/System/Library/Desktop Pictures' -maxdepth 1 -type f \( -name '*.heic' -o -name '*.jpg' -o -name '*.png' \) 2>/dev/null | sort | head -1)"
  fi
  ls '/System/Library/Desktop Pictures' 2>/dev/null | head -12
  if [ -n "$wall" ]; then
    echo "wallpaper: $(basename "$wall")"
    quiet 20 osascript -e "tell application \"System Events\" to tell every desktop to set picture to \"$wall\"" || echo 'wallpaper not set'
    sleep 3
  else
    echo 'no built-in wallpaper found'
  fi

  section 'desktop: a TextEdit window in front'
  desk="$work/desk"; mkdir -p "$desk"
  doc="$desk/TailDesk real-host test.rtf"
  cat > "$doc" <<RTF
{\rtf1\ansi\deff0{\fonttbl{\f0\fnil Menlo-Regular;}}
\f0\fs44 TailDesk real-host test\par
\fs30\par
Host: TailRemote ${VERSION} on a GitHub Actions macOS runner\par
Client: TailDesk (this repository) in an iOS simulator\par
Mode: Direct, same machine\par
\par
Text typed on the phone appears below:\par
\par
}
RTF
  open -a TextEdit "$doc" 2>&1 | head -2
  sleep 6
  quiet 15 osascript -e 'tell application "TextEdit" to activate' -e 'tell application "System Events" to tell process "TextEdit" to set position of window 1 to {60, 70}' -e 'tell application "System Events" to tell process "TextEdit" to set size of window 1 to {760, 520}' 2>&1 | head -3 || echo 'window placement skipped'
  # 游標移到文件最後
  quiet 10 osascript -e 'tell application "System Events" to key code 125 using command down' || echo 'cursor move skipped'

  section start
  ( perl -e 'alarm shift; exec @ARGV' 90 "$cli" start --headless > "$out/start.txt" 2>&1 & )
  for _ in 1 2 3 4 5 6 7 8 9 10; do lsof -nP -iTCP:7443 -iTCP:7444 -sTCP:LISTEN >/dev/null 2>&1 && break; sleep 3; done
  redact < "$out/start.txt" | head -20
  if ! pgrep -f 'TailRemote.app' >/dev/null 2>&1; then
    echo 'host process is not running after start --headless, trying plain start'
    ( perl -e 'alarm shift; exec @ARGV' 90 "$cli" start > "$out/start2.txt" 2>&1 & )
    sleep 15
    redact < "$out/start2.txt" | head -20
  fi

  section 'direct on'
  raw="$(perl -e 'alarm shift; exec @ARGV' 30 "$cli" direct on 2>&1)"
  url="$(printf '%s\n' "$raw" | grep -Eo 'https?://[0-9.]+:[0-9]+/?\?token=[A-Za-z0-9_.~%+/=-]+' | head -1)"
  if [ -z "$url" ]; then
    raw2="$(perl -e 'alarm shift; exec @ARGV' 20 "$cli" url 2>&1)"
    url="$(printf '%s\n' "$raw2" | grep -Eo 'https?://[0-9.]+:[0-9]+/?\?token=[A-Za-z0-9_.~%+/=-]+' | head -1)"
  fi
  if [ -n "$url" ]; then
    token="${url##*token=}"
    echo "::add-mask::$token"
    printf '%s' "$url" > "$urlfile"
    chmod 600 "$urlfile"
    echo "direct url: $(printf '%s' "$url" | redact) (token length ${#token})"
  else
    printf '%s\n' "$raw" | redact | head -10
  fi
  sleep 5

  section status
  status="$(perl -e 'alarm shift; exec @ARGV' 25 "$cli" status 2>&1 | redact)"
  printf '%s\n' "$status" | head -40
  section listening
  lsof -nP -iTCP:7443 -iTCP:7444 -sTCP:LISTEN 2>/dev/null | awk '{print "  " $1, $2, $9}' || true
  section 'privacy database after start'
  sudo sqlite3 "$sysdb" "select service, client, client_type, auth_value from access where client like '%ailremote%'" 2>&1 | head -8
  hostshot mac-host-start.png
  emit "$out/mac-host-start.png"
  section 'windows on screen'
  quiet 15 osascript -e 'tell application "System Events" to get the name of every process whose visible is true' 2>&1 | head -3 || true

  section gate
  if [ ! -s "$urlfile" ]; then echo 'MAC_GATE: no Direct URL'; exit 1; fi
  if ! lsof -nP -iTCP:7444 -sTCP:LISTEN >/dev/null 2>&1; then echo 'MAC_GATE: nothing listens on 7444'; exit 1; fi
  if printf '%s' "$status" | grep -qi 'Enable Screen Recording'; then
    echo 'MAC_GATE: the host still asks for Screen Recording permission; stopping before the iOS build'
    exit 1
  fi
  echo 'MAC_GATE: host is listening and does not ask for Screen Recording'
  exit 0
fi

if [ "$PHASE" = "run" ]; then
  : "${SIM_DEVICE:?SIM_DEVICE is not set}"
  SECONDS=0
  root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
  dd="${DERIVED_DATA:-${RUNNER_TEMP:-/tmp}/dd}"
  products="$dd/Build/Products/Debug-iphonesimulator"
  app="${APP_PATH:-$products/TailDesk.app}"
  if [ ! -s "$urlfile" ]; then echo 'IOS_RESULT: no Direct URL from the host step'; exit 1; fi
  url="$(cat "$urlfile")"
  token="${url##*token=}"
  echo "::add-mask::$token"
  base="${url%%\?*}"; base="${base%/}"
  echo "address: $base (token length ${#token})"

  # 這一段用到的檔案。設定檔裡有 token：權限 600，離開時一定刪掉
  mdir="$work/markers"; rm -rf "$mdir"; mkdir -p "$mdir"
  cfg="/tmp/taildesk-uitest-config.json"
  trap 'rm -f "$cfg"' EXIT
  wbin="$work/hostwatch"; wapp="$work/HostWatch.app"; wlog="$work/hostwatch.jsonl"
  xlog="$work/xcodebuild-test.log"
  tcopy="$work/connect-trace.txt"; rm -f "$tcopy"
  shots="$work/raw-shots.txt"; : > "$shots"
  results="$work/touch-results.txt"; : > "$results"
  typed='Hello from TailDesk on iOS'
  panel1='Typed with the iPhone keyboard 42'
  panel2='Typed again from the phone'

  # 印出來之前把 token 整串換掉（另外再過一次原本的 redact）
  scrub() { TD_SCRUB="$token" perl -pe 'BEGIN { $t = $ENV{TD_SCRUB} } s/\Q$t\E/<redacted>/g if length $t' | redact; }
  stamp() { echo "[t+${SECONDS}s] $*"; }

  section simulator
  xcrun simctl boot "$SIM_DEVICE" 2>/dev/null || true
  xcrun simctl bootstatus "$SIM_DEVICE" -b | tail -1
  xcrun simctl install "$SIM_DEVICE" "$app"
  # 狀態列固定成乾淨的樣子
  xcrun simctl status_bar "$SIM_DEVICE" override --time '9:41' --batteryState charged --batteryLevel 100 --cellularBars 4 --wifiBars 3 2>/dev/null || true
  # 用模擬器自己的螢幕鍵盤打字，不要接到主機的實體鍵盤
  defaults write com.apple.iphonesimulator ConnectHardwareKeyboard -bool false 2>/dev/null || true

  simshot() {
    local f="$out/$1"
    xcrun simctl io "$SIM_DEVICE" screenshot "$f" >/dev/null 2>&1 && sips -Z 1400 "$f" >/dev/null 2>&1
    [ -f "$f" ] && echo "phone screenshot: $1" || echo "phone screenshot failed: $1"
  }
  # 測試進行中只拍不縮（省時間），名字記下來，最後一起縮
  simraw() {
    xcrun simctl io "$SIM_DEVICE" screenshot "$out/$1" >/dev/null 2>&1
    if [ -f "$out/$1" ]; then echo "$1" >> "$shots"; stamp "phone screenshot: $1"; else echo "phone screenshot failed: $1"; fi
  }
  hostraw() {
    screencapture -x "$out/$1" 2>/dev/null
    if [ -f "$out/$1" ]; then echo "$1" >> "$shots"; stamp "host screenshot: $1"; else echo "host screenshot failed: $1"; fi
  }
  alive() { xcrun simctl spawn "$SIM_DEVICE" launchctl list 2>/dev/null | grep -qi taildesk; }
  appdata="$HOME/Library/Developer/CoreSimulator/Devices/$SIM_DEVICE/data/Containers/Data/Application"
  find_trace() { find "$appdata" -maxdepth 3 -name connect-trace.txt 2>/dev/null | head -1; }

  # ---- 主機上的事件監看視窗 ----
  watcher=not_started; wpid=''
  wait_watcher() {
    # wait_watcher <次數>：每 0.2 秒看一次記錄檔有沒有 start 那一行
    local i
    for i in $(seq 1 "$1"); do
      grep -q '"ev":"start"' "$wlog" 2>/dev/null && return 0
      sleep 0.2
    done
    return 1
  }
  start_watcher() {
    local i
    # 編譯是在背景先開始的，通常這時候早就好了
    for i in $(seq 1 100); do [ -f "$work/hostwatch-build.exit" ] && break; sleep 0.2; done
    if [ "$(cat "$work/hostwatch-build.exit" 2>/dev/null)" != "0" ]; then
      echo 'host monitor: build failed'
      head -20 "$work/hostwatch-build.log" 2>/dev/null
      watcher=build_failed
      return 0
    fi
    # 包成一個最小的 .app 用 open 開：這樣系統會把它帶到最前面
    mkdir -p "$wapp/Contents/MacOS"
    cat > "$wapp/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleExecutable</key><string>HostWatch</string>
  <key>CFBundleIdentifier</key><string>com.example.taildesk.hostwatch</string>
  <key>CFBundleName</key><string>HostWatch</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>1.0</string>
  <key>NSHighResolutionCapable</key><true/>
</dict>
</plist>
PLIST
    cp "$wbin" "$wapp/Contents/MacOS/HostWatch"
    open -n -a "$wapp" --args --log "$wlog" 2>&1 | head -2
    if ! wait_watcher 30; then
      echo 'host monitor: no start line after open; running the binary directly'
      ( "$wbin" --log "$wlog" >/dev/null 2>&1 & )
      if ! wait_watcher 20; then echo 'host monitor: did not start'; watcher=not_started; return 0; fi
    fi
    wpid="$(grep '"ev":"start"' "$wlog" | head -1 | sed -n 's/.*"pid":\([0-9][0-9]*\).*/\1/p')"
    watcher=running
    # 讓視窗畫出來、拿到鍵盤焦點
    sleep 0.6
    stamp "host monitor is up (pid ${wpid:-unknown})"
  }
  hide_watcher() {
    # 監看視窗看到這個檔案就自己收起來；再把 TextEdit 帶到前面
    : > "$wlog.hide"
    open -a TextEdit 2>/dev/null || true
    sleep 1
  }
  stop_watcher() {
    # 只停這個腳本自己開的那一個
    [ -n "$wpid" ] || return 0
    case "$(ps -p "$wpid" -o comm= 2>/dev/null)" in
      *HostWatch*|*hostwatch*) kill "$wpid" 2>/dev/null || true ;;
    esac
  }

  # 測試寫出標記之後，這裡做對應的事（拍照、開關監看視窗），做完才回覆
  on_marker() {
    case "$1" in
      01-connecting) [ -f "$out/ios-rh-01-connecting.png" ] || simraw ios-rh-01-connecting.png ;;
      02-session)
        simraw ios-rh-02-session.png
        hostraw mac-host-connected.png
        start_watcher ;;
      03-hook-typed) simraw ios-rh-03-typed.png; hostraw mac-host-typed.png ;;
      04-pointer) simraw ios-touch-01-pointer.png; hostraw mac-touch-01-pointer.png ;;
      05-keys) simraw ios-rh-04-keys.png ;;
      06-typed) simraw ios-touch-02-typed.png; hostraw mac-touch-02-typed.png; hide_watcher ;;
      07-textedit) simraw ios-touch-03-textedit.png; hostraw mac-touch-03-textedit.png ;;
      08-landscape) simraw ios-rh-05-landscape.png ;;
      09-landscape-later) simraw ios-rh-06-landscape-later.png ;;
    esac
  }

  # 舊的走法（不碰觸控）：App 靠啟動參數自己連線、打字、開按鍵列、轉橫向。
  # 只有 UI 測試連 App 都沒開起來的時候才用，免得原本那幾張圖也沒有
  legacy_flow() {
    local data i
    xcrun simctl terminate "$SIM_DEVICE" "$BUNDLE_APP" 2>/dev/null || true
    data="$(xcrun simctl get_app_container "$SIM_DEVICE" "$BUNDLE_APP" data 2>/dev/null || true)"
    [ -n "$data" ] && rm -f "$data/Documents/connect-trace.txt"
    xcrun simctl launch "$SIM_DEVICE" "$BUNDLE_APP" -connectAddress "$base" -connectToken "$token" -connectType "$typed" -connectTypeDelay 4 -connectKeysDelay 9 -connectLandscapeDelay 14 >/dev/null
    data="$(xcrun simctl get_app_container "$SIM_DEVICE" "$BUNDLE_APP" data 2>/dev/null || true)"
    trace="$data/Documents/connect-trace.txt"
    sleep 1
    simraw ios-rh-01-connecting.png
    connected=0
    for i in $(seq 1 30); do
      sleep 1
      if [ -f "$trace" ] && grep -q 'state=connected' "$trace"; then connected=1; break; fi
      if [ -f "$trace" ] && grep -q 'state=failed' "$trace"; then break; fi
      alive || { echo 'the app is no longer running'; break; }
    done
    echo "connected=$connected after about ${i}s"
    if [ "$connected" = "1" ]; then
      sleep 2
      simraw ios-rh-02-session.png
      hostraw mac-host-connected.png
      sleep 3
      simraw ios-rh-03-typed.png
      hostraw mac-host-typed.png
      sleep 2
      simraw ios-rh-04-keys.png
      sleep 5
      simraw ios-rh-05-landscape.png
      sleep 2
      simraw ios-rh-06-landscape-later.png
    fi
    [ -f "$trace" ] && cp "$trace" "$tcopy" 2>/dev/null
    return 0
  }

  section 'host answers on the Direct port'
  code="$(curl -s -o /dev/null -m 8 -w '%{http_code}' "$base/api/status" || true)"
  echo "GET /api/status without a token -> HTTP $code"

  section 'connect from the app'
  hostshot mac-host-before.png
  xcrun simctl terminate "$SIM_DEVICE" "$BUNDLE_APP" 2>/dev/null || true
  old="$(find_trace)"
  [ -n "$old" ] && rm -f "$old"

  mode=uitest
  if [ ! -d "$products/TailDeskUITests-Runner.app" ]; then
    echo 'no UI test runner among the build products (the build step did not run build-for-testing)'
    mode=legacy
  fi

  connected=0; failed=0; hook=0; finished=0; trace=''; xpid=''; xexit=''
  if [ "$mode" = "uitest" ]; then
    section 'UI test with real touches'
    # 監看視窗在背景先編譯，跟 xcodebuild 啟動的時間重疊
    rm -f "$work/hostwatch-build.exit" "$wlog" "$wlog.hide"
    ( xcrun swiftc -swift-version 5 -o "$wbin" "$root/tools/realhost/hostwatch.swift" > "$work/hostwatch-build.log" 2>&1; echo $? > "$work/hostwatch-build.exit" ) &

    # 設定給測試的兩條路：TEST_RUNNER_ 開頭的環境變數（xcodebuild 會拿掉開頭傳給測試），
    # 和一個權限 600 的檔案（環境變數沒傳到時用）。token 不上指令列
    TD_MARKER_DIR="$mdir" TD_CONNECT_ADDRESS="$base" TD_CONNECT_TOKEN="$token" TD_HOOK_TEXT="$typed" TD_PANEL_TEXT="$panel1" TD_PANEL_TEXT_2="$panel2" python3 - "$cfg" <<'PY'
import json, os, sys
keys = ["TD_MARKER_DIR", "TD_CONNECT_ADDRESS", "TD_CONNECT_TOKEN", "TD_HOOK_TEXT", "TD_PANEL_TEXT", "TD_PANEL_TEXT_2"]
fd = os.open(sys.argv[1], os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
with os.fdopen(fd, "w") as f:
    json.dump({k: os.environ.get(k, "") for k in keys}, f)
PY
    chmod 600 "$cfg" 2>/dev/null || true

    (
      cd "$root/ios" || exit 97
      TEST_RUNNER_TD_MARKER_DIR="$mdir" \
      TEST_RUNNER_TD_CONNECT_ADDRESS="$base" \
      TEST_RUNNER_TD_CONNECT_TOKEN="$token" \
      TEST_RUNNER_TD_HOOK_TEXT="$typed" \
      TEST_RUNNER_TD_PANEL_TEXT="$panel1" \
      TEST_RUNNER_TD_PANEL_TEXT_2="$panel2" \
      exec xcodebuild test-without-building -project TailDesk.xcodeproj -scheme TailDeskUITests \
        -destination "platform=iOS Simulator,id=$SIM_DEVICE" -derivedDataPath "$dd" \
        -only-testing:TailDeskUITests/TouchOnRealHostTests/testTouchOnRealHost \
        -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO
    ) > "$xlog" 2>&1 &
    xpid=$!
    stamp 'xcodebuild test-without-building started'

    markers='01-connecting 02-session 03-hook-typed 04-pointer 05-keys 06-typed 07-textedit 08-landscape 09-landscape-later done'
    trace_deadline=$((SECONDS + 90))
    deadline=$((SECONDS + 200))
    while [ "$SECONDS" -lt "$deadline" ]; do
      if [ -z "$trace" ]; then
        trace="$(find_trace)"
        if [ -n "$trace" ]; then
          stamp 'the app was launched by the test'
          simraw ios-rh-01-connecting.png
        fi
      fi
      if [ -n "$trace" ] && [ -f "$trace" ]; then
        # 每一輪都留一份：測試結束之後 App 的資料夾不一定還在
        cp "$trace" "$tcopy" 2>/dev/null || true
        if [ "$connected" = "0" ] && grep -q 'state=connected' "$tcopy" 2>/dev/null; then
          connected=1; : > "$mdir/connected.flag"; stamp 'app trace: connected'
        fi
        if [ "$connected" = "0" ] && [ "$failed" = "0" ] && grep -q 'state=failed' "$tcopy" 2>/dev/null; then
          failed=1; : > "$mdir/failed.flag"; stamp 'app trace: failed'
        fi
        if [ "$hook" = "0" ] && grep -q 'text sent' "$tcopy" 2>/dev/null; then
          hook=1; : > "$mdir/hooktext.flag"; stamp 'app trace: launch-hook text sent'
        fi
      fi
      for m in $markers; do
        if [ -f "$mdir/$m.marker" ] && [ ! -f "$mdir/$m.ack" ]; then
          on_marker "$m"
          : > "$mdir/$m.ack"
          stamp "marker $m handled"
          [ "$m" = "done" ] && finished=1
        fi
      done
      [ "$finished" = "1" ] && break
      if ! kill -0 "$xpid" 2>/dev/null; then stamp 'xcodebuild ended before the test reported done'; break; fi
      if [ -z "$trace" ] && [ "$SECONDS" -ge "$trace_deadline" ]; then stamp 'the UI test did not launch the app within 90 s'; break; fi
      sleep 0.2
    done
    [ "$finished" = "1" ] || stamp 'the test did not reach its last marker'

    if [ -z "$trace" ]; then
      # 測試連 App 都沒開起來（runner 起不來之類）：停掉自己開的 xcodebuild，改走舊的走法
      mode=legacy
      if kill -0 "$xpid" 2>/dev/null; then kill "$xpid" 2>/dev/null || true; fi
      wait "$xpid" 2>/dev/null; xexit=$?
      xpid=''
      xcrun simctl terminate "$SIM_DEVICE" com.example.taildesk.uitests.xctrunner 2>/dev/null || true
      echo "xcodebuild exit $xexit; its output (filtered):"
      grep -E 'error|Test Case|Testing failed|\*\* TEST|not currently configured|Unable|cannot|denied' "$xlog" 2>/dev/null | head -25 | scrub
      tail -12 "$xlog" 2>/dev/null | scrub
    fi
  fi

  if [ "$mode" = "legacy" ]; then
    section 'launch-hook flow without touch (fallback)'
    legacy_flow
  fi

  section 'app trace (states and seconds only)'
  if [ -f "$tcopy" ]; then redact < "$tcopy" | head -40; else echo 'no trace file'; fi

  section 'text in the host document'
  perl -e 'alarm shift; exec @ARGV or exit 127' 12 osascript -e 'tell application "TextEdit" to get text of document 1' > "$work/doctext.txt" 2>&1
  docexit=$?
  echo "osascript exit $docexit"
  tail -4 "$work/doctext.txt" | scrub

  section 'host status while connected'
  if [ -s "$clifile" ]; then limited 20 "$(cat "$clifile")" status | head -30; fi

  if [ -n "$xpid" ]; then
    section 'UI test result'
    for i in $(seq 1 80); do kill -0 "$xpid" 2>/dev/null || break; sleep 0.5; done
    if kill -0 "$xpid" 2>/dev/null; then
      echo 'xcodebuild is still running 40 s after the last marker; stopping it'
      kill "$xpid" 2>/dev/null || true
    fi
    wait "$xpid" 2>/dev/null; xexit=$?
    stamp "xcodebuild exit $xexit"
    grep -E "Test Case|Test Suite 'All tests'|Executed [0-9]+ test|error:|\*\* TEST|XCTSkip|Testing failed" "$xlog" 2>/dev/null | head -30 | scrub
    if [ "$xexit" != "0" ]; then echo '--- last lines of the xcodebuild output ---'; tail -25 "$xlog" 2>/dev/null | scrub; fi
  fi
  stop_watcher

  section 'touch results (host monitor log against the test steps)'
  rm -f "$work/typed-ok.txt"
  TD_MODE="$mode" TD_WLOG="$wlog" TD_STEPS="$mdir/steps.jsonl" TD_WATCHER="$watcher" \
  TD_HOOK_TEXT="$typed" TD_PANEL_TEXT="$panel1" TD_PANEL_TEXT_2="$panel2" \
  TD_DOC_FILE="$work/doctext.txt" TD_DOC_EXIT="$docexit" TD_RTF="$work/desk/TailDesk real-host test.rtf" \
  TD_UI_EXIT="$xexit" TD_TYPED_OK_FILE="$work/typed-ok.txt" python3 - <<'PY' | scrub | tee "$results"
# 把主機監看視窗的記錄（每行一個 JSON）和測試記下的每一步時間對起來。
# 沒跑到的檢查一律印 not_tested，不會印 1。
import json
import os

env = os.environ
mode = env.get("TD_MODE", "uitest")


def load(path):
    rows = []
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    row = json.loads(line)
                except ValueError:
                    continue
                if isinstance(row, dict):
                    rows.append(row)
    except OSError:
        return None
    return rows


def read_text(path):
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            return f.read()
    except OSError:
        return None


def num(value, default=0.0):
    try:
        return float(value)
    except (TypeError, ValueError):
        return default


def out(text):
    print("IOS_TOUCH: " + text)


def quoted(text, limit=90):
    kept = "".join(ch for ch in text if ch.isprintable())
    return json.dumps(kept[:limit], ensure_ascii=False)


events = load(env.get("TD_WLOG", "")) or []
step_rows = load(env.get("TD_STEPS", "")) or []
steps = {}
for row in step_rows:
    steps[str(row.get("step"))] = row

start = next((e for e in events if e.get("ev") == "start"), None)
t_start = num(start.get("t")) if start else None

CMD = 1 << 20
CTRL = 1 << 18


def state_at(t):
    last = None
    for e in events:
        if e.get("ev") == "state" and num(e.get("t")) <= t:
            last = e
    return last


def cursor_before(t):
    pos = None
    last = None
    for e in events:
        if num(e.get("t")) >= t:
            break
        if e.get("ev") in ("start", "cursor") and "x" in e and "y" in e:
            pos = (num(e["x"]), num(e["y"]))
            last = e
    return pos, last


def window(name):
    """回傳（這一步、這一步期間主機收到的事件、不能判斷的原因）"""
    if mode != "uitest":
        return None, [], "the UI test did not run; launch-hook flow only"
    s = steps.get(name)
    if s is None:
        return None, [], "this step did not run"
    note = str(s.get("note", ""))
    if note.startswith("skipped") or note.startswith("failed"):
        return s, [], note
    if start is None:
        return s, [], "the host monitor was not running (" + env.get("TD_WATCHER", "not_started") + ")"
    t0, t1 = num(s.get("t0")), num(s.get("t1"))
    if t_start > t0:
        return s, [], "the host monitor started after this step"
    rows = [e for e in events if t0 <= num(e.get("t")) <= t1]
    return s, rows, None


def where(s):
    """點擊或按鍵沒到的時候，附上監看視窗當時的狀態，方便判斷是誰的問題"""
    t0 = num(s.get("t0"))
    st = state_at(t0)
    _, last = cursor_before(num(s.get("t1")))
    parts = []
    if st is not None:
        parts.append("monitor_active=%d monitor_key=%d" % (1 if st.get("active") else 0, 1 if st.get("key") else 0))
    if last is not None and "inside" in last:
        parts.append("cursor_inside_monitor=%d" % (1 if last.get("inside") else 0))
    return " ".join(parts)


def typed_in(rows):
    parts = []
    for e in rows:
        if e.get("ev") == "paste":
            parts.append(str(e.get("chars", "")))
        elif e.get("ev") == "key":
            if int(num(e.get("mods"))) & (CMD | CTRL):
                continue
            parts.append(str(e.get("chars", "")))
    text = "".join(parts)
    return "".join(ch for ch in text if ch >= " " and ch != "\x7f" and not ("" <= ch <= ""))


def count(rows, ev, button=None):
    return len([e for e in rows if e.get("ev") == ev and (button is None or e.get("button") == button)])


def check_move(name, label, extra=False):
    s, rows, why = window(name)
    if why:
        out("%s=not_tested (%s)" % (label, why))
        return
    cur = [e for e in rows if e.get("ev") == "cursor"]
    if not cur:
        out("%s=0 cursor_samples=0" % label)
        return
    before, _ = cursor_before(num(s.get("t0")))
    if before is None:
        before = (num(cur[0].get("x")), num(cur[0].get("y")))
    dx = num(cur[-1].get("x")) - before[0]
    dy = -(num(cur[-1].get("y")) - before[1])
    moved = abs(dx) + abs(dy) >= 2
    line = "%s=%d dx=%+.0f dy=%+.0f cursor_samples=%d" % (label, 1 if moved else 0, dx, dy, len(cur))
    if extra:
        line += " left_button_downs=%d" % count(rows, "down", "left")
    out(line + " (host points, right and down positive)")


def check_clicks(name, label, button):
    s, rows, why = window(name)
    if why:
        out("%s=not_tested (%s)" % (label, why))
        return
    downs, ups = count(rows, "down", button), count(rows, "up", button)
    line = "%s=%d downs=%d ups=%d" % (label, 1 if downs >= 1 and ups >= 1 else 0, downs, ups)
    if downs == 0:
        line += " " + where(s)
    out(line.rstrip())


typed_ok = 0

# ---- 總覽 ----
ui_exit = env.get("TD_UI_EXIT", "")
if mode != "uitest":
    out("ui_test=not_run (fallback to the launch-hook flow, exit %s)" % (ui_exit or "none"))
elif ui_exit == "0":
    out("ui_test=passed")
else:
    out("ui_test=failed exit=%s" % (ui_exit or "unknown"))
config = steps.get("config")
if config is not None:
    out(str(config.get("note", "")).replace("config source: ", "config_source=").replace(" ", "_"))
if start is None:
    out("host_monitor=not_running (%s)" % env.get("TD_WATCHER", "not_started"))
else:
    first = state_at(num(steps.get("two_finger_tap_first", {}).get("t0"), t_start + 1.0))
    out("host_monitor=running window=%.0fx%.0f screen=%.0fx%.0f active=%d key=%d" % (
        num(start.get("win_w")), num(start.get("win_h")), num(start.get("screen_w")), num(start.get("screen_h")),
        1 if first and first.get("active") else 0, 1 if first and first.get("key") else 0))
    out("host_events cursor=%d left_down=%d right_down=%d drag=%d scroll=%d key=%d paste=%d" % (
        count(events, "cursor"), count(events, "down", "left"), count(events, "down", "right"),
        count(events, "drag"), count(events, "scroll"), count(events, "key"), count(events, "paste")))
timeouts = [name[len("marker "):] for name in steps if name.startswith("marker ")]
if timeouts:
    out("marker_timeouts=" + ",".join(sorted(timeouts)))

# ---- 一個手勢一行 ----
check_move("drag", "drag_moved_cursor", extra=True)
check_clicks("tap", "tap_left_click", "left")
check_clicks("two_finger_tap_first", "two_finger_tap_right_click_first_gesture", "right")
check_clicks("two_finger_tap_after_tap", "two_finger_tap_right_click_after_tap", "right")

s, rows, why = window("long_press_drag")
if why:
    out("long_press_drag_holds_left=not_tested (%s)" % why)
else:
    downs = [e for e in rows if e.get("ev") == "down" and e.get("button") == "left"]
    ups = [e for e in rows if e.get("ev") == "up" and e.get("button") == "left"]
    held_moves = 0
    if downs:
        t_down = num(downs[0].get("t"))
        t_up = num(ups[-1].get("t")) if ups else num(s.get("t1"))
        held_moves = len([e for e in rows if e.get("ev") in ("drag", "cursor") and t_down <= num(e.get("t")) <= t_up])
    ok = bool(downs) and bool(ups) and held_moves >= 1
    line = "long_press_drag_holds_left=%d downs=%d ups=%d moves_while_held=%d" % (1 if ok else 0, len(downs), len(ups), held_moves)
    if not downs:
        line += " " + where(s)
    out(line.rstrip())

s, rows, why = window("two_finger_pan")
if why:
    out("two_finger_pan_scrolls=not_tested (%s)" % why)
else:
    wheel = [e for e in rows if e.get("ev") == "scroll"]
    line = "two_finger_pan_scrolls=%d wheel_events=%d sum_dx=%+.0f sum_dy=%+.0f (two fingers moved down together)" % (
        1 if wheel else 0, len(wheel), sum(num(e.get("dx")) for e in wheel), sum(num(e.get("dy")) for e in wheel))
    if not wheel:
        line += " " + where(s)
    out(line.rstrip())
for name in ("session_frame", "public_two_finger_tap_start", "public_two_finger_tap"):
    extra = steps.get(name)
    if extra is not None:
        out("%s=%s" % (name, str(extra.get("note", "")).replace("\n", " ")))

panel = steps.get("open_key_panel")
if mode == "uitest" and panel is not None:
    out("key_panel_opened=%d %s" % (1 if panel.get("ok") else 0, str(panel.get("note", ""))))

s, rows, why = window("key_escape")
if why:
    out("key_row_key_on_host=not_tested (%s)" % why)
else:
    codes = [int(num(e.get("code"), -1)) for e in rows if e.get("ev") == "key"]
    line = "key_row_key_on_host=%d key=Escape keycode=53" % (1 if 53 in codes else 0)
    if 53 not in codes:
        line += " keycodes_seen=%s %s" % (codes[:8], where(s))
    out(line.rstrip())

s, rows, why = window("panel_text")
expected = env.get("TD_PANEL_TEXT", "")
if why:
    out("typed_text_on_host=not_tested (%s)" % why)
else:
    got = typed_in(rows)
    ok = bool(expected) and expected in got
    typed_ok = max(typed_ok, 1 if ok else 0)
    line = "typed_text_on_host=%d text=%s keys=%d pastes=%d" % (1 if ok else 0, quoted(got), count(rows, "key"), count(rows, "paste"))
    if not ok:
        line += " expected=%s %s" % (quoted(expected), where(s))
    out(line.rstrip())

hook_text = env.get("TD_HOOK_TEXT", "")
hook = steps.get("hook_text")
if mode != "uitest":
    out("typed_via_launch_hook=not_tested (no host monitor in the launch-hook flow; see typed_text_in_textedit)")
elif hook is None:
    out("typed_via_launch_hook=not_tested (this step did not run)")
elif not hook.get("ok"):
    out("typed_via_launch_hook=not_tested (%s)" % str(hook.get("note", "")))
elif start is None:
    out("typed_via_launch_hook=not_tested (the host monitor was not running)")
else:
    rows = [e for e in events if num(e.get("t")) <= num(hook.get("t1"))]
    got = typed_in(rows)
    ok = bool(hook_text) and hook_text in got
    typed_ok = max(typed_ok, 1 if ok else 0)
    line = "typed_via_launch_hook=%d text=%s" % (1 if ok else 0, quoted(got))
    if not ok:
        line += " expected=%s %s" % (quoted(hook_text), where(hook))
    out(line.rstrip())

# ---- TextEdit 裡的字：先用 osascript 讀文件，讀不到再看磁碟上的檔案 ----
doc = read_text(env.get("TD_DOC_FILE", ""))
doc_exit = env.get("TD_DOC_EXIT", "")
rtf = read_text(env.get("TD_RTF", ""))
if mode == "uitest":
    expected_doc = env.get("TD_PANEL_TEXT_2", "")
    s, _, why = window("panel_text_textedit")
    if why and "host monitor" in why:
        why = None
else:
    expected_doc = hook_text
    why = None
readable = doc is not None and doc_exit == "0"
doc_lines = [line for line in (doc or "").splitlines() if line.strip()]
last_line = doc_lines[-1] if doc_lines else ""
out("textedit_read exit=%s readable=%d chars=%d last_line=%s" % (doc_exit or "none", 1 if readable else 0, len(doc or "") if readable else 0, quoted(last_line)))
if why:
    out("typed_text_in_textedit=not_tested (%s)" % why)
elif readable:
    squash = lambda text: " ".join(text.split()).lower()
    ok = bool(expected_doc) and expected_doc in doc
    near = bool(expected_doc) and squash(expected_doc) in squash(doc)
    typed_ok = max(typed_ok, 1 if ok else 0)
    line = "typed_text_in_textedit=%d source=document" % (1 if ok else 0)
    if not ok:
        line += " expected=%s same_ignoring_case_and_spacing=%d" % (quoted(expected_doc), 1 if near else 0)
    out(line)
elif rtf is not None and expected_doc and expected_doc in rtf:
    typed_ok = 1
    out("typed_text_in_textedit=1 source=file_on_disk (the document could not be read with osascript)")
else:
    out("typed_text_in_textedit=not_tested (the TextEdit document could not be read: osascript exit %s)" % (doc_exit or "none"))
if mode == "uitest" and readable and hook_text:
    out("launch_hook_text_in_textedit=%d (1 would mean the monitor did not have the keyboard when the hook typed)" % (1 if hook_text in doc else 0))

check_move("landscape_drag", "landscape_drag_moved_cursor")

path = env.get("TD_TYPED_OK_FILE", "")
if path:
    with open(path, "w") as f:
        f.write(str(typed_ok))

# ---- 每一步和主機收到的事件（這份紀錄下載不到產物，所以印在這裡） ----
base = t_start if t_start is not None else (num(step_rows[0].get("t0")) if step_rows else 0.0)
for row in step_rows:
    print("IOS_TOUCH_STEP: %+8.2f..%+8.2f ok=%d %s | %s" % (
        num(row.get("t0")) - base, num(row.get("t1")) - base, 1 if row.get("ok") else 0, row.get("step"), row.get("note", "")))
printed = 0
run_keys = []
run_cursor = []


def flush():
    global printed, run_keys, run_cursor
    if run_keys:
        text = "".join(ch if ch.isprintable() else "." for ch in "".join(str(e.get("chars", "")) for e in run_keys))
        print("IOS_TOUCH_EVENT: %+8.2f key x%d codes=%s text=%s" % (
            num(run_keys[0].get("t")) - base, len(run_keys), [int(num(e.get("code"), -1)) for e in run_keys][:6], json.dumps(text[:70], ensure_ascii=False)))
        printed += 1
        run_keys = []
    if run_cursor:
        a, b = run_cursor[0], run_cursor[-1]
        print("IOS_TOUCH_EVENT: %+8.2f cursor x%d from %.0f,%.0f to %.0f,%.0f inside=%d" % (
            num(a.get("t")) - base, len(run_cursor), num(a.get("x")), num(a.get("y")), num(b.get("x")), num(b.get("y")), 1 if b.get("inside") else 0))
        printed += 1
        run_cursor = []


for e in events:
    if printed >= 140:
        print("IOS_TOUCH_EVENT: (more events not shown)")
        break
    ev = e.get("ev")
    if ev == "key":
        if run_cursor:
            flush()
        run_keys.append(e)
        continue
    if ev == "cursor":
        if run_keys:
            flush()
        run_cursor.append(e)
        continue
    if ev == "drag":
        continue
    flush()
    fields = " ".join("%s=%s" % (k, json.dumps(v, ensure_ascii=False)) for k, v in sorted(e.items()) if k not in ("ev", "t", "nx", "ny"))
    print("IOS_TOUCH_EVENT: %+8.2f %s %s" % (num(e.get("t")) - base, ev, fields))
    printed += 1
flush()
PY
  typed_ok="$(cat "$work/typed-ok.txt" 2>/dev/null || echo 0)"
  # 記錄檔留一份在產物裡（裡面只有測試用的字串，沒有 token）
  cp "$wlog" "$out/hostwatch.jsonl" 2>/dev/null || true
  cp "$mdir/steps.jsonl" "$out/steps.jsonl" 2>/dev/null || true
  cp "$results" "$out/touch-results.txt" 2>/dev/null || true
  rm -f "$cfg"

  section 'demo screens (corner tag)'
  xcrun simctl get_app_container "$SIM_DEVICE" "$BUNDLE_APP" >/dev/null 2>&1 || xcrun simctl install "$SIM_DEVICE" "$app"
  for state in session keys unstable reconnecting connecting error settings; do
    xcrun simctl terminate "$SIM_DEVICE" "$BUNDLE_APP" 2>/dev/null || true
    xcrun simctl launch "$SIM_DEVICE" "$BUNDLE_APP" -demo "$state" >/dev/null
    sleep 5
    simshot "ios-demo-$state.png"
  done
  xcrun simctl terminate "$SIM_DEVICE" "$BUNDLE_APP" 2>/dev/null || true
  xcrun simctl launch "$SIM_DEVICE" "$BUNDLE_APP" >/dev/null
  sleep 6
  simshot ios-connect.png

  section 'pictures'
  # 橫向那兩張：如果拍出來還是直的（畫面緩衝區沒有跟著轉），轉成橫的並說一聲
  for n in ios-rh-05-landscape.png ios-rh-06-landscape-later.png; do
    f="$out/$n"
    [ -f "$f" ] || continue
    pw="$(sips -g pixelWidth "$f" 2>/dev/null | awk '/pixelWidth/ {print $2}')"
    ph="$(sips -g pixelHeight "$f" 2>/dev/null | awk '/pixelHeight/ {print $2}')"
    echo "$n: ${pw:-?}x${ph:-?}"
    if [ "$mode" = "uitest" ] && [ -n "$pw" ] && [ -n "$ph" ] && [ "$ph" -gt "$pw" ]; then
      sips -r 270 "$f" >/dev/null 2>&1 && echo "$n: was captured upright; rotated by the script (sips -r 270)"
    fi
  done
  while read -r n; do
    [ -n "$n" ] && sips -Z 1400 "$out/$n" >/dev/null 2>&1
  done < "$shots"
  stamp 'run phase done'

  echo '-----BEGIN RESULTS-----'
  echo "IOS_RESULT: connected=$connected typed_text_on_host=$typed_ok"
  echo '-----END RESULTS-----'
  for f in "$out"/ios-rh-*.png "$out"/ios-touch-*.png "$out"/mac-host-before.png "$out"/mac-host-connected.png "$out"/mac-host-typed.png "$out"/mac-touch-*.png "$out"/ios-demo-*.png "$out"/ios-connect.png; do
    case "$f" in *\**) continue ;; esac
    emit "$f"
  done
  [ "$connected" = "1" ] || exit 1
  exit 0
fi

echo "unknown phase: $PHASE"
exit 2
