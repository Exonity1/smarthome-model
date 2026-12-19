// =====================================================================
//  SmartHome-Modell - ESP32-Firmware
//
//  Hardware (siehe README.md im Hauptordner):
//    LED-Streifen Teil 1        -> GPIO 13 (ueber 220 Ohm)
//    LED-Streifen Teil 2        -> GPIO 14 (ueber 220 Ohm)
//    Servo 1 Haustuer           -> GPIO 25
//    Servo 2 Fenster 1          -> GPIO 26
//    Servo 3 Fenster 2          -> GPIO 27
//    PN532 NFC (I2C)            -> SDA 21, SCL 22, VCC 3V3
//    TMP36 (am Kuehlkoerper)    -> GPIO 34, VCC 3V3
//    DRV8833 Kanal A (Peltier)  -> AIN1 32, AIN2 33, EEP an 3V3
//    Luefter                    -> dauerhaft ueber Step-Up am Netzteil
//
//  Die App sendet Befehle per Bluetooth LE (Nordic UART Service), der
//  ESP32 fuehrt sie aus und meldet seinen Zustand zurueck. Ausnahmen:
//  NFC entscheidet selbst ueber die Haustuer, und das Peltier schaltet
//  bei Ueberhitzung oder Sensorfehler selbst ab.
//  Das vollstaendige Protokoll steht in PROTOKOLL.md.
// =====================================================================

#include <Arduino.h>
#include <FastLED.h>
#include <ESP32Servo.h>
#include <Wire.h>
#include <Adafruit_PN532.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>

// =====================================================================
//  EINSTELLUNGEN - hier anpassen
// =====================================================================

// ---- Servos: Name, Pin, Winkel fuer ZU und AUF ----
const int NUM_SERVOS = 3;
const char *SERVO_NAME[NUM_SERVOS] = {"Haustuer", "Fenster 1", "Fenster 2"};
const int   SERVO_PIN[NUM_SERVOS]  = {25, 26, 27};
const int   SERVO_ZU[NUM_SERVOS]   = {180, 0, 7};  // Haustuer andersherum, Fenster 2 nicht ganz auf 0 (brummt sonst)
const int   SERVO_AUF[NUM_SERVOS]  = {85, 90, 90};
const int   SERVO_MS_PRO_GRAD      = 8;     // groesser = langsamer

// ---- LED-Streifen (zwei Teilstuecke an zwei Pins) ----
// Anzahl LEDs pro Stueck eintragen. Ein Stueck nicht benutzt? -> 0
const int LED_PIN_1    = 13;
const int LED_ANZAHL_1 = 24;
const int LED_PIN_2    = 14;
const int LED_ANZAHL_2 = 34;
const int NUM_LEDS = LED_ANZAHL_1 + LED_ANZAHL_2;
const int LED_MAX_MA = 1500;                 // Strombegrenzung

// ---- NFC: erlaubte Schluessel (UID) ----
struct Uid { uint8_t laenge; uint8_t b[7]; };
const Uid NFC_ERLAUBT[] = {
  {4, {0x0B, 0x82, 0xFB, 0x53}},
  {4, {0x4D, 0x21, 0x8A, 0x8E}},
};
const unsigned long TUER_OFFEN_MS = 5000;    // Haustuer schliesst nach 5 s

// ---- Klima (Peltier) ----
const int   PIN_IN1 = 32;
const int   PIN_IN2 = 33;
const int   PIN_TEMP = 34;
const float MAX_TEMP = 45.0;                 // Notabschaltung in Grad C
const int   MAX_LEISTUNG = 60;               // Prozent
const bool  RICHTUNG_TAUSCHEN = false;       // HEAT macht innen kalt? -> true

// ---- Bluetooth ----
#define BLE_NAME     "SmartHome"
#define NUS_SERVICE  "6E400001-B5A3-F393-E0A9-E50E24DCCA9E"
#define NUS_RX       "6E400002-B5A3-F393-E0A9-E50E24DCCA9E"  // App -> ESP32
#define NUS_TX       "6E400003-B5A3-F393-E0A9-E50E24DCCA9E"  // ESP32 -> App

// =====================================================================
//  Nachrichten an App und Serial Monitor
// =====================================================================
BLECharacteristic *txChar = nullptr;
volatile bool bleVerbunden = false;
QueueHandle_t befehlQueue;
const int BEFEHL_MAX = 64;

void sende(const String &msg) {
  Serial.println("-> " + msg);
  if (bleVerbunden && txChar) {
    String zeile = msg + "\n";              // jede Meldung endet mit \n
    txChar->setValue((uint8_t *)zeile.c_str(), zeile.length());
    txChar->notify();
    delay(5);                               // kurze Pause zwischen Meldungen
  }
}

