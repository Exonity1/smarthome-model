# Bluetooth-Protokoll App ↔ ESP32

Verbindung: **Bluetooth LE**, Gerätename **`SmartHome`**, Nordic UART Service.

| Zweck | UUID |
|---|---|
| Service | `6E400001-B5A3-F393-E0A9-E50E24DCCA9E` |
| RX – App schreibt Befehle | `6E400002-B5A3-F393-E0A9-E50E24DCCA9E` |
| TX – ESP32 sendet Meldungen (Notify) | `6E400003-B5A3-F393-E0A9-E50E24DCCA9E` |

Alle Nachrichten sind Text. **Jede Nachricht endet mit `\n`.** Groß-/Kleinschreibung
und Leerzeichen in Befehlen sind egal. Dieselben Befehle funktionieren auch im
Serial Monitor (115200 Baud).

## Befehle (App → ESP32)

| Befehl | Wirkung |
|---|---|
| `STATUS` | ESP32 sendet seinen kompletten Zustand |
| `LED:ON` / `LED:OFF` | Licht an (letzte Farbe) / aus |
| `LED:RAINBOW` | Regenbogen-Effekt |
| `LED:255,120,0` | feste Farbe R,G,B (0–255) |
| `LED:BRIGHT:150` | Helligkeit 0–255 |
| `SERVO:1:AUF` / `SERVO:1:ZU` | Servo 1 auf Auf- / Zu-Position |
| `SERVO:2:45` | Servo 2 auf 45° |
| `CLIMA:HEAT:30` | Heizen mit 30 % (max. 60 %) |
| `CLIMA:COOL:30` | Kühlen mit 30 % |
| `CLIMA:OFF` | Peltier aus |
| `PING` | Antwort `PONG` |

## Meldungen (ESP32 → App)

| Meldung | Bedeutung |
|---|---|
| `HELLO:SmartHome` | Beginn einer Statusmeldung |
| `LED:<OFF\|ON\|RAINBOW>:<r>,<g>,<b>:<helligkeit>` | Licht-Zustand |
| `SERVO:<nr>:<winkel>:<zu>:<auf>:<name>` | Servo-Zustand, z. B. `SERVO:1:90:0:90:Haustuer` |
| `CLIMA:<OFF\|HEAT\|COOL>:<leistung>:<max>` | Klima-Zustand |
| `TEMP:<grad>` / `TEMP:ERR` | Temperatur am Kühlkörper (alle 2 s) |
| `NFC:READY` / `NFC:MISSING` | NFC-Leser gefunden / fehlt |
| `NFC:OK:<uid>` / `NFC:DENIED:<uid>` | Karte erlaubt / abgelehnt |
| `DOOR:OPEN` / `DOOR:CLOSED` | Haustür durch NFC geöffnet / automatisch geschlossen |
| `ERR:OVERHEAT` | Notabschaltung Peltier (> 45 °C) |
| `ERR:SENSOR` | Temperatursensor liefert keine gültigen Werte |
| `ERR:UNKNOWN:<befehl>` / `ERR:FORMAT:<befehl>` | Befehl nicht verstanden |

Nach jedem Befehl meldet der ESP32 den neuen Zustand des betroffenen Bauteils
(z. B. auf `LED:RAINBOW` folgt `LED:RAINBOW:255,180,100:120`).
