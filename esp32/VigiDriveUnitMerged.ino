// VigiDrive vehicle unit - MERGED firmware v3 (wireless + real LD2451 radar).
// v3 (22 Dec): Manik's old continuous beep logic restored for ultrasonic:
// interval = map(distance, 5, alertRange, 60, 800) ms, 40 ms pulse,
// every cm closer = faster. alertRange by mode from phone:
// highway 200 / automatic 150 / mountain 100 cm (default highway 200).
// Radar/sim TTC tiers unchanged; ultrasonic continuous beep has priority
// when a close obstacle is inside alertRange. v2 tuning kept:
// 50 ms reads, median-of-3, 0.35/0.65 smoothing, hysteresis latch.
// 50 ms reads, median-of-3 spike rejection, faster 0.35/0.65 smoothing,
// 2 consecutive readings <=200 cm to enter alert, >210 cm to exit
// (hysteresis), <=60 cm critical stays immediate.
// Prepared 22 Dec 2026 so 23 Dec is wiring-only: flash this TODAY, test
// phone hotspot + Simulate + ultrasonic buzzer, then tomorrow just wire
// the LD2451 and its real targets take over from the simulated ones.
// Supersedes vigidrive-esp32-wireless.zip (sim only) and the bench sketch
// in vigidrive-ld2451-esp32-bench-test.md (serial fog toggle, buzzer 25).
//
// Wiring (Manik's actual pins):
//   US-016 analog out -> GPIO34      buzzer -> GPIO4      LED -> GPIO2
//   LD2451 TX -> GPIO16 (Serial2 RX) LD2451 RX -> GPIO17 (Serial2 TX)
//   LD2451 VIN -> 5V supply >=300mA (NOT ESP32 3.3V), GND common with ESP32
//   OT1 unconnected. UART 115200 8N1 factory default.
// Phone joins Wi-Fi "VigiDrive" / vigidrive123, app talks to 192.168.4.1
// (tap Stay connected, disable mobile-data auto-switch).
// Serial Monitor (115200) prints one CSV line per radar frame for the log.

#include <WiFi.h>
#include <WebServer.h>
#include <HardwareSerial.h>

const char* AP_SSID = "VigiDrive";
const char* AP_PASS = "vigidrive123";
const int BUZZER_PIN = 4;
const int LED_PIN = 2;
const int ULTRASONIC_PIN = 34;
const int MAX_ANGLE_DEG = 20;    // in-lane filter
const int MAX_ALERT_M = 50;      // ignore farther targets for alerts

HardwareSerial Radar(2);         // UART2: RX=16, TX=17
WebServer server(80);
String mode = "highway";
bool radarActive = false;        // fog auto OR manual override from app
double simDistanceM = 0;         // simulated target (app Simulate)
double simClosingMs = 0;
float ultrasonicCm = 999;        // latest raw reading
float smoothedCm = 999;          // median + fast-smoothed distance
float ultraHistory[3] = {999, 999, 999};
int ultraHistoryCount = 0;
int ultraNearStreak = 0;         // consecutive median readings <=200 cm
int ultraFarStreak = 0;          // consecutive median readings >210 cm
bool ultraAlertActive = false;   // hysteresis latch for ultrasonic alerts
unsigned long lastBeep = 0;
unsigned long lastUltraRead = 0;
bool beepOn = false;
unsigned long beepOffAt = 0;      // non-blocking 40 ms pulse end

// Real LD2451 state (nearest in-lane target)
int radarDistM = -1;             // -1 = no in-lane target in last frame
int radarAngleDeg = 0;
int radarDir = -1;               // 0 = closing, 1 = moving away
int radarSpeedKmh = 0;
int radarSnr = 0;
int radarCount = 0;
unsigned long lastRadarFrameMs = 0;   // any valid frame (fault detection)
unsigned long lastTargetMs = 0;       // last frame with in-lane target

float readUltrasonicCm() {
  long sum = 0;
  for (int i = 0; i < 16; i++) sum += analogRead(ULTRASONIC_PIN);
  float volts = (sum / 16.0f) * 3.3f / 4095.0f;
  if (volts > 3.2f) return 999;
  return 64.1f * volts + 4.5f;   // Manik's calibration
}

bool radarFault() {
  // Only after the radar has spoken once: silence >3s while active = fault.
  // Before first frame (not wired yet / today) this stays false.
  return radarActive && lastRadarFrameMs > 0 &&
         (millis() - lastRadarFrameMs) > 3000;
}

bool realTargetFresh() {
  return radarDistM >= 0 && (millis() - lastTargetMs) < 1500;
}

int alertRangeCm() {
  // Mode arrives from phone via /fog?mode=... (wire names in app).
  if (mode == "automatic") return 150;
  if (mode == "mountain") return 100;
  return 200;  // highway + default
}

