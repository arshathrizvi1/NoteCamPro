# NoteCam Pro v6.0.0 (Complete Pro Studio Suite + 108MP Ultra-HD + iPhone Silky Engine for Redmi Note 14)

Professional computational photography & cinema video Camera2 app engineered specifically for the **Redmi Note 14** series (HyperOS / HyperOS 2 & MediaTek) and Android 8.0–15+.

## Direct APK Download (v6.0.0 — Latest)
- **Download APK (18 MB, ARM64/ARMv7 Native OpenCV 4.10.0, signed v2):** [NoteCamPro-v6.0.0-release.apk](https://github.com/arshathrizvi1/NoteCamPro/raw/release/v1.0.0/releases/NoteCamPro-v6.0.0-release.apk)
- **SHA-256:** `eac25af87029c7aae0ccf1978704c26e3d9f84566a05ef590c2ee19c4f03d51f`

## What's New in v6.0.0 — Complete Pro Studio Suite
1. **Cinema Video & Broadcast Scopes:**
   - **ARRI / Blackmagic False Color IRE Exposure Heatmap:** Real-time GPU IRE false-color shader with bottom IRE legend (`0% Purple`, `20% Blue`, `45% Green`, `56% Pink Skin`, `80% Yellow`, `95%+ Red Clip`) for spot-on studio exposure.
   - **Live 3-Channel RGB Parade + Luma Histogram:** Live red, green, blue, and luminance histograms across Photo, Pro, Cinema Video, and Time-Lapse modes.
   - **Real-Time Audio dB VU Peak Meter:** 16-segment stereo dB level & peak-hold meter during Video recording (zero microphone lock conflicts on HyperOS).
   - **Cinematic Aspect Frame Guides:** Selectable `2.39:1 Scope`, `1.85:1 Cinema`, `9:16 Reels Safe`, and `90% Action Safe` overlays.
   - **EGL14 Cinema Time-Lapse Mode (`TIMELAPSE`):** Frame-gated hardware 30fps MP4 encoding (`0.5s`, `1s`, `2s`, `5s`, `10s`) with all 22 styles, Pro Color Tune, and `.cube` 3D LUTs baked live into the video.
2. **AI Portrait Bokeh & Computational Long Exposure Modes:**
   - **AI Portrait Bokeh Mode (`PORTRAIT`):** Live 60fps GPU bokeh preview + adjustable `f/1.4 – f/8.0` prime-lens aperture slider + tap-to-focus subject tracking + OpenCV GrabCut/YCrCb skin-prior matte & circular specular bokeh disc orbs.
   - **Long Exposure Mode (`LONG_EXP`):** O(1)-RAM streaming accumulator (`2s / 4s / 8s / 15s`, tap shutter again to finish early) with **Silky Water** (temporal averaging) and **Light Trails** (brightest-pixel lighten-max) modes.
3. **Pro Color Studio & Custom `.cube` 3D LUT Engine:**
   - **Manual Kelvin White Balance (`2500K – 8500K`):** Physically calibrated Tanner/Planckian blackbody Kelvin WB slider in Pro mode, matching identically across live GPU preview, recorded video, and saved photos.
   - **7 Live Pro Color Studio Sliders:** Real-time `Exposure`, `Contrast`, `Highlights`, `Shadows`, `Saturation`, `Warmth`, `Tint` (+ 1-tap Reset) inside the 3-tab Studio Drawer (`STYLES (22)` / `PRO TUNE` / `3D LUTS`).
   - **Adobe / DaVinci `.cube` 3D LUT Engine:** 4 built-in cinema LUTs (`Kodak 2383`, `Fuji Eterna`, `Teal & Gold`, `Nordic Mood`) + persistent `.cube` file import (supports 17³ / 33³ / 65³ cubes) running at 60fps via 2D-packed GLSL ES 2.0 `sampler2D` LUT textures in viewfinder & recorded video.
4. **Pro Photographer Utilities:**
   - **Built-In Pro Photo Studio Editor & EXIF Inspector:** Tap the gallery thumbnail to inspect photos with 6× pinch-zoom/pan, press-and-hold **Before / After**, full EXIF metadata viewer, and non-destructive re-grading across all 22 styles, 8 tune sliders, `.cube` LUTs, and watermark framing — with Save Copy & Share.
   - **Auto Exposure Bracketing (AEB) in Pro Mode:** `Off` / `3-Shot ±1.5EV` / `5-Shot ±2.0EV` saving individual `_AEB1.._AEB5` bracketed exposures.
   - **Optional Pro EXIF Watermark Frame:** Choose `Off`, `Leica White`, `Cinema Dark`, or `Minimal` overlay stamped with focal length, aperture, shutter speed, ISO, and device signature.

## Preserved v5.0.0 & v4.0.0 Foundations
- **True 108MP / 50MP Full-Sensor Ultra-HD Capture** (Android 12+ `SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION`) + **Zero-Downscale 1024-Row Native OpenCV C++ Strip Processing** + 1-tap `108MP`/`50MP` pill.
- **iPhone Silky Image & Video Engine:** OpenCV Gastal-Oliveira `Photo.edgePreservingFilter` + YCrCb Frequency-Separation Skin Polish + Velvet Highlight Bloom + Live 60fps GPU Silky Smoothing.
- **21 Curated AI & Studio Photographic Styles (+ Original = 22)** with color swatch carousel & 0–100% intensity.
- **Pure EGL14 Dual-Surface Zero-Stretch Cinema Video**, `AlignMTB` + Multi-Scale Mertens HDR+, Hardware Anti-Halo ISP (`EDGE_MODE_OFF`, `ANTIBANDING_AUTO`, `ABERRATION_HQ`, `DISTORTION_CORRECTION_HQ`), Stereo 256kbps AAC audio, Focus Peaking, Zebra Stripes, zoomed tap-to-focus, and single-pass upright EXIF rotation.
