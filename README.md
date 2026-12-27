# DuoCam

One camera session, two files: 16:9 and 9:16, saved silently to `DCIM/DuoCam`.

## Status: read this first
| Part | Checked how |
|---|---|
| Crop, rotation, stream choice, zoom presets (`core/Framing.kt`) | 8 unit tests pass |
| GL renderer, encoders, recorder | Type-checked against the API 23 `android.jar`; only newer-API symbols (MediaStore pending/path, MediaMuxer file descriptor) could not resolve |
| Camera binding, export, view model, Compose UI | **Not compiled** (Google's Maven repository was unreachable) |
| Anything on a phone | **Not run** |

Expect to fix some compile errors on first sync.

## Setup
1. Open the folder in a current Android Studio (AGP 9.4.0, Gradle 9.6.0, JDK 17+, SDK 37).
2. Sync, then run on a physical phone. Emulators do not represent camera or encoder limits.
3. Tests: `./gradlew testDebugUnitTest`

Stack: Kotlin 2.5.0, CameraX 1.7.0, Compose BOM 2026.12.00 (Material 3), Media3 1.11.2. minSdk 29.

## Permissions
- `CAMERA`: required.
- `RECORD_AUDIO`: optional. Without it, clips are silent and the screen says so.
- Storage: none. From API 29 an app can add its own videos via MediaStore. Supporting API 28 or lower
  would need `WRITE_EXTERNAL_STORAGE` (maxSdkVersion 28) and a different save path.

## Architecture
```
Compose UI ── CameraViewModel ─┬─ CameraSource (CameraX Preview use case only; zoom, torch, fps)
                               │        │ one stream, normally 4:3
                               │     Renderer (OpenGL, one thread)
                               │        ├─ crop 16:9 → VideoEncoder → Mp4Sink ┐
                               │        ├─ crop 9:16 → VideoEncoder → Mp4Sink ┤← one AAC audio track
                               │        └─ full frame → viewfinder            ┘
                               ├─ Recorder (fallback ladder, storage limits)
                               ├─ ExportQueue (Media3 Transformer, fallback only)
                               └─ Gallery (MediaStore, IS_PENDING)
```
A single Preview stream is used because it works on far more devices than several camera streams,
and it gives exact control of both crops.

## Resolution: what "both" really means
Both files are cut from one frame, so one of them always uses the narrower crop.
The app never upscales above the 720p floor; it lowers that file a tier instead and shows both sizes
before you record. With the phone upright and a 4000×3000 stream in 4K mode, you get
9:16 at 2160×3840 and 16:9 at 2560×1440. Two native 4K files would need a stream about 3840 px
on its short side, which most phones do not offer. Turn the phone sideways to give 16:9 the 4K file.

Orientation is locked when recording starts. The front viewfinder is mirrored; saved files are not.

## Fallback order
For the chosen quality, then each lower one:
1. Two live hardware encoders.
2. One full-frame master, cut into both files after stopping (needs about 2.5× the space, takes time,
   and re-encodes once). Unfinished exports resume at next launch.

A runtime encoder failure ends the clip, keeps what can be finalised, and skips that combination next time.

## Zoom
- The range comes from the device, capped at 30×. Presets: ultra-wide, 1×, 2×, 5× (or the maximum if below 5×).
- Where the main rear camera reports a range below 1×, the phone switches lenses itself and pinch is continuous.
- Where the ultra-wide is a separate camera, the 0.5× pill swaps cameras. This works only when not recording,
  and pinch does not cross between them.
- Some manufacturers hide the ultra-wide from third-party apps; then there is no 0.5× pill.
- The label shows the real value (often 0.6×, not 0.5×). 5× may be digital rather than a telephoto lens.

## Edge cases
| Case | Behaviour |
|---|---|
| No 4K stream | 4K disabled in the menu |
| 60 fps unsupported | Not listed |
| Thermal SEVERE | Warning; 4K or 60 fps cannot start; a 60 fps clip drops to 30 |
| Thermal CRITICAL | Clip is stopped and saved |
| Low storage | Will not start under the reserve; stops while there is still room to finalise |
| Large files | Stops near 3.9 GB per file |
| App sent to background | Clip is stopped and saved |
| No flash (most front cameras) | Flash button hidden |

Flash "auto" turns the torch on when a clip starts if the scene is dark (ISO 800+); it does not toggle mid-clip.

## Known limits
- A process crash or dead battery mid-clip leaves an unplayable MP4 (no index written).
- Post-recording export runs only while the app process is alive; there is no foreground service.
- SDR, H.264 (HEVC if needed), mono 48 kHz. No stabilisation setting, pause, or tap-to-focus.

## Device test checklist
1. Upright and upside-down/sideways in both landscape directions: picture upright in both files.
2. Front camera: viewfinder mirrored, files not; repeat rotated.
3. Guides match what each file contains.
4. Audio stays in sync over a 10-minute clip.
5. 4K for 10 minutes: heat, dropped frames.
6. Force the fallback (make `open()` throw for `DUAL_LIVE`) and check both exports.
7. Fill storage to under 1 GB.
