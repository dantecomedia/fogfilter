# FogFilter

## ⬇️ Download

**[Download fogfilter.apk (latest)](https://github.com/dantecomedia/fogfilter/releases/latest/download/fogfilter.apk)**. You can also browse every version on the [Releases page](https://github.com/dantecomedia/fogfilter/releases).

**Install on a Samsung Galaxy (Z Fold and others):**
1. Open the link above on the phone and download `fogfilter.apk`.
2. If Samsung blocks it, turn off **Settings → Security and privacy → Auto Blocker** while you install. You can turn it back on afterwards.
3. When asked, allow your browser or **My Files** to **Install unknown apps**.
4. Open the APK and tap **Install**. You need Android 8.0 or newer.

Tested on a foldable emulator: unfolded inner screen (2076×2152), cover-screen shape (1080×2364), all four orientations, and folding/unfolding without the camera restarting.

Android app that shows the rear camera live through a real-time GPU fog-removal pipeline, as a visibility aid when driving in fog.

## Filters (OpenGL ES, every frame)
1. **Fog removal**: the dark channel prior. The haze map is estimated at 1/8 resolution, and the fog colour (atmospheric light) is estimated continuously. Headlights and street lights are ignored so they don't skew it.
2. **Local contrast**: boosts large-radius luminance detail, so shapes stand out from the fog.
3. **Sharpen**: Laplacian fine-detail sharpening.
4. **Auto exposure + brightness + shadow lift**: dehazed images get darker, so this brings them back to a usable level.
5. **Colour modes**: Natural, Amber (cuts the blue light that fog scatters most, like fog glasses), High-contrast B&W.
6. **Edge highlight**: outlines lane markings, vehicles and kerbs in yellow (white in Amber mode), boosted deeper in the fog.

Uses the camera's native 4:3 frame for the widest field of view. **View: Fill** fills the screen, **View: Fit** shows the whole frame.

Presets: Light fog, Medium fog, Dense fog, Night fog, Max contrast. **Adjust** opens the sliders. **Compare** shows a split screen, original vs filtered (drag to move the divider). Pinch to zoom. Tap to hide the controls.

## Build
Requires JDK 17 and the Android SDK (platform 35).
```
./gradlew assembleRelease      # app/build/outputs/apk/release/app-release.apk
adb install -r app/build/outputs/apk/release/app-release.apk
```
The release build is signed with the debug key for sideloading. Use your own key before publishing.

## Safety
FogFilter is a visibility aid, not a substitute for looking at the road. Mount the phone, set it up before driving, and never handle it while moving.
