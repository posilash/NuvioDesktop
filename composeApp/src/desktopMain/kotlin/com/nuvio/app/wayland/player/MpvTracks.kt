package com.nuvio.app.wayland.player

import com.nuvio.app.wayland.mpv.Mpv

/** mpv's track list as the controller reads it from every desktop bridge. */
internal object MpvTracks {
    fun json(mpv: Mpv, type: String): String {
        val count = mpv.long("track-list/count") ?: return "[]"
        val isSub = type == "sub"
        val isAudio = type == "audio"
        val items = mutableListOf<String>()
        for (i in 0 until count) {
            val p = "track-list/$i"
            if (mpv.string("$p/type") != type) continue
            val id = mpv.long("$p/id") ?: continue
            val title = mpv.string("$p/title").orEmpty()
            val lang = mpv.string("$p/lang").orEmpty()
            val codec = mpv.string("$p/codec").orEmpty()
            val channels = if (isAudio) channels(mpv, p) else ""
            val base = title.ifEmpty { lang.ifEmpty { (if (isSub) "Subtitle " else "Track ") + (items.size + 1) } }
            val details = buildList {
                if (isAudio) add(channels)
                if (!isSub) add(codec)
            }.filter { it.isNotEmpty() && it != "unknown" && it !in base }
            val label = if (details.isEmpty()) base else "$base (${details.joinToString(", ")})"
            items += buildString {
                append("{\"index\":").append(items.size)
                append(",\"id\":\"").append(id).append('"')
                append(",\"label\":").append(quote(label))
                append(",\"language\":").append(quote(lang))
                append(",\"codec\":").append(quote(codec))
                append(",\"selected\":").append(mpv.flag("$p/selected") == true)
                append(",\"forced\":").append(mpv.flag("$p/forced") == true)
                append('}')
            }
        }
        return items.joinToString(",", "[", "]")
    }

    // mpv names layouts it does not know "unknownN"; the channel count reads better.
    private fun channels(mpv: Mpv, p: String): String {
        val layout = mpv.string("$p/demux-channels").orEmpty()
        if (layout.isNotEmpty() && !layout.startsWith("unknown")) {
            return when (layout) {
                "mono" -> "Mono"
                "stereo" -> "Stereo"
                else -> layout
            }
        }
        return when (val n = mpv.long("$p/demux-channel-count") ?: 0L) {
            1L -> "Mono"
            2L -> "Stereo"
            6L -> "5.1"
            8L -> "7.1"
            0L -> ""
            else -> "${n}ch"
        }
    }

    fun quote(value: String): String = buildString(value.length + 2) {
        append('"')
        for (c in value) {
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c < ' ' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
        append('"')
    }
}
