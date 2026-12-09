// Smart-Home-Modell - Schritt 4: Peltier-Element testen
//
// Aufbau:
//   DRV8833:  AIN1+BIN1 -> GPIO 32   AIN2+BIN2 -> GPIO 33
//             AO1+BO1 -> Peltier rot   AO2+BO2 -> Peltier schwarz
//             VCC/VM -> +5 V Netzteil, GND -> GND, EEP/SLP -> 3V3
//   Luefter:  MOSFET-Modul, Trigger an GPIO 18
//   TMP36:    innen -> GPIO 34, aussen -> GPIO 35 (beide an 3V3 + GND)
//
// Befehle im Serial Monitor (Enter):
//   heiz 30   -> innen heizen mit 30 % Leistung
//   kuehl 30  -> innen kuehlen mit 30 % Leistung
//   aus       -> Peltier aus (Luefter laeuft noch 30 s nach)
//   status    -> Werte sofort anzeigen
//
// SICHERHEIT: Wird ein Kuehlkoerper waermer als MAX_TEMP oder liefert ein
// Sensor unsinnige Werte, schaltet der ESP32 das Peltier sofort ab.

#include <Arduino.h>

// ---------- Pins ----------
const int PIN_IN1     = 32;
const int PIN_IN2     = 33;
const int PIN_LUEFTER = 18;
const int PIN_T_INNEN = 34;
const int PIN_T_AUSSEN = 35;

// ---------- Einstellungen ----------
const float MAX_TEMP       = 45.0;  // Abschaltgrenze in Grad C (PLA/PETG-Wand schonen)
const int   MAX_LEISTUNG   = 60;    // hoechstens 60 % (kleine Kuehlkoerper)
const unsigned long NACHLAUF_MS = 30000;  // Luefter-Nachlauf nach dem Abschalten
const int   PWM_FREQ  = 20000;      // 20 kHz, nicht hoerbar
const int   PWM_BITS  = 8;          // 0..255

// Ist bei "heiz" die INNENseite kalt statt warm, auf true setzen
const bool RICHTUNG_TAUSCHEN = false;

// Test OHNE Temperatursensoren: true setzen.
// Dann gilt stattdessen: max. 30 % Leistung und automatisch AUS nach 60 s.
const bool OHNE_SENSOREN = true;
const int  MAX_LEISTUNG_OHNE_SENSOR = 30;
const unsigned long MAX_LAUFZEIT_OHNE_SENSOR_MS = 60000;

// ---------- Zustand ----------
enum Modus { AUS, HEIZEN, KUEHLEN };
Modus modus = AUS;
int leistung = 0;                   // Prozent
unsigned long ausSeit = 0;
unsigned long einSeit = 0;
unsigned long letzteAusgabe = 0;
float tInnen = 0, tAussen = 0;

// ---------- PWM (funktioniert mit Arduino-ESP32 2.x und 3.x) ----------
void pwmInit(int pin, int kanal) {
#if ESP_ARDUINO_VERSION_MAJOR >= 3
  ledcAttach(pin, PWM_FREQ, PWM_BITS);
#else
  ledcSetup(kanal, PWM_FREQ, PWM_BITS);
  ledcAttachPin(pin, kanal);
#endif
}

void pwmSchreibe(int pin, int kanal, int wert) {
#if ESP_ARDUINO_VERSION_MAJOR >= 3
  ledcWrite(pin, wert);
#else
  ledcWrite(kanal, wert);
#endif
}

// ---------- Temperatur ----------
float leseTemp(int pin) {
  long summe = 0;
  for (int i = 0; i < 20; i++) {
    summe += analogReadMilliVolts(pin);
    delay(1);
  }
  float mv = summe / 20.0;
  return (mv - 500.0) / 10.0;      // TMP36: 500 mV bei 0 Grad, 10 mV pro Grad
}

bool sensorPlausibel(float t) {
  return t > -20.0 && t < 100.0;
}

// ---------- Peltier ansteuern ----------
void setzeAusgaenge() {
  int duty = map(leistung, 0, 100, 0, 255);
  bool vorwaerts = (modus == HEIZEN);
  if (RICHTUNG_TAUSCHEN) vorwaerts = !vorwaerts;

  if (modus == AUS) {
    pwmSchreibe(PIN_IN1, 0, 0);
    pwmSchreibe(PIN_IN2, 1, 0);
  } else if (vorwaerts) {
    pwmSchreibe(PIN_IN2, 1, 0);
    pwmSchreibe(PIN_IN1, 0, duty);
  } else {
    pwmSchreibe(PIN_IN1, 0, 0);
    pwmSchreibe(PIN_IN2, 1, duty);
  }
}

