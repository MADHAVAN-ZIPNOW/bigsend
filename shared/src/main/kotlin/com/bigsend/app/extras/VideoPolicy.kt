package com.bigsend.app.extras

/**
 * Optional lossy video shrinking. OFF by default and never applied silently: the person picks a preset and sees the estimated
 * size first. The original file is never modified or deleted; a shrunken copy is a new file that is sent instead. Already
 * efficient video (HEVC/AV1/VP9) is left alone because re-encoding it makes it worse, not smaller.
 * This object is the DECISION logic. The actual transcoding (Android MediaCodec) is not built yet, see docs/PHASE9_STATUS.md.
 */
enum class VideoPreset(val label: String, val bitrateFactor: Double, val maxHeight: Int?) {
    ORIGINAL("Original (no change)", 1.0, null),
    BALANCED("Balanced", 0.5, 1080),
    SMALL("Small", 0.25, 720),
}

enum class VideoCodec { H264, HEVC, AV1, VP9, OTHER }

data class VideoInfo(val codec: VideoCodec, val bitrateBps: Long, val durationMs: Long, val width: Int, val height: Int, val sizeBytes: Long)

data class VideoCaps(val hevcEncoder: Boolean, val av1Encoder: Boolean, /** Recent, powerful chips only: AV1 encoding is very slow elsewhere. */ val strongDevice: Boolean, val batteryPercent: Int = 100, val charging: Boolean = false)

sealed interface VideoDecision {
    object KeepOriginal : VideoDecision
    data class Skip(val why: String) : VideoDecision
    data class Shrink(val codec: VideoCodec, val targetBitrateBps: Long, val maxHeight: Int?, val estimatedBytes: Long, val savedPercent: Int, val note: String) : VideoDecision
}

object VideoPolicy {
    const val DEFAULT_ENABLED = false
    /** Under this size the saving is not worth minutes of encoding. */
    const val MIN_WORTH_BYTES = 50L * 1024 * 1024

    fun plan(v: VideoInfo, preset: VideoPreset, caps: VideoCaps, enabled: Boolean = DEFAULT_ENABLED, preferAv1: Boolean = false): VideoDecision {
        if (!enabled || preset == VideoPreset.ORIGINAL) return VideoDecision.KeepOriginal
        if (v.codec == VideoCodec.HEVC || v.codec == VideoCodec.AV1 || v.codec == VideoCodec.VP9)
            return VideoDecision.Skip("This video is already compressed efficiently (${v.codec}). Re-encoding would lose quality without saving much, so it is sent as is.")
        if (v.sizeBytes < MIN_WORTH_BYTES) return VideoDecision.Skip("This video is small already, so it is sent as is.")
        if (!caps.charging && caps.batteryPercent < 30) return VideoDecision.Skip("Battery is low. Shrinking a video uses a lot of power, so it is sent as is. Plug in to shrink it.")
        val useAv1 = preferAv1 && caps.av1Encoder && caps.strongDevice
        val codec = when {
            useAv1 -> VideoCodec.AV1
            caps.hevcEncoder -> VideoCodec.HEVC
            else -> return VideoDecision.Skip("This phone can't create the smaller video format, so it is sent as is.")
        }
        // HEVC/AV1 reach similar quality at lower bitrate than the H.264 source; the preset factor is applied on top of the source.
        val target = (v.bitrateBps * preset.bitrateFactor).toLong().coerceAtLeast(300_000)
        val scale = if (preset.maxHeight != null && v.height > preset.maxHeight) preset.maxHeight.toDouble() / v.height else 1.0
        val est = (target * scale * scale / 8.0 * v.durationMs / 1000.0).toLong().coerceAtMost(v.sizeBytes)
        val saved = if (v.sizeBytes > 0) (100 - est * 100 / v.sizeBytes).toInt().coerceIn(0, 99) else 0
        return VideoDecision.Shrink(codec, target, preset.maxHeight?.takeIf { v.height > it }, est, saved,
            "Estimated ${saved}% smaller. This is a preview estimate, the real size can differ. Your original stays untouched.")
    }
}
