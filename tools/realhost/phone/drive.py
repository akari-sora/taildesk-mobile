#!/usr/bin/env python3
"""Drives TailDesk on a phone against a real Mac and compares with what arrives there.

    drive.py SERIAL HOSTWATCH_LOG [KEY_PRESSES]

The app has to be connected already, with the phone upright. Run it twice. The first time, with the
keys of the app closed: it moves the pointer into the window before it clicks anything, then clicks, drags and presses keys.
From then on a tap beside a button of the app cannot click anything else on the Mac. The second time, with the keys open:
text, and how fast a key press shows. HOSTWATCH_LOG is the output of tools/realhost/hostwatch.swift, which runs on that Mac
and shows a window; it may be a file that grows over ssh. Every click and key goes into that window only: the script stops
when the pointer is outside of it, and sends no key before the window has the focus.
Needs adb and Pillow. Ends with 0 when everything arrived.
"""
import html, io, json, re, subprocess, sys, time
from PIL import Image, ImageChops

SERIAL, LOG = sys.argv[1], sys.argv[2]
PRESSES = int(sys.argv[3]) if len(sys.argv) > 3 else 12
failed = []


def adb(*args):
    return subprocess.run(["adb", "-s", SERIAL, *args], capture_output=True).stdout


def shell(command):
    return adb("shell", command).decode(errors="replace")


def events():
    found = []
    for line in open(LOG, errors="replace"):
        if line.startswith("{"):
            try:
                found.append(json.loads(line))
            except ValueError:
                pass  # the last line may be half written
    return found


def since(count, wait=1.0):
    time.sleep(wait)
    return [e for e in events()[count:] if e["ev"] != "cursor"]


def check(name, good, detail=""):
    print("ok  " if good else "FAIL", name, detail, flush=True)
    if not good:
        failed.append(name)