void peltierAus(const char *grund) {
  if (modus != AUS) ausSeit = millis();
  modus = AUS;
  leistung = 0;
  setzeAusgaenge();
  Serial.printf(">> Peltier AUS (%s)\n", grund);
}

void peltierEin(Modus neu, int prozent) {
  prozent = constrain(prozent, 0, OHNE_SENSOREN ? MAX_LEISTUNG_OHNE_SENSOR : MAX_LEISTUNG);
  if (prozent == 0) { peltierAus("0 %"); return; }

  // Beim Richtungswechsel erst kurz pausieren
  if (modus != AUS && modus != neu) {
    peltierAus("Richtungswechsel");
    delay(2000);
  }

  digitalWrite(PIN_LUEFTER, HIGH);  // Luefter IMMER zuerst an
  modus = neu;
  leistung = prozent;
  einSeit = millis();
  setzeAusgaenge();
  Serial.printf(">> %s mit %d %%\n", neu == HEIZEN ? "HEIZEN" : "KUEHLEN", prozent);
}

void zeigeStatus() {
  const char *m = modus == AUS ? "AUS" : (modus == HEIZEN ? "HEIZEN" : "KUEHLEN");
  Serial.printf("Modus: %-7s  Leistung: %3d %%  innen: %5.1f C  aussen: %5.1f C  Luefter: %s\n",
                m, leistung, tInnen, tAussen,
                digitalRead(PIN_LUEFTER) ? "an" : "aus");
}

// ---------- Programm ----------
void setup() {
  Serial.begin(115200);
  delay(500);

  pinMode(PIN_LUEFTER, OUTPUT);
  digitalWrite(PIN_LUEFTER, LOW);
  pwmInit(PIN_IN1, 0);
  pwmInit(PIN_IN2, 1);
  setzeAusgaenge();
  analogSetAttenuation(ADC_11db);   // Messbereich bis ca. 3,1 V

  Serial.println("\n=== Peltier-Test ===");
  Serial.println("Befehle: heiz <%>  |  kuehl <%>  |  aus  |  status");
  if (OHNE_SENSOREN) {
    Serial.printf("TEST OHNE SENSOREN: max. %d %%, automatisch AUS nach %lu s\n\n",
                  MAX_LEISTUNG_OHNE_SENSOR, MAX_LAUFZEIT_OHNE_SENSOR_MS / 1000);
  } else {
    Serial.printf("Max. Leistung %d %%, Abschaltung bei %.0f C\n\n", MAX_LEISTUNG, MAX_TEMP);
  }
}

void loop() {
  // 1) Temperaturen lesen und Sicherheit pruefen
  tInnen  = leseTemp(PIN_T_INNEN);
  tAussen = leseTemp(PIN_T_AUSSEN);

  if (OHNE_SENSOREN) {
    if (modus != AUS && millis() - einSeit > MAX_LAUFZEIT_OHNE_SENSOR_MS) {
      peltierAus("Zeitlimit 60 s (Test ohne Sensoren)");
    }
  } else if (modus != AUS) {
    if (!sensorPlausibel(tInnen) || !sensorPlausibel(tAussen)) {
      peltierAus("SENSORFEHLER - TMP36 pruefen");
    } else if (tInnen > MAX_TEMP || tAussen > MAX_TEMP) {
      peltierAus("UEBERHITZUNG");
    }
  }

  // 2) Luefter-Nachlauf
  if (modus == AUS && digitalRead(PIN_LUEFTER) && millis() - ausSeit > NACHLAUF_MS) {
    digitalWrite(PIN_LUEFTER, LOW);
    Serial.println(">> Luefter aus");
  }

  // 3) Befehle
  if (Serial.available()) {
    String z = Serial.readStringUntil('\n');
    z.trim();
    z.toLowerCase();
    if (z.startsWith("heiz"))       peltierEin(HEIZEN,  z.substring(4).toInt());
    else if (z.startsWith("kuehl")) peltierEin(KUEHLEN, z.substring(5).toInt());
    else if (z == "aus")            peltierAus("Befehl");
    else if (z == "status")         zeigeStatus();
    else if (z.length())            Serial.println("Befehle: heiz <%> | kuehl <%> | aus | status");
  }

  // 4) Alle 2 Sekunden Werte ausgeben
  if (millis() - letzteAusgabe > 2000) {
    letzteAusgabe = millis();
    zeigeStatus();
  }
}
