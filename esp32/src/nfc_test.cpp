// Smart-Home-Modell - Schritt 3: NFC-Leser PN532 testen (I2C)
//
// Anschluss:  PN532 VCC -> 3V3   GND -> GND   SDA -> GPIO 21   SCL -> GPIO 22
// DIP-Schalter auf dem PN532 auf I2C stellen (meist: 1 = ON, 2 = OFF).
//
// Karte oder Schluesselanhaenger an den Leser halten -> die UID erscheint
// im Serial Monitor. Die UIDs notieren, sie werden spaeter die
// "erlaubten Schluessel" fuer die Haustuer.

#include <Arduino.h>
#include <Wire.h>
#include <Adafruit_PN532.h>

#define SDA_PIN 21
#define SCL_PIN 22

// IRQ und RESET sind nicht angeschlossen (-1). Der Leser wird dann
// komplett ueber I2C abgefragt.
Adafruit_PN532 nfc(-1, -1, &Wire);

uint8_t letzteUid[7];
uint8_t letzteLaenge = 0;
unsigned long letzteZeit = 0;

void druckeUid(const uint8_t *uid, uint8_t laenge) {
  Serial.print("Karte erkannt, UID: ");
  for (uint8_t i = 0; i < laenge; i++) {
    Serial.printf("%02X ", uid[i]);
  }
  Serial.printf("(%d Bytes)\n", laenge);

  // Zum Kopieren in den spaeteren Code
  Serial.print("  Fuer den Code:  {");
  for (uint8_t i = 0; i < laenge; i++) {
    Serial.printf("0x%02X%s", uid[i], i < laenge - 1 ? ", " : "");
  }
  Serial.println("}");
}

void setup() {
  Serial.begin(115200);
  delay(500);
  Serial.println("\nNFC-Test startet...");

  Wire.begin(SDA_PIN, SCL_PIN);
  nfc.begin();

  uint32_t version = nfc.getFirmwareVersion();
  if (!version) {
    Serial.println("FEHLER: PN532 nicht gefunden!");
    Serial.println("  - DIP-Schalter auf I2C?");
    Serial.println("  - SDA an GPIO 21, SCL an GPIO 22?");
    Serial.println("  - VCC an 3V3, GND an GND?");
    Serial.println("Danach EN-Taste druecken.");
    while (true) delay(1000);
  }

  Serial.printf("PN532 gefunden, Chip PN5%02X, Firmware %d.%d\n",
                (version >> 24) & 0xFF, (version >> 16) & 0xFF,
                (version >> 8) & 0xFF);

  nfc.SAMConfig();  // Leser fuer Karten-Erkennung konfigurieren
  Serial.println("Bereit. Karte an den Leser halten...\n");
}

void loop() {
  uint8_t uid[7];
  uint8_t laenge = 0;

  // Wartet max. 200 ms auf eine Karte, damit loop() nicht blockiert
  bool gefunden = nfc.readPassiveTargetID(PN532_MIFARE_ISO14443A, uid, &laenge, 200);

  if (gefunden) {
    // Dieselbe Karte nicht im Dauertakt melden (erst nach 2 s erneut)
    bool gleicheKarte = (laenge == letzteLaenge) && memcmp(uid, letzteUid, laenge) == 0;
    if (!gleicheKarte || millis() - letzteZeit > 2000) {
      druckeUid(uid, laenge);
    }
    memcpy(letzteUid, uid, laenge);
    letzteLaenge = laenge;
    letzteZeit = millis();
  }
}
