# NoteCam Pro v3.0.0 (AI Engine + Live iPhone Vivid Styles for Redmi Note 14)

Lightweight, zero-lag Android Camera2 app engineered specifically for the **Redmi Note 14** series (HyperOS / HyperOS 2 & MediaTek) and Android 8.0–15+.

## Direct APK Download (v3.0.0 — Latest)
- **Download APK (1.8 MB, signed v2):** [NoteCamPro-v3.0.0-release.apk](https://github.com/arshathrizvi1/NoteCamPro/raw/release/v1.0.0/releases/NoteCamPro-v3.0.0-release.apk)
- **SHA-256:** `f47b964a3da2b57e76baf401e40fcfded29fd46a5d5ca6331d05b8f5513a2d20`

## What's Fixed & Upgraded in v3.0.0
- **Fixed Zoom Turning White:** Isolated multi-touch pinch-to-zoom from vertical exposure drag (matching iPhone Camera: brightness drag only activates while the yellow focus square is open), capped EV cleanly to ±2.0 EV, added a 1-tap `EV ✕` reset badge, and coalesced zoom updates on the Camera2 background thread.
- **Fixed Saved Photo Orientation:** Eliminated Xiaomi MediaTek double-rotation via cross-HAL EXIF inspection (`JpegOrientationHelper`) and single-pass physically upright baking (`EXIF = NORMAL`).
- **Fixed Stretched Aspect Ratio:** Added mathematical OpenGL center-crop UV scaling (`PreviewTransformCalculator`), synchronous `SurfaceTexture` buffer sizing before Camera2 session creation, full-width iPhone-style `4:3` / `1:1` / `16:9` framing, and exact aspect-ratio photo cropping.
- **Live 60fps iPhone Photographic Styles + On-Device AI Engine:** 10 live GPU styles (**iPhone Vivid**, **Vivid Warm**, **Vivid Cool**, **Rich Contrast**, **Dramatic**, **Leica Vibrant**, **Golden Hour**, **Cine Teal**, **Noir B&W**, **Original**) with **0–100% Intensity slider**, 3-frame Smart Noise Fusion, AF Convergence Lock, Retinex Smart HDR, Skin-Tone Protection, and Multi-Scale Super-Detail Sharpening.