double ttcSeconds() {
  if (realTargetFresh()) {
    if (radarDir != 0) return -1;              // moving away: no TTC
    double closingMs = radarSpeedKmh / 3.6;
    return closingMs > 0.1 ? radarDistM / closingMs : -1;
  }
  return simClosingMs > 0.1 ? simDistanceM / simClosingMs : -1;
}

String alertLevel() {
  if (!radarActive) return "SAFE";
  if (radarFault()) return "RADAR_FAULT";
  if (ultraAlertActive && smoothedCm > 3 && smoothedCm < alertRangeCm()) {
    if (smoothedCm <= 60) return "CRITICAL";   // close obstacle, ultrasonic
    if (smoothedCm <= 120) return "WARNING";
    return "CAUTION";
  }
  if (realTargetFresh()) {
    if (radarDistM < 15) return "CRITICAL";
    if (radarDistM < 30) return "WARNING";
  }
  double t = ttcSeconds();
  if (t >= 0 && t < 2) return "CRITICAL";
  if (t >= 0 && t < 4) return "WARNING";
  if (t >= 0 && t < 7) return "CAUTION";
  if (realTargetFresh()) return "CAUTION";     // in-lane target within 50 m
  return "SAFE";
}

// ---- LD2451 frame parser (Hi-Link protocol V1.03) ----
// F4 F3 F2 F1 | len(2, LE) | count, alarm, 5 bytes/target | F8 F7 F6 F5
// per target: angle=byte-0x80, dist m, dir 0=closing/1=away, speed km/h, snr
void handleFrame(const uint8_t* d, int len) {
  if (len < 2) return;
  int count = d[0];
  int alarm = d[1];
  lastRadarFrameMs = millis();
  radarCount = count;
  radarDistM = -1;
  Serial.printf("%lu,%d,%d", millis(), count, alarm);
  for (int i = 0; i < count; i++) {
    int o = 2 + i * 5;
    if (o + 4 >= len) break;
    int angle = (int)d[o] - 0x80;
    int dist = d[o + 1], dir = d[o + 2], speed = d[o + 3], snr = d[o + 4];
    Serial.printf(",%d,%d,%d,%d,%d", angle, dist, dir, speed, snr);
    if (abs(angle) <= MAX_ANGLE_DEG && dist <= MAX_ALERT_M &&
        (radarDistM < 0 || dist < radarDistM)) {
      radarDistM = dist; radarAngleDeg = angle; radarDir = dir;
      radarSpeedKmh = speed; radarSnr = snr;
    }
  }
  Serial.println();
  if (radarDistM >= 0) lastTargetMs = millis();
}

void pollRadar() {
  static uint8_t buf[64];
  static int idx = 0, expected = -1;
  const uint8_t HDR[4] = {0xF4, 0xF3, 0xF2, 0xF1};
  const uint8_t FTR[4] = {0xF8, 0xF7, 0xF6, 0xF5};
  while (Radar.available()) {
    uint8_t b = Radar.read();
    if (idx < 4) {
      idx = (b == HDR[idx]) ? idx + 1 : (b == HDR[0] ? 1 : 0);
      if (idx == 4) { memcpy(buf, HDR, 4); expected = -1; }
      continue;
    }
    if (idx < (int)sizeof(buf)) buf[idx] = b;
    idx++;
    if (idx == 6) {
      int dataLen = buf[4] | (buf[5] << 8);
      expected = 4 + 2 + dataLen + 4;
      if (dataLen < 2 || expected > (int)sizeof(buf)) { idx = 0; expected = -1; }
    }
    if (expected > 0 && idx >= expected) {
      if (memcmp(buf + expected - 4, FTR, 4) == 0)
        handleFrame(buf + 6, expected - 10);
      idx = 0; expected = -1;
    }
  }
}

// ---- HTTP (same endpoints the app already uses, plus radar fields) ----
void handleFog() {
  if (server.hasArg("state")) radarActive = server.arg("state") == "on";
  if (server.hasArg("mode")) mode = server.arg("mode");
  digitalWrite(LED_PIN, radarActive ? HIGH : LOW);
  if (!radarActive) digitalWrite(BUZZER_PIN, LOW);
  server.send(200, "text/plain", "ok\nmode=" + mode + "\nradar=" +
              (radarActive ? "on" : "off") + "\n");
}
void handleSim() {
  if (server.hasArg("dist")) simDistanceM = server.arg("dist").toDouble();
  if (server.hasArg("speed")) simClosingMs = server.arg("speed").toDouble();
  server.send(200, "text/plain", "ok\n");
}
void handleStatus() {
  String body = "mode=" + mode + "\n";
  body += String("radar=") + (radarActive ? "on" : "off") + "\n";
  body += "ultrasonic_cm=" + String(smoothedCm, 0) + "\n";
  body += "ultrasonic_raw_cm=" + String(ultrasonicCm, 0) + "\n";
  body += String("ultrasonic_alert=") + (ultraAlertActive ? "1" : "0") + "\n";
  body += "alert_range_cm=" + String(alertRangeCm()) + "\n";
  body += "sim_distance_m=" + String(simDistanceM, 1) + "\n";
  body += "radar_seen=" + String(lastRadarFrameMs > 0 ? 1 : 0) + "\n";
  body += "radar_targets=" + String(radarCount) + "\n";
  body += "radar_dist_m=" + String(realTargetFresh() ? radarDistM : -1) + "\n";
  body += "radar_angle_deg=" + String(radarAngleDeg) + "\n";
  body += "radar_dir=" + String(radarDir) + "\n";   // 0 closing, 1 away
  body += "radar_speed_kmh=" + String(radarSpeedKmh) + "\n";
  body += "radar_snr=" + String(radarSnr) + "\n";
  body += "ttc_s=" + String(ttcSeconds(), 2) + "\n";
  body += "alert=" + alertLevel() + "\n";
  server.send(200, "text/plain", body);
}

