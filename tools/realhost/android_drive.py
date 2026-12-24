#!/usr/bin/env python3
"""在模擬器裡操作 TailDesk，連上真的 TailRemote 主機，把看到的畫面存下來。

主機可以在同一台機器上（--host-tools：直接跑 host-tools.ps1），
也可以在通道另一頭的機器上（--host-agent：問那邊的 host_agent.py）。
只透過 adb 操作畫面（點欄位、打字、按按鈕），App 本身沒有為了這個測試多開任何入口。
token 從檔案讀，不會印出來；所有輸出都先把 token 換掉。
截圖除了存檔，最後也用 base64 印在紀錄裡（-----BEGIN SHOT 檔名----- 到 -----END SHOT-----）。
"""

import argparse
import base64
import math
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

PKG = "com.taildesk.mobile"
ACT = PKG + "/.MainActivity"
# 狀態標籤顯示的字（App 的預設語言是英文；模擬器也是英文）。要整個相等，「Disconnected」不算
CONNECTED = "Connected"
TYPED = "Hello from TailDesk on Android"
TYPED_2 = "typed live over WebRTC"

SECRETS = []
T0 = time.time()

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:  # noqa: BLE001
    pass


# 沒有硬體加速的模擬器慢很多：RH_SLOW 是所有等待和 adb 逾時的倍數
SLOW = max(1.0, float(os.environ.get("RH_SLOW", "1") or "1"))


def nap(seconds):
    time.sleep(seconds * SLOW)


def redact(text):
    for s in SECRETS:
        if s:
            text = text.replace(s, "<token>")
    text = re.sub(r"(?i)(token=)[A-Za-z0-9_\-.~%+/=]+", r"\1<token>", text)
    text = re.sub(r"(?i)(tr_direct[A-Za-z0-9_]*=)[^;\s\"']+", r"\1<cookie>", text)
    return text


def say(msg=""):
    line = "[%6.1fs] %s" % (time.time() - T0, redact(str(msg)))
    sys.stdout.write(line + "\n")
    sys.stdout.flush()


def is_connected(text):
    return (text or "").strip() == CONNECTED


class Adb:
    def __init__(self, path):
        self.path = path

    def run(self, *args, timeout=30, binary=False):
        try:
            p = subprocess.run([self.path] + list(args), stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout * SLOW)
        except subprocess.TimeoutExpired:
            return b"" if binary else ""
        if binary:
            return p.stdout
        return (p.stdout + p.stderr).decode("utf-8", "replace").replace("\r", "")

    def shell(self, cmd, timeout=30):
        return self.run("shell", cmd, timeout=timeout)