// =====================================================================
//  LED-Streifen
// =====================================================================
CRGB leds[NUM_LEDS];
enum LedModus { LED_AUS, LED_FARBE, LED_REGENBOGEN };
LedModus ledModus = LED_AUS;
CRGB ledFarbe = CRGB(255, 180, 100);
uint8_t ledHelligkeit = 120;
unsigned long ledBlinkBis = 0;
CRGB ledBlinkFarbe;

void ledMelden() {
  const char *m = ledModus == LED_AUS ? "OFF" : (ledModus == LED_FARBE ? "ON" : "RAINBOW");
  sende(String("LED:") + m + ":" + ledFarbe.r + "," + ledFarbe.g + "," + ledFarbe.b +
        ":" + ledHelligkeit);
}

void ledSetup() {
  // Beide Stuecke teilen sich einen Speicher: Stueck 1 = leds[0..],
  // Stueck 2 = dahinter. Die App merkt davon nichts.
  if (LED_ANZAHL_1 > 0) FastLED.addLeds<WS2812B, LED_PIN_1, GRB>(leds, 0, LED_ANZAHL_1);
  if (LED_ANZAHL_2 > 0) FastLED.addLeds<WS2812B, LED_PIN_2, GRB>(leds, LED_ANZAHL_1, LED_ANZAHL_2);
  FastLED.setMaxPowerInVoltsAndMilliamps(5, LED_MAX_MA);
  FastLED.setBrightness(ledHelligkeit);
  FastLED.clear(true);
}

void ledBlink(CRGB farbe, unsigned long ms) {
  ledBlinkFarbe = farbe;
  ledBlinkBis = millis() + ms;
}

void ledUpdate() {
  static unsigned long letzte = 0;
  static uint8_t hue = 0;
  if (millis() - letzte < 20) return;
  letzte = millis();

  if ((long)(ledBlinkBis - millis()) > 0) {
    fill_solid(leds, NUM_LEDS, ledBlinkFarbe);
  } else {
    switch (ledModus) {
      case LED_AUS:        fill_solid(leds, NUM_LEDS, CRGB::Black); break;
      case LED_FARBE:      fill_solid(leds, NUM_LEDS, ledFarbe); break;
      case LED_REGENBOGEN: fill_rainbow(leds, NUM_LEDS, hue++, 4); break;
    }
  }
  FastLED.setBrightness(ledHelligkeit);
  FastLED.show();
}

// =====================================================================
//  Servos (fahren sanft, auch gleichzeitig)
// =====================================================================
Servo servos[NUM_SERVOS];
int servoIst[NUM_SERVOS];
int servoSoll[NUM_SERVOS];

void servoMelden(int i) {
  sende("SERVO:" + String(i + 1) + ":" + servoSoll[i] + ":" + SERVO_ZU[i] + ":" +
        SERVO_AUF[i] + ":" + SERVO_NAME[i]);
}

void servoSetup() {
  for (int i = 0; i < NUM_SERVOS; i++) {
    servos[i].setPeriodHertz(50);
    servos[i].attach(SERVO_PIN[i], 500, 2400);
    servoIst[i] = servoSoll[i] = SERVO_ZU[i];
    servos[i].write(servoIst[i]);
  }
}

void servoFahre(int i, int grad) {
  servoSoll[i] = constrain(grad, 0, 180);
  servoMelden(i);
}

void servoUpdate() {
  static unsigned long letzte = 0;
  if (millis() - letzte < (unsigned long)SERVO_MS_PRO_GRAD) return;
  letzte = millis();
  for (int i = 0; i < NUM_SERVOS; i++) {
    if (servoIst[i] < servoSoll[i])      servoIst[i]++;
    else if (servoIst[i] > servoSoll[i]) servoIst[i]--;
    else continue;
    servos[i].write(servoIst[i]);
  }
}

// =====================================================================
//  Klima: Peltier ueber DRV8833 Kanal A + ein TMP36
// =====================================================================
ESP32PWM pwmA, pwmB;
enum KlimaModus { KLIMA_AUS, KLIMA_HEIZEN, KLIMA_KUEHLEN };
KlimaModus klimaModus = KLIMA_AUS;
int klimaLeistung = 0;
float temperatur = NAN;

bool tempPlausibelRoh(float t) { return !isnan(t) && t > -20.0 && t < 100.0; }
bool tempPlausibel(float t) { return tempPlausibelRoh(t); }

