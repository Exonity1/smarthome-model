// =====================================================================
//  Smart-Home-Modell - Hauptfirmware
//
//  Der ESP32 fuehrt Befehle aus, die per Bluetooth (BLE, Nordic UART
//  Service) oder ueber den Serial Monitor kommen. Nur NFC entscheidet
//  er selbst (Tuer auf bei erlaubter Karte), und das Peltier schaltet
//  er bei Ueberhitzung selbst ab.
//
//  Befehle (gross/klein egal), Antworten kommen per BLE + Serial:
//    LED:255,120,0      Farbe setzen (R,G,B 0-255)
//    LED:OFF / LED:ON   aus / an (letzte Farbe)
//    LED:RAINBOW        Regenbogen-Effekt
//    LED:BRIGHT:150     Helligkeit 0-255
//    SERVO:1:90         Servo 1 auf 90 Grad
//    SERVO:1:AUF        Servo 1 auf "auf"-Position (ZU = zu)
//    CLIMA:HEAT:30      Heizen mit 30 %
//    CLIMA:COOL:30      Kuehlen mit 30 %
//    CLIMA:OFF          Peltier aus
//    STATUS             aktuellen Zustand senden
//
//  Meldungen vom ESP32:
//    OK:<befehl>  ERR:<grund>  TEMP:<innen>,<aussen>
//    NFC:OK:<uid>  NFC:DENIED:<uid>  DOOR:OPEN / DOOR:CLOSED
// =====================================================================

#include <Arduino.h>

// ---------- Module ein (1) / aus (0) -------------------------------
// Erst einschalten, wenn das Bauteil auch verkabelt ist.
#define USE_LED     1
#define USE_SERVO   1
#define USE_NFC     1
#define USE_KLIMA   0
#define USE_BLE     1

#if USE_LED
#include <FastLED.h>
#endif
#if USE_SERVO || USE_KLIMA
#include <ESP32Servo.h>   // enthaelt auch ESP32PWM fuer das Peltier
#endif
#if USE_NFC
#include <Wire.h>
#include <Adafruit_PN532.h>
#endif
#if USE_BLE
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>
#endif

// =====================================================================
//  Nachrichten senden (Serial + BLE)
// =====================================================================
#if USE_BLE
#define BLE_NAME     "SmartHome"
#define NUS_SERVICE  "6E400001-B5A3-F393-E0A9-E50E24DCCA9E"
#define NUS_RX       "6E400002-B5A3-F393-E0A9-E50E24DCCA9E"  // App -> ESP32
#define NUS_TX       "6E400003-B5A3-F393-E0A9-E50E24DCCA9E"  // ESP32 -> App
BLECharacteristic *txChar = nullptr;
volatile bool bleVerbunden = false;
QueueHandle_t befehlQueue;
const int BEFEHL_MAX = 64;
#endif

void sende(const String &msg) {
  Serial.println("-> " + msg);
#if USE_BLE
  if (bleVerbunden && txChar) {
    txChar->setValue((uint8_t *)msg.c_str(), msg.length());
    txChar->notify();
  }
#endif
}

// =====================================================================
//  LED-Streifen
// =====================================================================
#if USE_LED
const int LED_PIN  = 13;
const int NUM_LEDS = 60;
const int MAX_MA   = 1500;           // Strombegrenzung (Netzteil 5 A)

CRGB leds[NUM_LEDS];
enum LedModus { LED_AUS, LED_FARBE, LED_REGENBOGEN };
LedModus ledModus = LED_AUS;
CRGB ledFarbe = CRGB(255, 180, 100); // warmweiss
uint8_t ledHelligkeit = 120;
unsigned long ledBlinkBis = 0;
CRGB ledBlinkFarbe;