class Ui:
    """畫面上各個元件的位置。先用 uiautomator，拿不到就退回 dumpsys 的 view 階層。"""

    def __init__(self, adb):
        self.adb = adb
        self.nodes = {}
        self.sys_nodes = {}
        self.source = "none"
        self.last_uia = ""
        self.last_dumpsys = ""

    def refresh(self):
        self.nodes = {}
        self.sys_nodes = {}
        for _ in range(3):
            out = self.adb.shell("uiautomator dump /sdcard/rh-ui.xml", timeout=25)
            self.last_uia = out.strip()[:400]
            if "dumped to" in out:
                xml = self.adb.run("exec-out", "cat", "/sdcard/rh-ui.xml", timeout=15)
                if self._parse_xml(xml):
                    self.source = "uiautomator"
                    return True
                if self.sys_nodes:
                    # 畫面讀到了，只是最上面不是 TailDesk（例如系統對話框）；重讀也一樣
                    break
            nap(0.7)
        self.last_dumpsys = self.adb.shell("dumpsys activity top", timeout=20)
        if self._parse_dumpsys(self.last_dumpsys):
            self.source = "dumpsys"
            return True
        self.source = "none"
        return False

    def diagnose(self):
        """找不到元件時，把兩種讀法各拿到什麼印出來（不含欄位內容）。"""
        say("uiautomator said: %r" % self.last_uia)
        say("ids on screen outside the app: %s" % (" ".join(sorted(self.sys_nodes)[:30]) or "none"))
        say("app ids found (%s): %s" % (self.source, " ".join(sorted(self.nodes)) or "none"))
        text = self.last_dumpsys or ""
        heads = [l.strip() for l in text.splitlines() if re.match(r"\s*(TASK|ACTIVITY) ", l)]
        say("dumpsys activity top: %d characters; sections: %s" % (len(text), " || ".join(heads)[:600] or "none"))
        block = self._app_block(text)
        if "View Hierarchy" in block:
            lines = block.split("View Hierarchy", 1)[1].splitlines()[:70]
            say("-----BEGIN VIEW HIERARCHY (first %d lines)-----" % len(lines))
            for line in lines:
                say(line[:220])
            say("-----END VIEW HIERARCHY-----")
        else:
            say("the app's section has no View Hierarchy part")

    def _parse_xml(self, xml):
        start = xml.find("<?xml")
        if start < 0:
            start = xml.find("<hierarchy")
        if start < 0:
            return False
        try:
            root = ET.fromstring(xml[start:])
        except ET.ParseError:
            return False
        for n in root.iter("node"):
            rid = n.get("resource-id", "")
            if not rid:
                continue
            m = re.match(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", n.get("bounds", ""))
            if not m:
                continue
            l, t, r, b = map(int, m.groups())
            if r <= l or b <= t:
                continue
            node = {"bounds": (l, t, r, b), "text": n.get("text", "")}
            if rid.startswith(PKG + ":id/"):
                self.nodes[rid.split("/", 1)[1]] = node
            else:
                # 別的套件（系統對話框等）：留完整的 id，用來認出擋在前面的東西
                self.sys_nodes[rid] = node
        return bool(self.nodes)

    @staticmethod
    def _app_block(text):
        """dumpsys activity top 每個 task 各列一段，順序不保證；只取 TailDesk 那一段。"""
        blocks = re.split(r"(?m)^(?=\s*ACTIVITY )", text)
        for b in blocks:
            if re.match(r"\s*ACTIVITY %s/" % re.escape(PKG), b):
                # 下一個 TASK 標頭之後不是這個 activity 的
                return re.split(r"(?m)^\s*TASK ", b, 1)[0]
        return ""

    def _parse_dumpsys(self, text):
        # 每一行：縮排 + 類別{雜湊 旗標 旗標 左,上-右,下 #id app:id/名字}，座標相對於上一層
        text = self._app_block(text)
        if "View Hierarchy" not in text:
            return False
        part = text.split("View Hierarchy", 1)[1]
        stack = []
        line_re = re.compile(r"^(\s*)\S+\{\S+ (\S+) \S+ (-?\d+),(-?\d+)-(-?\d+),(-?\d+)(?: #\S+ (\S+))?")
        for line in part.splitlines():
            m = line_re.match(line)
            if not m:
                if stack and line.strip() and not line.startswith(" "):
                    break
                continue
            depth = len(m.group(1))
            flags = m.group(2)
            l, t, r, b = int(m.group(3)), int(m.group(4)), int(m.group(5)), int(m.group(6))
            while stack and stack[-1][0] >= depth:
                stack.pop()
            ox = stack[-1][1] if stack else 0
            oy = stack[-1][2] if stack else 0
            shown = (stack[-1][3] if stack else True) and flags.startswith("V")
            stack.append((depth, ox + l, oy + t, shown))
            name = (m.group(7) or "").rstrip("}")
            if shown and name.startswith("app:id/") and r > l and b > t:
                self.nodes[name.split("/", 1)[1]] = {"bounds": (ox + l, oy + t, ox + r, oy + b), "text": None}
        return bool(self.nodes)

    def has(self, name):
        return name in self.nodes

    def text(self, name):
        n = self.nodes.get(name)
        return None if n is None else n["text"]

    def center(self, name):
        l, t, r, b = self.nodes[name]["bounds"]
        return (l + r) // 2, (t + b) // 2

    def bounds(self, name):
        return self.nodes[name]["bounds"]


class Driver:
    def __init__(self, args):
        self.adb = Adb(args.adb)
        self.ui = Ui(self.adb)
        self.out = args.out
        self.host_tools = args.host_tools
        self.host_agent = (args.host_agent or "").rstrip("/")
        # 代理在通道另一頭，不經過任何代理伺服器
        self.http = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        self.shots = []
        self.connected_how = ""
        self.touch_log_seen = 0
        os.makedirs(self.out, exist_ok=True)

    # ---- 主機那一側 ----
    def has_host(self):
        return bool(self.host_tools or self.host_agent)

    def agent_get(self, path, timeout=90):
        """回傳 (狀態碼, 內容 bytes, 標頭)。連不上時狀態碼是 0。"""
        try:
            with self.http.open(self.host_agent + path, timeout=timeout) as r:
                return r.status, r.read(), r.headers
        except urllib.error.HTTPError as e:
            return e.code, e.read(), e.headers
        except Exception as e:  # noqa: BLE001
            return 0, ("host agent not reachable: %s" % type(e).__name__).encode(), {}

    def host(self, action, path=None):
        if self.host_agent:
            _code, body, _h = self.agent_get("/host/" + action)
            return body.decode("utf-8", "replace").replace("\r", "")
        if not self.host_tools:
            return ""
        cmd = ["pwsh", "-NoProfile", "-File", self.host_tools, "-Action", action]
        if path:
            cmd += ["-Path", path]
        try:
            p = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=60)
            return p.stdout.decode("utf-8", "replace").replace("\r", "")
        except Exception as e:  # noqa: BLE001
            return "host tool failed: %s" % e

    def host_shot(self, name):
        path = os.path.join(self.out, name + ".png")
        if self.host_agent:
            code, body, headers = self.agent_get("/host/shot?name=" + urllib.parse.quote(name))
            if code == 200 and body[:8] == b"\x89PNG\r\n\x1a\n":
                with open(path, "wb") as f:
                    f.write(body)
                say(urllib.parse.unquote(headers.get("X-Host-Log", "") or "") or "host screenshot: %s.png" % name)
            else:
                say("host screenshot %s failed (status %d): %s" % (name, code, body[:200].decode("utf-8", "replace").strip()))
        else:
            say(self.host("shot", path).strip())
        if os.path.exists(path):
            self.shots.append(path)

    def host_foreground(self):
        """主機上現在最前面的視窗是誰、記事本在哪。讀不到的欄位是 None。"""
        out = self.host("foreground")
        fg = re.search(r"FOREGROUND pid=(\d+) name=(\S*)", out)
        np_pid = re.search(r"NOTEPAD_PID (\d+)", out)
        rect = re.search(r"NOTEPAD_RECT (-?\d+),(-?\d+),(-?\d+),(-?\d+)", out)
        return {
            "pid": int(fg.group(1)) if fg else None,
            "name": fg.group(2) if fg else "",
            "notepad": int(np_pid.group(1)) if np_pid else None,
            "rect": tuple(int(x) for x in rect.groups()) if rect else None,
        }

    def host_cursor(self):
        m = re.search(r"CURSOR (-?\d+),(-?\d+)", self.host("cursor"))
        return (int(m.group(1)), int(m.group(2))) if m else None

    def host_probe(self, label=""):
        """主機游標位置（GetCursorPos）和最前面的程式。回傳 ((x, y) 或 None, 程式名)。"""
        out = self.host("probe")
        line = ""
        for l in out.splitlines():
            if l.startswith("PROBE"):
                line = l.strip()
        say("host probe %s: %s" % (label, line or out.strip()[-200:]))
        m = re.search(r"pos=(-?\d+),(-?\d+)", line)
        fg = re.search(r"foreground=(\S*)", line)
        return ((int(m.group(1)), int(m.group(2))) if m else None, fg.group(1) if fg else "")

    def touch_log(self, label):
        """App 自己的除錯記錄（只有座標、次數和狀態）。每次只印新的幾行。"""
        out = self.adb.run("logcat", "-d", "-v", "time", "-s", "TailDesk:D", timeout=30)
        lines = [l for l in out.splitlines() if "TailDesk" in l]
        fresh = lines[self.touch_log_seen:]
        self.touch_log_seen = len(lines)
        say("-----BEGIN TOUCH LOG %s (%d new lines)-----" % (label, len(fresh)))
        for l in fresh[-60:]:
            say(l[:300])
        say("-----END TOUCH LOG-----")

    def swipe_check(self, label, dx=280, dy=130, ms=1200):
        """在遠端畫面上慢慢滑一下，回傳主機游標前後的位置。"""
        self.ui.refresh()
        if not self.ui.has("session_view"):
            say("swipe %s skipped: %s" % (label, self.state_line()))
            return None, None
        l, t, r, b = self.ui.bounds("session_view")
        cx, cy = (l + r) // 2, (t + b) // 2
        p0, _ = self.host_probe(label + " before")
        c0 = self.host_cursor()
        self.adb.shell("input swipe %d %d %d %d %d" % (cx - dx // 2, cy - dy // 2, cx + dx // 2, cy + dy // 2, ms))
        # 主機那邊的讀數會晚幾秒才跟上（第一次有指標輸入之前，GetCursorInfo 還會回報游標被隱藏、位置不動），
        # 所以兩種讀法都看，最多等 8 秒
        c1, p1 = c0, p0
        for _ in range(6):
            nap(1.2)
            c1 = self.host_cursor()
            if c1 is not None and c1 != c0:
                break
        p1, _ = self.host_probe(label + " after")
        say("swipe %s: session_view=%s host cursor (probe) %s -> %s, (forms) %s -> %s" % (label, (l, t, r, b), p0, p1, c0, c1))
        self.touch_log(label)
        if c0 is not None and c1 is not None:
            return c0, c1
        return p0, p1

    def start_check(self):
        """把游標推到左下角（開始按鈕），點一下，看主機最前面的程式有沒有換成開始功能表。"""
        self.ui.refresh()
        if not self.ui.has("session_view"):
            return "not run (session view not found)"
        l, t, r, b = self.ui.bounds("session_view")
        cx, cy = (l + r) // 2, (t + b) // 2
        mx, my = min(0.40 * (r - l), 420), min(0.40 * (b - t), 520)
        pos = None
        for _ in range(6):
            self.adb.shell("input swipe %d %d %d %d 900" % (cx + mx / 2, cy - my / 2, cx - mx / 2, cy + my / 2))
            nap(0.7)
            pos, _fg = self.host_probe("steer to Start")
            if pos is not None and pos[0] <= 30 and pos[1] >= 680:
                break
        if pos is None:
            return "unknown (the host cursor position could not be read)"
        if not (pos[0] <= 30 and pos[1] >= 680):
            return "not run (could not steer the host cursor to the Start button, it is at %s)" % (pos,)
        _p, fg0 = self.host_probe("before Start tap")
        self.adb.shell("input tap %d %d" % (cx, cy))
        # 開始功能表在這種機器上要好幾秒才會變成最前面的程式（上一輪 3.5 秒時還沒，10 秒時截圖已經開了），最多等 24 秒
        start_re = r"(?i)SearchApp|SearchHost|StartMenuExperienceHost|ShellExperienceHost"
        fg1, waited = fg0, 0.0
        for _ in range(12):
            nap(2.0)
            waited += 2.0
            _p, fg1 = self.host_probe("after Start tap +%ds" % waited)
            if re.search(start_re, fg1):
                break
        opened = bool(re.search(start_re, fg1)) and fg1 != fg0
        nap(1.5)
        self.shot("rh-13c-start-open")
        self.host_shot("rh-host-13c-start-open")
        self.touch_log("start tap")
        # 收起來：游標移回畫面中間，再把記事本叫回最前面
        for _ in range(2):
            self.adb.shell("input swipe %d %d %d %d 900" % (cx - mx / 2, cy + my / 2, cx + mx / 2, cy - my / 2))
            nap(0.6)
        fg2 = fg1
        for i in range(5):
            say(self.host("activate").strip())
            nap(2.0)
            _p, fg2 = self.host_probe("after closing Start")
            if not re.search(start_re, fg2):
                break
            if i == 1:
                # 還開著就在畫面中間點一下（游標已經離開開始功能表那一塊）
                self.adb.shell("input tap %d %d" % (cx, cy))
        say("Start check: foreground %s -> %s -> %s (waited %.0f s)" % (fg0, fg1, fg2, waited))
        return opened

    def drag_check(self):
        """長按之後移動＝按住左鍵拖曳。主機上的證據：抓著記事本的標題列拖，記事本視窗的位置變了。

        回傳 True／False，或說明為什麼沒辦法判斷的字串。
        """
        if not self.has_host():
            return "not run (no host tools)"
        say(self.host("activate").strip())
        nap(1.0)
        f0 = self.host_foreground()
        if f0["rect"] is None:
            return "unknown (the host did not report Notepad's position)"
        nl, nt, nr, nb = f0["rect"]
        nw = nr - nl
        if nw < 200 or nt < 30 or nt > 300:
            return "not run (Notepad's window is not where this check expects it: %s)" % (f0["rect"],)
        self.ui.refresh()
        if not self.ui.has("session_view"):
            return "not run (session view not found)"
        l, t, r, b = self.ui.bounds("session_view")
        cx, cy = (l + r) // 2, (t + b) // 2
        tx, ty = nl + 0.35 * nw, nt + 15
        band_x = (nl + 0.15 * nw, nl + 0.60 * nw)
        band_y = (nt + 5, nt + 25)
        n = max(26.0, ty / 1.25)  # 從螢幕最上緣往下滑幾 px；每試一次用量到的比例修正
        rx = 1.3
        cur = None
        on_bar = False
        for attempt in range(6):
            # 先把游標推到螢幕最上緣（位置會被邊界夾住，是固定的起點）
            for _ in range(3):
                self.adb.shell("input swipe %d %d %d %d 500" % (cx, cy + 260, cx, cy - 260))
                nap(0.9)
                cur = self.host_cursor()
                if cur is None:
                    return "unknown (the host cursor position could not be read)"
                if cur[1] <= 2:
                    break
            # 橫向：移到標題列中間那一段的上方
            for _ in range(5):
                if band_x[0] <= cur[0] <= band_x[1]:
                    break
                sx = max(-420.0, min(420.0, (tx - cur[0]) / rx))
                if abs(sx) < 40:
                    sx = 40.0 if sx >= 0 else -40.0
                self.adb.shell("input swipe %d %d %d %d %d" % (cx - sx / 2, cy, cx + sx / 2, cy, int(max(400, abs(sx) * 6))))
                nap(0.9)
                new = self.host_cursor()
                if new is None:
                    return "unknown (the host cursor position could not be read)"
                if abs(new[0] - cur[0]) > 3:
                    rx = max(0.2, min(8.0, abs(new[0] - cur[0]) / abs(sx)))
                cur = new
            # 直向：慢慢往下滑到標題列
            self.adb.shell("input swipe %d %d %d %d 2000" % (cx, cy - n / 2, cx, cy + n / 2))
            nap(1.0)
            cur = self.host_cursor()
            if cur is None:
                return "unknown (the host cursor position could not be read)"
            say("drag check: attempt %d, slid down %.0f px, host cursor %s, title bar x %d..%d y %d..%d" % (
                attempt + 1, n, cur, band_x[0], band_x[1], band_y[0], band_y[1]))
            if band_x[0] <= cur[0] <= band_x[1] and band_y[0] <= cur[1] <= band_y[1]:
                on_bar = True
                break
            if cur[1] > 0:
                n = max(24.0, min(400.0, n * ty / cur[1]))
        if not on_bar:
            return "not run (could not steer the host cursor onto Notepad's title bar, it is at %s)" % (cur,)
        # 長按 0.7 秒（App 的門檻是 0.42 秒），再分六小步往右下移，放開
        x0, y0 = cx, cy
        parts = ["input motionevent DOWN %d %d" % (x0, y0), "sleep 0.7"]
        for i in range(1, 7):
            parts.append("input motionevent MOVE %d %d" % (x0 + 12 * i, y0 + 6 * i))
        parts += ["sleep 0.3", "input motionevent UP %d %d" % (x0 + 72, y0 + 36)]
        out = self.adb.shell("; ".join(parts), timeout=90).strip()
        if out:
            say("motionevent output: " + out[:300])
        nap(2.0)
        f1 = self.host_foreground()
        c1 = self.host_cursor()
        say("drag check: Notepad rect %s -> %s, host cursor %s -> %s" % (f0["rect"], f1["rect"], cur, c1))
        self.shot("rh-13d-after-drag")
        self.host_shot("rh-host-13d-after-drag")
        self.touch_log("long-press drag")
        if re.search(r"(?i)error|unknown command|exception", out):
            return "not run (this emulator image does not take 'input motionevent')"
        if f1["rect"] is None:
            return "unknown (the host did not report Notepad's position after the drag)"
        ml, mt, mr, mb = f1["rect"]
        moved = abs(ml - nl) > 10 or abs(mt - nt) > 10
        same_size = abs((mr - ml) - nw) <= 4 and abs((mb - mt) - (nb - nt)) <= 4
        return bool(moved and same_size)

    def host_notepad_text(self):
        out = self.host("notepad-text")
        m = re.search(r"-----BEGIN NOTEPAD TEXT-----\n(.*)-----END NOTEPAD TEXT-----", out, re.S)
        if not m:
            say(out.strip())
            return None
        return m.group(1)

    # ---- 手機那一側 ----
    def shot(self, name):
        path = os.path.join(self.out, name + ".png")
        data = self.adb.run("exec-out", "screencap", "-p", binary=True, timeout=30)
        if data[:8] != b"\x89PNG\r\n\x1a\n":
            say("screenshot %s failed (%d bytes)" % (name, len(data)))
            return
        with open(path, "wb") as f:
            f.write(data)
        self.shots.append(path)
        say("phone screenshot: %s.png %d bytes" % (name, len(data)))

    def tap(self, name):
        x, y = self.ui.center(name)
        self.adb.shell("input tap %d %d" % (x, y))
        say("tap %s (%d,%d)" % (name, x, y))

    def type_text(self, text, secret=False):
        arg = text.replace(" ", "%s")
        if not re.fullmatch(r"[A-Za-z0-9_%.:/\-+=~@,]+", arg):
            raise RuntimeError("text has characters this driver does not type")
        self.adb.shell("input text '%s'" % arg, timeout=40)
        say("typed %s" % ("<%d characters>" % len(text) if secret else text))

    def hide_keyboard_if_shown(self):
        if "mInputShown=true" in self.adb.shell("dumpsys input_method"):
            self.adb.shell("input keyevent 4")
            nap(0.8)
            say("soft keyboard was up, closed it")

    def app_alive(self):
        return bool(self.adb.shell("pidof " + PKG).strip())

    def launch(self, fresh=True, demo=None):
        if fresh:
            self.adb.shell("am force-stop " + PKG)
            if demo is None:
                self.adb.shell("pm clear " + PKG)
        cmd = "am start -W -n " + ACT
        if demo:
            cmd += " --es demo " + demo
        say(self.adb.shell(cmd, timeout=40).strip().replace("\n", " | "))
        nap(2.5)

    def focus_line(self):
        out = self.adb.shell("dumpsys window windows", timeout=20)
        m = re.search(r"mCurrentFocus=(.*)", out)
        return m.group(1).strip() if m else ""

    def blocking_dialog(self):
        """擋在最前面的「沒有回應」或當掉對話框的標題；沒有就回空字串。"""
        f = self.focus_line()
        return f if re.search(r"Not Responding|isn't responding|has stopped|keeps stopping|Application Error", f) else ""

    def settle(self, limit=150):
        """模擬器剛開機、又跟建置搶 CPU 時，系統介面常會跳「沒有回應」。等它消掉、機器靜下來再動手。"""
        t0 = time.time()
        self.adb.shell("settings put global hide_error_dialogs 1")
        tries = 0
        while time.time() - t0 < limit * SLOW:
            dlg = self.blocking_dialog()
            load = (self.adb.shell("cat /proc/loadavg").split() or ["?"])[0]
            if not dlg:
                try:
                    calm = float(load) < 6.0
                except ValueError:
                    calm = True
                if calm:
                    say("SETTLE: no dialog in front, load %s, after %.0f s" % (load, time.time() - t0))
                    return True
                nap(4.0)
                continue
            tries += 1
            say("SETTLE: dialog in front: %s (load %s, try %d)" % (dlg[:120], load, tries))
            self.ui.refresh()
            wait = self.ui.sys_nodes.get("android:id/aerr_wait")
            if wait:
                l, t, r, b = wait["bounds"]
                self.adb.shell("input tap %d %d" % ((l + r) // 2, (t + b) // 2))
                say("SETTLE: tapped Wait")
            elif tries <= 2:
                # 讀不到按鈕位置：對話框的第二列大約在畫面寬 30%、高 55.5% 的地方
                m = re.search(r"(\d+)x(\d+)", self.adb.shell("wm size"))
                if m:
                    w, h = int(m.group(1)), int(m.group(2))
                    self.adb.shell("input tap %d %d" % (int(w * 0.30), int(h * 0.555)))
                    say("SETTLE: tapped where Wait should be (uiautomator said %r)" % self.ui.last_uia[:120])
            elif tries == 3:
                say("SETTLE: closing system dialogs: " + self.adb.shell("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS").strip()[-80:])
            else:
                # 最後一招：讓沒回應的那個行程重開，對話框跟著消失
                pkg = re.search(r"(?:Not Responding|Application Error): (\S+?)\}?$", dlg)
                if pkg:
                    say("SETTLE: restarting %s: %s" % (pkg.group(1), self.adb.shell("su 0 pkill -f " + pkg.group(1)).strip()[:120] or "ok"))
            nap(5.0)
        say("SETTLE: gave up after %.0f s; in front: %s" % (time.time() - t0, self.focus_line()[:120]))
        return False

    def still_connected(self):
        """狀態標籤讀得到就看字；讀不到（只有版面）就問主機還有沒有這條連線，並照實寫是哪一種。"""
        txt = self.ui.text("status_text")
        if txt is not None:
            return is_connected(txt)
        st = self.host("status") if self.has_host() else ""
        listed = bool(re.search(r"(?im)^\s*Sessions:\s*(?!none)\S", st))
        return "status text unreadable; host lists a session: %s" % listed

    def state_line(self):
        page = "session" if self.ui.has("session_view") else ("connect" if self.ui.has("connect_button") else "?")
        bits = ["page=" + page, "ui=" + self.ui.source]
        for k in ("status_text", "overlay_title", "overlay_detail", "connect_message", "host_error"):
            v = self.ui.text(k)
            if v:
                bits.append("%s=%r" % (k, v))
        return " ".join(bits)

    def connect(self, base, token, tag):
        """回傳 True（狀態標籤顯示 Connected）、False（沒連上）。"""
        say("---- connect attempt %s: %s ----" % (tag, base))
        self.launch(fresh=True)
        found = False
        for attempt in range(3):
            if self.ui.refresh() and self.ui.has("host_input"):
                found = True
                break
            say("connect page not found (look %d): %s; in front: %s" % (attempt + 1, self.state_line(), self.focus_line()[:120]))
            if attempt == 0:
                self.ui.diagnose()
                self.shot("rh-%s-no-connect-page" % tag)
            self.settle(limit=60)
            if not self.app_alive() or PKG not in self.focus_line():
                self.launch(fresh=False)
        if not found:
            return False
        self.shot("rh-%s-00-connect-empty" % tag)
        self.tap("host_input")
        nap(0.6)
        self.type_text(base)
        self.hide_keyboard_if_shown()
        self.ui.refresh()
        self.tap("token_input")
        nap(0.6)
        self.type_text(token, secret=True)
        self.hide_keyboard_if_shown()
        nap(0.5)
        self.ui.refresh()
        say("fields: host_input=%r" % self.ui.text("host_input"))
        self.shot("rh-%s-01-connect-filled" % tag)
        if not self.ui.has("connect_button"):
            say("connect button not visible: " + self.state_line())
            return False
        t_tap = time.time()
        self.tap("connect_button")
        seen = []
        first = True
        layout_hits = 0
        deadline = time.time() + 50 * SLOW
        while time.time() < deadline:
            nap(0.4 if first else 1.2)
            ok = self.ui.refresh()
            line = self.state_line() if ok else "ui unreadable"
            if not seen or seen[-1] != line:
                seen.append(line)
                say("+%.1fs %s" % (time.time() - t_tap, line))
            if first:
                self.shot("rh-%s-02-after-tap" % tag)
                first = False
            if not self.app_alive():
                say("APP_DIED during connect")
                self.crash_log()
                return False
            st = self.ui.text("status_text") or ""
            if self.ui.has("session_view") and is_connected(st):
                say("CONNECT_SECONDS %.1f (tap to the status chip reading connected; includes polling delay)" % (time.time() - t_tap))
                self.connected_how = "status chip text"
                return True
            if ok and self.ui.has("session_view") and not self.ui.has("overlay") and not self.ui.has("connect_button"):
                # 讀不到文字時只能看版面：連線頁收起來、遮罩也收起來。這不算讀到 Connected，要看截圖
                layout_hits += 1
                if layout_hits >= 3:
                    say("status text unreadable; session page is up with no overlay for 3 polls")
                    self.connected_how = "layout only (text unreadable)"
                    return True
            else:
                layout_hits = 0
            if (self.ui.text("connect_message") or self.ui.text("host_error")) and time.time() - t_tap > 3:
                # 回到連線頁而且有錯誤訊息（已經存過的主機寫在它那一列上）：這次失敗了
                break
        say("not connected: " + self.state_line())
        self.shot("rh-%s-fail" % tag)
        self.app_log()
        return False

    def crash_log(self):
        out = self.adb.run("logcat", "-d", "-t", "800", timeout=30)
        keep = []
        hit = 0
        for line in out.splitlines():
            if re.search(r"FATAL EXCEPTION|UnsatisfiedLinkError|Fatal signal|panicked", line):
                hit = 45
            if hit > 0:
                keep.append(line)
                hit -= 1
        say("-----BEGIN CRASH LOG-----")
        for line in keep[:160]:
            say(line)
        say("-----END CRASH LOG-----")

    def app_log(self):
        pid = self.adb.shell("pidof " + PKG).strip()
        out = self.adb.run("logcat", "-d", "-t", "1500", timeout=30)
        lines = [l for l in out.splitlines() if (pid and (" %s " % pid) in l) or re.search(r"taildesk|tr_ffi|tr-rtc|str0m|MediaCodec.*(rror|fail)", l, re.I)]
        say("-----BEGIN APP LOG (last %d of %d matching lines)-----" % (min(len(lines), 120), len(lines)))
        for line in lines[-120:]:
            say(line[:400])
        say("-----END APP LOG-----")

    def set_rotation(self, landscape):
        self.adb.shell("settings put system accelerometer_rotation 0")
        self.adb.shell("settings put system user_rotation %d" % (1 if landscape else 0))
        nap(3.0)

    def session(self):
        results = {}
        nap(3.0)
        self.shot("rh-10-session-portrait")
        self.host_shot("rh-host-10-during-session")
        st = self.host("status")
        say("host status while connected:\n" + st.strip())
        results["HOST_LISTS_SESSION"] = bool(re.search(r"(?im)^\s*Sessions:\s*(?!none)\S", st))

        # 指標（打字之前）：先滑一下，看主機游標有沒有跟著動
        p0, p1 = self.swipe_check("before typing")
        results["POINTER_MOVED_BEFORE_TYPING"] = (p0 != p1) if (p0 and p1) else "unknown"
        self.shot("rh-10b-after-first-swipe")
        self.host_shot("rh-host-10b-after-first-swipe")

        # 打字：主機那邊先把記事本叫到最前面，手機開鍵盤列、打字、送出
        say(self.host("activate").strip())
        before = self.host_notepad_text()
        self.ui.refresh()
        if self.ui.has("keyboard_button"):
            self.tap("keyboard_button")
            nap(1.2)
            self.ui.refresh()
        if self.ui.has("text_input") and self.ui.has("send_button"):
            self.tap("text_input")
            nap(0.6)
            self.type_text(TYPED)
            self.hide_keyboard_if_shown()
            nap(0.6)
            self.ui.refresh()
            self.shot("rh-11-typing-before-send")
            if self.ui.has("send_button"):
                self.tap("send_button")
            nap(3.0)
            self.shot("rh-12-typed-portrait")
            self.host_shot("rh-host-12-after-typing")
            after = self.host_notepad_text()
            if after is None:
                results["TYPED_TEXT_ON_HOST"] = "unknown (could not read Notepad)"
            else:
                results["TYPED_TEXT_ON_HOST"] = (TYPED in after) and (before is None or TYPED not in before)
                say("notepad tail: %r" % after[-120:])
        else:
            say("key panel not found: " + self.state_line())
            results["TYPED_TEXT_ON_HOST"] = "not run (key panel not found)"

        # 先把鍵盤列收起來，再試指標
        self.ui.refresh()
        if self.ui.has("key_panel") and self.ui.has("keyboard_button"):
            self.tap("keyboard_button")
            nap(1.2)

        # 指標：在遠端畫面上滑一下，看主機的游標有沒有動
        self.ui.refresh()
        if self.ui.has("session_view"):
            l, t, r, b = self.ui.bounds("session_view")
            p0, p1 = self.swipe_check("after typing", dx=-260, dy=120)
            results["POINTER_MOVED_ON_HOST"] = (p0 != p1) if (p0 and p1) else "unknown"
            self.shot("rh-13-after-pointer")
            self.host_shot("rh-host-13-after-pointer")

            # 點擊：先讓主機上別的視窗在最前面，把游標移到記事本上，手機點一下，看記事本有沒有變成最前面
            try:
                results["TAP_CLICK_ON_HOST"] = self.tap_check(l, t, r, b)
            except Exception as e:  # noqa: BLE001
                results["TAP_CLICK_ON_HOST"] = "unknown (%s)" % type(e).__name__
            self.touch_log("tap check")
            # 點擊（第二種證據）：點開始按鈕，看開始功能表有沒有開
            try:
                results["TAP_OPENED_START_MENU"] = self.start_check()
            except Exception as e:  # noqa: BLE001
                results["TAP_OPENED_START_MENU"] = "unknown (%s)" % type(e).__name__
            say(self.host("activate").strip())
            nap(1.0)
            # 長按拖曳：抓著記事本的標題列拖一段
            try:
                results["LONG_PRESS_DRAG_MOVED_WINDOW"] = self.drag_check()
            except Exception as e:  # noqa: BLE001
                results["LONG_PRESS_DRAG_MOVED_WINDOW"] = "unknown (%s)" % type(e).__name__
            say(self.host("activate").strip())
            nap(1.0)

        # 把鍵盤列收起來，截乾淨的直向和橫向
        self.ui.refresh()
        if self.ui.has("key_panel") and self.ui.has("keyboard_button"):
            self.tap("keyboard_button")
            nap(1.2)
        self.shot("rh-14-session-portrait-clean")
        self.set_rotation(True)
        self.shot("rh-15-session-landscape")
        ok = self.ui.refresh()
        say("after rotation: " + (self.state_line() if ok else "ui unreadable"))
        results["STILL_CONNECTED_AFTER_ROTATION"] = self.still_connected()

        # 橫向錄一小段真的連線畫面：一邊移動指標一邊打第二句
        try:
            self.record_clip()
        except Exception as e:  # noqa: BLE001
            say("recording failed: %s" % e)
        self.shot("rh-16-session-landscape-after")
        self.host_shot("rh-host-16-end")
        self.set_rotation(False)

        # 再放著一下，確認還連著
        nap(12)
        ok = self.ui.refresh()
        say("after holding: " + (self.state_line() if ok else "ui unreadable"))
        results["STILL_CONNECTED_AT_END"] = self.still_connected()
        self.shot("rh-17-session-end")

        # 中斷
        if self.ui.has("disconnect_button"):
            self.tap("disconnect_button")
            nap(4.0)
            self.ui.refresh()
            say("after disconnect: " + self.state_line())
            self.shot("rh-18-after-disconnect")
            st = self.host("status")
            say("host status after disconnect:\n" + st.strip())
            results["HOST_SESSION_GONE_AFTER_DISCONNECT"] = bool(re.search(r"(?im)^\s*Sessions:\s*none", st))
        return results

    def tap_check(self, l, t, r, b):
        """手機上點一下（沒有移動的單指點擊＝在游標位置按左鍵），主機上的證據是最前面的視窗換成記事本。

        回傳 True／False，或說明為什麼沒辦法判斷的字串。沒有把握的情況一律不算通過。
        """
        if not self.has_host():
            return "not run (no host tools)"
        say(self.host("unfocus").strip())
        nap(1.0)
        f0 = self.host_foreground()
        say("host foreground before the tap: pid=%s name=%s (notepad pid=%s rect=%s)" % (f0["pid"], f0["name"], f0["notepad"], f0["rect"]))
        if f0["pid"] is None or f0["notepad"] is None or f0["rect"] is None:
            return "unknown (the host did not report its foreground window or Notepad's position)"
        if f0["pid"] == f0["notepad"]:
            return "not run (could not move focus away from Notepad first, so a click would prove nothing)"
        nl, nt, nr, nb = f0["rect"]
        nw, nh = nr - nl, nb - nt
        if nw < 200 or nh < 150:
            return "not run (Notepad's window is too small or minimised)"
        # 目標放在記事本的文字區裡，避開標題列、功能表和右邊被檔案總管蓋住的那一條
        tx, ty = nl + 0.40 * nw, nt + 0.62 * nh
        box = (nl + 0.12 * nw, nt + 0.38 * nh, nl + 0.68 * nw, nt + 0.86 * nh)
        cx, cy = (l + r) // 2, (t + b) // 2
        max_x, max_y = min(0.42 * (r - l), 450), min(0.42 * (b - t), 600)
        ratio = 1.3  # 手機上滑 1 px，主機游標大約移動幾 px；每滑一次就用實際量到的值修正
        inside = False
        for i in range(10):
            cur = self.host_cursor()
            if cur is None:
                return "unknown (the host cursor position could not be read)"
            if box[0] <= cur[0] <= box[2] and box[1] <= cur[1] <= box[3]:
                inside = True
                say("host cursor %s is over Notepad's text area after %d steering swipe(s)" % (cur, i))
                break
            sx = max(-max_x, min(max_x, (tx - cur[0]) / ratio))
            sy = max(-max_y, min(max_y, (ty - cur[1]) / ratio))
            dist = math.hypot(sx, sy)
            if dist < 40:
                # 太短的滑動會被當成點擊，最短也要滑 40 px
                scale = 40 / max(dist, 0.001)
                sx, sy, dist = sx * scale, sy * scale, 40
            ms = int(max(300, min(2400, dist * 6)))
            self.adb.shell("input swipe %d %d %d %d %d" % (cx - sx / 2, cy - sy / 2, cx + sx / 2, cy + sy / 2, ms))
            nap(0.8)
            new = self.host_cursor()
            if new is not None:
                moved = math.hypot(new[0] - cur[0], new[1] - cur[1])
                if moved > 3:
                    ratio = max(0.2, min(8.0, moved / dist))
        if not inside:
            return "not run (could not steer the host cursor onto Notepad in 10 swipes)"
        self.adb.shell("input tap %d %d" % (cx, cy))
        say("tap session_view (%d,%d)" % (cx, cy))
        nap(1.5)
        f1 = self.host_foreground()
        say("host foreground after the tap: pid=%s name=%s" % (f1["pid"], f1["name"]))
        self.shot("rh-13b-after-tap")
        self.host_shot("rh-host-13b-after-tap")
        if f1["pid"] is None:
            return "unknown (the host did not report its foreground window after the tap)"
        return f1["pid"] == f0["notepad"]

    def record_clip(self):
        remote = "/sdcard/rh-clip.mp4"
        self.adb.shell("rm -f " + remote)
        say(self.host("activate").strip())
        self.ui.refresh()
        if not (self.ui.has("session_view") and self.ui.has("keyboard_button")):
            say("clip skipped: " + self.state_line())
            return
        l, t, r, b = self.ui.bounds("session_view")
        cx, cy = (l + r) // 2, (t + b) // 2
        kx, ky = self.ui.center("keyboard_button")
        rec = subprocess.Popen(
            [self.adb.path, "shell", "screenrecord --time-limit 14 --bit-rate 2500000 --size 1200x540 " + remote],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        nap(1.5)
        self.adb.shell("input tap %d %d" % (kx, ky))
        nap(0.8)
        self.ui.refresh()
        if self.ui.has("text_input") and self.ui.has("send_button"):
            self.tap("text_input")
            nap(0.6)
            self.type_text(TYPED_2)
            # 橫向時軟鍵盤一出來，整排按鍵會被往上推；收掉鍵盤、重讀畫面之後才知道送出鈕在哪
            self.hide_keyboard_if_shown()
            nap(0.6)
            self.ui.refresh()
            if self.ui.has("send_button"):
                self.tap("send_button")
            else:
                say("send button not found after typing: " + self.state_line())
            nap(1.5)
            self.ui.refresh()
            if self.ui.has("keyboard_button"):
                kx, ky = self.ui.center("keyboard_button")
        self.adb.shell("input tap %d %d" % (kx, ky))
        nap(0.6)
        self.adb.shell("input swipe %d %d %d %d 900" % (cx - 300, cy - 120, cx + 200, cy + 60))
        self.adb.shell("input swipe %d %d %d %d 900" % (cx + 200, cy + 60, cx - 100, cy + 150))
        try:
            out, _ = rec.communicate(timeout=30 * SLOW)
            say("screenrecord: " + out.decode("utf-8", "replace").strip()[:200])
        except subprocess.TimeoutExpired:
            rec.kill()
        nap(1.0)
        local = os.path.join(self.out, "rh-clip-landscape.mp4")
        say(self.adb.run("pull", remote, local, timeout=60).strip()[:200])
        if os.path.exists(local) and os.path.getsize(local) > 20000:
            self.shots.append(local)
            say("clip: %d bytes" % os.path.getsize(local))
        after = None
        for _ in range(4):
            after = self.host_notepad_text()
            if after is not None and TYPED_2 in after:
                break
            nap(2.0)
        if after is not None:
            say("SECOND_TEXT_ON_HOST %s" % (TYPED_2 in after))

    def demo_shots(self):
        """示範模式的新標籤長什麼樣：只是看畫面，跟真連線無關，檔名也分開。"""
        self.set_rotation(False)
        for state in ("session", "keys"):
            self.launch(fresh=True, demo=state)
            self.shot("demo-%s-portrait" % state)
        self.set_rotation(True)
        self.launch(fresh=True, demo="session")
        self.shot("demo-session-landscape")
        self.set_rotation(False)

    def emit(self):
        for path in self.shots:
            name = os.path.basename(path)
            with open(path, "rb") as f:
                data = base64.b64encode(f.read()).decode("ascii")
            sys.stdout.write("-----BEGIN SHOT %s-----\n" % name)
            for i in range(0, len(data), 1000):
                sys.stdout.write(data[i:i + 1000] + "\n")
            sys.stdout.write("-----END SHOT-----\n")
            sys.stdout.flush()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--adb", required=True)
    ap.add_argument("--url-file", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--host-tools", default="", help="主機在同一台機器上：host-tools.ps1 的路徑")
    ap.add_argument("--host-agent", default="", help="主機在通道另一頭：host_agent.py 的網址，例如 http://10.9.0.1:7460")
    ap.add_argument("--alt-host", default="10.0.2.2", help="照網址連不上時改試的主機位址")
    ap.add_argument("--no-emit", action="store_true")
    args = ap.parse_args()

    with open(args.url_file, "r", encoding="utf-8-sig") as f:
        url = f.read().strip()
    m = re.match(r"^(http://(\d+\.\d+\.\d+\.\d+):(\d+))/?\?token=(\S+)$", url)
    if not m:
        print("DRIVE_RESULT: the Direct URL file is not in the expected form")
        return 2
    base, ip, port, token = m.group(1), m.group(2), m.group(3), m.group(4)
    SECRETS.append(token)
    if not re.fullmatch(r"\d{1,3}(\.\d{1,3}){3}", args.alt_host or ""):
        print("DRIVE_RESULT: --alt-host is not an IPv4 address")
        return 2

    d = Driver(args)
    rc = 1
    try:
        d.adb.shell("settings put global window_animation_scale 0")
        d.adb.shell("settings put global transition_animation_scale 0")
        d.adb.shell("settings put global animator_duration_scale 0")
        d.set_rotation(False)
        d.adb.run("logcat", "-c")
        d.adb.shell("setprop log.tag.TailDesk DEBUG")
        say("debug log switch: " + d.adb.shell("getprop log.tag.TailDesk").strip())
        say("host address the phone will use: %s (token: %d characters, not shown)" % (base, len(token)))
        say("emulator can reach the host port: " + d.adb.shell(
            "toybox nc -w 3 %s %s < /dev/null > /dev/null 2>&1; echo nc-exit=$?" % (ip, port), timeout=15).strip()[:200])

        d.settle()
        connected = d.connect(base, token, "a")
        via = base
        alt = "http://%s:%s" % (args.alt_host, port)
        if not connected and alt != base:
            connected = d.connect(alt, token, "b")
            via = alt
        if not connected:
            print("DRIVE_RESULT: the app did not reach the connected state on either address")
        else:
            say("connected through " + via)
            results = d.session()
            print("-----BEGIN RESULTS-----")
            print("CONNECTED_VIA %s" % via)
            print("CONNECTED_SEEN_BY %s" % d.connected_how)
            for k, v in results.items():
                print("%s %s" % (k, v))
            print("-----END RESULTS-----")
            print("DRIVE_RESULT: the app showed the connected state against the real host; see the screenshots for what was on screen")
            rc = 0
        try:
            d.demo_shots()
        except Exception as e:  # noqa: BLE001
            say("demo screenshots failed: %s" % e)
    except Exception as e:  # noqa: BLE001
        say("driver error: %r" % (e,))
        try:
            d.shot("rh-driver-error")
        except Exception:  # noqa: BLE001
            pass
    finally:
        sys.stdout.flush()
        if not args.no_emit:
            d.emit()
    return rc


if __name__ == "__main__":
    sys.exit(main())
