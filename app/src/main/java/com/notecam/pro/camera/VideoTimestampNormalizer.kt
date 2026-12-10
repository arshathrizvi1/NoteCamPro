package com.notecam.pro.camera

import kotlin.math.abs

/**
 * Pure, deterministic EGL presentation timestamp normalizer for Android MediaRecorder Surface input.
 *
 * SOLVES THE "30-HOUR UNPLAYABLE VIDEO" BUG ON REAL ANDROID / REDMI / MEDIATEK DEVICES:
 * - On modern Camera2 HALs (`SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME`), `SurfaceTexture.getTimestamp()`
 *   uses `CLOCK_BOOTTIME` (`elapsedRealtimeNanos`), which counts deep-sleep time (often 20–100+ hours
 *   ahead of `CLOCK_MONOTONIC`).
 * - Meanwhile, `MediaRecorder`'s internal Audio track (`AudioSource`) AND `EGL_ANDROID_presentation_time`
 *   strictly operate in `CLOCK_MONOTONIC` (`System.nanoTime()`).
 * - Feeding raw `CLOCK_BOOTTIME` timestamps into `eglPresentationTimeANDROID` creates a massive gap
 *   between Audio PTS (`0..15s`) and Video PTS (`30h..30h15s`), causing Android's `MPEG4Writer` to
 *   produce an unplayable 30-hour MP4 file!
 *
 * This normalizer maps every camera frame smoothly onto `CLOCK_MONOTONIC` while preserving exact
 * hardware frame-to-frame camera cadence, guarding against HAL jumps/0-timestamps, handling pause/resume,
 * and anchoring Time-Lapse frames at `CLOCK_MONOTONIC` + exact 30fps spacing (`33_333_333ns`).
 */
class VideoTimestampNormalizer(
    private val monoClockNs: () -> Long = { System.nanoTime() }
) {
    private var anchored: Boolean = false
    private var cameraToMonoOffsetNs: Long = 0L
    private var lastEmittedPtsNs: Long = Long.MIN_VALUE
    private var timeLapseBaseMonoNs: Long = 0L
    private var timeLapseFrameIndex: Long = 0L

    fun reset() {
        anchored = false
        cameraToMonoOffsetNs = 0L
        lastEmittedPtsNs = Long.MIN_VALUE
        timeLapseBaseMonoNs = 0L
        timeLapseFrameIndex = 0L
    }

    /**
     * Call right when recording resumes after MediaRecorder.pause() so the next video frame
     * re-anchors cleanly onto live CLOCK_MONOTONIC without carrying stale pre-pause drift.
     */
    fun onResumedFromPause() {
        anchored = false
    }

    /**
     * Maps an incoming camera [rawCameraTimestampNs] (from `SurfaceTexture.getTimestamp()`)
     * into a strictly monotonic `CLOCK_MONOTONIC` nanosecond PTS ready for `eglPresentationTimeANDROID`.
     */
    fun nextNormalVideoPtsNs(rawCameraTimestampNs: Long): Long {
        val nowMono = monoClockNs()

        val candidate = if (rawCameraTimestampNs > 0L) {
            if (!anchored) {
                cameraToMonoOffsetNs = rawCameraTimestampNs - nowMono
                anchored = true
                nowMono
            } else {
                val mapped = rawCameraTimestampNs - cameraToMonoOffsetNs
                // Guardrail: if HAL jumped clocks, reset timestamps, or drifted >350ms from live monotonic clock,
                // re-anchor onto live CLOCK_MONOTONIC so A/V sync never drifts or explodes duration.
                if (abs(mapped - nowMono) > MAX_ALLOWED_DRIFT_NS) {
                    cameraToMonoOffsetNs = rawCameraTimestampNs - nowMono
                    nowMono
                } else {
                    mapped
                }
            }
        } else {
            // Broken HAL returning 0 timestamps: use live CLOCK_MONOTONIC directly
            anchored = false
            nowMono
        }

        val monotonicPts = if (lastEmittedPtsNs != Long.MIN_VALUE && candidate <= lastEmittedPtsNs) {
            lastEmittedPtsNs + MIN_FRAME_STEP_NS
        } else {
            candidate
        }
        lastEmittedPtsNs = monotonicPts
        return monotonicPts
    }

    /**
     * Computes exact `CLOCK_MONOTONIC`-anchored 30fps presentation timestamps for Time-Lapse video
     * (never starts at 0ns so Android 12–15 GraphicBufferSource never drops early frames!).
     */
    fun nextTimeLapsePtsNs(targetOutputFps: Int = 30): Long {
        val fps = targetOutputFps.coerceIn(15, 60)
        val stepNs = 1_000_000_000L / fps.toLong()
        if (timeLapseFrameIndex == 0L) {
            timeLapseBaseMonoNs = monoClockNs()
        }
        val pts = timeLapseBaseMonoNs + timeLapseFrameIndex * stepNs
        timeLapseFrameIndex++
        lastEmittedPtsNs = pts
        return pts
    }

    companion object {
        private const val MAX_ALLOWED_DRIFT_NS = 350_000_000L // 350ms guardrail
        private const val MIN_FRAME_STEP_NS = 1_000_000L      // 1ms strict monotonicity floor
    }
}
