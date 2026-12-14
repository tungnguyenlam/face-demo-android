# 📅 FaceDash — face-aware calendar dashboard for Android

Turn an old Android phone into an always-on desk dashboard: a live clock, **today's calendar agenda**, and a **face-aware presence sensor** that runs fully on-device.

No cloud, no accounts — face detection and recognition happen locally with MediaPipe + TFLite, and calendar events are read straight from the phone's calendar provider.

![Dashboard](docs/screenshots/dashboard.png)

## What it does

- **🕐 Desk dashboard** — big clock + date, and today's agenda pulled from calendars synced via [ICSx⁵](https://f-droid.org/packages/be.rmy.android.http_shortcuts.calendar/) (ICS subscription) through `CalendarContract`. Highlights the event happening *right now* and all-day items.
- **👤 Face-aware presence** — every few seconds the camera checks who's in front of the screen. When you leave, the screen dims; when you come back, it wakes up. Keeps the phone as a desk display without burning battery or privacy.
- **🍅 Face-aware Pomodoro** — focus/break timer (default 60/10) that only counts while you're actually seated, detected via the same face check.
- **🔍 Face Demo** — a separate screen for live detection & recognition: bounding boxes, per-frame timings, and a "save face" button that stores face embeddings for recognition.
- **⚙️ Tunable** — recognition threshold (cosine), detection sensitivity, check interval & window, dim brightness, Pomodoro lengths — all from an in-app settings screen.

## How it works

| Layer | Tech |
|---|---|
| Face detection | [MediaPipe BlazeFace](https://developers.google.com/mediapipe) (`blaze_face_short_range.tflite`, ~30–40 ms/frame on a Helio G35) |
| Face recognition | MobileFaceNet embedding (TFLite) + cosine similarity against saved samples, threshold **0.65** default |
| Storage | Face embeddings in a local `FaceStore` (no network, ever) |
| Calendar | `CalendarContract` queries over ICS-synced calendars (ICSx⁵) |
| Camera | CameraX |

```
CameraX ──► BlazeFace ──► crop face ──► MobileFaceNet ──► cosine vs samples ──► present?
                                                                              │
DashboardActivity ◄── dim / wake / Pomodoro state ◄───────────────────────────┘
      │
      └── CalendarContract ──► "Hôm nay" agenda list
```

## Screens

![Settings](docs/screenshots/settings.png)

The Face Demo screen shows live bounding boxes, per-frame timings (detection ~35 ms, recognition ~280 ms on a Helio G35) and a "save face" button for enrolling new reference samples.

## Build & install

Requires JDK 17 and an Android device (arm64, minSdk 26).

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Open the desk dashboard directly:

```bash
adb shell am start -n vn.tung.facedemo/.DashboardActivity
```

Calendar access: grant the calendar permission and have at least one synced calendar (ICSx⁵ or any ICS subscription app works — the app itself never sees your calendar URLs).

## Notes & gotchas

- **Recognition in dim light:** low camera luma + few saved samples weakens recognition. Capture more reference samples (Settings → "Chụp thêm mẫu") before lowering the threshold.
- Models ship in `app/src/main/assets/` and are stored uncompressed (`noCompress += "tflite"`).
- All processing is on-device; the app requests camera + calendar permissions only.

## License

MIT — see [LICENSE](LICENSE). Model files: BlazeFace (MediaPipe, Apache 2.0) and MobileFaceNet-derived embeddings for personal use.