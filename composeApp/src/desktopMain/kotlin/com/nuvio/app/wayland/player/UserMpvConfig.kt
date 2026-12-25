package com.nuvio.app.wayland.player

import java.io.File

/** The user's mpv.conf, where standalone mpv looks for it: $MPV_HOME, then the XDG config directory, then ~/.mpv. */
internal object UserMpvConfig {
    val file: File?
        get() {
            val home = System.getProperty("user.home")
            val xdg = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.startsWith("/") } ?: "$home/.config"
            return listOfNotNull(
                System.getenv("MPV_HOME")?.takeIf { it.isNotEmpty() },
                "$xdg/mpv",
                "$home/.mpv",
            ).map { File(it, "mpv.conf") }.firstOrNull(File::isFile)
        }
}
