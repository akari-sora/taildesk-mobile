# 在 GitHub 的 Windows 代管機器上試著把 TailRemote 主機跑起來，再用 desktop-smoke 連一次。
#
# 這支腳本只在 CI 的拋棄式機器上跑。每一步都有時間上限；哪一步不成就把看到的印出來，接著做下一步。
# 連線用的 token 只留在這台機器的記憶體和暫存檔裡：印到紀錄之前一律換成 <redacted>。
param(
    [string]$Version = 'v2.4.0',
    [string]$Repo = 'LewisOrton/tailremote',
    [string]$Phase = 'host'   # host：下載、啟動、找出連線網址；smoke：用 desktop-smoke 連
)

$ErrorActionPreference = 'Continue'
$ProgressPreference = 'SilentlyContinue'
$work = Join-Path $env:RUNNER_TEMP 'realhost'
$dl = Join-Path $work 'dl'
$app = Join-Path $work 'app'
$out = Join-Path $work 'out'
$secretFile = Join-Path $work 'direct-url.txt'   # 不上傳
New-Item -ItemType Directory -Force $work, $dl, $app, $out | Out-Null

function Section([string]$t) { Write-Host ""; Write-Host "===== $t =====" }

function Redact([string]$s) {
    if ($null -eq $s) { return '' }
    $s = $s -replace '(?i)(token=)[A-Za-z0-9_\-\.~%+/=]+', '$1<redacted>'
    $s = $s -replace '(?i)("?(?:direct_?)?token"?\s*[:=]\s*"?)[A-Za-z0-9_\-\.~%+/=]{6,}', '$1<redacted>'
    $s = $s -replace '(?i)(cookie:?\s*[A-Za-z0-9_\-]+=)[^;\s"]+', '$1<redacted>'
    return $s
}

function Say([string]$s) { Write-Host (Redact $s) }

# 跑一個指令，最多等 $Secs 秒；逾時就連同子行程一起結束。回傳合併後的輸出（沒遮過的原文）。
function Run-Limited([string]$Exe, [string[]]$ArgList, [int]$Secs, [switch]$KeepRunning) {
    $so = [System.IO.Path]::GetTempFileName(); $se = [System.IO.Path]::GetTempFileName()
    $p = $null
    try {
        if ($ArgList -and $ArgList.Count -gt 0) {
            $p = Start-Process -FilePath $Exe -ArgumentList $ArgList -RedirectStandardOutput $so -RedirectStandardError $se -PassThru -WindowStyle Hidden
        } else {
            $p = Start-Process -FilePath $Exe -RedirectStandardOutput $so -RedirectStandardError $se -PassThru -WindowStyle Hidden
        }
    } catch {
        return "[could not start: $($_.Exception.Message)]"
    }
    $done = $p.WaitForExit($Secs * 1000)
    $note = ''
    if (-not $done) {
        if ($KeepRunning) {
            $note = "[still running after ${Secs}s, left running, pid $($p.Id)]"
        } else {
            & taskkill /T /F /PID $p.Id 2>&1 | Out-Null
            $note = "[timed out after ${Secs}s, stopped]"
        }
    } else {
        $note = "[exit $($p.ExitCode)]"
    }
    Start-Sleep -Milliseconds 300
    $text = ''
    try { $text += (Get-Content $so -Raw -ErrorAction SilentlyContinue) } catch {}
    try { $e = (Get-Content $se -Raw -ErrorAction SilentlyContinue); if ($e) { $text += "`n[stderr]`n$e" } } catch {}
    return "$text`n$note"
}

function Clip([string]$s, [int]$max = 6000) {
    if ($null -eq $s) { return '' }
    if ($s.Length -gt $max) { return $s.Substring(0, $max) + "`n[... cut, $($s.Length) chars in all]" }
    return $s
}

function Listening() {
    try {
        return Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
            Where-Object { $_.LocalPort -in 7443, 7444 } |
            ForEach-Object {
                $pn = ''
                try { $pn = (Get-Process -Id $_.OwningProcess -ErrorAction SilentlyContinue).ProcessName } catch {}
                "$($_.LocalAddress):$($_.LocalPort) pid=$($_.OwningProcess) $pn"
            }
    } catch { return @() }
}

