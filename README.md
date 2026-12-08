# NoteCam Pro v5.0.0 (108MP Ultra-HD + iPhone Silky Engine + 21 Curated AI Styles for Redmi Note 14)

Professional computational photography & cinema video Camera2 app engineered specifically for the **Redmi Note 14** series (HyperOS / HyperOS 2 & MediaTek) and Android 8.0–15+.

## Direct APK Download (v5.0.0 — Latest)
- **Download APK (18 MB, ARM64/ARMv7 Native OpenCV 4.10.0, signed v2):** [NoteCamPro-v5.0.0-release.apk](https://github.com/arshathrizvi1/NoteCamPro/raw/release/v1.0.0/releases/NoteCamPro-v5.0.0-release.apk)
- **SHA-256:** `6dff42febd0087feb8d46310ac4d491e7ecf6f4420f57670055146951e4ce090`

## What's New & Upgraded in v5.0.0
- **True 108MP / Full-Sensor Ultra-HD Capture + Zero-Downscale Native Saving:**
  - **Android 12+ (`API 31+`) Ultra-High-Resolution Sensor Support:** Queries `REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR`, `SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION`, and `SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION`, configuring `OutputConfiguration.addSensorPixelModeUsed(SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)` and `CaptureRequest.SENSOR_PIXEL_MODE = SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION` to unlock native **108MP (`12000×9000`)** whenever exposed by the device Camera2 HAL (with automatic fallback to standard HAL Hi-Res if the vendor HAL restricts 3rd-party Camera2 apps to 50MP).
  - **Zero-Downscale 50MP / 108MP Native OpenCV C++ Strip Engine:** Previous versions downsampled Hi-Res photos above 4608px to ~12MP; v5.0 processes full native 50MP (`8160×6144`) and 108MP (`12000×9000`) images in bounded 1024-row C++ native strips (~25 MB peak scratch RAM) preserving 100% of pixels with zero Java Heap OOM.
  - **1-Tap `108MP` / `50MP` Viewfinder Pill:** Instant 1-tap switch right below the top bar between fast 12MP 3-Frame AI Silky stacking and Full-Sensor Ultra-HD, plus transparent physical-array vs HAL-max reporting in Hardware Diagnostics.
- **True "Smooth as iPhone" Silky Image & Video Engine:**
  - **Native OpenCV Gastal-Oliveira Recursive Domain-Transform Filter (`Photo.edgePreservingFilter`):** Melts gritty MediaTek luminance & chroma sensor grain on skies, walls, and shadows while keeping eyes, hair, and fine textures razor-sharp with zero border ringing.
  - **YCrCb Frequency-Separation Skin Polish + Velvet Optical Highlight Bloom:** Softly evens portrait skin luminance without plastic blurring, paired with Apple/Leica-style creamy highlight roll-off.
  - **Hardware HQ Denoise on Bursts (`NOISE_REDUCTION_MODE_HIGH_QUALITY` + `EDGE_MODE_OFF`):** Feeds cleaner base frames into 3-Frame Smart Photo and 4-Frame Night stacks.
  - **Live 60fps GPU Silky Smoothing in Viewfinder & Cinema Video:** Real-time 5-tap edge-preserving bilateral smoothing + skin radiance + velvet highlight bloom in our EGL14 OpenGL ES 2.0 pipeline (baked directly into recorded zero-stretch MP4 videos!).
  - **Selectable Smoothness Levels:** Choose **Off**, **Natural**, **iPhone Silky (Default)**, or **Ultra Creamy** in Settings.
- **21 Curated AI & Studio Photographic Styles (+ Original = 22 Total) with Color Swatch Carousel:**
  - **iPhone Styles:** `iPhone Vivid`, `iPhone Silky`, `iPhone Natural`, `Vivid Warm`, `Vivid Cool`, `Amber Glow`, `Rose Gold`, `Luminous`, `Rich Contrast`, `Dramatic`
  - **Scene-Adaptive AI & Film/Editorial:** `AI Magic` (auto-adapts warmth, shadow lift & vibrance per scene), `Soft Peach`, `Paris Chic`, `Tokyo Film`, `Dreamy Mist`, `Emerald Lush`, `Golden Hour`, `Leica Auth`, `Leica Vibrant`, `Cinema Film`, `Noir B&W`, `Original`
  - Every filter previews live at 60fps in Photo & Video modes with real-time intensity control (0–100%).
- **All v4.0.0 Pro Foundations Preserved:**
  - Pure EGL14 Dual-Surface zero-stretch Cinema Video, `AlignMTB` + Multi-Scale Mertens HDR+, Hardware Anti-Halo ISP (`EDGE_MODE_OFF`, `ANTIBANDING_AUTO`, `ABERRATION_HQ`, `DISTORTION_CORRECTION_HQ`), Stereo `CAMCORDER` 256kbps AAC audio, Focus Peaking, Zebra Stripes, zoomed tap-to-focus, and single-pass upright EXIF rotation.
