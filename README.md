# SmartHome-Modell

3D-gedrucktes Hausmodell mit ESP32, gesteuert über eine Android-App per Bluetooth.

```
├── esp32/        ESP32-Firmware (PlatformIO, VS Code)
├── android/      Android-App (Kotlin, Jetpack Compose, Android Studio)
├── blender_3d/   3D-Modelle und Druckdateien
└── PROTOKOLL.md  Bluetooth-Befehle zwischen App und ESP32
```

## Funktionen

- **Licht:** WS2812B-LED-Streifen, Farbe, Helligkeit, Regenbogen
- **Haustür, Fenster 1, Fenster 2:** 3 Servos
- **Haustür per NFC:** erlaubte Karte öffnet die Tür für 5 s
- **Heizen/Kühlen:** Peltier-Element mit Temperaturüberwachung und Notabschaltung
- **App:** Übersicht über alles, Steuerung, Temperaturverlauf, Ereignisliste

## Verkabelung

Strom kommt vom 5-V/5-A-Netzteil. **Alle GND sind miteinander verbunden.**

| Bauteil | Anschluss | ESP32 |
|---|---|---|
| LED-Streifen Teil 1 | DIN (über 220 Ω) | GPIO 13 |
| LED-Streifen Teil 2 | DIN (über 220 Ω) | GPIO 14 |
| | +5 V / GND (1000 µF dazwischen) | Netzteil |
| Servo 1 Haustür | Signal | GPIO 25 |
| Servo 2 Fenster 1 | Signal | GPIO 26 |
| Servo 3 Fenster 2 | Signal | GPIO 27 |
| | +5 V / GND | Netzteil |
| PN532 NFC (DIP: I²C) | SDA / SCL | GPIO 21 / 22 |
| | VCC / GND | 3V3 / GND |
| TMP36 (Kühlkörper innen) | Signal (Mitte) | GPIO 34 |
| | +V / GND | 3V3 / GND |
| DRV8833 | AIN1 / AIN2 | GPIO 32 / 33 |
| | EEP | 3V3 |
| | VCC / GND | Netzteil |
| | AO1 / AO2 | Peltier rot / schwarz |
| Lüfter | über Step-Up 5 → 12 V | Netzteil (läuft dauerhaft) |
| ESP32 | 5V-Pin über Diode 1N5819 (Ring zum ESP32) | Netzteil |

## Firmware (esp32/)

1. Ordner `esp32` in VS Code mit PlatformIO öffnen.
2. Unten Umgebung **`env:smarthome`** wählen, dann **Upload**.
3. Einstellungen (Servo-Winkel, erlaubte NFC-Karten, Temperaturgrenze) stehen
   oben in `esp32/src/smarthome.cpp` im Abschnitt **EINSTELLUNGEN**.

Die anderen Umgebungen (`led_test`, `servo_test`, `nfc_test`, `peltier_test`)
sind Einzeltests der Bauteile.

## App (android/)

1. In Android Studio **File → Open** und den Ordner `android` wählen.
2. Gradle-Sync abwarten (lädt beim ersten Mal Gradle und Bibliotheken).
3. Handy per USB verbinden (Entwickleroptionen + USB-Debugging an), **Run ▶**.

Voraussetzung: Android 12 oder neuer. Die App fragt beim Start nach den
Bluetooth-Berechtigungen und verbindet sich automatisch mit `SmartHome`.

Die App hat unten zwei Seiten:

- **Steuerung**: alles von Hand (Licht, Haustür/Fenster, Klima, Temperaturverlauf, NFC-Log).
- **Assistent**: Texteingabe für die lokale KI (aus `smai/`). Sätze wie „Mach das Licht blau“,
  „Mach die Fenster auf“ oder „Mir ist kalt“ werden offline auf dem Handy in Befehle übersetzt
  und über dieselbe Bluetooth-Verbindung ans Haus geschickt.
  Pro Nachricht wird eine Funktion ausgeführt (Szenen wie „Gute Nacht“ fassen mehrere Aktionen zusammen).

### KI-Modell einrichten

Das Modell ist zu groß für Git und muss einmal heruntergeladen werden:

1. `Qwen2.5-0.5B-Instruct-Q4_K_M.gguf` von
   <https://huggingface.co/bartowski/Qwen2.5-0.5B-Instruct-GGUF> laden (ca. 400 MB).
2. In `model.gguf` umbenennen.
3. Entweder nach `android/app/src/main/assets/model.gguf` legen (wird in die App gepackt),
   oder ohne Neubau aufs Handy schieben:
   `adb push model.gguf /sdcard/Android/data/de.smarthome.app/files/model.gguf`

Beim ersten Build installiert Android Studio NDK und CMake automatisch; der native
Teil (llama.cpp) braucht beim ersten Mal einige Minuten. Ohne Modell startet die App
trotzdem, nur der Assistent zeigt dann „KI-Modell fehlt“.

## App herunterladen

Fertige APK (inkl. KI-Modell): **https://exonity1.github.io/smarthome-model/**

## APK automatisch bauen (GitHub Actions)

Die Action `.github/workflows/android-apk.yml` baut die App in der Cloud,
inklusive llama.cpp und KI-Modell (wird beim Bauen von Hugging Face geladen).

- Läuft automatisch bei jedem Push auf `main`, der etwas in `android/` ändert.
- Von Hand: auf GitHub **Actions → Android APK → Run workflow**.
- Die fertige APK liegt im jeweiligen Lauf unter **Artifacts → SmartHome-APK**
  (als ZIP herunterladen, entpacken, APK aufs Handy kopieren und installieren).
- Bei jedem Build auf `main` wird außerdem das Release `apk-latest` mit der Datei
  `SmartHome.apk` erneuert. Darauf verlinkt die Download-Seite in `docs/` (GitHub Pages).
- Für eine feste Version einen Tag pushen, z. B. `git tag v1.0` und
  `git push origin v1.0`. Dann wird die APK zusätzlich an ein GitHub-Release gehängt.

Hinweis: Die Cloud-APK ist mit einem anderen Debug-Schlüssel signiert als eine
App aus Android Studio. Ist schon eine selbst gebaute Version installiert,
diese vorher deinstallieren.