function PrivateIp() {
    try {
        $ip = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
            Where-Object { $_.IPAddress -match '^(10\.|192\.168\.|172\.(1[6-9]|2[0-9]|3[01])\.)' } |
            Select-Object -First 1 -ExpandProperty IPAddress
        return $ip
    } catch { return $null }
}

function Screenshot([string]$path) {
    try {
        Add-Type -AssemblyName System.Windows.Forms, System.Drawing
        $b = [System.Windows.Forms.SystemInformation]::VirtualScreen
        $bmp = New-Object System.Drawing.Bitmap $b.Width, $b.Height
        $g = [System.Drawing.Graphics]::FromImage($bmp)
        $g.CopyFromScreen($b.Left, $b.Top, 0, 0, $bmp.Size)
        $bmp.Save($path, [System.Drawing.Imaging.ImageFormat]::Png)
        $g.Dispose(); $bmp.Dispose()
        Write-Host "host screenshot saved: $(Split-Path $path -Leaf) ($($b.Width)x$($b.Height))"
    } catch { Write-Host "host screenshot failed: $($_.Exception.Message)" }
}

function Find-Token([string]$text) {
    if (-not $text) { return $null }
    $m = [regex]::Match($text, '(?i)token=([A-Za-z0-9_\-\.~%+/=]{6,})')
    if ($m.Success) { return $m.Groups[1].Value }
    return $null
}

# ---------------------------------------------------------------- smoke
if ($Phase -eq 'smoke') {
    Section 'desktop-smoke against the host on this machine'
    if (-not (Test-Path $secretFile)) { Write-Host 'SMOKE_SKIPPED: no Direct URL was found in the host phase'; exit 0 }
    $url = (Get-Content $secretFile -Raw).Trim()
    Say "url: $url"
    $exe = Join-Path $env:GITHUB_WORKSPACE 'target\debug\desktop-smoke.exe'
    if (-not (Test-Path $exe)) { Write-Host 'SMOKE_SKIPPED: desktop-smoke.exe was not built'; exit 0 }
    Screenshot (Join-Path $out 'host-desktop-before.png')
    $env:TAILDESK_DUMP_ANNEXB = Join-Path $out 'received-video.h264'
    $env:TAILDESK_SMOKE_SECS = '12'
    $r = Run-Limited $exe @($url, 'normal') 60
    Say (Clip $r 12000)
    Screenshot (Join-Path $out 'host-desktop-after.png')
    if (Test-Path $env:TAILDESK_DUMP_ANNEXB) { Write-Host "dump bytes: $((Get-Item $env:TAILDESK_DUMP_ANNEXB).Length)" }
    if ($r -match '\[exit 0\]') { Write-Host 'SMOKE_RESULT: connected and received a keyframe' } else { Write-Host 'SMOKE_RESULT: failed' }
    # 指標對照測試：一步一步送移動、點擊、拖曳，每一步之後讀這台主機的游標位置和最前面的視窗
    Section 'pointer check against the host on this machine'
    $tools = Join-Path $PSScriptRoot 'host-tools.ps1'
    & pwsh -NoProfile -File $tools -Action cursor-selftest 2>&1 | ForEach-Object { Write-Host $_ }
    Remove-Item Env:TAILDESK_DUMP_ANNEXB -ErrorAction SilentlyContinue
    $env:TAILDESK_SMOKE_SECS = '100'
    $env:TAILDESK_SMOKE_HOOK = (ConvertTo-Json -Compress @('pwsh', '-NoProfile', '-File', $tools, '-Action', 'probe', '-Path'))
    $r2 = Run-Limited $exe @($url, 'pointer-check') 150
    Say (Clip $r2 30000)
    Remove-Item Env:TAILDESK_SMOKE_HOOK -ErrorAction SilentlyContinue
    if ($r2 -match 'pointer-check steps finished') { Write-Host 'POINTER_CHECK: all steps were sent' } else { Write-Host 'POINTER_CHECK: did not finish' }
    foreach ($n in 'baseline', 'type-text', 'hover-b', 'swipe', 'click-start', 'key-escape', 'drag', 'right-click') {
        & pwsh -NoProfile -File $tools -Action emit -Path (Join-Path $out "pc-$n.png") 2>&1 | ForEach-Object { Write-Host $_ }
    }
    Section 'host status after the session'
    $cliFile = Join-Path $work 'cli.txt'
    if (Test-Path $cliFile) {
        $cli = (Get-Content $cliFile -Raw).Trim()
        Say (Clip (Run-Limited $cli @('status') 20))
    }
    exit 0
}

