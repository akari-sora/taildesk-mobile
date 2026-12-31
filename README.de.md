# TailDesk

[English](README.md) · [繁體中文](README.zh-TW.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · Deutsch · [Español](README.es.md) · [Français](README.fr.md)

TailDesk ist eine App für Android, iPhone und iPad, die den Bildschirm deines eigenen Computers zeigt und ihn von dort aus bedient.

Auf dem Computer muss [TailRemote](https://github.com/LewisOrton/tailremote) laufen, ein eigenständiges Open-Source-Programm für Mac, Windows und Linux. TailDesk verbindet sich nur damit, nicht mit VNC, Windows-Remotedesktop oder TeamViewer. Es ist für Leute, die TailRemote schon nutzen oder nutzen möchten und ihren Computer über [Tailscale](https://tailscale.com) oder im selben lokalen Netz erreichen.

![Die Liste der Computer auf Telefon und Tablet, eine Sitzung im Hoch- und Querformat und die Tastenreihe](docs/showcase/android-0.3.0.png)

*Version 0.3.0 auf Android im Demomodus: die Liste der Computer auf Telefon und Tablet, eine Sitzung und die Tastenreihe.*

## Was es kann

| | Android | iPhone, iPad |
| --- | --- | --- |
| Berührung wie auf einem Trackpad: bewegen, klicken, Rechtsklick, ziehen, scrollen, zoomen | ja | ja |
| Stift (S Pen, Apple Pencil) zeigt direkt; ohne Druckstufen | ja | ja |
| Text in jeder Sprache; Esc, Strg, Pfeile, F1 bis F12; Strg+Alt+Entf für Windows | ja | ja |
| Liste deiner Computer mit Online-Anzeige; einen schlafenden über einen anderen wecken | ja | ja |
| Echte Tastatur, Maus und Touchpad | ja | nein |
| Liste mit Tastenkürzeln, Passwortfeld, Zwischenablage Taste für Taste senden | ja | nein |
| Text in beide Richtungen kopieren und einfügen | ja | nein |
| Ton des Computers hören (anfangs aus) | ja | nein |
| Dateien in beide Richtungen: Fotos und Dateien zum Computer, am Computer kopierte Dateien aufs Telefon | ja | nein |
| Eigene Kürzeltasten, eine ganze Computertastatur, Tasten im schwarzen Rand neben dem Bild | ja | nein |
| Direkt tippen (der Zeiger springt dorthin), nur ansehen, kleines Fenster über anderen Apps | ja | nein |
| Bildschirm auswählen | ja | nur Hauptbildschirm |
| Bildrate, Datenrate und Bildgröße wählen | ja | nein: 60 fps, bis 25 Mbit/s |

Es zeigt immer nur einen Computer.

**Wie weit es getestet ist:** Version 0.3.0 lief auf einem echten Telefon (Galaxy Note9, Android 10) mit einem echten Mac. Tastatur, Maus und Touchpad wurden im Emulator geprüft. Version 0.4.0 wurde mit allem, was darin neu ist, nur im Emulator getestet. Damit noch nicht ausprobiert: ein Computer mit Windows oder Linux, ein Tablet, eine echte Tastatur oder Maus, ein echtes iPhone. Einzelheiten stehen in [docs/TESTED.md](docs/TESTED.md) (Englisch).

## Installieren

**Android 9 oder neuer**, 64 Bit: Lade `TailDesk-0.4.1.apk` aus den Releases dieses Projekts und öffne die Datei auf dem Telefon. Android fragt, ob du die Installation erlaubst. Die App ist in keinem Store und aktualisiert sich nicht selbst. Nach 0.3.2 hat jedes Release zwei Dateien: `TailDesk-<Version>.apk` ist die für Telefone und Tablets, `TailDesk-<Version>-x86_64.apk` nur für Emulatoren und Chromebooks mit Intel- oder AMD-Prozessor. So prüfst du, ob die Datei echt ist:

```sh
apksigner verify --print-certs TailDesk-0.4.1.apk
# SHA-256 digest: 3f3bdac2471019fb8cf19ffe87b9f0ae409ba05d69f94382d0f4ced4883a571c
```

`apksigner` gehört zum Android SDK: `build-tools/<Version>/apksigner` in dessen Ordner.

**iPhone und iPad (iOS 15 oder neuer):** Es gibt keine fertige App. Du brauchst einen Mac mit Xcode, um sie [zu bauen](ios/README.md) (Englisch).

## Verbinden

1. Richte TailRemote auf dem Computer ein. Erlaube ihm auf einem Mac *Bildschirmaufnahme* und *Bedienungshilfen*.
2. Gib in TailDesk die Adresse ein, die TailRemote anzeigt:
   - `https://…` geht über Tailscale. Tailscale muss eingeschaltet sein; ein Token gibt es nicht.
   - `http://192.168.…:Port` ist der direkte Weg (Direct-Modus). Gib zusätzlich das Token ein, das TailRemote anzeigt.
3. Tippe auf *Verbinden*. Der Computer steht danach unter *Meine Geräte*. Langes Drücken entfernt ihn.

Im *Demomodus* kannst du dich ohne Computer umsehen.

## Berechtigungen und Datenschutz

- **Niemand sieht zu.** Kein Konto, keine Werbung, keine Statistik, keine Absturzberichte. Wir erhalten nichts.
- **Android-Berechtigungen:** Internet; Netzwerkstatus lesen, um die Adresse von Tailscale und WLAN zu finden; Benachrichtigungen, ein Dienst im Vordergrund und den Prozessor wach halten, damit eine Dateiübertragung fertig wird, wenn du die App verlässt; Speicher, nur auf Android 9, um empfangene Dateien zu sichern; ab Android 16.1 die Win- oder ⌘-Taste einer echten Tastatur empfangen. **iOS** fragt beim direkten Verbinden nach dem lokalen Netzwerk.
- **Auf deinem Gerät** speichert die App Namen und Adressen deiner Computer, die Adressen ihrer Netzwerkkarten zum Wecken und deine Einstellungen. Tokens, die Tailscale-Zugangsdaten und eine zufällige Gerätenummer sind mit einem Schlüssel aus dem Android Keystore verschlüsselt oder liegen im iOS-Schlüsselbund. Android nimmt nichts davon in Backups auf.
- **Beim Öffnen** fragt die App jeden Computer in der Liste, ob er online ist, ohne das Token zu senden. Ist Tailscale aus und braucht ein Computer in der Liste es, bittet die Android-App die Tailscale-App, sich zu verbinden.
- **`http` ist nicht verschlüsselt.** Das Token wird offen übertragen, ebenso Dateien und der Austausch, der das verschlüsselte Bild vorbereitet. Nutze es nur in einem Netz, dem du vertraust, oder mit einer Tailscale-Adresse. Die Android-App lehnt `http` außer bei privaten und Tailscale-Adressen ab.
- **„Aus Tailscale importieren“ ist freiwillig.** Es fragt `api.tailscale.com` mit Zugangsdaten, die du selbst anlegst, nach deinen Geräten, und zwar nur, wenn du darauf tippst.
- **Die Zwischenablage** des Telefons wird nur gelesen, wenn du auf *Einfügen* oder *Zwischenablage als Tastenanschläge senden* tippst. Text, den du am Computer kopiert hast, kommt nur mit *Aufs Telefon kopieren* auf das Telefon.
- **Dateien** gehen nur an einen Computer, wenn du sie in der App auswählst oder an TailDesk teilst. Am Computer kopierte Dateien werden angeboten und kommen erst mit *Auf dem Telefon speichern* aufs Telefon, in den Ordner *Download/TailDesk*.
- **Andere Computer:** Nach einer Verbindung über `https` fragt die Android-App diesen Computer nach den übrigen TailRemote-Computern in deinem Tailscale-Netz. Sie zeigt, wie viele es sind; du wählst aus, welche in die Liste kommen.

## Einen Fehler melden

Eröffne hier ein Issue und fülle das Formular aus. Veröffentliche nie ein Token und entferne Adressen und Namen aus Bildschirmfotos. Sicherheitsprobleme: [SECURITY.md](SECURITY.md) (Englisch). Mithelfen: [CONTRIBUTING.md](CONTRIBUTING.md) (Englisch).

## Bauen

`scripts/test.sh` führt die Tests aus, `scripts/build-android.sh` erzeugt eine APK. [docs/BUILDING.md](docs/BUILDING.md) (Englisch) beginnt bei einem leeren Computer. Was sich geändert hat: [CHANGELOG.md](CHANGELOG.md) (Englisch).

## Lizenz

[AGPL-3.0-only](LICENSE). Woher das Protokoll kommt und welche Lizenzen die enthaltenen Teile haben: [NOTICE.md](NOTICE.md) (Englisch).

Die Übersetzungen der App und dieser Seite sind maschinell erstellt. Korrekturen sind willkommen.
