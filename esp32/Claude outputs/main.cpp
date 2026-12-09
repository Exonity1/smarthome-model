// Smart-Home-Modell – Schritt 1: LED-Streifen testen
// WS2812B, 60 LEDs, Daten an GPIO 13
//
// Ablauf: 3x Rot/Gruen/Blau nacheinander (Farbreihenfolge pruefen),
// danach ein laufender Regenbogen.

#include <Arduino.h>
#include <FastLED.h>

#define LED_PIN     13      // Datenleitung (ueber 220-330 Ohm Widerstand)
#define NUM_LEDS    60
#define BRIGHTNESS  60      // 0-255, fuer den Test bewusst niedrig
#define MAX_MA      1500    // Strombegrenzung in mA

CRGB leds[NUM_LEDS];

void fillAndShow(const CRGB &color, const char *name) {
  Serial.printf("Farbe: %s\n", name);
  fill_solid(leds, NUM_LEDS, color);
  FastLED.show();
  delay(1000);
}

void setup() {
  Serial.begin(115200);
  delay(500);
  Serial.println("\nLED-Test startet...");

  FastLED.addLeds<WS2812B, LED_PIN, GRB>(leds, NUM_LEDS);
  FastLED.setBrightness(BRIGHTNESS);
  FastLED.setMaxPowerInVoltsAndMilliamps(5, MAX_MA);
  FastLED.clear(true);

  // Farbtest: Zeigt der Streifen bei "Rot" gruen an,
  // oben GRB durch RGB ersetzen.
  for (int i = 0; i < 3; i++) {
    fillAndShow(CRGB::Red,   "Rot");
    fillAndShow(CRGB::Green, "Gruen");
    fillAndShow(CRGB::Blue,  "Blau");
  }

  Serial.println("Farbtest fertig, starte Regenbogen.");
}

void loop() {
  static uint8_t hue = 0;
  fill_rainbow(leds, NUM_LEDS, hue, 255 / NUM_LEDS);
  FastLED.show();
  hue++;
  delay(20);
}