void ledSetup() {
  FastLED.addLeds<WS2812B, LED_PIN, GRB>(leds, NUM_LEDS);
  FastLED.setMaxPowerInVoltsAndMilliamps(5, MAX_MA);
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
  if (millis() - letzte < 20) return;   // ca. 50 Bilder pro Sekunde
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
#endif

// =====================================================================
//  Servos (fahren sanft, alle gleichzeitig moeglich)
// =====================================================================
#if USE_SERVO
const int NUM_SERVOS = 3;
const int SERVO_PINS[NUM_SERVOS]  = {25, 26, 27};
const char *SERVO_NAMEN[NUM_SERVOS] = {"Haustuer", "Fenster", "Garage"};
// Positionen fuer "zu" und "auf" - an euer Modell anpassen!
const int SERVO_ZU[NUM_SERVOS]  = {0, 0, 0};
const int SERVO_AUF[NUM_SERVOS] = {90, 90, 90};
const int SERVO_MS_PRO_GRAD = 8;     // groesser = langsamer

Servo servos[NUM_SERVOS];
int servoIst[NUM_SERVOS];
int servoSoll[NUM_SERVOS];

void servoSetup() {
  for (int i = 0; i < NUM_SERVOS; i++) {
    servos[i].setPeriodHertz(50);
    servos[i].attach(SERVO_PINS[i], 500, 2400);
    servoIst[i] = servoSoll[i] = SERVO_ZU[i];
    servos[i].write(servoIst[i]);
  }
}

void servoFahre(int i, int grad) {
  servoSoll[i] = constrain(grad, 0, 180);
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
#endif

// =====================================================================
//  Klima: Peltier (DRV8833) + Luefter + TMP36
// =====================================================================
#if USE_KLIMA
const int PIN_IN1      = 32;
const int PIN_IN2      = 33;
const int PIN_LUEFTER  = 18;
const int PIN_T_INNEN  = 34;
const int PIN_T_AUSSEN = 35;

const float MAX_TEMP     = 45.0;     // Abschaltgrenze
const int   MAX_LEISTUNG = 60;       // Prozent
const unsigned long NACHLAUF_MS = 30000;
const bool RICHTUNG_TAUSCHEN = false; // bei "HEAT" wird innen kalt? -> true

ESP32PWM pwmA, pwmB;
enum KlimaModus { KLIMA_AUS, KLIMA_HEIZEN, KLIMA_KUEHLEN };
KlimaModus klimaModus = KLIMA_AUS;
int klimaLeistung = 0;
unsigned long klimaAusSeit = 0;
float tInnen = 0, tAussen = 0;

float leseTemp(int pin) {
  long summe = 0;
  for (int i = 0; i < 16; i++) summe += analogReadMilliVolts(pin);
  return (summe / 16.0 - 500.0) / 10.0;   // TMP36
}

bool plausibel(float t) { return t > -20.0 && t < 100.0; }

void klimaAusgaenge() {
  int duty = map(klimaLeistung, 0, 100, 0, 255);
  bool vor = (klimaModus == KLIMA_HEIZEN);
  if (RICHTUNG_TAUSCHEN) vor = !vor;
  if (klimaModus == KLIMA_AUS) { pwmA.write(0); pwmB.write(0); }
  else if (vor)                { pwmB.write(0); pwmA.write(duty); }
  else                         { pwmA.write(0); pwmB.write(duty); }
}

void klimaAus(const char *grund) {
  if (klimaModus != KLIMA_AUS) klimaAusSeit = millis();
  klimaModus = KLIMA_AUS;
  klimaLeistung = 0;
  klimaAusgaenge();
  sende(String("CLIMA:OFF:") + grund);
}

void klimaEin(KlimaModus neu, int prozent) {
  prozent = constrain(prozent, 0, MAX_LEISTUNG);
  if (prozent == 0) { klimaAus("0%"); return; }
  if (klimaModus != KLIMA_AUS && klimaModus != neu) {
    klimaAus("RICHTUNGSWECHSEL");
    delay(1500);                      // kurze Pause vor dem Umpolen
  }
  digitalWrite(PIN_LUEFTER, HIGH);    // Luefter immer zuerst an
  klimaModus = neu;
  klimaLeistung = prozent;
  klimaAusgaenge();
  sende(String("CLIMA:") + (neu == KLIMA_HEIZEN ? "HEAT:" : "COOL:") + prozent);
}

void klimaSetup() {
  pinMode(PIN_LUEFTER, OUTPUT);
  digitalWrite(PIN_LUEFTER, LOW);
  pwmA.attachPin(PIN_IN1, 20000, 8);
  pwmB.attachPin(PIN_IN2, 20000, 8);
  klimaAusgaenge();
  analogSetAttenuation(ADC_11db);
}

void klimaUpdate() {
  static unsigned long letzteMessung = 0, letzteMeldung = 0;
  if (millis() - letzteMessung >= 1000) {
    letzteMessung = millis();
    tInnen = leseTemp(PIN_T_INNEN);
    tAussen = leseTemp(PIN_T_AUSSEN);
    if (klimaModus != KLIMA_AUS) {
      if (!plausibel(tInnen) || !plausibel(tAussen)) {
        klimaAus("SENSOR");
        sende("ERR:SENSOR");
      } else if (tInnen > MAX_TEMP || tAussen > MAX_TEMP) {
        klimaAus("OVERHEAT");
        sende("ERR:OVERHEAT");
      }
    }
  }
  if (millis() - letzteMeldung >= 2000) {
    letzteMeldung = millis();
    sende("TEMP:" + String(tInnen, 1) + "," + String(tAussen, 1));
  }
  if (klimaModus == KLIMA_AUS && digitalRead(PIN_LUEFTER) &&
      millis() - klimaAusSeit > NACHLAUF_MS) {
    digitalWrite(PIN_LUEFTER, LOW);
  }
}
#endif

// =====================================================================
//  NFC (PN532 ueber I2C) - entscheidet selbst ueber die Haustuer
// =====================================================================
#if USE_NFC
const int SDA_PIN = 21;
const int SCL_PIN = 22;
const unsigned long TUER_OFFEN_MS = 5000;   // Tuer schliesst nach 5 s

struct Uid { uint8_t laenge; uint8_t b[7]; };
// Erlaubte Schluessel (aus dem NFC-Test). Der 7-Byte-Tag ist NICHT
// erlaubt -> gut fuer die Demo als "falscher Schluessel".
const Uid ERLAUBT[] = {
  {4, {0x0B, 0x82, 0xFB, 0x53}},
  {4, {0x4D, 0x21, 0x8A, 0x8E}},
};
const int ANZAHL_ERLAUBT = sizeof(ERLAUBT) / sizeof(ERLAUBT[0]);

Adafruit_PN532 nfc(-1, -1, &Wire);
bool nfcBereit = false;
unsigned long tuerZuUm = 0;

bool istErlaubt(const uint8_t *uid, uint8_t laenge) {
  for (int i = 0; i < ANZAHL_ERLAUBT; i++) {
    if (ERLAUBT[i].laenge == laenge && memcmp(ERLAUBT[i].b, uid, laenge) == 0) return true;
  }
  return false;
}

void nfcSetup() {
  Wire.begin(SDA_PIN, SCL_PIN);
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
#if USE_SERVO
  servoFahre(0, SERVO_AUF[0]);
  tuerZuUm = millis() + TUER_OFFEN_MS;
  sende("DOOR:OPEN");
#endif
}

void nfcUpdate() {
#if USE_SERVO
  if (tuerZuUm && (long)(millis() - tuerZuUm) >= 0) {
    servoFahre(0, SERVO_ZU[0]);
    tuerZuUm = 0;
    sende("DOOR:CLOSED");
  }
#endif
  if (!nfcBereit) return;
  static unsigned long letzteAbfrage = 0, letzteKarteZeit = 0;
  static uint8_t letzteUid[7];
  static uint8_t letzteLaenge = 0;
  if (millis() - letzteAbfrage < 300) return;
  letzteAbfrage = millis();

  uint8_t uid[7];
  uint8_t laenge = 0;
  if (!nfc.readPassiveTargetID(PN532_MIFARE_ISO14443A, uid, &laenge, 50)) return;

  // Dieselbe Karte erst nach 3 s erneut auswerten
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

  if (istErlaubt(uid, laenge)) {
    sende("NFC:OK:" + hex);
#if USE_LED
    ledBlink(CRGB::Green, 1000);
#endif
    tuerOeffnen();
  } else {
    sende("NFC:DENIED:" + hex);
#if USE_LED
    ledBlink(CRGB::Red, 1000);
#endif
  }
}
#endif

// =====================================================================
//  Bluetooth (BLE, Nordic UART Service)
// =====================================================================
#if USE_BLE
class ServerCallbacks : public BLEServerCallbacks {
  void onConnect(BLEServer *server) override { bleVerbunden = true; }
  void onDisconnect(BLEServer *server) override {
    bleVerbunden = false;
    BLEDevice::startAdvertising();    // wieder sichtbar werden
  }
};

class RxCallbacks : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic *c) override {
    // Befehl nur in die Warteschlange legen, ausgefuehrt wird in loop()
    String s = String(c->getValue().c_str());
    char puffer[BEFEHL_MAX];
    strncpy(puffer, s.c_str(), BEFEHL_MAX - 1);
    puffer[BEFEHL_MAX - 1] = '\0';
    xQueueSend(befehlQueue, puffer, 0);
  }
};