# ---------------------------------------------------------------- host
Section 'machine'
try { Get-CimInstance Win32_OperatingSystem | ForEach-Object { Write-Host "$($_.Caption) $($_.Version)" } } catch {}
try { Get-CimInstance Win32_VideoController | ForEach-Object { Write-Host "video: $($_.Name) | driver $($_.DriverVersion) | $($_.CurrentHorizontalResolution)x$($_.CurrentVerticalResolution)" } } catch {}
Write-Host "interactive: $([Environment]::UserInteractive) session: $((Get-Process -Id $PID).SessionId) user: $env:USERNAME"
try { & query.exe session 2>&1 | ForEach-Object { Write-Host $_ } } catch {}
Write-Host "private ipv4: $(PrivateIp)"
try {
    $ci = Get-ComputerInfo -Property 'HyperV*' -ErrorAction SilentlyContinue
    Write-Host "HyperVisorPresent=$($ci.HyperVisorPresent) VMMonitorModeExtensions=$($ci.HyperVRequirementVMMonitorModeExtensions) Virtualization=$($ci.HyperVRequirementVirtualizationFirmwareEnabled)"
} catch {}
foreach ($f in 'HypervisorPlatform', 'Microsoft-Hyper-V', 'VirtualMachinePlatform') {
    try { $s = Get-WindowsOptionalFeature -Online -FeatureName $f -ErrorAction SilentlyContinue; Write-Host "feature $f : $($s.State)" } catch { Write-Host "feature $f : unknown" }
}
Write-Host "ANDROID_HOME=$env:ANDROID_HOME emulator present: $(Test-Path (Join-Path "$env:ANDROID_HOME" 'emulator\emulator.exe'))"

Section 'release assets'
$assets = $null
try {
    $json = & gh release view $Version -R $Repo --json 'tagName,publishedAt,isPrerelease,assets' 2>&1
    $rel = $json | ConvertFrom-Json
    Write-Host "tag $($rel.tagName) published $($rel.publishedAt) prerelease=$($rel.isPrerelease)"
    $assets = $rel.assets
    $assets | ForEach-Object { Write-Host ("  {0}  {1} bytes" -f $_.name, $_.size) }
} catch {
    Write-Host "gh release view failed: $json"
    & gh release list -R $Repo -L 5 2>&1 | ForEach-Object { Write-Host $_ }
}

Section 'download and verify'
& gh release download $Version -R $Repo -D $dl -p '*windows*' -p '*SHA256*' -p '*.sha256' 2>&1 | ForEach-Object { Write-Host $_ }
Get-ChildItem $dl | ForEach-Object { Write-Host ("  {0}  {1} bytes" -f $_.Name, $_.Length) }
$sums = @{}
Get-ChildItem $dl -File | Where-Object { $_.Name -match 'SHA256|\.sha256$' } | ForEach-Object {
    foreach ($line in (Get-Content $_.FullName)) {
        $m = [regex]::Match($line, '^\s*([0-9a-fA-F]{64})\s+\*?(.+?)\s*$')
        if ($m.Success) { $sums[[System.IO.Path]::GetFileName($m.Groups[2].Value)] = $m.Groups[1].Value.ToLower() }
        elseif ($line -match '^\s*([0-9a-fA-F]{64})\s*$') { $sums[($_.Name -replace '\.sha256$', '')] = $Matches[1].ToLower() }
    }
}
$verified = @{}
Get-ChildItem $dl -File | Where-Object { $_.Name -notmatch 'SHA256|\.sha256$' } | ForEach-Object {
    $h = (Get-FileHash $_.FullName -Algorithm SHA256).Hash.ToLower()
    if ($sums.ContainsKey($_.Name)) {
        $ok = ($sums[$_.Name] -eq $h)
        $verified[$_.Name] = $ok
        Write-Host "  $($_.Name): sha256 $(if ($ok) { 'matches the published sum' } else { 'DOES NOT MATCH' })"
    } else {
        Write-Host "  $($_.Name): no published sum found (sha256 $h)"
    }
}
if ($verified.Values -contains $false) { Write-Host 'HOST_RESULT: stopped, a download does not match its published checksum'; exit 0 }

