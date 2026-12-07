# NoteCam Pro (Redmi Note 14 Edition)

Lightweight, zero-lag Android Camera2 app engineered specifically for the **Redmi Note 14** series (HyperOS / HyperOS 2 & MediaTek) and Android 8.0–15+.

## Direct APK Download (v1.0.0)
- **Download APK (1.7 MB, signed v2):** [NoteCamPro-v1.0.0-release.apk](https://github.com/arshathrizvi1/NoteCamPro/raw/release/v1.0.0/releases/NoteCamPro-v1.0.0-release.apk)
- **SHA-256:** `e4a19420db33d6984916a67b0af2f42bd04256afb92312619f86243c9d785ab9`

## Key Features
- **Zero-Lag Camera2 Engine:** Dedicated background `HandlerThread` + `AutoFitSurfaceView` preview capped at 1080p for lag-free framing on MediaTek GPUs, paired with `HIGH_QUALITY` ISP still capture and 98–100% JPEG quality.
- **HyperOS / HyperOS 2 Multi-Lens Discovery:** Dynamically discovers Ultra-Wide, Main Wide, Macro, and Front lenses without hardcoded camera ID crashes.
- **HDR+ 3-Frame Exposure Fusion:** Captures `-2 EV / 0 EV / +2 EV` brackets and merges highlights & shadows with anti-ghosting protection in low-RAM strips.
- **Night 4-Frame Denoise Stack:** Median-anchored multi-frame stacking to cut low-light sensor noise without motion ghosting.
- **4K / High-Bitrate HDR Video:** Supports 4K UHD (when supported by device HAL), 2K, 1080p, 720p, 30/60fps, H.265 HEVC or H.264, up to 50 Mbps bitrate, 10-bit HLG10 HDR (when exposed by HAL), OIS + EIS stabilization, and Pause/Resume.
- **Pro Manual Controls:** Manual ISO, Shutter Speed, Manual Focus, EV, White Balance, Tap-to-Focus + AE/AF Lock, Electronic Level Horizon, Grids, Live Luminance Histogram, RAW (.DNG), and built-in Camera2 Hardware Diagnostics.

## Redmi Note 14 Hardware Note
Redmi Note 14 4G (Helio G99-Ultra) and Redmi Note 14 5G (Dimensity 7025-Ultra) cap video recording at 1080p at the hardware/HAL level (4K hardware encoding is on Redmi Note 14 Pro / Pro+ 5G). NoteCam Pro automatically adapts to your phone's HAL—unlocking true 4K & 10-bit HDR where supported, or smoothly running high-bitrate 1080p (up to 60fps / 50 Mbps HEVC) with zero crashes.

## Install Steps
1. Tap the download link above on your phone to download `NoteCamPro-v1.0.0-release.apk`.
2. Open the downloaded `.apk` and allow **Install unknown apps** if HyperOS prompts.
3. Grant **Camera** and **Microphone** permissions, then check **Settings → Inspect Redmi / Camera2 Hardware Report**.