void bleSetup() {
  befehlQueue = xQueueCreate(10, BEFEHL_MAX);
  BLEDevice::init(BLE_NAME);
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
#endif

// =====================================================================
//  Befehle auswerten
// =====================================================================
void statusSenden() {
#if USE_LED
  const char *m = ledModus == LED_AUS ? "OFF" : (ledModus == LED_FARBE ? "ON" : "RAINBOW");
  sende(String("LED:") + m + ":" + ledFarbe.r + "," + ledFarbe.g + "," + ledFarbe.b +
        ":" + ledHelligkeit);
#endif
#if USE_SERVO
  for (int i = 0; i < NUM_SERVOS; i++) {
    sende("SERVO:" + String(i + 1) + ":" + servoSoll[i]);
  }
#endif
#if USE_KLIMA
  const char *k = klimaModus == KLIMA_AUS ? "OFF" : (klimaModus == KLIMA_HEIZEN ? "HEAT" : "COOL");
  sende(String("CLIMA:") + k + ":" + klimaLeistung);
  sende("TEMP:" + String(tInnen, 1) + "," + String(tAussen, 1));
#endif
}

void befehl(String roh) {
  // Nur druckbare Zeichen uebernehmen (entfernt unsichtbare Stoerzeichen
  // wie \r, \0 oder Bytes aus dem Terminal)
  String zeile;
  int stoerzeichen = 0;
  for (unsigned int i = 0; i < roh.length(); i++) {
    char c = roh[i];
    if (c >= 0x20 && c <= 0x7E) zeile += c;
    else if (c != '\r' && c != '\n') stoerzeichen++;
  }
  if (stoerzeichen) Serial.printf("(%d Stoerzeichen entfernt)\n", stoerzeichen);
  zeile.trim();
  zeile.replace(" ", "");          // Leerzeichen ignorieren
  if (zeile.length() == 0) return;
  String z = zeile;
  z.toUpperCase();

  int p = z.indexOf(':');
  String cmd  = p < 0 ? z : z.substring(0, p);
  String rest = p < 0 ? "" : z.substring(p + 1);

  if (cmd == "LED") {
#if USE_LED
    if (rest == "OFF")          ledModus = LED_AUS;
    else if (rest == "ON")      ledModus = LED_FARBE;
    else if (rest == "RAINBOW") ledModus = LED_REGENBOGEN;
    else if (rest.startsWith("BRIGHT:")) {
      ledHelligkeit = constrain(rest.substring(7).toInt(), 0, 255);
    } else {
      int k1 = rest.indexOf(','), k2 = rest.indexOf(',', k1 + 1);
      if (k1 < 0 || k2 < 0) { sende("ERR:FORMAT:" + zeile); return; }
      ledFarbe = CRGB(constrain(rest.substring(0, k1).toInt(), 0, 255),
                      constrain(rest.substring(k1 + 1, k2).toInt(), 0, 255),
                      constrain(rest.substring(k2 + 1).toInt(), 0, 255));
      ledModus = LED_FARBE;
    }
    sende("OK:" + z);
#else
    sende("ERR:DISABLED:LED");
#endif

  } else if (cmd == "SERVO") {
#if USE_SERVO
    int q = rest.indexOf(':');
    int nr = rest.substring(0, q).toInt();
    if (q < 0 || nr < 1 || nr > NUM_SERVOS) { sende("ERR:FORMAT:" + zeile); return; }
    String w = rest.substring(q + 1);
    int grad;
    if (w == "AUF" || w == "OPEN")       grad = SERVO_AUF[nr - 1];
    else if (w == "ZU" || w == "CLOSE")  grad = SERVO_ZU[nr - 1];
    else                                 grad = w.toInt();
    servoFahre(nr - 1, grad);
    sende("OK:" + z);
#else
    sende("ERR:DISABLED:SERVO");
#endif

  } else if (cmd == "CLIMA") {
#if USE_KLIMA
    if (rest == "OFF")                 klimaAus("BEFEHL");
    else if (rest.startsWith("HEAT:")) klimaEin(KLIMA_HEIZEN, rest.substring(5).toInt());
    else if (rest.startsWith("COOL:")) klimaEin(KLIMA_KUEHLEN, rest.substring(5).toInt());
    else sende("ERR:FORMAT:" + zeile);
#else
    sende("ERR:DISABLED:CLIMA");
#endif

  } else if (cmd == "STATUS") {
    statusSenden();
  } else {
    sende("ERR:UNKNOWN:" + zeile);
  }
}

// =====================================================================
//  Programm
// =====================================================================
void setup() {
  Serial.begin(115200);
  delay(500);
  Serial.println("\n=== SmartHome startet ===");

#if USE_SERVO || USE_KLIMA
  ESP32PWM::allocateTimer(0);
  ESP32PWM::allocateTimer(1);
  ESP32PWM::allocateTimer(2);
  ESP32PWM::allocateTimer(3);
#endif
#if USE_LED
  ledSetup();
#endif
#if USE_SERVO
  servoSetup();
#endif
#if USE_KLIMA
  klimaSetup();
#endif
#if USE_NFC
  nfcSetup();
#endif
#if USE_BLE
  bleSetup();
#endif
  Serial.println("Bereit. Befehle hier oder per App eingeben, z.B. LED:255,0,0");
}

void loop() {
  // Befehle aus dem Serial Monitor
  if (Serial.available()) befehl(Serial.readStringUntil('\n'));

#if USE_BLE
  // Befehle aus der App
  char puffer[BEFEHL_MAX];
  while (xQueueReceive(befehlQueue, puffer, 0) == pdTRUE) befehl(String(puffer));

  static bool warVerbunden = false;
  if (bleVerbunden != warVerbunden) {
    warVerbunden = bleVerbunden;
    Serial.println(bleVerbunden ? "BLE: App verbunden" : "BLE: App getrennt");
    if (bleVerbunden) { delay(300); statusSenden(); }
  }
#endif

#if USE_LED
  ledUpdate();
#endif
#if USE_SERVO
  servoUpdate();
#endif
#if USE_KLIMA
  klimaUpdate();
#endif
#if USE_NFC
  nfcUpdate();
#endif
}
