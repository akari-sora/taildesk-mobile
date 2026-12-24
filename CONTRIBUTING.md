# Contributing

Reports of faults, corrections of translations and code are welcome.

**Where:** the project is developed on GitLab. The repository on GitHub is a copy of it. You can open an issue in either place. Code is merged on GitLab only, so a pull request on GitHub is not merged there with the button.

**Before you send code**

1. For anything larger than a fix, open an issue first and say what you want to change.
2. Set up the tools with [docs/BUILDING.md](docs/BUILDING.md). You need no key and no TailRemote computer.
3. Run `scripts/check.sh`. It has to end with `all passed`.
4. If you changed Swift code, build the app and run the scheme `TailDeskTests` on a Mac ([ios/README.md](ios/README.md)). If you have no Mac, say so.
5. Say what you tried, on which device, with which version of TailRemote. If you could not try something, say that too.

**Rules**

- Decisions belong in classes that need no screen and no network, with a test. Examples: `SessionLogic.kt`, `SessionDecisions.swift`.
- Never write tokens, typed text or addresses to a log.
- A new text needs an entry in all eight languages on that platform. `python3 tools/l10n/check.py` finds missing ones. Machine translation is fine; say so.
- New libraries only with a good reason: the Android app has none besides the Kotlin standard library.
- Many comments in the code are in Chinese. New ones may be in English.

**Licence:** what you send is published under [AGPL-3.0-only](LICENSE), like the rest.
