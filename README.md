# VigiDrive Android app and merged ESP32 firmware

The `android-app` branch contains the Android Studio project and the merged
ESP32 vehicle unit firmware.

## Android app

Open this repository root in Android Studio and allow Gradle sync to finish.
The app source is under `app/src/main/java/com/vigidrive/app/`, with its layout
and resources under `app/src/main/res/`. The fog classifier model is stored at
`app/src/main/assets/fog_model.onnx`.

Core files:

- `MainActivity.kt` — driving view, customization, camera/classification UI,
  alerts, and trip logging.
- `FogClassifier.kt` — on-device ONNX inference.
- `FogStateMachine.kt` — fog/radar state and alert logic.
- `Esp32Client.kt` — phone-to-ESP32 HTTP communication.
- `TripLogger.kt` — trip CSV logging.

## ESP32 firmware

The merged v3 sketch is `esp32/VigiDriveUnitMerged.ino`. It includes the
wireless vehicle unit, ultrasonic sensing, and LD2451 radar support. See the
comments at the top of the sketch for wiring, hotspot, and test notes.

## Legacy web prototype

The previous web app and backend are preserved under `legacy-web/`. They are
archived and are not part of the Android app build.

## Local files

Do not commit `local.properties`, Gradle caches, build output, signing files,
or environment files. These are covered by the root `.gitignore`.
