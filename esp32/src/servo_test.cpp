// Smart-Home-Modell - Schritt 2: Servos einzeln testen
//
// Bedienung im Serial Monitor (115200 Baud), Eingabe + Enter:
//   1 90      -> Servo 1 auf 90 Grad
//   2 0       -> Servo 2 auf 0 Grad
//   sweep 3   -> Servo 3 langsam von 0 bis 180 und zurueck
//   aus 1     -> Servo 1 loslassen (kein Haltestrom mehr)
//   hilfe     -> diese Liste
//
// Immer nur EINEN Servo anschliessen, solange der ESP32 nur ueber USB laeuft.

#include <Arduino.h>
#include <ESP32Servo.h>

const int NUM_SERVOS = 4;
const int SERVO_PINS[NUM_SERVOS] = {25, 26, 27, 14};

// Pulsbreiten fuer Micro-Servos (SG90-Klasse). Faehrt ein Servo bei 0 oder
// 180 Grad hart an den Anschlag und brummt, MIN auf 600 bzw. MAX auf 2300 aendern.
const int PULSE_MIN = 500;
const int PULSE_MAX = 2400;

Servo servos[NUM_SERVOS];
int position[NUM_SERVOS] = {90, 90, 90, 90};

void hilfe() {
  Serial.println();
  Serial.println("=== Servo-Test ===");
  for (int i = 0; i < NUM_SERVOS; i++) {
    Serial.printf("  Servo %d -> GPIO %d\n", i + 1, SERVO_PINS[i]);
  }
  Serial.println("Befehle:  <nr> <grad>  |  sweep <nr>  |  aus <nr>  |  hilfe");
  Serial.println("Beispiel: 1 90");
  Serial.println();
}

bool gueltigeNummer(int nr) {
  if (nr < 1 || nr > NUM_SERVOS) {
    Serial.printf("Servo-Nummer muss 1 bis %d sein.\n", NUM_SERVOS);
    return false;
  }
  return true;
}

void anschliessen(int i) {
  if (!servos[i].attached()) {
    servos[i].setPeriodHertz(50);
    servos[i].attach(SERVO_PINS[i], PULSE_MIN, PULSE_MAX);
  }
}

void fahre(int i, int grad) {
  grad = constrain(grad, 0, 180);
  anschliessen(i);
  servos[i].write(grad);
  position[i] = grad;
  Serial.printf("Servo %d -> %d Grad\n", i + 1, grad);
}

void sweep(int i) {
  Serial.printf("Servo %d: Sweep 0 -> 180 -> 90\n", i + 1);
  anschliessen(i);
  for (int g = position[i]; g >= 0; g--)   { servos[i].write(g); delay(10); }
  for (int g = 0; g <= 180; g++)           { servos[i].write(g); delay(15); }
  for (int g = 180; g >= 90; g--)          { servos[i].write(g); delay(15); }
  position[i] = 90;
  Serial.println("Sweep fertig.");
}

void setup() {
  Serial.begin(115200);
  delay(500);
  // Timer fuer die PWM-Erzeugung reservieren
  ESP32PWM::allocateTimer(0);
  ESP32PWM::allocateTimer(1);
  hilfe();
}

void loop() {
  if (!Serial.available()) return;

  String zeile = Serial.readStringUntil('\n');
  zeile.trim();
  zeile.toLowerCase();
  if (zeile.length() == 0) return;

  if (zeile == "hilfe" || zeile == "help") {
    hilfe();
  } else if (zeile.startsWith("sweep")) {
    int nr = zeile.substring(5).toInt();
    if (gueltigeNummer(nr)) sweep(nr - 1);
  } else if (zeile.startsWith("aus")) {
    int nr = zeile.substring(3).toInt();
    if (gueltigeNummer(nr)) {
      servos[nr - 1].detach();
      Serial.printf("Servo %d losgelassen.\n", nr);
    }
  } else {
    int leer = zeile.indexOf(' ');
    if (leer < 0) {
      Serial.println("Unbekannter Befehl. 'hilfe' eingeben.");
      return;
    }
    int nr = zeile.substring(0, leer).toInt();
    int grad = zeile.substring(leer + 1).toInt();
    if (gueltigeNummer(nr)) fahre(nr - 1, grad);
  }
}
