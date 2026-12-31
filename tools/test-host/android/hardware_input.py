#!/usr/bin/env python3
"""A real keyboard, mouse and touchpad for the Android app, and what the host receives from them.

Plugs virtual USB devices into an Android emulator (/system/bin/uinput, API 34 or later), uses them while TailDesk
shows a session with the test host, and compares the host's log with what was pressed.

    hardware_input.py --serial emulator-5554 --host http://localhost:18443 [--platform windows|macos] [CASE ...]

The app has to be connected to the test host already, and --host has to reach the host's /test/ pages.
The cases letterbox and margin_buttons run only when named: use a full-screen landscape
1920x1080 emulator and the test host --size 1512x982, with its default cursor.
It verifies real mouse motion, pointer icon state, buttons and scrolling on both
margins; --screenshots records the actual rendered cursor for visual inspection.
The case japanese runs only when it is named. It needs Gboard with Japanese (QWERTY) next to English, English chosen,
and "Type through this device's input method" switched on in the app.
Exit code 0: every case passed.
"""
import argparse
import json
import pathlib
import re
import subprocess
import sys
import time
import urllib.request

EV_SYN, EV_KEY, EV_REL, EV_ABS = 0, 1, 2, 3
REL_X, REL_Y, REL_HWHEEL, REL_WHEEL = 0, 1, 6, 8
KEY = dict(ESC=1, N1=2, BACKSPACE=14, TAB=15, W=17, ENTER=28, LEFTCTRL=29, A=30, LEFTSHIFT=42, O=24, I=23, G=34, H=35, K=37, N=49, Z=44, X=45, C=46,
           RIGHTSHIFT=54, LEFTALT=56, SPACE=57, F5=63, RIGHTCTRL=97, RIGHTALT=100, UP=103, LEFT=105, RIGHT=106,
           DOWN=108, DELETE=111, F12=88, LEFTMETA=125)
BTN = dict(LEFT=0x110, RIGHT=0x111, MIDDLE=0x112, SIDE=0x113, EXTRA=0x114)
UI_SET_EVBIT, UI_SET_KEYBIT, UI_SET_RELBIT, UI_SET_ABSBIT, UI_SET_PROPBIT = 100, 101, 102, 103, 110


class Device:
    """One virtual device. It stays plugged in until close()."""

    def __init__(self, serial, name, configuration, abs_info=None, product=1):
        self.process = subprocess.Popen(["adb", "-s", serial, "shell", "uinput", "-"], stdin=subprocess.PIPE,
                                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, text=True)
        command = dict(id=1, command="register", name=name, vid=0x1234, pid=product, bus="usb",
                       configuration=[dict(type=t, data=d) for t, d in configuration])
        if abs_info:
            command["abs_info"] = abs_info
        self.write(command)

    def write(self, command):
        self.process.stdin.write(json.dumps(command) + "\n")
        self.process.stdin.flush()

    def send(self, *events):
        """events: (type, code, value); one report"""
        flat = [n for event in events for n in event]
        self.write(dict(id=1, command="inject", events=flat + [EV_SYN, 0, 0]))

    def close(self):
        self.process.stdin.close()
        self.process.wait(timeout=10)


class Keyboard(Device):
    def __init__(self, serial):
        super().__init__(serial, "TailDesk test keyboard", [(UI_SET_EVBIT, [EV_KEY]), (UI_SET_KEYBIT, list(range(1, 249)))])

    def down(self, name):
        self.send((EV_KEY, KEY[name], 1))

    def up(self, name):
        self.send((EV_KEY, KEY[name], 0))

    def press(self, *names):
        for name in names:
            self.down(name)
            time.sleep(0.03)
        for name in reversed(names):
            self.up(name)
            time.sleep(0.03)


class Mouse(Device):
    def __init__(self, serial):
        super().__init__(serial, "TailDesk test mouse", [
            (UI_SET_EVBIT, [EV_KEY, EV_REL]), (UI_SET_KEYBIT, list(BTN.values())),
            (UI_SET_RELBIT, [REL_X, REL_Y, REL_HWHEEL, REL_WHEEL])], product=2)

    def move(self, dx, dy, steps=1):
        for _ in range(steps):
            self.send((EV_REL, REL_X, dx), (EV_REL, REL_Y, dy))
            time.sleep(0.008)

    def button(self, name, down):
        self.send((EV_KEY, BTN[name], int(down)))

    def click(self, name):
        self.button(name, True)
        time.sleep(0.05)
        self.button(name, False)
        time.sleep(0.05)

    def wheel(self, notches, horizontal=False):
        self.send((EV_REL, REL_HWHEEL if horizontal else REL_WHEEL, notches))


