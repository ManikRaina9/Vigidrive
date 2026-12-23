# Sunday 20 Dec — build order (v3, ready-to-open project)

This v3 is a complete Android Studio project. No copy-pasting code,
no SETUP snippets, no creating a new project.

1. Unzip, open Android Studio -> **Open** -> select the
   `vigidrive-android-v3` folder (the one containing `settings.gradle.kts`).
2. Let Gradle sync finish fully (first sync downloads CameraX + ONNX
   Runtime; several minutes is normal). If Studio offers an AGP/Gradle
   upgrade, click **Don't remind me / dismiss** — do not upgrade today.
3. OnePlus: Developer options -> USB debugging ON, plug in, accept the
   RSA prompt, press **Run** (green triangle). Allow Camera + Location.
4. First test, no ESP32 needed: press **ON**, use "Classify a saved
   photo" on a dense-fog image 3 times. The 3rd dense frame (>=60%)
   should flip RADAR ON and speak. Then tap Simulate:
   60 m CAUTION -> 25 m WARNING -> 10 m CRITICAL.
   (Simulate cycles: none -> 60 -> 25 -> 10 -> none.)
5. ESP32: flash `esp32/VigiDriveUnitSim.ino`, join phone to Wi-Fi
   `VigiDrive` / `vigidrive123`, repeat step 4: LED + buzzer follow.
   No internet on that hotspot is expected — offline by design.
6. If anything errors: send Bertie the exact red error text (or a
   screenshot) plus which step. Don't change versions yourself.

Monday 21 Dec sir demo = steps 4-5.
