# NoteCam Pro v4.0.0 (OpenCV Photonic Engine + Zero-Stretch EGL14 Cinema Video for Redmi Note 14)

Professional computational photography & cinema video Camera2 app engineered specifically for the **Redmi Note 14** series (HyperOS / HyperOS 2 & MediaTek) and Android 8.0–15+.

## Direct APK Download (v4.0.0 — Latest)
- **Download APK (18 MB, ARM64/ARMv7 Native OpenCV 4.10.0, signed v2):** [NoteCamPro-v4.0.0-release.apk](https://github.com/arshathrizvi1/NoteCamPro/raw/release/v1.0.0/releases/NoteCamPro-v4.0.0-release.apk)
- **SHA-256:** `2b6cceecf7acb0a27ea0d906af99a801d4b80ecab943551627904fed4e601ad7`

## What's Fixed & Upgraded in v4.0.0
- **Eliminated Harsh "Border Sharp" Oversharpening & Edge Halos (Photos & Videos):**
  - **Hardware ISP Anti-Halo Tuning:** Sets `CaptureRequest.EDGE_MODE_OFF` by default in both video and AI photo capture (stopping MediaTek ISP digital border outlining at the source), plus `CONTROL_AE_ANTIBANDING_MODE_AUTO` (kills 50Hz/60Hz indoor LED flicker), `COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY` (kills purple/green edge fringing), and optical `DISTORTION_CORRECTION_MODE_HIGH_QUALITY`.
  - **Native C++ OpenCV 4.10.0 NEON Photonic Engine (`OpenCvPhotoEngine`):** Genuine `AlignMTB` handheld sub-pixel burst alignment, Multi-Scale Laplacian Pyramid **Mertens HDR+ Fusion**, half-res CIE-Lab **chroma-only bilateral denoising** (removes MediaTek indoor color blotches without smearing skin/texture), and **Kaiming He Fast Guided Image Filter** edge-preserving local tone mapping (zero glowing HDR borders!).
  - **Directional Perpendicular-to-Edge Halo Suppressor (`AiPhotoEngine`):** Measures Sobel gradient magnitude `|∇L|`, drops micro-texture enhancement to `0.0` at strong object contours, actively suppresses pre-existing ISP border ringing ridges, applies an ACES-inspired soft filmic highlight shoulder, and protects human skin tones (78% softness damping).
  - **Selectable Optical Sharpness Profile:** Choose between **iPhone Soft (Default, Zero Halos)**, **Balanced**, and **Crisp** in Settings.
- **Fixed Video Aspect-Ratio Stretching Forever + Live Graded Cinema Video:**
  - **Pure EGL14 Dual-Surface Cinema Engine (`CameraEglCore` + `CameraGlPreviewView`):** Recreates a fresh `SurfaceTexture` + `Surface` whenever preview dimensions change (ending MediaTek HAL 4:3→16:9 stream-reuse stretch) and renders every camera frame through our zero-stretch GPU center-crop + ACES filmic shader simultaneously to **Display** and **MediaRecorder** (`eglPresentationTimeANDROID` sync, exact 90° CCW landscape encoder projection, zero session-restart black flash!).
  - **Live iPhone Photographic Styles in Video Mode Too:** All 12 studio styles (**iPhone Vivid**, **iPhone Natural**, **Vivid Warm**, **Vivid Cool**, **Rich Contrast**, **Leica Authentic**, **Leica Vibrant**, **Golden Hour**, **Cinema Film**, **Dramatic**, **Noir B&W**, **Original**) now preview live AND bake directly into recorded MP4 videos.
  - **Upgraded Stereo Camera Audio:** Records with `AudioSource.CAMCORDER` stereo 256 kbps 48 kHz AAC-LC (with automatic fallback).
- **Pro Camera & Accuracy Upgrades:**
  - Fixed zoomed tap-to-focus coordinate mapping on Android 11+ (`CONTROL_ZOOM_RATIO`).
  - Added live display-only **Pro Focus Peaking** (auto-activates during manual focus) and **Overexposure Zebra Stripes**.
  - Kept all v3.0.0 fixes intact: pinch-to-zoom EV isolation (±2.0 EV cap + 1-tap `EV ✕` reset) and single-pass upright EXIF photo orientation (`JpegOrientationHelper`).
