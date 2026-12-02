# Curved Browser (fake VR, no stereo)

A flat Android WebView shown on a big curved screen inside a dark 3D room. Tilt/turn the phone to look around.

## Build
1. Open this folder in Android Studio (Koala or newer) and let Gradle sync.
2. Plug in a phone (USB debugging on) and press Run. Or: `gradle assembleDebug` and install `app/build/outputs/apk/debug/app-debug.apk`.

## Controls
- Look around: move the phone (gyro). The ring in the middle is your pointer.
- Tap anywhere: click on the page where the ring is.
- Drag: scroll the page under the ring.
- Top bar: back, address/search box, Go, and a recenter button (⟲) to set "straight ahead".

## Tuning
- `CurvedScreenRenderer.RADIUS` / `ARC`: screen distance and how far it wraps (ARC is radians, 1.75 = ~100 degrees).
- `MainActivity.CSS_W` / `CSS_H`: page size in CSS pixels (bigger = more desktop-like, smaller text).
- Screen stays black? Set `SOFTWARE_CANVAS = true` in MainActivity.

## Known limits
- Typing into web page fields may not bring up the keyboard; use the address bar for searching.
- No video fullscreen, downloads, tabs or DRM video (it is drawn through a texture).
- Repaints at ~30 fps continuously, so it uses more battery than a normal browser.