def nodes():
    """id or text -> centre of what is on the phone's screen"""
    found = {}
    for node in re.findall(r"<node [^>]*>", adb("exec-out", "uiautomator dump /dev/tty").decode(errors="replace")):
        a = dict(re.findall(r'([\w-]+)="([^"]*)"', node))
        x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", a.get("bounds", "0 0 0 0")))
        for name in (a.get("resource-id", "").split("/")[-1], html.unescape(a.get("text", ""))):
            if name:
                found.setdefault(name, ((x1 + x2) // 2, (y1 + y2) // 2))
    return found


window = next((e for e in reversed(events()) if e["ev"] == "start"), None)
if window is None:
    sys.exit("no window in the log: start hostwatch on the Mac first")


# The app starts in the middle of the picture, wherever the Mac's pointer still is from the time before.
# So only what the Mac reports after a move of this run says where a click would go.
seen_before = len(events())


def pointer():
    return next(((e["x"], e["y"]) for e in reversed(events()[seen_before:]) if e["ev"] == "cursor"), None)


def inside():
    # the lower left part of the window: system dialogs come up in the middle
    x, y = pointer()
    left, bottom = window["win_x"], window["win_y"]
    return left + 40 < x < left + window["win_w"] * 0.38 and bottom + 30 < y < bottom + window["win_h"] * 0.4


def need_window():
    if not inside():
        sys.exit(f"the pointer is at {pointer()}, not in the free part of the window: nothing sent")


page = nodes()
if "session_view" not in page:
    sys.exit("TailDesk shows no session: connect first")
# A place that works like a trackpad: above the keys, or below the picture
cx, cy = page["session_view"]
cy = int(page["Esc"][1] * 0.7) if "Esc" in page else int(cy * 1.45)

for _ in range(3):
    if pointer():
        break
    shell(f"input swipe {cx} {cy} {cx - 120} {cy + 60} 350")
    time.sleep(1)
else:
    sys.exit("the Mac's pointer does not follow: nothing clicked")

goal = (window["win_x"] + window["win_w"] * 0.16, window["win_y"] + window["win_h"] * 0.16)
for _ in range(25):
    dx, dy = goal[0] - pointer()[0], goal[1] - pointer()[1]
    if abs(dx) < 45 and abs(dy) < 45:
        break
    step = [max(-300, min(300, v / 3)) for v in (dx, -dy)]
    length = max(abs(step[0]), abs(step[1]))
    if length < 32:  # a shorter one would count as a tap
        step = [v * 32 / length for v in step]
    shell(f"input swipe {cx} {cy} {int(cx + step[0])} {int(cy + step[1])} 350")
    time.sleep(0.5)
check("the pointer goes where it should", inside(), str(tuple(round(v) for v in pointer())))

keys_open = "text_input" in page
if not keys_open:  # with the keys open, a key would go into the app's text field
    need_window()
    n = len(events())
    shell(f"input tap {cx} {cy}")
    got = since(n)
    clicks = [(e["ev"], e.get("button")) for e in got if e["ev"] in ("down", "up")]
    check("one tap is one left click", clicks == [("down", "left"), ("up", "left")], str(clicks))

    need_window()
    n = len(events())
    shell(f"input draganddrop {cx} {cy} {cx + 80} {cy} 1500")
    kinds = [e["ev"] for e in since(n, 2)]
    check("hold and move is a drag", kinds[:1] == ["down"] and kinds.count("drag") > 5 and kinds.count("up") == 1,
          f"{kinds.count('drag')} moves")

    state = [e for e in events() if e["ev"] == "state"]
    if not (state and state[-1].get("key")):
        sys.exit("the window on the Mac does not have the focus: no keys sent")
    for name, code in (("KEYCODE_A", 0), ("KEYCODE_DPAD_LEFT", 123), ("KEYCODE_F5", 96)):
        n = len(events())
        shell(f"input keyevent {name}")
        got = [(e["ev"], e.get("code")) for e in since(n)]
        check(f"{name} arrives once and is released", got == [("key", code), ("keyup", code)], str(got))
    print("failed: %d" % len(failed) if failed else "first half: all arrived")
    print("now open the keys in TailDesk (the keyboard button) and start again for the second half")
    sys.exit(1 if failed else 0)

# Typed text and the Esc key of the app's own key row
n = len(events())
x, y = page["text_input"]
shell(f"input tap {x} {y}; sleep 0.5; input text hello")
time.sleep(0.5)
page = nodes()
x, y = page["send_button"]
shell(f"input tap {x} {y}")
typed = "".join(e.get("chars", "") for e in since(n, 1.5) if e["ev"] == "key")
check("typed text arrives", typed == "hello", repr(typed))


def picture(png):
    image = Image.open(io.BytesIO(png)).convert("L")
    return image.crop((0, int(image.height * 0.10), image.width, int(image.height * 0.42)))


def difference(a, b):
    return ImageChops.difference(a, b).point(lambda v: 255 if v > 60 else 0).histogram()[255]


x, y = page["Esc"]
in_time = 0
for i in range(PRESSES):
    before = picture(adb("exec-out", "screencap", "-p"))
    n = len(events())
    # tap, wait and take the picture on the phone itself, so that adb's own delay does not count
    shell(f"input tap {x} {y}; sleep 0.3; screencap -p /data/local/tmp/td-drive.png")
    after = picture(adb("exec-out", "cat", "/data/local/tmp/td-drive.png"))
    time.sleep(1.6)
    later = difference(after, picture(adb("exec-out", "screencap", "-p")))
    keys = sum(e["ev"] == "key" for e in events()[n:])
    good = keys == 1 and difference(before, after) > 8 and later <= 8
    in_time += good
    if not good:
        print(f"     press {i + 1}: {keys} arrived, changed {difference(before, after)}, changed later {later}")
shell("rm -f /data/local/tmp/td-drive.png")
check("a key press is on the phone 300 ms later", in_time == PRESSES, f"{in_time} of {PRESSES}")

print("second half: all arrived" if not failed else f"failed: {len(failed)}")
sys.exit(1 if failed else 0)