// Der ESP32-ADC faengt Stoerungen vom Peltier (PWM), den Servos und Bluetooth
// ein. Darum: viele Einzelmessungen, sortieren, Ausreisser oben und unten
// verwerfen, Mitte mitteln (getrimmter Mittelwert).
float leseTempRoh() {
  const int N = 41;
  uint16_t mv[N];
  for (int i = 0; i < N; i++) {
    mv[i] = analogReadMilliVolts(PIN_TEMP);
    delayMicroseconds(150);
  }
  // einfaches Sortieren (N ist klein)
  for (int i = 1; i < N; i++) {
    uint16_t x = mv[i];
    int j = i - 1;
    while (j >= 0 && mv[j] > x) { mv[j + 1] = mv[j]; j--; }
    mv[j + 1] = x;
  }
  long summe = 0;
  for (int i = 10; i < N - 10; i++) summe += mv[i];   // mittlere 21 Werte
  float mittel = summe / (float)(N - 20);
  return (mittel - 500.0) / 10.0;          // TMP36: 500 mV bei 0 Grad, 10 mV/Grad
}

// Zusaetzlich glaetten und einzelne Spruenge ignorieren
float leseTemp() {
  static float glatt = NAN;
  static int sprungZaehler = 0;
  float t = leseTempRoh();
  if (!tempPlausibelRoh(t)) return t;
  if (isnan(glatt)) { glatt = t; return glatt; }

  // Spruenge > 3 Grad innerhalb 1 s sind physikalisch unmoeglich -> verwerfen,
  // ausser sie bleiben 3 Messungen lang bestehen (dann ist es echt)
  if (fabs(t - glatt) > 3.0) {
    if (++sprungZaehler < 3) return glatt;
  }
  sprungZaehler = 0;
  glatt = glatt * 0.7 + t * 0.3;           // gleitender Mittelwert
  return glatt;
}


void klimaMelden() {
  const char *m = klimaModus == KLIMA_AUS ? "OFF" : (klimaModus == KLIMA_HEIZEN ? "HEAT" : "COOL");
  sende(String("CLIMA:") + m + ":" + klimaLeistung + ":" + MAX_LEISTUNG);
}

void tempMelden() {
  if (tempPlausibel(temperatur)) sende("TEMP:" + String(temperatur, 1));
  else                           sende("TEMP:ERR");
}

void klimaAusgaenge() {
  int duty = map(klimaLeistung, 0, 100, 0, 255);
  bool vor = (klimaModus == KLIMA_HEIZEN);
  if (RICHTUNG_TAUSCHEN) vor = !vor;
  if (klimaModus == KLIMA_AUS) { pwmA.write(0); pwmB.write(0); }
  else if (vor)                { pwmB.write(0); pwmA.write(duty); }
  else                         { pwmA.write(0); pwmB.write(duty); }
}

void klimaAus() {
  klimaModus = KLIMA_AUS;
  klimaLeistung = 0;
  klimaAusgaenge();
  klimaMelden();
}

void klimaEin(KlimaModus neu, int prozent) {
  prozent = constrain(prozent, 0, MAX_LEISTUNG);
  if (prozent == 0) { klimaAus(); return; }
  if (!tempPlausibel(temperatur)) {
    sende("ERR:SENSOR");
    klimaAus();
    return;
  }
  if (klimaModus != KLIMA_AUS && klimaModus != neu) {
    // Vor dem Umpolen kurz ausschalten
    klimaModus = KLIMA_AUS;
    klimaAusgaenge();
    delay(1000);
  }
  klimaModus = neu;
  klimaLeistung = prozent;
  klimaAusgaenge();
  klimaMelden();
}

void klimaSetup() {
  pwmA.attachPin(PIN_IN1, 20000, 8);
  pwmB.attachPin(PIN_IN2, 20000, 8);
  klimaAusgaenge();
  temperatur = leseTemp();
}

void klimaUpdate() {
  static unsigned long letzteMessung = 0, letzteMeldung = 0;
  static int zuHeissZaehler = 0;
  if (millis() - letzteMessung >= 1000) {
    letzteMessung = millis();
    temperatur = leseTemp();
    if (klimaModus != KLIMA_AUS) {
      if (!tempPlausibel(temperatur)) {
        sende("ERR:SENSOR");
        klimaAus();
      } else if (temperatur > MAX_TEMP) {
        if (++zuHeissZaehler >= 3) {        // 3 s am Stueck zu heiss
          zuHeissZaehler = 0;
          sende("ERR:OVERHEAT");
          klimaAus();
        }
      } else {
        zuHeissZaehler = 0;
      }
    }
  }
  if (millis() - letzteMeldung >= 2000) {
    letzteMeldung = millis();
    tempMelden();
  }
}

