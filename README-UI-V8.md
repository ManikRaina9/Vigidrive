# VigiDrive UI v8 (supersedes v7)

Concept-style layout, real data only (no fake YOLO boxes / visibility metres /
pedestrian distances):

- Header logo + VigiDrive + ON/OFF pill, fog banner, full-width live camera
- Driving modes as 3 large stacked cards (Highway red / Automatic amber /
  Mountain green); selected card brightens + radio dot
- Slim alert/mode line + 2x2 stat boxes: Target/Stopping, TTC, Speed, Inference
- Fixed bottom bar: Driving View | Simulate | Classify | Customize
- Scroll down: live feed smoothly becomes a small floating window top-left,
  content shifts up, bottom bar slides away; scroll up / tap floating feed to
  restore. No tap-to-shrink.
- Driving/Customize overlays fade+slide in/out
- Camera exposure +~1 EV (feed was darker than stock camera app)
- Weather themes, sustained detection only (never single-frame colour flips;
  label/confidence text still updates every frame):
  * 10 consecutive no-fog frames -> CLEAR theme: deep sky-blue to teal-green
    gradient, green banner, sun icon
  * 10 consecutive light-fog frames -> LIGHT CLOUD theme: grey-blue misty
    gradient, muted amber/grey banner, cloud icon
  * Dense fog + radar ON (existing 3-frame rule, or manual RADAR ON) ->
    DENSE theme immediately: near-black storm gradient with dark red tint,
    red banner, fog icon
  * Radar off (8-frame rule) returns to the previous stable theme until the
    next 10-frame streak; OFF/ON resets to neutral theme + clears streaks
  * Theme changes crossfade smoothly over ~600 ms; mode cards keep their
    red/amber/green identity in every theme

## Replace in your v3 project

1. `MainActivity.kt` + `FogStateMachine.kt` -> `app/src/main/java/com/vigidrive/app/`
2. `activity_main.xml` -> `app/src/main/res/layout/`
3. `AndroidManifest.xml` -> `app/src/main/`
4. Copy the whole `res/` folder from this zip into `app/src/main/` (merge/overwrite)
5. Connect OnePlus, press Run. Do NOT delete the old app first.

## Test checklist

- [ ] Logo header + home-screen icon still correct
- [ ] Mode cards: tap each, selected card clearly brighter, no text wrapping
- [ ] ON: feed brighter than v7, fog banner updates, 2x2 boxes update live
- [ ] Scroll down slowly: feed floats top-left smoothly, bottom bar hides;
      scroll up: feed + bar return smoothly, no jerking/black feed
- [ ] Tap floating feed: scrolls back to top, full feed restored
- [ ] Bottom bar: Driving View / Simulate (60/25/10 m + voice) / Classify
      (dense photo x3 -> RADAR ON) / Customize (AUTO/RADAR ON/RADAR OFF)
- [ ] Driving view: mini camera top-right, X top-left exits view only,
      radar keeps running; exit while scrolled down returns feed to floating
- [ ] OFF: feed stops, System OFF, boxes reset, neutral theme; ON clean
- [ ] Weather themes: 10 clear frames -> sky/teal theme; 10 light frames ->
      grey-blue cloud theme; dense photo x3 / manual RADAR ON -> dark storm
      red theme; single-frame label flips do NOT change colour; transitions
      smooth (~600 ms), text/cards readable in every theme
- [ ] Home while ON: PiP small window; return resumes

Verified before sending: Kotlin compile-checked clean (kotlinc + pinned
CameraX 1.7.0 / AppCompat 1.8.0 jars + android-37 jar + R stub), XML parsed,
aapt2 resource compile+link clean. Not yet run on a phone.