class Touchpad(Device):
    """100 x 60 mm, clickable, up to five fingers"""
    WIDTH, HEIGHT, PER_MM = 4000, 2400, 40

    def __init__(self, serial):
        def axis(code, top, resolution=0):
            return dict(code=code, info=dict(value=0, minimum=0, maximum=top, fuzz=0, flat=0, resolution=resolution))
        axes = [axis(0x00, self.WIDTH, self.PER_MM), axis(0x01, self.HEIGHT, self.PER_MM), axis(0x2f, 4),
                axis(0x35, self.WIDTH, self.PER_MM), axis(0x36, self.HEIGHT, self.PER_MM), axis(0x39, 65535)]
        super().__init__(serial, "TailDesk test touchpad", [
            (UI_SET_EVBIT, [EV_KEY, EV_ABS]),
            (UI_SET_KEYBIT, [BTN["LEFT"], 0x145, 0x14a, 0x14d, 0x14e, 0x14f, 0x148]),
            (UI_SET_ABSBIT, [a["code"] for a in axes]), (UI_SET_PROPBIT, [0, 2])], axes, product=3)
        self.tracking = 1

    def fingers(self, start, end, steps=20, pause=0.012, hold=0.0):
        """start and end: a list of (x, y) in millimetres, one entry for each finger"""
        tools = {1: 0x145, 2: 0x14d, 3: 0x14e}
        for step in range(steps + 1):
            events = []
            for slot, (a, b) in enumerate(zip(start, end)):
                x, y = (round((p + (q - p) * step / steps) * self.PER_MM) for p, q in zip(a, b))
                events.append((EV_ABS, 0x2f, slot))
                if step == 0:
                    events.append((EV_ABS, 0x39, self.tracking + slot))
                events += [(EV_ABS, 0x35, x), (EV_ABS, 0x36, y)]
                if slot == 0:
                    events += [(EV_ABS, 0x00, x), (EV_ABS, 0x01, y)]
            if step == 0:
                events += [(EV_KEY, 0x14a, 1), (EV_KEY, tools[len(start)], 1)]
            self.send(*events)
            time.sleep(pause)
        time.sleep(hold)
        self.send(*[e for slot in range(len(start)) for e in ((EV_ABS, 0x2f, slot), (EV_ABS, 0x39, -1))],
                  (EV_KEY, 0x14a, 0), (EV_KEY, tools[len(start)], 0))
        self.tracking += len(start)


