# VigiDrive Android app skeleton + ESP32 unit firmware (pre-radar)

Built the night of 18 Dec 2026 so Saturday starts with integration, not a
blank Android Studio project. This is the Monday-demo pipeline end to end:
select mode → classify fog on the phone → radar logic → ESP32 buzzer over
Wi-Fi → voice alert → CSV trip log, with a simulated radar target standing
in until the HLK-LD2451 arrives.

## What's inside
- `app/src/main/java/com/vigidrive/app/`
  - `MainActivity.kt` — mode select (Highway/Automatic/Mountain), CameraX
    preview + 1 fps analysis, gallery-photo classification (demo fallback),
    GPS speed, voice alerts, simulated-target button
  - `FogClassifier.kt` — ONNX Runtime inference, preprocessing identical to
    training (RGB, squash 224×224, /255, ImageNet mean/std); classes
    0=dense_fog, 1=light_fog, 2=no_fog
  - `FogStateMachine.kt` — Backend logic (ON after 3 dense ≥0.6, OFF after 8
    non-dense) + E3 stopping distance + E4 TTC/alert levels
  - `Esp32Client.kt` — phone → unit HTTP calls on the unit hotspot
  - `TripLogger.kt` — E9 CSV log, one row per frame
- `app/src/main/res/layout/activity_main.xml`
- `app/src/main/assets/fog_model.onnx` — your verified converted model (16 MB)
- `esp32/VigiDriveUnitSim.ino` — flash this to your current plain ESP32:
  creates Wi-Fi hotspot `VigiDrive` / `vigidrive123`, buzzer GPIO4, LED GPIO2,
  tiered beeping by TTC, simulated target endpoint
- `BUILD-SUNDAY-20Dec.md` — exact Sunday build sequence

## Setup
This v3 pack is a complete, ready-to-open Android Studio project
(Gradle files, manifest, permissions and dependencies already set).
Follow `BUILD-SUNDAY-20Dec.md`: unzip -> Open the folder in Android
Studio -> let sync finish -> Run on the OnePlus. No copy-pasting.

## Monday demo script (works with zero new hardware)
1. Select Highway, press Start → app announces mode.
2. "Classify a saved photo" with a dense-fog image three times (or point the
   camera at fog photos on a screen) → third dense frame flips RADAR ON,
   voice speaks, ESP32 LED lights.
3. Tap "Simulate radar target" to cycle 60 m → 25 m → 10 m closing targets:
   TTC goes 6.0 s (CAUTION) → 3.1 s (WARNING) → 1.7 s (CRITICAL), buzzer
   speeds up, voice warns.
4. Show the CSV log path on screen — that's the highway-test evidence format.

## Checked tonight
- State machine: activates only on the 3rd consecutive dense frame at
  confidence ≥0.6 (matching MIN_CONF in Manik's FastAPI backend; the SRS
  v0.2 figure of 0.4 still needs updating or justifying before Monday),
  deactivates after exactly 8 non-dense frames.
- Stopping distance (E3): 60 km/h → 60 m clear / 82 m dense fog;
  80 km/h → 96 m / 134 m. Assumptions stated in code: reaction 1.5 s,
  μ = 0.40 clear, 0.25 dense fog. Be ready to defend or adjust these.
- Model file is the same ONNX verified against PyTorch earlier tonight.

## Honest status
- **Compile-checked 19 Dec night**: all Kotlin sources compile clean
  against the exact pinned versions (CameraX 1.7.0, ONNX Runtime 1.32.0,
  AppCompat 1.8.0, Android API 37), and the layout/manifest/theme link
  cleanly with aapt2. The full Gradle sync + Run still happens first on
  your laptop, so if Studio flags anything, send the exact error.
- Camera route is decided: the Android phone's own camera (OnePlus for
  build/test, Samsung possibly for the demo). No extra camera to order.
  The packed unit is ESP32 + HLK-LD2451 + ultrasonic + buzzer.
- When the LD2451 arrives, the simulated target values in the ESP32 sketch
  get replaced by the real parser from the bench-test pack; the app side
  (TTC, alerts, logging) stays the same.
