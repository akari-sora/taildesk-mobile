#!/usr/bin/env python3
"""Writes the licences of everything that is inside the TailDesk app, for the file that has to go with every release.

    scripts/third-party.py > THIRD-PARTY-NOTICES.txt        the Android app
    scripts/third-party.py --ios > THIRD-PARTY-NOTICES.txt  the iOS app

It asks cargo which Rust packages end up in tr-ffi for that platform (no build tools, no test packages) and copies the
licence files out of the downloaded packages. Some packages come without one. Then the files of another package from the
same repository are used, or, where the author leaves the choice, the Apache License 2.0; the output says so.
Needs cargo from rustup. Exit code 1: a text is still missing; the package is named on stderr and in the output, so that
somebody looks it up.
"""
import argparse
import html.parser
import json
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TARGETS = {"android": ["aarch64-linux-android", "x86_64-linux-android"], "ios": ["aarch64-apple-ios"]}
LICENCE_FILE = re.compile(r"^(licen[cs]e|copying|notice|copyright|unlicense)", re.IGNORECASE)
LICENCE_FOLDER = re.compile(r"^licen[cs]es$", re.IGNORECASE)  # LICENSES/MIT.txt, as reuse.software recommends

# Not Rust packages, so cargo does not know them. To check: cd android && ./gradlew :app:dependencies --configuration releaseRuntimeClasspath
ALSO_INSIDE = {
    "android": [
        ("Kotlin standard library", "Apache-2.0; a few functions derive from Boost, BSL-1.0", "https://github.com/JetBrains/kotlin"),
        ("JetBrains annotations", "Apache-2.0", "https://github.com/JetBrains/java-annotations"),
    ],
    "ios": [],
}
RUST_STD = ("Rust standard library", "MIT OR Apache-2.0", "https://github.com/rust-lang/rust")


class PlainText(html.parser.HTMLParser):
    """The text of a HTML page without its tags"""
    def __init__(self, page):
        super().__init__()
        self.parts = []
        self.feed(page)

    def handle_data(self, data):
        self.parts.append(data)

    def __str__(self):
        lines = [line.rstrip() for line in "".join(self.parts).splitlines()]
        return re.sub(r"\n{3,}", "\n\n", "\n".join(lines)).strip()


def cargo(*arguments, program="cargo"):
    return subprocess.run([program, *arguments], cwd=ROOT, stdout=subprocess.PIPE, check=True, encoding="utf-8").stdout


def shipped(target):
    """The packages that are linked into tr-ffi. cargo metadata alone would also name what only the tools in tools/ switch on"""
    tree = cargo("tree", "-p", "tr-ffi", "--target", target, "-e", "normal,no-proc-macro", "--prefix", "none", "--format", "{p}", "--locked")
    linked = {tuple(line.split()[:2]) for line in tree.splitlines() if line.strip()}
    metadata = json.loads(cargo("metadata", "--format-version", "1", "--locked", "--filter-platform", target))
    return [p for p in metadata["packages"] if p["source"] is not None and (p["name"], "v" + p["version"]) in linked]


def licence_files(package):
    """Also in subfolders: aws-lc-sys carries the C library and the licences of its parts there"""
    folder = Path(package["manifest_path"]).parent
    found = [f for f in sorted(folder.rglob("*")) if f.is_file()
             and (LICENCE_FILE.match(f.name) or LICENCE_FOLDER.match(f.parent.name))]
    return [(f.relative_to(folder), f.read_text(encoding="utf-8", errors="replace").strip()) for f in found
            if f.suffix.lower() in ("", ".txt", ".md") or LICENCE_FILE.match(f.suffix[1:])]


def repository(package):
    return re.sub(r"(\.git)?/?$", "", package["repository"] or "")


def may_use_apache(package):
    return "Apache-2.0" in re.split(r"\s+OR\s+|/", package["license"] or "")


def is_apache(text):
    return text.startswith("Apache License") and "END OF TERMS AND CONDITIONS" in text


def rust_std_notices():
    """rustup installs them with the compiler: the licences of the standard library and of the packages inside it"""
    page = Path(cargo("--print", "sysroot", program="rustc").strip()) / "share/doc/rust/COPYRIGHT-library.html"
    return str(PlainText(page.read_text(encoding="utf-8"))) if page.is_file() else None


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--ios", action="store_true")
    platform = "ios" if parser.parse_args().ios else "android"
    packages = {(p["name"], p["version"]): p for target in TARGETS[platform] for p in shipped(target)}

    print(f"TailDesk for {'iOS' if platform == 'ios' else 'Android'} contains the software listed here.")
    print("TailDesk itself is AGPL-3.0-only, see LICENSE.\n")
    for name, licence, url in [RUST_STD, *ALSO_INSIDE[platform]]:
        print(f"{name}\n    {licence}\n    {url}")
    texts, missing, without = {}, [], []
    for (name, version), package in sorted(packages.items()):
        print(f"{name} {version}\n    {package['license'] or 'see its licence file'}\n    {package['repository'] or ''}".rstrip())
        files = licence_files(package)
        if not files:
            without.append(package)
        for path, text in files:
            texts.setdefault(text, []).append(f"{name} {version}: {path}")

    apache = min((text for text in texts if is_apache(text)), key=len, default=None)
    for package in without:
        title = f"{package['name']} {package['version']}"
        siblings = [p for p in packages.values() if p not in without and repository(p) and repository(p) == repository(package)]
        if siblings:
            for path, text in licence_files(siblings[0]):
                texts[text].append(f"{title}: no file in the package; this one is from {siblings[0]['name']}, same repository")
        elif apache and may_use_apache(package):
            texts[apache].append(f"{title}: no file in the package; used under the Apache License 2.0, one of the licences offered")
        else:
            missing.append(title)
    for name, _, _ in ALSO_INSIDE[platform]:
        texts[apache].append(name) if apache else missing.append(name)
    std = rust_std_notices()
    if std:
        texts[std] = [RUST_STD[0]]
    else:
        missing.append(RUST_STD[0])

    if missing:
        print("\nNo licence text found: " + ", ".join(missing))
        print("No licence text found: " + ", ".join(missing), file=sys.stderr)
    for text, users in texts.items():
        print("\n" + "=" * 100 + "\n" + "\n".join(users) + "\n" + "-" * 100 + "\n" + text)
    print(f"{len(packages)} Rust packages, {len(texts)} different licence texts", file=sys.stderr)
    return 1 if missing else 0


if __name__ == "__main__":
    sys.exit(main())
