// VigiDrive vehicle unit - pre-radar firmware for the Monday demo.
// Your current plain ESP32: creates the "VigiDrive" Wi-Fi hotspot,
// receives mode + fog state from the Android app, drives buzzer/LED,
// and accepts a simulated radar target so TTC alerts work before the
// HLK-LD2451 arrives. When the radar lands, replace the simulated
// target values with the LD2451 parser from the bench-test pack.
//
// Wiring (from SRS): buzzer GPIO4, status LED GPIO2 (onboard on many boards).
// Phone must join Wi-Fi "VigiDrive" (password below), then the app talks
// to http://192.168.4.1

#include <WiFi.h>
#include <WebServer.h>

const char* AP_SSID = "VigiDrive";
const char* AP_PASS = "vigidrive123";
const int BUZZER_PIN = 4;
const int LED_PIN = 2;

WebServer server(80);
String mode = "highway";
bool fogActive = false;
double simDistanceM = 0;
double simClosingMs = 0;
unsigned long lastBeep = 0;
bool beepOn = false;

double ttcSeconds() {
  return simClosingMs > 0.1 ? simDistanceM / simClosingMs : -1;
}
String alertLevel() {
  double t = ttcSeconds();
  if (!fogActive || t < 0) return "SAFE";
  if (t < 2) return "CRITICAL";
  if (t < 4) return "WARNING";
  if (t < 7) return "CAUTION";
  return "SAFE";
}

void handleFog() {
  if (server.hasArg("state")) fogActive = server.arg("state") == "on";
  if (server.hasArg("mode")) mode = server.arg("mode");
  digitalWrite(LED_PIN, fogActive ? HIGH : LOW);
  server.send(200, "text/plain", "ok\nmode=" + mode + "\nfog=" + (fogActive ? "on" : "off") + "\n");
}
void handleSim() {
  if (server.hasArg("dist")) simDistanceM = server.arg("dist").toDouble();
  if (server.hasArg("speed")) simClosingMs = server.arg("speed").toDouble();
  server.send(200, "text/plain", "ok\n");
}
void handleStatus() {
  String body = "mode=" + mode + "\n";
  body += String("fog=") + (fogActive ? "on" : "off") + "\n";
  body += "sim_distance_m=" + String(simDistanceM, 1) + "\n";
  body += "sim_closing_ms=" + String(simClosingMs, 1) + "\n";
  body += "ttc_s=" + String(ttcSeconds(), 2) + "\n";
  body += "alert=" + alertLevel() + "\n";
  server.send(200, "text/plain", body);
}

void setup() {
  Serial.begin(115200);
  pinMode(BUZZER_PIN, OUTPUT);
  pinMode(LED_PIN, OUTPUT);
  WiFi.softAP(AP_SSID, AP_PASS);
  Serial.print("VigiDrive unit IP: ");
  Serial.println(WiFi.softAPIP());  // 192.168.4.1
  server.on("/fog", handleFog);
  server.on("/sim", handleSim);
  server.on("/status", handleStatus);
  server.on("/", []() { server.send(200, "text/plain", "VigiDrive unit\n"); });
  server.begin();
}

void loop() {
  server.handleClient();
  // Tiered buzzer: faster as TTC drops. Silent when fog is not active.
  String alert = alertLevel();
  unsigned long interval = 0;
  if (alert == "CAUTION") interval = 800;
  else if (alert == "WARNING") interval = 350;
  else if (alert == "CRITICAL") interval = 120;
  if (interval == 0) {
    digitalWrite(BUZZER_PIN, LOW);
    beepOn = false;
  } else if (millis() - lastBeep >= interval) {
    lastBeep = millis();
    beepOn = !beepOn;
    digitalWrite(BUZZER_PIN, beepOn ? HIGH : LOW);
  }
}
