package com.nuvio.wayland

import kotlin.math.roundToInt

/** The source's colour space and HDR metadata, as mpv reports them in video-params. */
data class SourceColor(
    val prim: String,
    val trc: String,
    val minLuma: Double,
    val maxLuma: Double,
    val maxCll: Double,
    val maxFall: Double,
    /** Mastering display red, green, blue and white, CIE 1931 xy. */
    val mastering: List<Double>?,
) {
    companion object {
        fun read(m: Mpv): SourceColor? {
            fun d(name: String) = m.getProperty("video-params/$name")?.toDoubleOrNull() ?: 0.0
            val prim = m.getProperty("video-params/primaries") ?: return null
            val trc = m.getProperty("video-params/gamma") ?: return null
            val mastering = listOf("red-x", "red-y", "green-x", "green-y", "blue-x", "blue-y", "white-x", "white-y")
                .map { d("prim-$it") }
                .takeIf { p -> p.all { it > 0.0 } }
            return SourceColor(prim, trc, d("min-luma"), d("max-luma"), d("max-cll"), d("max-fall"), mastering)
        }
    }
}

/**
 * What the video is rendered as and described to the compositor as.
 *
 * Worked out the way standalone mpv derives its swapchain hint with
 * target-colorspace-hint-mode=source (mppl_video_get_target_hint): the source,
 * with the user's --target-prim/--target-trc/--target-peak over it. The render
 * API has no hint, so the host fills the options the user left auto and
 * describes the result itself, as mpv's set_color_management does.
 */
data class VideoColor(
    val prim: String,
    val trc: String,
    val minLuma: Double,
    val maxLuma: Double,
    val maxCll: Double,
    val maxFall: Double,
    val mastering: List<Double>?,
) {
    val isHdr: Boolean get() = trc == "pq" || trc == "hlg"

    /** The Wayland description, or null when the compositor has no name for these. */
    fun description(): VideoSubsurface.Description? {
        val p = PRIMARIES[prim] ?: return null
        val t = TRANSFERS[trc] ?: return null
        return VideoSubsurface.Description(
            primaries = p,
            transfer = t,
            pq = trc == "pq",
            minLum = (minLuma * 10000).roundToInt(),
            maxLum = maxLuma.roundToInt(),
            maxCll = maxCll.roundToInt(),
            maxFall = maxFall.roundToInt(),
            mastering = mastering?.map { (it * 1_000_000).roundToInt() },
        )
    }

    companion object {
        fun of(source: SourceColor, userPrim: String, userTrc: String, userPeak: String?): VideoColor {
            val trc = userTrc.takeUnless { it == "auto" } ?: source.trc
            val sourcePeak = source.maxLuma.takeIf { it > 0 } ?: if (source.trc == "pq") 10000.0 else 1000.0
            val maxLuma = userPeak?.toDoubleOrNull()?.takeIf { it > 0 } ?: sourcePeak
            var maxCll = source.maxCll.takeIf { it > 0 } ?: maxLuma
            var maxFall = source.maxFall
            if (sourcePeak > maxLuma) {
                // Tone mapped: nothing brighter than the target leaves mpv.
                if (maxLuma < maxCll) maxCll = maxLuma
                maxFall = 0.0
            }
            if (maxFall > maxCll) maxFall = 0.0
            return VideoColor(
                prim = userPrim.takeUnless { it == "auto" } ?: source.prim,
                trc = trc,
                minLuma = source.minLuma,
                maxLuma = maxLuma,
                maxCll = maxCll,
                maxFall = maxFall,
                mastering = source.mastering,
            )
        }

        // mpv's names to wp_color_manager_v1's, as wayland_common.c maps them.
        private val PRIMARIES = mapOf(
            "bt.709" to 1, "bt.470m" to 2, "bt.601-625" to 3, "bt.601-525" to 4, "film-c" to 5,
            "bt.2020" to 6, "dci-p3" to 8, "display-p3" to 9, "adobe" to 10,
        )
        private val TRANSFERS = mapOf(
            "bt.1886" to 1, "gamma2.2" to 2, "gamma2.8" to 3, "linear" to 5, "srgb" to 9,
            "pq" to 11, "st428" to 12, "hlg" to 13,
        )
    }
}