class Run:
    def __init__(self, args):
        self.args = args
        self.keyboard = Keyboard(args.serial)
        self.mouse = Mouse(args.serial)
        time.sleep(1.5)
        self.failed = []

    def adb(self, *command):
        return subprocess.run(["adb", "-s", self.args.serial, "shell", *command], capture_output=True, text=True).stdout

    def get(self, path):
        with urllib.request.urlopen(self.args.host + path, timeout=5) as answer:
            return answer.read().decode()

    def state(self):
        return json.loads(self.get("/test/state"))

    def received(self, action, wait=0.6):
        """Everything the host logged while the action ran"""
        start = self.state()["log"]
        action()
        time.sleep(wait)
        return [json.loads(line) for line in self.get(f"/test/log?from={start}").splitlines() if line]

    def check(self, name, got, wanted):
        ok = got == wanted
        print(("PASS  " if ok else "FAIL  ") + name + ("" if ok else f"\n      wanted {wanted}\n      got    {got}"))
        if not ok:
            self.failed.append(name)

    def go_to(self, x, y):
        """Moves the mouse to a place on the host's screen. Android accelerates the pointer, so look where it is"""
        self.mouse.move(-2, 2, steps=3)
        # Large letterboxes and low emulator pointer acceleration can take
        # more than 60 corrections to return from the screen edge.
        for _ in range(180):
            time.sleep(0.03)
            moves = [e for e in map(json.loads, self.get(f"/test/log?from={max(0, self.state()['log'] - 5)}").splitlines())
                     if e["op"] == "move"]
            if not moves:
                self.mouse.move(-5, 5, steps=5)
                continue
            dx, dy = x - moves[-1]["x"], y - moves[-1]["y"]
            if abs(dx) < 0.03 and abs(dy) < 0.03:
                return
            self.mouse.move(*(max(-25, min(25, round(d * 60) or (d > 0) - (d < 0))) for d in (dx, dy)))
        raise RuntimeError("the pointer did not get there")

    @staticmethod
    def keys(log):
        return [(e["op"][4:], e["code"], e["mods"]) for e in log if e["op"].startswith("key-") and not e["repeat"]]

    @staticmethod
    def buttons(log):
        return [(e["op"][7:], e["button"]) for e in log if e["op"].startswith("button-")]

    def stroke(self, code, mods=0):
        return [("down", code, mods), ("up", code, mods)]

    # ---- keyboard ----

    def case_keys(self):
        """each key arrives once, down and up"""
        k = self.keyboard
        names = dict(A="KeyA", N1="Digit1", SPACE="Space", ENTER="Enter", BACKSPACE="Backspace", TAB="Tab", ESC="Escape",
                     UP="ArrowUp", LEFT="ArrowLeft", DOWN="ArrowDown", RIGHT="ArrowRight", DELETE="Delete", F5="F5", F12="F12")
        log = self.received(lambda: [k.press(name) for name in names])
        self.check("14 keys once each", self.keys(log), [e for code in names.values() for e in self.stroke(code)])

    def case_shortcut(self):
        """Ctrl+C; on a Mac the left Ctrl key is Command"""
        code, bit = ("MetaLeft", 8) if self.args.platform == "macos" else ("ControlLeft", 2)
        log = self.received(lambda: self.keyboard.press("LEFTCTRL", "C"))
        self.check("Ctrl+C", self.keys(log), [("down", code, bit), ("down", "KeyC", bit), ("up", "KeyC", bit), ("up", code, 0)])
        log = self.received(lambda: self.keyboard.press("RIGHTCTRL", "C"))
        self.check("right Ctrl stays Ctrl", self.keys(log),
                   [("down", "ControlRight", 2), ("down", "KeyC", 2), ("up", "KeyC", 2), ("up", "ControlRight", 0)])

    def case_sides(self):
        log = self.received(lambda: self.keyboard.press("RIGHTSHIFT", "A"))
        self.check("right Shift", self.keys(log),
                   [("down", "ShiftRight", 1), ("down", "KeyA", 1), ("up", "KeyA", 1), ("up", "ShiftRight", 0)])
        log = self.received(lambda: self.keyboard.press("RIGHTALT", "A"))
        self.check("right Alt", self.keys(log),
                   [("down", "AltRight", 4), ("down", "KeyA", 4), ("up", "KeyA", 4), ("up", "AltRight", 0)])

    def case_repeat(self):
        """a held key repeats and is released once"""
        def hold():
            self.keyboard.down("X")
            time.sleep(1.2)
            self.keyboard.up("X")
        log = self.received(hold)
        repeats = sum(1 for e in log if e["op"] == "key-down" and e["repeat"])
        self.check("held key: one down, one up", self.keys(log), self.stroke("KeyX"))
        self.check(f"held key: {repeats} repeats, at least 8", repeats >= 8, True)

    def case_focus(self):
        """a key and a button held while the app goes away are released"""
        def leave():
            self.keyboard.down("LEFTCTRL")
            self.keyboard.down("W")
            time.sleep(0.3)
            self.adb("input", "keyevent", "3")
            time.sleep(1.0)
            self.keyboard.up("W")
            self.keyboard.up("LEFTCTRL")
        log = self.keys(self.received(leave))
        self.check("leaving the app releases everything", sorted(c for op, c, _ in log if op == "up"),
                   sorted(c for op, c, _ in log if op == "down"))
        self.check("and it was two keys", len([1 for op, *_ in log if op == "down"]), 2)
        self.adb("am", "start", "-W", "-n", "com.taildesk.mobile/.MainActivity")
        time.sleep(2.0)
        log = self.received(lambda: self.keyboard.press("A"))
        self.check("typing works after coming back", self.keys(log), self.stroke("KeyA"))

    def case_unplug(self):
        """a keyboard that disappears with a key down does not leave it down on the host"""
        def pull():
            other = Keyboard(self.args.serial)
            time.sleep(1.2)
            other.down("W")
            time.sleep(0.3)
            other.close()
            time.sleep(0.8)
        self.check("unplugging releases the key", self.keys(self.received(pull)), self.stroke("KeyW"))

    # ---- mouse ----

    def case_corners(self):
        """
        Hovering reaches all four corners of the host's screen, without a button. Each corner on its own from the middle:
        a mouse that rests on the very first row for half a second makes Android show its status bar over a full-screen app.
        """
        for name, dx, dy, wanted in [("top left", -90, -90, (0, 0)), ("top right", 90, -90, (1, 0)),
                                     ("bottom right", 90, 90, (1, 1)), ("bottom left", -90, 90, (0, 1))]:
            self.go_to(0.5, 0.5)
            log = self.received(lambda: self.mouse.move(dx, dy, steps=30), wait=0.2)
            moves = [(round(e["x"], 2), round(e["y"], 2)) for e in log if e["op"] == "move"]
            self.check(f"corner {name}", moves[-1] if moves else None, wanted)
            self.check(f"corner {name}: no button", self.buttons(log), [])

    def case_letterbox(self):
        """The reported 1920x1080 / 1512x982 mismatch, including an unhandled right-edge wheel."""
        host_size = self.state()["size"]
        display = re.search(r"cur=(\d+)x(\d+)", self.adb("dumpsys", "window", "displays"))
        if not display or tuple(map(int, display.groups())) != (1920, 1080) or host_size != [1512, 982]:
            raise RuntimeError("letterbox requires fullscreen 1920x1080 and test-host --size 1512x982")

        def icon():
            match = re.search(r"mPointerIconType=(\w+)", self.adb("dumpsys", "input"))
            if not match:
                raise RuntimeError("device does not expose mPointerIconType; cannot verify cursor")
            return match.group(1)

        def at_edge(side, position):
            return abs(position[0] - side) < .002 and abs(position[1] - height) < .06

        def screenshot(name):
            if self.args.screenshots:
                folder = pathlib.Path(self.args.screenshots)
                folder.mkdir(parents=True, exist_ok=True)
                raw = subprocess.check_output(["adb", "-s", self.args.serial, "exec-out", "screencap", "-p"])
                (folder / (name + ".png")).write_bytes(raw)

        # The app has its own buttons in the middle of the right margin
        height = .15
        for name, dx, edge in [("left", -90, 0.0), ("right", 90, 1.0)]:
            self.go_to(.5, height)
            self.check(f"{name}: system pointer visible in picture", icon(), "ARROW")
            log = self.received(lambda: self.mouse.move(dx, 0, steps=30))
            moves = [e for e in log if e["op"] == "move"]
            self.check(f"{name}: hover clamps to edge",
                       bool(moves) and at_edge(edge, (moves[-1]["x"], moves[-1]["y"])), True)
            self.check(f"{name}: system pointer hidden in margin", icon(), "NULL")
            self.check(f"{name}: hovering presses nothing", self.buttons(log), [])
            screenshot("letterbox-" + name)
            log = self.received(lambda: self.mouse.click("RIGHT"))
            self.check(f"{name}: exactly one right-click", self.buttons(log), [("down", 2), ("up", 2)])
            clicks = [e for e in log if e["op"] == "button-down"]
            self.check(f"{name}: click stays on clamped edge",
                       len(clicks) == 1 and at_edge(edge, (clicks[0]["x"], clicks[0]["y"])), True)
            log = self.received(lambda: self.mouse.wheel(-1), wait=1)
            wheels = [e for e in log if e["op"] == "wheel"]
            self.check(f"{name}: exactly one wheel notch", [round(e["dy"]) for e in wheels], [120])
            self.check(f"{name}: wheel stays on clamped edge",
                       len(wheels) == 1 and wheels[0]["at"] is not None and
                       at_edge(edge, wheels[0]["at"]), True)
        self.go_to(.5, .5)
        self.check("after returning to picture: system pointer restored", icon(), "ARROW")
        screenshot("letterbox-restored")

    def case_margin_buttons(self):
        """The buttons of the app in the right margin: pointer visible on the way there, nothing but the shortcut for the host"""
        icon = lambda: re.search(r"mPointerIconType=(\w+)", self.adb("dumpsys", "input")).group(1)
        # The middle of the second of four buttons; half way down is the gap between two
        self.go_to(.5, .47)
        self.received(lambda: self.mouse.move(90, 0, steps=30))
        # At the edge of the screen, next to the column of buttons
        self.check("system pointer visible beside the buttons", icon() == "NULL", False)
        # In short moves: Android speeds up one long move, and the pointer would end up past the button
        for _ in range(3):
            self.received(lambda: self.mouse.move(-5, 0, steps=3))
        log = self.received(lambda: self.mouse.wheel(-1), wait=1)
        self.check("wheel over a button: nothing", [e["op"] for e in log if e["op"] in ("wheel", "move")], [])
        log = self.received(lambda: self.mouse.click("RIGHT"))
        self.check("right click on a button: nothing", (self.buttons(log), [e for e in log if e["op"] == "move"]), ([], []))

    def case_buttons(self):
        self.go_to(0.5, 0.5)
        for name, number in [("LEFT", 0), ("MIDDLE", 1), ("RIGHT", 2), ("SIDE", 3), ("EXTRA", 4)]:
            log = self.received(lambda: self.mouse.click(name))
            self.check(f"button {name}", self.buttons(log), [("down", number), ("up", number)])

    def case_side_button_stays(self):
        """Android turns the side button into Back; ten of them must not end the session"""
        self.go_to(0.5, 0.5)
        before = self.state()["sessions"]
        self.received(lambda: [self.mouse.click("SIDE") for _ in range(10)])
        now = self.state()
        self.check("ten side clicks: same session, still connected", (now["sessions"], now["connected"]), (before, True))

    def case_wheel(self):
        self.go_to(0.5, 0.5)
        for name, notches, horizontal, wanted in [("down", -1, False, (0, 120)), ("up", 1, False, (0, -120)),
                                                  ("right", 1, True, (120, 0))]:
            log = self.received(lambda: self.mouse.wheel(notches, horizontal))
            self.check(f"wheel one notch {name}", [(round(e["dx"]), round(e["dy"])) for e in log if e["op"] == "wheel"], [wanted])
            self.check(f"wheel {name}: no button", self.buttons(log), [])

    def case_drag(self):
        def drag():
            self.mouse.button("LEFT", True)
            time.sleep(0.05)
            self.mouse.move(4, 2, steps=40)
            self.mouse.button("LEFT", False)
        self.go_to(0.3, 0.3)
        log = self.received(drag)
        self.check("drag: one press", self.buttons(log), [("down", 0), ("up", 0)])
        ends = [e for e in log if e["op"].startswith("button-")]
        moves = [e for e in log if e["op"] == "move"]
        far = len(ends) == 2 and abs(ends[1]["x"] - ends[0]["x"]) > 0.05
        self.check(f"drag: moved while held, {len(moves)} moves", far and len(moves) > 5, True)

    def case_ctrl_wheel(self):
        """the wheel carries the modifier: Ctrl+wheel zooms in most programs"""
        self.go_to(0.5, 0.5)
        def turn():
            self.keyboard.down("RIGHTCTRL")
            time.sleep(0.05)
            self.mouse.wheel(1)
            time.sleep(0.1)
            self.keyboard.up("RIGHTCTRL")
        log = self.received(turn)
        self.check("Ctrl+wheel", [e["mods"] for e in log if e["op"] == "wheel"], [2])

    def case_lock(self):
        """Ctrl+Alt+Shift+Z locks the mouse, moves are relative, the same keys release it"""
        def toggle():
            self.keyboard.press("LEFTCTRL", "LEFTALT", "LEFTSHIFT", "Z")
        log = self.received(toggle)
        self.check("the shortcut's letter stays here", [e for e in self.keys(log) if e[1] == "KeyZ"], [])
        ups, downs = ([c for op, c, _ in self.keys(log) if op == wanted] for wanted in ("up", "down"))
        self.check("its modifiers are released", sorted(ups), sorted(downs))
        self.check("the pointer is captured", self.captured(), True)
        self.received(lambda: self.mouse.move(-60, -60, steps=80))
        log = self.received(lambda: self.mouse.move(10, 0, steps=20))
        moves = [e for e in log if e["op"] == "move"]
        self.check("locked: moves right only", bool(moves) and moves[-1]["x"] > 0.02 and moves[-1]["y"] < 0.02, True)
        log = self.received(lambda: self.mouse.click("RIGHT"))
        self.check("locked: right button", self.buttons(log), [("down", 2), ("up", 2)])
        log = self.received(lambda: self.mouse.wheel(-1))
        self.check("locked: wheel", [round(e["dy"]) for e in log if e["op"] == "wheel"], [120])
        self.received(toggle)
        self.check("released again", self.captured(), False)

    def case_unlock_first_action(self):
        """After capture, click/wheel at the restored system pointer without moving it first."""
        def toggle():
            self.keyboard.press("LEFTCTRL", "LEFTALT", "LEFTSHIFT", "Z")

        def near_center(x, y):
            return abs(x - 0.5) < 0.06 and abs(y - 0.5) < 0.06

        # Exercise the two first-event paths separately. A hover from the first
        # click must not make the later scroll test pass accidentally.
        for kind, action in [("right click", lambda: self.mouse.click("RIGHT")),
                             ("wheel", lambda: self.mouse.wheel(-1))]:
            self.go_to(0.5, 0.5)
            self.received(toggle)
            self.check(f"{kind}: locked", self.captured(), True)
            log = self.received(lambda: self.mouse.move(-60, -60, steps=80))
            moves = [e for e in log if e["op"] == "move"]
            self.check(f"{kind}: moved far while locked",
                       bool(moves) and moves[-1]["x"] < 0.15 and moves[-1]["y"] < 0.15, True)
            self.received(toggle)
            self.check(f"{kind}: released", self.captured(), False)
            # Deliberately no mouse.move() between unlock and the action.
            log = self.received(action)
            if kind == "right click":
                self.check("first unlocked right click: once", self.buttons(log), [("down", 2), ("up", 2)])
                events = [e for e in log if e["op"] == "button-down"]
                self.check("first unlocked right click: restored position",
                           bool(events) and near_center(events[0]["x"], events[0]["y"]), True)
            else:
                events = [e for e in log if e["op"] == "wheel"]
                self.check("first unlocked wheel: once", [round(e["dy"]) for e in events], [120])
                self.check("first unlocked wheel: restored position",
                           bool(events) and events[0]["at"] is not None and near_center(*events[0]["at"]), True)

    def case_unlock_touchpad(self):
        """After capture, a two-finger scroll without moving the pointer first scrolls where the pointer is"""
        pad = Touchpad(self.args.serial)
        time.sleep(1.5)
        try:
            self.go_to(0.5, 0.5)
            self.received(lambda: self.keyboard.press("LEFTCTRL", "LEFTALT", "LEFTSHIFT", "Z"))
            self.check("touchpad after unlock: locked", self.captured(), True)
            moves = [e for e in self.received(lambda: self.mouse.move(-60, -60, steps=80)) if e["op"] == "move"]
            self.check("touchpad after unlock: moved far while locked",
                       bool(moves) and moves[-1]["x"] < 0.15 and moves[-1]["y"] < 0.15, True)
            self.received(lambda: self.keyboard.press("LEFTCTRL", "LEFTALT", "LEFTSHIFT", "Z"))
            self.check("touchpad after unlock: released", self.captured(), False)
            log = self.received(lambda: pad.fingers([(45, 45), (60, 45)], [(45, 25), (60, 25)]), wait=1.0)
            wheels = [e for e in log if e["op"] == "wheel"]
            self.check("touchpad after unlock: scrolls", sum(e["dy"] for e in wheels) > 60, True)
            self.check("touchpad after unlock: where the pointer is",
                       bool(wheels) and wheels[0]["at"] is not None and
                       all(abs(v - 0.5) < 0.06 for v in wheels[0]["at"]), True)
            self.check("touchpad after unlock: presses nothing", self.buttons(log), [])
        finally:
            pad.close()

    def captured(self):
        """Android captures the pointer a moment after the app asks, and lets go a moment after"""
        time.sleep(0.5)
        # After an app stopped answering, the dump repeats the state of that moment further down
        now = re.search(r"Pointer Capture Requested: (\w+)", self.adb("dumpsys", "input"))
        return now is not None and now.group(1) == "true"

    # ---- touchpad ----

    def case_touchpad(self):
        self.go_to(0.5, 0.5)
        pad = Touchpad(self.args.serial)
        time.sleep(1.5)
        try:
            log = self.received(lambda: pad.fingers([(40, 30)], [(60, 30)]))
            self.check("touchpad: one finger moves", any(e["op"] == "move" for e in log), True)
            self.check("touchpad: moving presses nothing", self.buttons(log), [])
            log = self.received(lambda: pad.fingers([(45, 45), (60, 45)], [(45, 25), (60, 25)]), wait=1.0)
            wheels = [e for e in log if e["op"] == "wheel"]
            self.check("touchpad: two fingers scroll", sum(e["dy"] for e in wheels) > 60, True)
            self.check("touchpad: scrolling presses nothing", self.buttons(log), [])
            # Android lets the scroll run out; a tap before that only stops it
            time.sleep(2.0)
            log = self.received(lambda: pad.fingers([(50, 30)], [(50, 30)], steps=2, hold=0.03), wait=1.0)
            self.check("touchpad: tap is a click", self.buttons(log), [("down", 0), ("up", 0)])
            log = self.received(lambda: pad.fingers([(45, 30), (60, 30)], [(45, 30), (60, 30)], steps=2, hold=0.03), wait=1.0)
            self.check("touchpad: two-finger tap is a right click", self.buttons(log), [("down", 2), ("up", 2)])
            log = self.received(lambda: pad.fingers([(45, 30), (55, 30)], [(30, 30), (70, 30)]), wait=1.0)
            self.check("touchpad: pinching zooms here, not on the host", (self.buttons(log), [e for e in log if e["op"] == "magnify"]),
                       ([], []))
        finally:
            pad.close()

    def case_japanese(self):
        """text goes through the input method and arrives when it is chosen, not while it is being composed"""
        k = self.keyboard

        def type_slowly(*names):
            for name in names:
                k.press(name)
                time.sleep(0.12)

        def texts(log):
            return [e["text"] for e in log if e["op"] == "text"]

        k.press("LEFTCTRL", "SPACE")
        time.sleep(1.5)
        log = self.received(lambda: type_slowly(*"NIHONGO", "SPACE"), wait=1.0)
        self.check("nothing is sent while composing", (texts(log), self.keys(log)), ([], []))
        log = self.received(lambda: type_slowly("ENTER"))
        self.check("the chosen word arrives once, without the Enter", (texts(log), self.keys(log)), (["日本語"], []))
        log = self.received(lambda: type_slowly("K", "A", "BACKSPACE", "BACKSPACE"))
        self.check("the first Backspace is the input method's, the second the host's", self.keys(log), self.stroke("Backspace"))
        log = self.received(lambda: type_slowly("ENTER", "ESC", "LEFT", "F5"))
        self.check("keys that are not text go to the host", self.keys(log),
                   [e for code in ("Enter", "Escape", "ArrowLeft", "F5") for e in self.stroke(code)])
        k.press("LEFTCTRL", "SPACE")

    def close(self):
        self.keyboard.close()
        self.mouse.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--host", default="http://localhost:18443")
    parser.add_argument("--platform", default="windows", choices=["windows", "macos", "linux"])
    parser.add_argument("--screenshots", help="directory for letterbox visual proof PNGs")
    parser.add_argument("cases", nargs="*")
    args = parser.parse_args()
    names = [n[5:] for n in Run.__dict__ if n.startswith("case_")]
    unknown = set(args.cases) - set(names)
    if unknown:
        parser.error(f"unknown case {', '.join(sorted(unknown))}; there are {', '.join(names)}")
    run = Run(args)
    try:
        for name in args.cases or [n for n in names if n not in {"japanese", "letterbox", "margin_buttons"}]:
            getattr(run, "case_" + name)()
    finally:
        run.close()
    print(f"\n{len(run.failed)} failed" if run.failed else "\nall passed")
    return 1 if run.failed else 0


if __name__ == "__main__":
    sys.exit(main())
