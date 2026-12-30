package com.litetv.iptv.data

data class Channel(
    val id: String,
    val number: Int,
    val name: String,
    val group: String,
    val logoUrl: String = "",
    val tvgId: String = "",
    val url: String,
    val userAgent: String = "",
    val referrer: String = "",
    val origin: String = "",
    val headers: Map<String, String> = emptyMap(),
    val manifestType: String = "",
    val licenseType: String = "",
    val licenseKey: String = ""
) {
    val isUdp: Boolean
        get() = url.startsWith("udp://", ignoreCase = true) ||
                url.startsWith("rtp://", ignoreCase = true)

    val isDash: Boolean
        get() = manifestType.equals("mpd", ignoreCase = true) ||
                manifestType.equals("dash", ignoreCase = true) ||
                url.contains(".mpd", ignoreCase = true) ||
                url.contains("mpd.php", ignoreCase = true) ||
                url.contains("Live_DASH", ignoreCase = true)

    val isClearKey: Boolean
        get() = licenseType.contains("clearkey", ignoreCase = true)

    val isWidevine: Boolean
        get() = licenseType.contains("widevine", ignoreCase = true)

    val protocolBadge: String
        get() = when {
            isUdp -> "UDP"
            isDash && isClearKey -> "MPD•K"
            isDash && isWidevine -> "MPD•W"
            isDash -> "MPD"
            url.contains(".m3u8", ignoreCase = true) -> "HLS"
            url.startsWith("rtsp://", ignoreCase = true) -> "RTSP"
            else -> "LIVE"
        }
}

data class PlaylistResult(
    val channels: List<Channel>,
    val epgUrls: List<String>
)

data class PlaylistSource(
    val id: String,
    val name: String,
    val type: SourceType,
    val uri: String,
    val epgUrl: String = ""
) {
    enum class SourceType { ASSET, URL, FILE }
}

data class EpgProgram(
    val channelId: String,
    val title: String,
    val description: String = "",
    val startMs: Long,
    val endMs: Long
) {
    fun progressPercent(nowMs: Long): Int {
        if (endMs <= startMs) return 0
        val p = ((nowMs - startMs) * 100L / (endMs - startMs)).toInt()
        return p.coerceIn(0, 100)
    }
}

data class RecentChannelRecord(
    val id: String,
    val name: String,
    val group: String,
    val logoUrl: String,
    val tvgId: String,
    val url: String,
    val playedAtMs: Long
)
