# taildesk-mobile

[English](README.md) · [繁體中文](README.zh-TW.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · Deutsch · [Español](README.es.md) · [Français](README.fr.md)

Ein mobiler Client für TailRemote-Hosts (Protokoll bis v2.3.1 geprüft; Live-Host-Sitzungen gegen v2.1.0 aufgezeichnet). Der Kern ist in Rust geschrieben; Android (Kotlin) und iOS (Swift) haben jeweils eine dünne Hülle darüber.
Die Lizenz ist AGPL-3.0 (nur Version 3, `AGPL-3.0-only`); der vollständige Text steht in [LICENSE](LICENSE). Woher das Protokoll stammt und weitere Hinweise stehen in [NOTICE.md](NOTICE.md).

## Vorschau

![TailDesk: der entfernte Mac-Desktop im iPhone-Simulator im Querformat, der entfernte Windows-Desktop im Android-Emulator und der eigene Bildschirm des Mac-Hosts](docs/showcase/hero.png)

**Jeder Telefonbildschirm unten ist ein echter Screenshot aus einem Emulator oder Simulator**, auf einer Maschine von GitHub Actions mit dem eigenen Screenshot-Befehl des Emulators bzw. Simulators gespeichert, der Inhalt ist nicht retuschiert
(Querformat-Aufnahmen, die im Hochformat gespeichert wurden, sind aufrecht gedreht worden); die Rahmen, der Hintergrund und die Beschriftungen in den Bildern wurden mit `tools/showcase/make_gallery.py` gesetzt.

### Mit einem echten Host verbunden

![TailDesk im iOS-Simulator, verbunden mit TailRemote v2.1.0 unter macOS: der entfernte Desktop, vom Telefon aus getippter Text, das Fenster auf der Host-Seite, das Touch-Ereignisse zählt, und rechts der eigene Bildschirm des Hosts](docs/showcase/real-session.png)

**iOS.** TailDesk im iOS-Simulator, im Direct-Modus verbunden mit einem Host mit TailRemote v2.1.0; beide liefen auf derselben macOS-Maschine von GitHub Actions (Commit `53f491a`, `.github/workflows/real-host.yml`).
Das Telefon zeigt den Desktop dieses Macs; vom Telefon gesendeter Text erscheint in dem auf dem Host geöffneten Dokument, und das Bild rechts wurde auf dem Host selbst aufgenommen.
Ein UI-Test injizierte danach Berührungen in die App, während ein kleines Überwachungsfenster auf dem Host zählte, was ankam: Ein Ziehen mit einem Finger bewegte den Zeiger des Hosts, ein Tippen ergab einen Linksklick, ein Tippen mit zwei Fingern ergab einen Rechtsklick,
ein langes Drücken mit anschließendem Ziehen hielt die linke Taste gedrückt, ein Verschieben mit zwei Fingern scrollte, und die Esc-Taste sowie Text von der Tastatur kamen an.
Das Dokument, das Überwachungsfenster und das Hintergrundbild auf dem Desktop wurden vom Testskript geöffnet bzw. gesetzt.

![TailDesk im Android-Emulator, verbunden mit TailRemote v2.1.0 unter Windows: der entfernte Desktop, vom Telefon aus im Editor getippter Text, das durch ein Tippen geöffnete Startmenü und rechts der eigene Bildschirm des Hosts](docs/showcase/real-session-android.png)

**Android.** TailDesk im Android-Emulator (API 34, auf einer Linux-Maschine von GitHub Actions), im Direct-Modus verbunden mit einem Host mit TailRemote v2.1.0 auf einer zweiten Maschine mit Windows,
über einen WireGuard-Tunnel, den der Workflow zwischen den beiden aufbaut (Commit `f577960`).
Die Verbindung kam in etwa fünf Sekunden zustande. Vom Telefon gesendeter Text erschien im Editor auf dem Host, ein Wischen bewegte den Zeiger des Hosts, ein Tippen öffnete das Startmenü, ein langes Drücken mit anschließendem Ziehen verschob ein Fenster,
und die Verbindung hielt über eine Drehung hinweg und bis zum Ende des Laufs (etwa fünf Minuten).

Was das nicht abdeckt: Die Berührungen wurden von Testwerkzeugen injiziert, nicht von einem Finger gemacht; die Zwei-Finger-Gesten unter Android und das Ziehen mit dem iPhone im Querformat wurden nicht durchgeführt;
der Modus Tailscale Serve und ein physisches Telefon sind nicht ausprobiert worden (siehe unten „Was geprüft wurde und was nicht“).

### Android

![Acht Android-Bildschirme: die Verbinden-Seite, eine Meldung über einen Verbindungsfehler, Verbindung wird hergestellt, Verbindung wird wiederhergestellt, Instabil, der entfernte Bildschirm, die Sondertastenleiste, Einstellungen](docs/showcase/android-screens.png)

Emulator mit Android 14 (API 34, x86_64), das Debug-APK von Commit `97fff0b`.
Die in der Ecke mit „Demobildschirm“ markierten Bilder zeigen den eingebauten Demomodus der App: Das Testmuster wird von der App selbst lokal gezeichnet, nichts geht über das Netzwerk, und es werden keine Eingaben gesendet.
Auch die Zustände „Verbindung wird hergestellt“, „Verbindung wird wiederhergestellt“ und „Instabil“ werden vom Demomodus direkt eingeschaltet, um das Layout zu zeigen; sie sind keine echte, laufende Verbindung.

### iOS

![Acht iOS-Bildschirme: die Verbinden-Seite, eine Meldung über einen Verbindungsfehler, Verbindung wird hergestellt, Verbindung wird wiederhergestellt, Instabil, der entfernte Bildschirm, die Sondertastenleiste, Einstellungen](docs/showcase/ios-screens.png)

iPhone-Simulator (Xcode 16.4), ein unsignierter Build von Commit `97fff0b`. Auch dieser Satz ist Demomodus; die Bildschirme aus der Verbindung mit einem echten Host stehen im Abschnitt oben.

### Querformat

![Der entfernte Mac-Desktop mit dem iPhone im Querformat und der entfernte Windows-Desktop mit dem Android-Telefon im Querformat (beide aufgenommen, während eine Verbindung mit einem echten Host bestand)](docs/showcase/landscape.png)

Dieselben Verbindungen wie oben; jedes Telefon wurde nach dem Verbinden ins Querformat gedreht.

### Diashow

![Eine Diashow derselben Screenshots](docs/showcase/tour.gif)

Dies ist eine Diashow, für die die **Standbild-Screenshots** aus dem Demomodus nacheinander aneinandergereiht wurden. Sie ist **keine Bildschirmaufnahme**; Übergangs- und Gestenanimationen sind hier nicht zu sehen.

### Flüssigkeit (grobe Messungen im Emulator und im Simulator)

| Punkt | Android-Emulator | iOS-Simulator |
|---|---|---|
| Kaltstart bis zum ersten Bildschirm, drei Läufe | 4014, 2828, 2358 ms (TotalTime aus `am start -W`) | 300, 341, 301 ms (Prozessstart bis zum ersten Frame) |
| Frame-Zeit im Demomodus | 91 Frames, Median 109 ms, 90. Perzentil 150 ms (`dumpsys gfxinfo`, wobei zwischendurch per Befehl über den Bildschirm gewischt wurde) | jedes Mal 250 Frames, Durchschnitt 16.67 ms, 0 Frames über 25 ms (Abstand zwischen den Callbacks der Bildschirmaktualisierung) |

Diese Zahlen sind **nur ein grober Anhaltspunkt**: Der Android-Emulator hatte keine GPU und renderte in Software, daher lässt sich die gemessene Langsamkeit weder der App noch dem Emulator zuordnen; der iOS-Simulator lief auf einem Cloud-Mac und steht nicht für ein Telefon.
Gemessen wurde der Demomodus (ein lokal gezeichnetes Muster), **nicht der echte Pfad der Videodekodierung**. Latenz und verlorene Frames auf einem physischen Telefon und mit einem echten Host sind nicht gemessen worden.
Die Zahlen stammen aus dem Lauf von GitHub Actions für Commit `0ca23d8`.

### Testausgabe

Die wörtliche Ausgabe von `cargo test --workspace` unter Linux x86_64 steht in [docs/showcase/terminal-tests.txt](docs/showcase/terminal-tests.txt) (95 Tests bestanden, bei Commit `53f491a`).

## Inhalt

| Pfad | Inhalt |
|---|---|
| `crates/tr-proto` | Typen für die HTTP-Signalisierung, das Format der Eingabepakete, das Parsen von H.264/HEVC-Access-Units und SPS, die Umrechnung von Bildschirmkoordinaten, Intervalle für den Verbindungswiederaufbau |
| `crates/tr-input` | Zustandsautomaten für Zeiger, Mausrad, Tastatur und Texteingabe |
| `crates/tr-rtc` | Die WebRTC-Sitzung, geschrieben mit `str0m` 0.26.0, auf einem IO-Thread |
| `crates/tr-ffi` | Die C-API für iOS (`include/taildesk_ffi.h`) sowie die JNI-Einstiegspunkte und die MediaCodec-Dekodierung für Android |
| `tools/desktop-smoke` | Ein Kommandozeilenwerkzeug, das vom Desktop aus eine Verbindung zu einem Host durchführt |
| `android/` | Quellcode der Android-App und ihre Gradle-Konfigurationsdateien (`*.gradle.kts`; es gibt keinen Gradle-Wrapper). Siehe [android/README.md](android/README.md) |
| `ios/` | Quellcode der iOS-App und die XcodeGen-Projektbeschreibung `project.yml` (es gibt kein `.xcodeproj`; es wird mit XcodeGen erzeugt). Siehe [ios/README.md](ios/README.md) |

Die Apps für beide Plattformen wurden auf GitHub Actions gebaut (siehe unten „Cloud-Builds“) und sind nicht auf einem physischen Gerät gelaufen. Der Android-Emulator, der iOS-Simulator und `desktop-smoke` haben sich jeweils mit einem echten Host verbunden (siehe unten „Was geprüft wurde und was nicht“).

`tr-ffi` erzeugt sowohl eine dynamische als auch eine statische Bibliothek (`crate-type = ["cdylib", "staticlib"]`): Android verwendet `libtr_ffi.so`;
im iOS-Ausgabeverzeichnis liegen `libtr_ffi.dylib` und `libtr_ffi.a` nebeneinander, deshalb bindet `ios/project.yml` die `.a` über ihren vollständigen Pfad ein, statt `-ltr_ffi` zu verwenden.

## Bauen und Testen auf dem Desktop

Benötigt Rust 1.89 oder neuer und einen C-Compiler (zum Grund siehe unten „Krypto-Backend“).

```bash
cargo build --workspace --all-targets
cargo test --workspace
cargo clippy --workspace --all-targets
cargo check -p tr-ffi --features host-typecheck   # type-check the Android JNI and decoding code on the desktop
cargo build -p desktop-smoke --release
```

Exit-Codes von `desktop-smoke <URL> [normal|hold-video-ready|two-moves|kill-held-input]`:
0 mindestens ein Keyframe wurde empfangen; 1 ein Schritt vor dem Verbinden ist fehlgeschlagen; 2 Engine-Fehler; 3 kein Keyframe; 4 die Verbindung ist abgebrochen.
`kill-held-input` endet absichtlich abrupt und gibt immer 0 zurück. Exit-Code 0 bedeutet nicht, dass das Verhalten, das der jeweilige Modus durchspielen soll, korrekt ist; das muss auf der Host-Seite geprüft werden.

## Krypto-Backend

Der Workspace verwendet das Feature `rust-crypto` von `str0m`. Diese Konfiguration kompiliert weiterhin C und Assembler:

```
tr-ffi → tr-rtc → str0m 0.26.0 → str0m-rust-crypto 0.7.0 → dimpl 0.9.0 (feature rcgen) → aws-lc-rs → aws-lc-sys
```

`str0m-rust-crypto` aktiviert das Feature `rcgen` von `dimpl`, und das Feature `rcgen` von `dimpl` zieht dessen Feature `aws-lc-rs` nach sich.
Das Bauen für Android braucht daher die NDK-Toolchain (`aarch64-linux-android-clang`); ohne sie bleibt der Build beim Build-Skript von `aws-lc-sys` stehen.

`cargo tree` zeigt, dass `aws-lc-sys` mit dem Feature `apple-crypto` von `str0m` stattdessen nicht im Abhängigkeitsgraphen ist.
Es wurde nur der Abhängigkeitsgraph angesehen; kompiliert wurde nichts. Das Build-Skript von `str0m-apple-crypto` verwendet die Swift-Toolchain. Der Workspace ist bisher nicht darauf umgestellt worden.

## Cloud-Builds

`.github/workflows/ci.yml` baut auf GitHub Actions, du brauchst also keinen eigenen Mac und kein eigenes Android SDK:

| Job | Maschine | Was er tut | Wann er läuft |
|---|---|---|---|
| Rust-Kern | Linux | Bauen, Testen, `host-typecheck` und eine Prüfung mit der in `rust-version` deklarierten Mindestversion | Bei jedem Push |
| Android | Linux | Baut `libtr_ffi.so` mit dem NDK (arm64-v8a, x86_64); Gradle führt die Unit-Tests aus und erstellt das Debug-APK | Bei jedem Push |
| Screenshots im Android-Emulator | Linux | Installiert das APK im Emulator, nimmt jeden Bildschirm mit den Demo-Argumenten auf und misst grob Startzeit und Frame-Zeit | Manuell ausgelöst oder wenn die Commit-Nachricht `[ci shot]` enthält |
| iOS | macOS | XcodeGen erzeugt das Projekt, führt die Unit-Tests aus, baut die statische Rust-Bibliothek, baut die App für den Simulator (unsigniert), nimmt jeden Bildschirm mit den Demo-Argumenten auf und misst grob Startzeit und Frame-Zeit | Manuell ausgelöst oder wenn die Commit-Nachricht `[ci ios]` enthält |
| Verbindung mit einem echten Host (`real-host.yml`) | Windows, Linux, macOS | Lädt den Host TailRemote v2.1.0 herunter und führt ihn auf einer Windows- oder macOS-Maschine aus. `desktop-smoke` und der iOS-Simulator verbinden sich auf derselben Maschine; der Android-Emulator läuft auf einer zweiten Maschine mit Linux (unter den gehosteten Maschinen haben die Linux-Maschinen die Hardwarebeschleunigung, die der Emulator braucht) und erreicht den Windows-Host über einen WireGuard-Tunnel, der zwischen den beiden aufgebaut wird. Es wird im Direct-Modus verbunden, Touch- und Tastatureingaben werden gesteuert und Screenshots aufgenommen | Pushes auf Nicht-main-Branches, die diesen Workflow, `tools/realhost/` oder `tools/desktop-smoke/` berühren, und dann abhängig von `[ci host]`, `[ci host-mac]`, `[ci host-ios]`, `[ci host-android]` in der Commit-Nachricht; er kann auch manuell gestartet werden |

Pushes, die nur Dokumentation ändern (`*.md`, `docs/`, `tools/showcase/`, `LICENSE`), lösen keinen Lauf aus; ebenso wenig eine Commit-Nachricht, die `[skip ci]` enthält.
macOS-Maschinen werden mit einem höheren Multiplikator abgerechnet als Linux, daher läuft der iOS-Job nicht jedes Mal.
Der Android-Job legt keinen Gradle-Wrapper im Repository ab: Er erzeugt mit dem Gradle der Maschine einen 8.9-Wrapper in einem leeren Verzeichnis und verwendet dann diesen.

## Was geprüft wurde und was nicht

Geprüft (Linux-x86_64-Desktop):

- Die `cargo`-Befehle oben in „Bauen und Testen auf dem Desktop“.
- `include/taildesk_ffi.h` wurde mit einem C11-Compiler auf Syntax geprüft.
- Das Paketformat, die Eingabe-Zustandsautomaten, das SPS-Parsen, die Koordinatenumrechnung, die Intervalle für den Verbindungswiederaufbau, die Entscheidungslogik des Decoders und die Thread-Sicherheit der C-API haben jeweils Unit-Tests.

Die Commit-Historie wurde einmal umgeschrieben, bevor das Repository öffentlich gemacht wurde: Nur die E-Mail-Adresse am ersten Commit wurde ersetzt, und die Dateiinhalte haben sich nicht geändert. Die Commit-IDs in diesem Dokument sind die nach dem Umschreiben; die Aufzeichnungen der damaligen Läufe von GitHub Actions wurden gelöscht und sind im Web nicht auffindbar.

Geprüft (GitHub Actions, 2026-12-16, zwei Läufe, für die Commits `e113796` und `d4666a9`):

- Android: `cargo ndk` hat `libtr_ffi.so` für arm64-v8a und x86_64 mit dem NDK gebaut; 20 JNI-Symbole werden exportiert, genauso viele wie die `external fun`-Deklarationen in `NativeBridge.kt`;
  die 68 Tests von `testDebugUnitTest` wurden bestanden; `assembleDebug` hat ein Debug-APK erzeugt, das `libtr_ffi.so` für beide ABIs enthält.
- iOS: XcodeGen 2.49.0 kann `project.yml` lesen; die 27 Tests von `TailDeskTests` wurden unter Xcode 16.4 bestanden;
  `tr-ffi` hat eine statische Bibliothek für `aarch64-apple-ios-sim` gebaut; `TailDesk` wurde für den Simulator gebaut und gelinkt (unsigniert);
  die App startete auf einem iPhone-Simulator, und ihr Prozess lebte nach 15 Sekunden noch.
- Android-Emulator (Android 14, API 34, x86_64): Das Debug-APK wurde installiert, `MainActivity` hat erfolgreich einen Kaltstart ausgeführt und blieb im Vordergrund, der Prozess lebte nach 12 Sekunden noch, und in logcat gab es kein FATAL.

Erneut geprüft nach der Neugestaltung der Oberfläche (GitHub Actions, 2026-12-16, Commit `0ca23d8`, alle vier Jobs bestanden):

- Android: Die 79 Tests von `testDebugUnitTest` wurden bestanden, und `assembleDebug` hat ein Debug-APK erzeugt.
- iOS: Die 33 Tests von `TailDeskTests` wurden bestanden, und `TailDesk` wurde für den Simulator gebaut und gelinkt (unsigniert).
- Der Emulator und der Simulator: Mit den Demo-Argumenten wurde jeder der acht Bildschirme (die Verbinden-Seite, eine Meldung über einen Verbindungsfehler, Verbindung wird hergestellt, Verbindung wird wiederhergestellt, Instabil, der entfernte Bildschirm, die Sondertastenleiste, Einstellungen) einmal geöffnet; der Prozess lebte jedes Mal noch, und im logcat von Android gab es kein FATAL.
  Das bestätigt nur, dass die Bildschirme erscheinen; Gesten und Tasten wurden später gegen einen echten Host durchgespielt (unten).

Erneut geprüft, nachdem die Apps übersetzt wurden (GitHub Actions, 2026-12-16, Commit `97fff0b`, alle vier Jobs bestanden):

- Rust-Kern, einschließlich `tools/l10n/check.py`, das die String-Kataloge der acht Sprachen auf jeder Plattform prüft (dieselben Schlüssel und dieselben Platzhalter in jeder Sprache).
- Android: Die Unit-Tests wurden bestanden, und `assembleDebug` hat ein Debug-APK mit den acht Sprachen erzeugt.
- iOS: `TailDeskTests` wurde bestanden, und `TailDesk` wurde für den Simulator gebaut und gelinkt (unsigniert).
- Der Emulator und der Simulator: Die acht Bildschirme wurden erneut aufgenommen, nun mit der Oberfläche auf Englisch.

Mit einem echten Host verbunden (GitHub Actions, 2026-12-16, `.github/workflows/real-host.yml`; der Host ist die ausführbare Datei von TailRemote v2.1.0 von der Release-Seite des Upstream-Projekts, nach dem Download gegen den offiziell veröffentlichten SHA-256 geprüft):

- `desktop-smoke` gegen den Host auf einer Windows-Maschine (Commit `c41fe0f`): Es verband sich im Direct-Modus und empfing den ersten H.264-Keyframe (180145 Bytes, aus dem Log abgelesen).
  Ein späterer Lauf (Commit `a4fd058`) sendete auch Eingaben: getippter Text, Zeigerbewegungen, ein Klick auf die Start-Schaltfläche, Escape, ein Ziehen und ein Rechtsklick wirkten jeweils auf dem Host.
- Der iOS-Simulator gegen den Host auf derselben macOS-Maschine (Commits `00b1b8a`, `4298e48` und `53f491a`): `GET /api/status` ohne Token lieferte 401; die App wechselte in etwa einer halben Sekunde von „Verbindung wird hergestellt“ zu „Verbunden“;
  der Desktop des Hosts ist im Screenshot sichtbar; der von der App gesendete Text erschien im Dokument des Hosts (sichtbar im eigenen Screenshot des Hosts); der Status des Hosts zeigte eine direkte Sitzung, 1024x768, 16 fps (zweiter Lauf).
  Damit der Host auf einer Maschine, an der niemand sitzt, den Bildschirm aufnehmen und Eingaben senden konnte, hat das Skript die Datenschutz-Datenbank dieser Wegwerf-Maschine direkt bearbeitet (Bildschirmaufnahme, Bedienungshilfen); auf deinem eigenen Mac erteilst du diese Berechtigungen von Hand, wie es die Anleitung von TailRemote beschreibt.
- iOS-Touch gegen diesen Host (Commit `53f491a`, der UI-Test `TouchOnRealHostTests`): Der Test injizierte Berührungen in die App, und ein Überwachungsfenster, das der Test auf dem Host öffnete, zeichnete auf, was ankam.
  Ein Ziehen mit einem Finger um (30, 20) Punkte bewegte den Zeiger des Hosts um (+135, +90); ein Tippen ergab einen Linksklick; ein Tippen mit zwei Fingern ergab einen Rechtsklick, sowohl als allererste Geste als auch nach einem Tippen;
  ein langes Drücken mit anschließendem Ziehen hielt die linke Taste über 18 Bewegungen gedrückt; ein Verschieben mit zwei Fingern ergab 32 Scroll-Ereignisse; die Esc-Taste der Sondertastenleiste kam an (Tastencode 53); 33 auf der Bildschirmtastatur getippte Zeichen kamen an.
  Die Zwei-Finger-Berührungen wurden über die Ereignisschnittstelle von XCTest synthetisiert.
- Der Android-Emulator gegen den Host auf einer zweiten Maschine (Commit `f577960`): Der Emulator (Android 14, API 34, x86_64) lief auf einer Linux-Maschine mit KVM und der Host auf einer Windows-Maschine, verbunden durch einen WireGuard-Tunnel zwischen den beiden.
  Die App verband sich in 4.9 Sekunden, und der Host listete die Sitzung auf; von der App gesendeter Text erschien im Editor des Hosts; ein Wischen bewegte den Zeiger des Hosts; ein Tippen mit dem Zeiger auf der Start-Schaltfläche öffnete das Startmenü;
  ein langes Drücken mit anschließendem Ziehen verschob das Editor-Fenster; die App war nach einer Drehung und am Ende des Laufs, etwa fünf Minuten später, noch verbunden; nach dem Trennen war die Sitzung aus der Liste des Hosts verschwunden.
  Die Berührungen wurden mit `adb` injiziert.
  (Fünf frühere Versuche ließen den Emulator auf der Windows-Maschine neben dem Host laufen; die gehosteten Standard-Windows-Maschinen haben dafür keine Hardwarebeschleunigung, und er ist nie hochgefahren.)

Nicht geprüft:

- **Kein Finger hat den Bildschirm berührt.** Jede Berührung oben wurde von einem Testwerkzeug in einen Emulator oder einen Simulator injiziert.
- Android gegen einen echten Host: Das Scrollen mit zwei Fingern und der Rechtsklick mit zwei Fingern wurden nicht durchgeführt (der Eingabebefehl von `adb` kann keine zwei Finger injizieren).
- iOS gegen einen echten Host: Das Ziehen mit dem Telefon im Querformat wurde nicht gemessen (die Überwachung auf der Host-Seite war zu diesem Zeitpunkt bereits beendet).
- Der Modus Tailscale Serve (https) ist nicht ausprobiert worden; er braucht ein echtes Tailnet mit eingeschalteten HTTPS-Zertifikaten. Gegen einen echten Host wurde nur der Direct-Modus verifiziert.
- Latenz und verlorene Frames sind nicht gemessen worden. Der Lauf mit zwei Maschinen geht durch einen Tunnel zwischen zwei Cloud-Maschinen, nicht durch ein Heim- oder Mobilfunknetz.
- Es ist nicht auf einem physischen Gerät gelaufen. Niemand hat es tatsächlich benutzt, um zu sehen, ob Übergänge, Gestenrückmeldung und haptische Rückmeldung flüssig sind.
- iOS: Es wurde nicht für das Geräte-Target (`aarch64-apple-ios`) gebaut und nicht signiert. `-lresolv` in den Link-Einstellungen ist möglicherweise unnötig (siehe `ios/README.md`).
- Android: Ob `libtr_ffi.so` die Anforderung der Ausrichtung auf 16-KB-Seitengröße erfüllt, wurde nicht geprüft; es wurde kein Release-Build erstellt und nichts signiert.
- Erkennen einer abgebrochenen Verbindung und Wiederverbinden: Nur die reinen Funktionen, die die Entscheidung treffen, wurden getestet; gegen eine echte Netzwerkunterbrechung wurde es nicht getestet.
- Senden von Text als Tastenanschläge, wenn der Host Linux ist: Die Zuordnungstabelle ist ein US-Tastaturlayout, das dieses Projekt selbst geschrieben hat, und wurde nicht gegen einen Host verifiziert.

## Sprachen

Die Apps werden in Englisch (Standard), traditionellem Chinesisch, vereinfachtem Chinesisch, Japanisch, Koreanisch, Deutsch, Spanisch und Französisch ausgeliefert.
Sie folgen der Systemsprache (ab Android 13 funktioniert auch die Spracheinstellung pro App); einen Sprachumschalter in der App gibt es nicht.
Die Übersetzungen der Apps und dieser Seiten wurden maschinell erstellt und nicht von Muttersprachlern geprüft; Korrekturen sind willkommen.
