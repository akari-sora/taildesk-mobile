#!/usr/bin/env python3
"""Changes display, stream mode and picture size from the app's menu and checks what the host was asked for.

    stream_changes.py --serial emulator-5554 --host http://localhost:18443

Start the test host with --size 3024x1964 --hz 120, set the app to English, Standard and Fast, and connect it.
Exit code 0: every step passed.
"""
import argparse
import html
import json
import re
import subprocess
import sys
import time
import urllib.request


class App:
    def __init__(self, serial):
        self.serial = serial

    def adb(self, *command):
        return subprocess.run(["adb", "-s", self.serial, *command], capture_output=True, text=True, check=True).stdout

    def find(self, wanted):
        """Centre of the first element with this id, text or description"""
        for node in re.findall(r"<node [^>]*>", self.adb("exec-out", "uiautomator", "dump", "/dev/tty")):
            a = {k: html.unescape(v) for k, v in re.findall(r'([\w-]+)="([^"]*)"', node)}
            if wanted in (a.get("resource-id", "").split("/")[-1], a.get("text"), a.get("content-desc")):
                x0, y0, x1, y1 = map(int, re.findall(r"-?\d+", a["bounds"]))
                return (x0 + x1) // 2, (y0 + y1) // 2
        return None

    def tap(self, wanted):
        for _ in range(5):
            at = self.find(wanted)
            if at:
                self.adb("shell", "input", "tap", str(at[0]), str(at[1]))
                time.sleep(0.4)
                return
        sys.exit(f"not on the screen: {wanted}")

    def scroll_menu(self):
        x, y = self.find("menu")
        self.adb("shell", "input", "swipe", str(x), str(y + 200), str(x), str(y - 300), "300")
        time.sleep(0.8)

    def choose(self, entry):
        """More > Display and quality > entry. The bar is found by its place: it is gone before a dump is done"""
        if self.find("menu") is None:
            handle = self.find("bar_handle")
            if handle:
                self.adb("shell", f"input tap {handle[0]} {handle[1]}; sleep 0.5; input tap {self.more[0]} {self.more[1]}")
                time.sleep(0.5)
        self.tap("Display and quality")
        if self.find(entry) is None:
            self.scroll_menu()
        self.tap(entry)

    def learn_more_button(self):
        """The bar hides itself after 3 s: open it and look at once"""
        for _ in range(8):
            at = self.find("more_button")
            if at:
                self.more = at
                return
            handle = self.find("bar_handle")
            if handle:
                self.adb("shell", "input", "tap", str(handle[0]), str(handle[1]))
        sys.exit("the More button was not found; give its place with --more X,Y")


class Host:
    def __init__(self, url):
        self.url = url

    def state(self):
        with urllib.request.urlopen(self.url + "/test/state", timeout=5) as r:
            return json.load(r)

    def post(self, path, body):
        urllib.request.urlopen(
            urllib.request.Request(self.url + path, json.dumps(body).encode(), method="POST"), timeout=5).close()

    def wait(self, ready, seconds=12):
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            state = self.state()
            if ready(state):
                return state
            time.sleep(0.1)
        return self.state()


failures = 0


def check(name, ok, detail=""):
    global failures
    failures += not ok
    print(("PASS" if ok else "FAIL"), name, "" if ok else detail, flush=True)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--serial", required=True)
    p.add_argument("--host", default="http://localhost:18443")
    p.add_argument("--more", help="X,Y of the More button, if it is not found by itself")
    a = p.parse_args()
    app, host = App(a.serial), Host(a.host)
    if a.more:
        app.more = tuple(map(int, a.more.split(",")))
    else:
        app.learn_more_button()

    def step(name, entry, reconnects, display, size, fps, mbps):
        before = host.state()
        app.choose(entry)
        after = host.wait(lambda s: len(s["requests"]) > len(before["requests"]) and s["connected"]
                          and s["frames"] > before["frames"] + 5)
        new = after["requests"][len(before["requests"]):]
        asked = next(iter(new[-1].values())) if new else {}
        got = dict(display=after["display"], size=after["size"], fps=after["fps"], mbps=asked.get("maxBitrateMbps"),
                   sessions=after["sessions"] - before["sessions"])
        want = dict(display=display, size=size, fps=fps, mbps=mbps, sessions=int(reconnects))
        check(name, got == want and len(new) == 1, f"\n  got  {got} {[list(r)[0] for r in new]}\n  want {want}")
        time.sleep(1)

    step("sharp: a new offer with the largest sizes", "Sharp", True, "1", [3024, 1964], 60, 25)
    step("another display, same session", "Second display · 1280×800", False, "2", [1280, 800], 60, 25)
    step("an upright display, same session", "Upright display · 1200×1920", False, "3", [1200, 1920], 60, 25)
    step("back to the first, same session", "Synthetic display · 3024×1964 · Primary", False, "1", [3024, 1964], 60, 25)
    step("high quality, same session, 120 fps on a 120 Hz display", "High quality", False, "1", [3024, 1964], 120, 40)
    step("a 60 Hz display gets 60 fps in high quality", "Second display · 1280×800", False, "2", [1280, 800], 60, 40)
    step("standard, same session", "Standard", False, "2", [1280, 800], 60, 25)
    step("data saver: a new offer", "Data saver", True, "2", [1280, 800], 30, 3)
    step("out of data saver: a new offer", "Standard", True, "2", [1280, 800], 60, 25)

    # A host that cannot do it: the app has to get there by reconnecting
    host.post("/test/refuse", {"changes": True})
    before = host.state()
    app.choose("Synthetic display · 3024×1964 · Primary")
    after = host.wait(lambda s: s["sessions"] > before["sessions"] and s["connected"])
    host.post("/test/refuse", {"changes": False})
    kinds = [next(iter(r)) for r in after["requests"][len(before["requests"]):]]
    check("refused: reconnects to the chosen display",
          kinds == ["refused", "offer"] and after["display"] == "1", f"{kinds} display {after['display']}")
    time.sleep(1)

    before = host.state()
    app.choose("Fast")
    after = host.wait(lambda s: s["sessions"] > before["sessions"] and s["connected"])
    asked = after["requests"][-1].get("offer", {})
    check("fast: a new offer with this device's size",
          after["sessions"] == before["sessions"] + 1 and asked.get("maxWidth", 0) < 3024, str(asked))
    print(f"{failures} failed" if failures else "all passed")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
