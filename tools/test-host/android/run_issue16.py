#!/usr/bin/env python3
"""Run the letterbox and first-after-unlock regressions on a NEW, disposable AVD.

No real remote computer, credentials, or device farm is needed. The synthetic
test host runs inside the emulator, with the exact 1512x982 source picture.
The caller must boot a blank Android 14+ emulator and build the matching test
host, APK and NDK libc++_shared.so before invoking this script.
"""
import argparse
import json
import pathlib
import re
import subprocess
import sys
import time
import urllib.request
import uuid
import xml.etree.ElementTree as ET

PKG = "com.taildesk.mobile"
PORT = 18443


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="new disposable emulator-NNNN only")
    parser.add_argument("--apk", required=True, type=pathlib.Path)
    parser.add_argument("--host-bin", required=True, type=pathlib.Path)
    parser.add_argument("--libcxx", required=True, type=pathlib.Path)
    parser.add_argument("--out", required=True, type=pathlib.Path)
    parser.add_argument("--platform", choices=["windows", "macos"], default="windows")
    parser.add_argument("--case", action="append", help="override the issue 16 cases (repeatable)")
    parser.add_argument("--full", action="store_true", help="also run normal input suite (not Japanese IME)")
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d+", args.serial):
        parser.error("must be an explicitly named emulator")
    for f in (args.apk, args.host_bin, args.libcxx):
        if not f.is_file():
            parser.error(f"not a file: {f}")
    args.out.mkdir(parents=True, exist_ok=True)
    adb = ["adb", "-s", args.serial]
    run_id = uuid.uuid4().hex[:12]
    work = "/data/local/tmp/taildesk-input-" + run_id
    ui_xml = "/sdcard/taildesk-input-" + run_id + ".xml"
    forward = None
    host = None

    def call(*cmd, timeout=30, check=True):
        r = subprocess.run([*adb, *cmd], capture_output=True, timeout=timeout, check=check)
        return r.stdout.decode(errors="replace").strip()

    def shell(*cmd, timeout=30, check=True):
        return call("shell", *cmd, timeout=timeout, check=check)

    def retry(fn, seconds=30):
        until = time.monotonic() + seconds
        last = None
        while time.monotonic() < until:
            try:
                result = fn()
                if result is not None and result is not False:
                    return result
            except (OSError, ValueError, subprocess.SubprocessError, ET.ParseError) as error:
                last = error
            time.sleep(.5)
        raise RuntimeError(f"timed out waiting for test prerequisite: {last or 'not ready'}")

    def hierarchy():
        shell("uiautomator", "dump", ui_xml, timeout=25)
        return ET.fromstring(shell("cat", ui_xml))

    def node(id_):
        return next((n for n in hierarchy().iter("node") if n.get("resource-id") == id_), None)

    def tap(node_):
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", node_.get("bounds", "")))
        shell("input", "tap", str((x1+x2)//2), str((y1+y2)//2))

    def state():
        with urllib.request.urlopen(f"http://127.0.0.1:{forward}/test/state", timeout=2) as res:
            return json.load(res)

    # Refuse shared or physical devices; never wipe a pre-existing install.
    if shell("getprop", "ro.kernel.qemu") != "1" or int(shell("getprop", "ro.build.version.sdk")) < 34:
        parser.error("requires an Android API 34+ emulator")
    if shell("pm", "path", PKG, check=False):
        parser.error("the app is already installed; use a blank disposable emulator")
    if not shell("command -v uinput", check=False):
        parser.error("emulator lacks /system/bin/uinput")
    try:
        shell("mkdir", "-p", work)
        shell("wm", "size", "1080x1920")
        shell("wm", "density", "240")
        shell("settings", "put", "system", "accelerometer_rotation", "0")
        shell("settings", "put", "system", "user_rotation", "1")
        shell("settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
        shell("input", "keyevent", "82")
        retry(lambda: "cur=1920x1080" in shell("dumpsys", "window", "displays"))
        def guest_ip():
            for interface in ("wlan0", "eth0"):
                ips = shell("ip", "-4", "addr", "show", interface, check=False)
                match = re.search(r"inet (\d+\.\d+\.\d+\.\d+)/", ips)
                if match:
                    return match.group(1)
            return None
        ip = retry(guest_ip, seconds=60)
        call("push", str(args.host_bin), work+"/test-host", timeout=60)
        call("push", str(args.libcxx), work+"/libc++_shared.so", timeout=60)
        shell("chmod", "755", work+"/test-host")
        host_out = (args.out/"host-console.log").open("wb")
        with host_out:
            host = subprocess.Popen(
                [*adb, "shell", f"cd {work} && echo $$ > pid && LD_LIBRARY_PATH=. exec {work}/test-host "
                 f"--ip {ip} --port {PORT} --token test --name Issue16-QA --size 1512x982 "
                 f"--platform {args.platform} --still --log {work}/input.jsonl"],
                stdout=host_out, stderr=subprocess.STDOUT,
            )
            forward = call("forward", "tcp:0", f"tcp:{PORT}")
            retry(state)
            call("install", str(args.apk), timeout=120)
            # This package was absent before our install. Android auto-backup
            # can restore the previous test app even after an uninstall.
            if shell("pm", "clear", PKG) != "Success":
                raise RuntimeError("could not clear newly installed test app")
            shell("am", "start", "-W", "-n", f"{PKG}/.MainActivity")
            tap(retry(lambda: node(f"{PKG}:id/host_input")))
            shell("input", "text", f"http://{ip}:{PORT}")
            tap(retry(lambda: node(f"{PKG}:id/token_input")))
            shell("input", "text", "test")
            tap(retry(lambda: node(f"{PKG}:id/connect_button")))
            retry(lambda: state()["connected"] and state()["frames"] > 0, seconds=45)
            def ready():
                tree = hierarchy()
                for n in tree.iter("node"):
                    if n.get("resource-id") == "android:id/ok" and n.get("text", "").lower() == "got it":
                        tap(n)
                        return False
                    if n.get("resource-id") == f"{PKG}:id/session_view":
                        return True
                return False
            retry(ready)
            cmd = [sys.executable, "-u", str(pathlib.Path(__file__).with_name("hardware_input.py")),
                   "--serial", args.serial, "--host", f"http://127.0.0.1:{forward}",
                   "--platform", args.platform, "--screenshots", str(args.out)]

            def run(command, log_name):
                with (args.out/log_name).open("w") as out:
                    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True) as run_:
                        for line in run_.stdout:
                            print(line, end="", flush=True)
                            out.write(line)
                        if run_.wait() != 0:
                            raise RuntimeError(f"{log_name} failed")

            run(cmd + (args.case or ["letterbox", "margin_buttons", "unlock_first_action", "unlock_touchpad"]), "issue16.log")
            if args.full:
                run(cmd, "hardware-suite.log")
    finally:
        # Own only this synthetic server; never stop a user service or other AVD.
        if host is not None:
            pid = shell("cat", work+"/pid", check=False)
            if pid.isdigit():
                cmdline = shell("cat", f"/proc/{pid}/cmdline", check=False)
                if cmdline.startswith(work+"/test-host"):
                    shell("kill", pid, check=False)
            if host.poll() is None:
                host.terminate()
                try:
                    host.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    host.kill()
                    host.wait()
        for filename in ("input.jsonl",):
            call("pull", work+"/"+filename, str(args.out/filename), check=False)
        if forward:
            call("forward", "--remove", "tcp:"+forward, check=False)
        shell("rm", "-f", ui_xml, check=False)
        shell("rm", "-rf", work, check=False)
    print("Issue 16 device regression: all passed")


if __name__ == "__main__":
    main()