$zip = Get-ChildItem $dl -Filter '*.zip' | Select-Object -First 1
$setup = Get-ChildItem $dl -Filter '*setup*.exe' | Select-Object -First 1

function Probe-Dir([string]$root) {
    # 回傳看起來是命令列工具的那個 exe（--help 的輸出裡有 direct 或 status）
    $exes = Get-ChildItem $root -Recurse -Filter '*.exe' -ErrorAction SilentlyContinue | Sort-Object { $_.FullName.Length }
    Write-Host "exe files under $root :"
    $exes | Select-Object -First 30 | ForEach-Object { Write-Host ("  {0}  {1} bytes" -f $_.FullName.Substring($root.Length), $_.Length) }
    $found = $null
    foreach ($e in ($exes | Where-Object { $_.Name -match '(?i)tailremote' } | Select-Object -First 4)) {
        Section "$($e.Name) --help"
        $h = Run-Limited $e.FullName @('--help') 20
        Say (Clip $h 5000)
        if (-not $found -and $h -match '(?i)\bdirect\b' -and $h -match '(?i)\bstatus\b') { $found = $e.FullName }
    }
    return $found
}

function Start-Host([string]$cli) {
    Section 'version / status before start'
    Say (Clip (Run-Limited $cli @('--version') 15) 800)
    Say (Clip (Run-Limited $cli @('status') 25))
    Section 'start'
    Say (Clip (Run-Limited $cli @('start') 40 -KeepRunning))
    for ($i = 0; $i -lt 10; $i++) { if (Listening) { break }; Start-Sleep -Seconds 3 }
    Write-Host "listening on 7443/7444: $((Listening) -join ' ; ')"
    Section 'direct on'
    $d = Run-Limited $cli @('direct', 'on') 30
    Say (Clip $d)
    Start-Sleep -Seconds 4
    Section 'status'
    $s = Run-Limited $cli @('status') 25
    Say (Clip $s)
    Section 'url'
    $u = Run-Limited $cli @('url') 20
    Say (Clip $u)
    Section 'direct (no argument) / direct status / direct --help'
    $d2 = Run-Limited $cli @('direct') 20
    Say (Clip $d2 3000)
    $d3 = Run-Limited $cli @('direct', 'status') 20
    Say (Clip $d3 3000)
    Say (Clip (Run-Limited $cli @('direct', '--help') 20) 3000)
    Write-Host "listening on 7443/7444: $((Listening) -join ' ; ')"
    return "$d`n$s`n$u`n$d2`n$d3"
}

function Show-Data() {
    Section 'data folders and logs'
    $text = ''
    foreach ($root in @("$env:APPDATA", "$env:LOCALAPPDATA", "$env:PROGRAMDATA", "$env:USERPROFILE")) {
        Get-ChildItem $root -Directory -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '(?i)tailremote' } | ForEach-Object {
            Write-Host "folder: $($_.FullName)"
            Get-ChildItem $_.FullName -Recurse -File -ErrorAction SilentlyContinue | Select-Object -First 40 | ForEach-Object {
                Write-Host ("  {0}  {1} bytes" -f $_.FullName, $_.Length)
                if ($_.Length -lt 200000 -and $_.Extension -match '(?i)^\.(json|log|txt|toml|ini|yaml|yml)$') {
                    $c = Get-Content $_.FullName -Raw -ErrorAction SilentlyContinue
                    $text += "`n$c"
                    if ($_.Extension -match '(?i)log|txt') { Say (Clip ("--- tail of $($_.Name)`n" + (($c -split "`n" | Select-Object -Last 40) -join "`n")) 5000) }
                    else { Say (Clip ("--- $($_.Name)`n$c") 3000) }
                }
            }
        }
    }
    return $text
}