// =====================================================================
//  NFC (PN532) - oeffnet die Haustuer selbststaendig
// =====================================================================
Adafruit_PN532 nfc(-1, -1, &Wire);
bool nfcBereit = false;
unsigned long tuerZuUm = 0;

bool nfcErlaubt(const uint8_t *uid, uint8_t laenge) {
  for (const Uid &u : NFC_ERLAUBT) {
    if (u.laenge == laenge && memcmp(u.b, uid, laenge) == 0) return true;
  }
  return false;
}

void nfcSetup() {
  Wire.begin(21, 22);
  nfc.begin();
  if (nfc.getFirmwareVersion()) {
    nfc.SAMConfig();
    nfcBereit = true;
    Serial.println("NFC: PN532 bereit");
  } else {
    Serial.println("NFC: PN532 NICHT gefunden (DIP-Schalter / Kabel pruefen)");
  }
}

void tuerOeffnen() {
  servoFahre(0, SERVO_AUF[0]);
  tuerZuUm = millis() + TUER_OFFEN_MS;
  sende("DOOR:OPEN");
}

void nfcUpdate() {
  // automatisch wieder schliessen
  if (tuerZuUm && (long)(millis() - tuerZuUm) >= 0) {
    tuerZuUm = 0;
    servoFahre(0, SERVO_ZU[0]);
    sende("DOOR:CLOSED");
  }
  if (!nfcBereit) return;

  static unsigned long letzteAbfrage = 0, letzteKarteZeit = 0;
  static uint8_t letzteUid[7];
  static uint8_t letzteLaenge = 0;
  if (millis() - letzteAbfrage < 300) return;
  letzteAbfrage = millis();

  uint8_t uid[7];
  uint8_t laenge = 0;
  if (!nfc.readPassiveTargetID(PN532_MIFARE_ISO14443A, uid, &laenge, 50)) return;

  bool gleich = laenge == letzteLaenge && memcmp(uid, letzteUid, laenge) == 0;
  bool neu = !gleich || millis() - letzteKarteZeit > 3000;
  memcpy(letzteUid, uid, laenge);
  letzteLaenge = laenge;
  letzteKarteZeit = millis();
  if (!neu) return;

  String hex;
  for (uint8_t i = 0; i < laenge; i++) {
    char b[3];
    sprintf(b, "%02X", uid[i]);
    hex += b;
  }

  if (nfcErlaubt(uid, laenge)) {
    sende("NFC:OK:" + hex);
    ledBlink(CRGB::Green, 1000);
    tuerOeffnen();
  } else {
    sende("NFC:DENIED:" + hex);
    ledBlink(CRGB::Red, 1000);
  }
}

// =====================================================================
//  Bluetooth LE (Nordic UART Service)
// =====================================================================
class ServerCallbacks : public BLEServerCallbacks {
  void onConnect(BLEServer *server) override { bleVerbunden = true; }
  void onDisconnect(BLEServer *server) override {
    bleVerbunden = false;
    BLEDevice::startAdvertising();
  }
};

class RxCallbacks : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic *c) override {
    // Kann mehrere Befehle enthalten (getrennt durch \n); in Warteschlange legen
    String s = String(c->getValue().c_str());
    int start = 0;
    while (start < (int)s.length()) {
      int ende = s.indexOf('\n', start);
      if (ende < 0) ende = s.length();
      String teil = s.substring(start, ende);
      start = ende + 1;
      if (teil.length() == 0) continue;
      char puffer[BEFEHL_MAX];
      strncpy(puffer, teil.c_str(), BEFEHL_MAX - 1);
      puffer[BEFEHL_MAX - 1] = '\0';
      xQueueSend(befehlQueue, puffer, 0);
    }
  }
};

void bleSetup() {
  befehlQueue = xQueueCreate(16, BEFEHL_MAX);
  BLEDevice::init(BLE_NAME);
  BLEDevice::setMTU(185);
  BLEServer *server = BLEDevice::createServer();
  server->setCallbacks(new ServerCallbacks());

  BLEService *service = server->createService(NUS_SERVICE);
  txChar = service->createCharacteristic(NUS_TX, BLECharacteristic::PROPERTY_NOTIFY);
  txChar->addDescriptor(new BLE2902());
  BLECharacteristic *rxChar = service->createCharacteristic(
      NUS_RX, BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_WRITE_NR);
  rxChar->setCallbacks(new RxCallbacks());
  service->start();

  BLEAdvertising *adv = BLEDevice::getAdvertising();
  adv->addServiceUUID(NUS_SERVICE);
  adv->setScanResponse(true);
  BLEDevice::startAdvertising();
  Serial.println("BLE: sichtbar als \"" BLE_NAME "\"");
}

