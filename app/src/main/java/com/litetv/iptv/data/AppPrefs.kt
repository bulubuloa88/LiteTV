package com.litetv.iptv.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

class AppPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("litetv_prefs", Context.MODE_PRIVATE)

    var activePlaylistId: String
        get() = prefs.getString(KEY_ACTIVE_PLAYLIST, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_PLAYLIST, value).apply()

    var lastChannelId: String
        get() = prefs.getString(KEY_LAST_CHANNEL_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_CHANNEL_ID, value).apply()

    var udpxyUrl: String
        get() = prefs.getString(KEY_UDPXY_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_UDPXY_URL, value.trim().trimEnd('/')).apply()

    var aspectRatioMode: Int
        get() = prefs.getInt(KEY_ASPECT_MODE, 0) // 0=Fit, 1=Fill, 2=Zoom
        set(value) = prefs.edit().putInt(KEY_ASPECT_MODE, value).apply()

    var bufferProfile: Int
        get() = prefs.getInt(KEY_BUFFER_PROFILE, 0) // 0=Fast, 1=Balanced, 2=Large
        set(value) = prefs.edit().putInt(KEY_BUFFER_PROFILE, value).apply()

    var autoPlayOnStart: Boolean
        get() = prefs.getBoolean(KEY_AUTO_PLAY, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_PLAY, value).apply()

    var tvHomeChannelId: Long
        get() = prefs.getLong(KEY_HOME_CHANNEL_ID, -1L)
        set(value) = prefs.edit().putLong(KEY_HOME_CHANNEL_ID, value).apply()

    var homeChannelSource: Int
        get() = prefs.getInt(KEY_HOME_CHANNEL_SOURCE, HOME_SOURCE_RECENT)
        set(value) = prefs.edit().putInt(KEY_HOME_CHANNEL_SOURCE, value).apply()

    fun getFavorites(): Set<String> {
        return prefs.getStringSet(KEY_FAVORITES, emptySet())?.toSet() ?: emptySet()
    }

    fun getFavoriteRecords(): List<RecentChannelRecord> {
        val raw = prefs.getString(KEY_FAVORITE_RECORDS, null) ?: return emptyList()
        return parseRecordsJson(raw)
    }

    fun toggleFavorite(channel: Channel): Boolean {
        val current = getFavorites().toMutableSet()
        val records = getFavoriteRecords().filter { it.id != channel.id }.toMutableList()
        val added = if (current.contains(channel.id)) {
            current.remove(channel.id)
            false
        } else {
            current.add(channel.id)
            records.add(
                0,
                RecentChannelRecord(
                    id = channel.id,
                    name = channel.name,
                    group = channel.group,
                    logoUrl = channel.logoUrl,
                    tvgId = channel.tvgId,
                    url = channel.url,
                    playedAtMs = System.currentTimeMillis()
                )
            )
            true
        }
        prefs.edit()
            .putStringSet(KEY_FAVORITES, current)
            .putString(KEY_FAVORITE_RECORDS, serializeRecordsJson(records))
            .apply()
        return added
    }

    fun getRecentChannels(): List<RecentChannelRecord> {
        val raw = prefs.getString(KEY_RECENT_CHANNELS, null) ?: return emptyList()
        return parseRecordsJson(raw)
    }

    private fun parseRecordsJson(raw: String): List<RecentChannelRecord> {
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                RecentChannelRecord(
                    id = obj.optString("id"),
                    name = obj.optString("name"),
                    group = obj.optString("group"),
                    logoUrl = obj.optString("logoUrl"),
                    tvgId = obj.optString("tvgId"),
                    url = obj.optString("url"),
                    playedAtMs = obj.optLong("playedAtMs")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun serializeRecordsJson(list: List<RecentChannelRecord>): String {
        val arr = JSONArray()
        list.forEach { r ->
            arr.put(JSONObject().apply {
                put("id", r.id)
                put("name", r.name)
                put("group", r.group)
                put("logoUrl", r.logoUrl)
                put("tvgId", r.tvgId)
                put("url", r.url)
                put("playedAtMs", r.playedAtMs)
            })
        }
        return arr.toString()
    }

    fun addRecentChannel(channel: Channel) {
        val list = getRecentChannels().filter { it.id != channel.id }.toMutableList()
        list.add(
            0,
            RecentChannelRecord(
                id = channel.id,
                name = channel.name,
                group = channel.group,
                logoUrl = channel.logoUrl,
                tvgId = channel.tvgId,
                url = channel.url,
                playedAtMs = System.currentTimeMillis()
            )
        )
        val trimmed = list.take(MAX_RECENT)
        val arr = JSONArray()
        trimmed.forEach { r ->
            arr.put(JSONObject().apply {
                put("id", r.id)
                put("name", r.name)
                put("group", r.group)
                put("logoUrl", r.logoUrl)
                put("tvgId", r.tvgId)
                put("url", r.url)
                put("playedAtMs", r.playedAtMs)
            })
        }
        prefs.edit().putString(KEY_RECENT_CHANNELS, arr.toString()).apply()
    }

    fun getPlaylists(): List<PlaylistSource> {
        val raw = prefs.getString(KEY_PLAYLISTS, null)
        val list = mutableListOf<PlaylistSource>()
        if (!raw.isNullOrBlank()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val typeStr = obj.optString("type", "URL")
                    val type = runCatching { PlaylistSource.SourceType.valueOf(typeStr) }
                        .getOrDefault(PlaylistSource.SourceType.URL)
                    if (type == PlaylistSource.SourceType.ASSET) continue
                    list.add(
                        PlaylistSource(
                            id = obj.optString("id"),
                            name = obj.optString("name"),
                            type = type,
                            uri = obj.optString("uri"),
                            epgUrl = obj.optString("epgUrl")
                        )
                    )
                }
            } catch (_: Exception) {
            }
        }
        return list
    }

    fun savePlaylists(list: List<PlaylistSource>) {
        val arr = JSONArray()
        list.forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("type", p.type.name)
                put("uri", p.uri)
                put("epgUrl", p.epgUrl)
            })
        }
        prefs.edit().putString(KEY_PLAYLISTS, arr.toString()).apply()
    }

    fun addPlaylist(source: PlaylistSource) {
        val list = getPlaylists().filter { it.id != source.id }.toMutableList()
        list.add(source)
        savePlaylists(list)
        activePlaylistId = source.id
    }

    fun removePlaylist(id: String) {
        val list = getPlaylists().filter { it.id != id }
        savePlaylists(list)
        if (activePlaylistId == id) {
            activePlaylistId = list.firstOrNull()?.id ?: ""
        }
    }

    companion object {
        const val DEFAULT_PLAYLIST_ID = "builtin_vtv_m3u"
        const val HOME_SOURCE_RECENT = 0
        const val HOME_SOURCE_FAVORITES = 1
        private const val MAX_RECENT = 20
        private const val KEY_ACTIVE_PLAYLIST = "active_playlist_id"
        private const val KEY_LAST_CHANNEL_ID = "last_channel_id"
        private const val KEY_FAVORITES = "favorite_channel_ids"
        private const val KEY_FAVORITE_RECORDS = "favorite_channel_records_json"
        private const val KEY_RECENT_CHANNELS = "recent_channels_json"
        private const val KEY_PLAYLISTS = "playlists_json"
        private const val KEY_UDPXY_URL = "udpxy_url"
        private const val KEY_ASPECT_MODE = "aspect_mode"
        private const val KEY_BUFFER_PROFILE = "buffer_profile"
        private const val KEY_AUTO_PLAY = "auto_play_on_start"
        private const val KEY_HOME_CHANNEL_ID = "tv_home_channel_id"
        private const val KEY_HOME_CHANNEL_SOURCE = "tv_home_channel_source"

        fun defaultPlaylist() = PlaylistSource(
            id = DEFAULT_PLAYLIST_ID,
            name = "VTV.m3u (Mặc định)",
            type = PlaylistSource.SourceType.ASSET,
            uri = "VTV.m3u"
        )
    }
}