function Find-TokenInSettings([string]$text) {
    if (-not $text) { return $null }
    $m = [regex]::Match($text, '(?i)"(?:direct_?)?(?:network_?)?token"\s*:\s*"([A-Za-z0-9_\-\.~%+/=]{6,})"')
    if ($m.Success) { return $m.Groups[1].Value }
    return $null
}

$cli = $null
$all = ''
if ($zip) {
    Section "portable zip: $($zip.Name)"
    Expand-Archive -Path $zip.FullName -DestinationPath $app -Force
    Get-ChildItem $app -Recurse -File | Select-Object -First 60 | ForEach-Object { Write-Host ("  {0}  {1} bytes" -f $_.FullName.Substring($app.Length), $_.Length) }
    $cli = Probe-Dir $app
    if ($cli) { $all = Start-Host $cli } else { Write-Host 'no command-line tool recognised in the portable zip' }
}

if (-not (Listening) -and $setup) {
    Section "installer: $($setup.Name) (silent)"
    $log = Join-Path $out 'installer.log'
    Say (Clip (Run-Limited $setup.FullName @('/VERYSILENT', '/SUPPRESSMSGBOXES', '/NORESTART', "/LOG=$log") 180))
    if (Test-Path $log) { Get-Content $log -Tail 25 | ForEach-Object { Say $_ } }
    $inst = @("$env:ProgramFiles\TailRemote", "${env:ProgramFiles(x86)}\TailRemote", "$env:LOCALAPPDATA\Programs\TailRemote") | Where-Object { Test-Path $_ } | Select-Object -First 1
    if (-not $inst) {
        $inst = Get-ChildItem "$env:ProgramFiles", "$env:LOCALAPPDATA\Programs" -Directory -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '(?i)tailremote' } | Select-Object -First 1 -ExpandProperty FullName
    }
    Write-Host "installed to: $inst"
    if ($inst) {
        $cli2 = Probe-Dir $inst
        if ($cli2) { $cli = $cli2; $all += "`n" + (Start-Host $cli) }
    }
}

$settings = Show-Data

Section 'processes'
Get-Process -ErrorAction SilentlyContinue | Where-Object { $_.ProcessName -match '(?i)tailremote' } | ForEach-Object { Write-Host "  $($_.ProcessName) pid=$($_.Id) session=$($_.SessionId)" }
try { Get-Service -ErrorAction SilentlyContinue | Where-Object { $_.Name -match '(?i)tailremote' } | ForEach-Object { Write-Host "  service $($_.Name): $($_.Status)" } } catch {}

Section 'http checks'
$ip = PrivateIp
foreach ($u in @("http://127.0.0.1:7444/api/status", "http://${ip}:7444/api/status", "http://127.0.0.1:7443/api/status", "https://127.0.0.1:7443/api/status")) {
    $r = & curl.exe -s -k -m 6 -o NUL -w '%{http_code}' -H "Origin: http://${ip}:7444" $u 2>&1
    Write-Host "  $u -> $r"
}

Section 'result'
$tok = Find-Token $all
if (-not $tok) { $tok = Find-TokenInSettings $settings }
$l = Listening
if ($cli) { Set-Content -Path (Join-Path $work 'cli.txt') -Value $cli -NoNewline }
if ($tok -and ($l -match ':7444')) {
    Set-Content -Path $secretFile -Value "http://${ip}:7444/?token=$tok" -NoNewline
    Write-Host "HOST_RESULT: listening on 7444 and a Direct token was found (length $($tok.Length))"
} elseif ($l) {
    Write-Host "HOST_RESULT: listening ($($l -join ' ; ')) but no Direct token was found"
} else {
    Write-Host 'HOST_RESULT: nothing is listening on 7443 or 7444'
}
Screenshot (Join-Path $out 'host-desktop-start.png')
exit 0