float median3(float a, float b, float c) {
  if (a > b) { float x = a; a = b; b = x; }
  if (b > c) { float x = b; b = c; c = x; }
  if (a > b) { float x = a; a = b; b = x; }
  return b;
}

void updateUltrasonic() {
  ultrasonicCm = readUltrasonicCm();
  ultraHistory[2] = ultraHistory[1];
  ultraHistory[1] = ultraHistory[0];
  ultraHistory[0] = ultrasonicCm;
  if (ultraHistoryCount < 3) ultraHistoryCount++;
  // Median-of-3 kills single spikes (false beeps); until 3 samples exist
  // use the raw value so start-up is not delayed.
  float med = (ultraHistoryCount < 3)
      ? ultrasonicCm
      : median3(ultraHistory[0], ultraHistory[1], ultraHistory[2]);

  if (med <= 60) {
    // Critical fast path: no streak wait, snap smoothed value down.
    ultraAlertActive = true;
    ultraNearStreak = 2;
    ultraFarStreak = 0;
    smoothedCm = med;
    return;
  }
  if (med <= 200) {
    ultraNearStreak++;
    ultraFarStreak = 0;
    if (ultraNearStreak >= 2) ultraAlertActive = true;
  } else if (med > 210) {
    ultraFarStreak++;
    ultraNearStreak = 0;
    if (ultraFarStreak >= 2) ultraAlertActive = false;
  }
  // 200-210 cm: hysteresis band, keep previous latch state.
  if (med >= 900) {
    if (!ultraAlertActive) smoothedCm = 999;
  } else {
    smoothedCm = (smoothedCm >= 900) ? med
                                     : 0.35f * smoothedCm + 0.65f * med;
  }
}

void setup() {
  Serial.begin(115200);
  Radar.begin(115200, SERIAL_8N1, 16, 17);
  pinMode(BUZZER_PIN, OUTPUT);
  pinMode(LED_PIN, OUTPUT);
  WiFi.softAP(AP_SSID, AP_PASS);
  Serial.print("VigiDrive unit IP: ");
  Serial.println(WiFi.softAPIP());
  Serial.println("ms,target_count,alarm,angle_deg,dist_m,dir(0=closing,1=away),rel_speed_kmh,snr");
  server.on("/fog", handleFog);
  server.on("/sim", handleSim);
  server.on("/status", handleStatus);
  server.on("/", []() { server.send(200, "text/plain", "VigiDrive unit\n"); });
  server.begin();
}

void loop() {
  server.handleClient();
  pollRadar();
  if (millis() - lastUltraRead >= 50) {
    lastUltraRead = millis();
    updateUltrasonic();
  }
  // Buzzer: Manik's old continuous logic for ultrasonic (priority),
  // tiered intervals for radar/sim TTC, slow pulse for radar fault.
  // All pulses non-blocking (40 ms, fault 200 ms) - no delay() stalls.
  unsigned long interval = 0;
  unsigned long pulseMs = 40;
  int range = alertRangeCm();
  if (radarActive && ultraAlertActive &&
      smoothedCm > 3 && smoothedCm < range) {
    // Every cm closer = faster: 800 ms at alertRange -> 60 ms at 5 cm.
    interval = constrain(map((long)smoothedCm, 5L, (long)range, 60L, 800L), 60L, 800L);
  } else {
    String alert = alertLevel();
    if (alert == "CAUTION") interval = 800;
    else if (alert == "WARNING") interval = 350;
    else if (alert == "CRITICAL") interval = 120;
    else if (alert == "RADAR_FAULT") { interval = 2000; pulseMs = 200; }
  }
  unsigned long now = millis();
  if (beepOn && now >= beepOffAt) {
    digitalWrite(BUZZER_PIN, LOW);
    beepOn = false;
  }
  if (interval == 0) {
    digitalWrite(BUZZER_PIN, LOW);
    beepOn = false;
  } else if (!beepOn && now - lastBeep >= interval) {
    lastBeep = now;
    beepOffAt = now + pulseMs;
    beepOn = true;
    digitalWrite(BUZZER_PIN, HIGH);
  }
}