// =====================================================================
//  Befehle
// =====================================================================
void statusSenden() {
  sende("HELLO:" BLE_NAME);
  ledMelden();
  for (int i = 0; i < NUM_SERVOS; i++) servoMelden(i);
  klimaMelden();
  tempMelden();
  sende(String("NFC:") + (nfcBereit ? "READY" : "MISSING"));
}

void befehl(const String &roh) {
  // nur druckbare Zeichen, ohne Leerzeichen, Grossbuchstaben
  String z;
  for (unsigned int i = 0; i < roh.length(); i++) {
    char c = roh[i];
    if (c > 0x20 && c <= 0x7E) z += (char)toupper(c);
  }
  if (z.length() == 0) return;

  int p = z.indexOf(':');
  String cmd  = p < 0 ? z : z.substring(0, p);
  String rest = p < 0 ? "" : z.substring(p + 1);

  if (cmd == "STATUS") {
    statusSenden();

  } else if (cmd == "LED") {
    if (rest == "OFF")                   ledModus = LED_AUS;
    else if (rest == "ON")               ledModus = LED_FARBE;
    else if (rest == "RAINBOW")          ledModus = LED_REGENBOGEN;
    else if (rest.startsWith("BRIGHT:")) ledHelligkeit = constrain(rest.substring(7).toInt(), 0, 255);
    else {
      int k1 = rest.indexOf(','), k2 = rest.indexOf(',', k1 + 1);
      if (k1 < 0 || k2 < 0) { sende("ERR:FORMAT:" + z); return; }
      ledFarbe = CRGB(constrain(rest.substring(0, k1).toInt(), 0, 255),
                      constrain(rest.substring(k1 + 1, k2).toInt(), 0, 255),
                      constrain(rest.substring(k2 + 1).toInt(), 0, 255));
      ledModus = LED_FARBE;
    }
    ledMelden();

  } else if (cmd == "SERVO") {
    int q = rest.indexOf(':');
    int nr = q < 0 ? 0 : rest.substring(0, q).toInt();
    if (nr < 1 || nr > NUM_SERVOS) { sende("ERR:FORMAT:" + z); return; }
    String w = rest.substring(q + 1);
    int grad;
    if (w == "AUF" || w == "OPEN")      grad = SERVO_AUF[nr - 1];
    else if (w == "ZU" || w == "CLOSE") grad = SERVO_ZU[nr - 1];
    else                                grad = w.toInt();
    if (nr == 1) tuerZuUm = 0;         // manuelle Steuerung beendet Auto-Schliessen
    servoFahre(nr - 1, grad);

  } else if (cmd == "CLIMA") {
    if (rest == "OFF")                 klimaAus();
    else if (rest.startsWith("HEAT:")) klimaEin(KLIMA_HEIZEN, rest.substring(5).toInt());
    else if (rest.startsWith("COOL:")) klimaEin(KLIMA_KUEHLEN, rest.substring(5).toInt());
    else sende("ERR:FORMAT:" + z);

  } else if (cmd == "PING") {
    sende("PONG");

  } else {
    sende("ERR:UNKNOWN:" + z);
  }
}

// =====================================================================
//  Programm
// =====================================================================
void setup() {
  Serial.begin(115200);
  delay(300);
  Serial.println("\n=== SmartHome startet ===");

  ESP32PWM::allocateTimer(0);
  ESP32PWM::allocateTimer(1);
  ESP32PWM::allocateTimer(2);
  ESP32PWM::allocateTimer(3);

  ledSetup();
  servoSetup();
  klimaSetup();
  nfcSetup();
  bleSetup();
  Serial.println("Bereit. Befehle hier oder per App, z.B. LED:255,0,0 oder STATUS");
}

void loop() {
  if (Serial.available()) befehl(Serial.readStringUntil('\n'));

  char puffer[BEFEHL_MAX];
  while (xQueueReceive(befehlQueue, puffer, 0) == pdTRUE) befehl(String(puffer));

  static bool warVerbunden = false;
  if (bleVerbunden != warVerbunden) {
    warVerbunden = bleVerbunden;
    Serial.println(bleVerbunden ? "BLE: App verbunden" : "BLE: App getrennt");
    if (bleVerbunden) { delay(500); statusSenden(); }
  }

  ledUpdate();
  servoUpdate();
  klimaUpdate();
  nfcUpdate();
}
