# NoteCam Pro v7.0.0 (Flagship UI Redesign + Video Playback Fix + Auto-Max Video + Full Redmi Note 14 Triple-Camera Support)

Professional computational photography & cinema video Camera2 app engineered specifically for the **Redmi Note 14** series (4G Helio G99-Ultra, 5G Dimensity 7025-Ultra, Pro & Pro+ 5G) on HyperOS / HyperOS 2 and Android 8.0–15+.

## Direct APK Download (v7.0.0 — Latest)
- **Download APK (18 MB, ARM64/ARMv7 Native OpenCV 4.10.0, signed v2):** [NoteCamPro-v7.0.0-release.apk](https://github.com/arshathrizvi1/NoteCamPro/raw/release/v1.0.0/releases/NoteCamPro-v7.0.0-release.apk)
- **SHA-256:** `fd0f787ef55a2d1cb87b22c1189e497cbca61ef68fa4528b40c58a1b7e574445`

## What's Fixed & Upgraded in v7.0.0
1. **Fixed the "30-Hour Duration / Unplayable Video" Bug Permanently:**
   - **Root Cause Solved (`VideoTimestampNormalizer`):** Modern Camera2 HALs (`SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME`) stamp `SurfaceTexture.getTimestamp()` using `CLOCK_BOOTTIME` (which counts deep sleep — often 30+ hours ahead of awake uptime), whereas Android `MediaRecorder`'s internal Audio track & `EGL_ANDROID_presentation_time` require `CLOCK_MONOTONIC` (`System.nanoTime()`). Feeding unnormalized timestamps caused `MPEG4Writer` to create unplayable 30-hour MP4 files.
   - **Exact Sync & Start/Stop Lifecycle:** Every video & time-lapse frame is now cleanly normalized onto `CLOCK_MONOTONIC` with strict monotonicity and jump guardrails; EGL surface preparation is separated from frame emission (`prepareEncoder → recorder.start → beginEncoding`), GL commands flush with `glFinish()` before teardown, default codec is universal **H.264 (AVC)** (with automatic H.264 fallback if HEVC fails), and `MediaStoreSaver` verifies exact MP4 duration via `MediaMetadataRetriever`.
2. **True Hardware Auto-Max Video Resolution & FPS Detection:**
   - Intersects **Camera2 `StreamConfigurationMap`** + **`getOutputMinFrameDuration`** + **Hardware `MediaCodecList` AVC/HEVC `VideoCapabilities`** + **`CamcorderProfile`** to auto-detect the exact real maximum video resolution & frame rate on any phone (`Auto Max` default: e.g. `1080p 60fps` on Redmi Note 14 4G, `1080p 30fps` on Redmi Note 14 5G, `4K 30fps` on Note 14 Pro/Pro+ — zero fake unsupported modes!).
3. **Full Redmi Note 14 Triple Rear Camera Discovery & Utilization:**
   - **Redmi Note 14 4G (Helio G99-Ultra):** **108MP Main Wide** (`1×`, `2×`, `3×` lossless in-sensor zoom) + **2MP Dedicated Macro** (4cm close-up) + **2MP Depth Sensor** (Portrait hardware bokeh assist).
   - **Redmi Note 14 5G / Pro / Pro+:** **108MP/200MP Main OIS** (`1×`, `2×`, `3×`) + **8MP Ultra-Wide** (`0.6×` 120° FOV) + **2MP Dedicated Macro** (4cm close-up).
   - Discovers standard `cameraIdList`, Android 9+ `physicalCameraIds`, and HyperOS auxiliary lens IDs while deduplicating virtual aliases, never mistaking the 2MP Depth sensor for Macro, and providing automatic **Super Macro Assist (2× close-focus on Main 108MP)** if Xiaomi HyperOS blocks a hidden aux ID.
4. **Flagship Leica LUX × iPhone 16 Pro × Xiaomi 14 Ultra UI Redesign:**
   - Full-bleed edge-to-edge AMOLED viewfinder with unobstructed launch (Studio Drawer closed by default & smoothly animated on tap).
   - Clean minimalist top header with soft vignette gradients, Champagne Leica Gold (`#F5C451`) active highlights, symmetrical floating **AI · Triple-Camera Lens Dock (`0.6× · 1× · 2× · 3× · Macro`) · Studio** bar, custom slim gold SeekBars, auto-centering pill-highlighted mode carousel, sculpted dual-ring shutter button, and rounded-square gallery frame.
   - New **Rear Triple-Camera Hardware Card** inside Settings showing all detected back cameras & verified auto-max video capabilities.

## All Complete Pro Studio Suite Features Preserved
- **Cinema Scopes & Time-Lapse:** ARRI/Blackmagic False Color IRE heatmap + legend, live 3-channel RGB Parade + Luma Histogram, real-time Audio dB VU Peak Meter, Cinematic Frame Guides (`2.39:1`, `1.85:1`, `9:16 Safe`, `90% Action Safe`), and EGL14 graded Time-Lapse.
- **AI Portrait Bokeh & Long Exposure:** Live GPU bokeh + `f/1.4 – f/8.0` aperture slider + OpenCV GrabCut/skin-prior matte & specular bokeh disc orbs; streaming O(1)-RAM **Silky Water** & **Light Trails** Long Exposure (`2s–15s`).
- **Pro Color Studio & Custom `.cube` 3D LUTs:** Manual Kelvin WB (`2500K–8500K`), 7 live Pro Tune sliders, 4 built-in cinema LUTs (`Kodak 2383`, `Fuji Eterna`, `Teal & Gold`, `Nordic Mood`) + persistent SAF `.cube` import at 60fps.
- **Built-In Photo Editor, AEB & Watermark:** 6× pinch-zoom/pan, hold Before/After, EXIF inspector, non-destructive re-grade, Pro 3/5-shot AEB bracketing, Leica White / Cinema Dark / Minimal EXIF watermarks, 108MP/50MP zero-downscale native C++ strip processing, and iPhone Silky Engine.
