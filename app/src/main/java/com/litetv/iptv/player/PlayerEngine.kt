package com.litetv.iptv.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import com.litetv.iptv.data.Channel
import com.litetv.iptv.data.M3uParser
import okhttp3.OkHttpClient

data class StreamTechInfo(
    val width: Int = 0,
    val height: Int = 0,
    val fps: Float = 0f,
    val videoCodec: String = "",
    val audioCodec: String = "",
    val bitrateKbps: Int = 0
) {
    fun formatSummary(): String {
        val parts = mutableListOf<String>()
        if (height > 0) parts.add("${height}p")
        if (fps > 1f) parts.add("${fps.toInt()}fps")
        if (videoCodec.isNotEmpty()) parts.add(videoCodec)
        if (audioCodec.isNotEmpty()) parts.add(audioCodec)
        return parts.joinToString(" • ")
    }
}

data class TrackOption(
    val label: String,
    val groupIndex: Int,
    val trackIndex: Int,
    val isSelected: Boolean,
    val isAuto: Boolean = false
)

@OptIn(UnstableApi::class)
class PlayerEngine(
    private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val bufferProfile: Int = 0
) {
    val trackSelector = DefaultTrackSelector(context).apply {
        setParameters(
            buildUponParameters()
                .setTunnelingEnabled(false)
                .setAllowVideoMixedMimeTypeAdaptiveness(true)
                .setAllowAudioMixedMimeTypeAdaptiveness(true)
        )
    }

    val player: ExoPlayer

    init {
        val (minBuf, maxBuf, startBuf, rebuf) = when (bufferProfile) {
            1 -> intArrayOf(5_000, 30_000, 2_000, 3_000)   // Balanced
            2 -> intArrayOf(10_000, 50_000, 3_500, 5_000)  // Large
            else -> intArrayOf(2_500, 18_000, 1_200, 2_000) // Fast zapping
        }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(minBuf, maxBuf, startBuf, rebuf)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        // [v1.0.3] Dùng EXTENSION_RENDERER_MODE_ON: ưu tiên hardware decoder trên TV,
        // tự fallback sang FFmpegAudioRenderer (MP2/AC3/EAC3...) trên điện thoại
        val renderersFactory = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)

        player = ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            // [v1.0.3] Bật quản lý AudioFocus chuẩn cho điện thoại & Android TV
            .setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ true)
            .build()
            .apply {
                playWhenReady = true
            }
    }

    fun playChannel(channel: Channel, udpxyBaseUrl: String = "") {
        val effectiveUrl = resolveEffectiveUrl(channel, udpxyBaseUrl)
        val mediaSource = buildMediaSource(channel, effectiveUrl)
        player.stop()
        player.setMediaSource(mediaSource)
        player.prepare()
        player.playWhenReady = true
    }

    private fun resolveEffectiveUrl(channel: Channel, udpxyBaseUrl: String): String {
        if (channel.isUdp && udpxyBaseUrl.isNotBlank()) {
            val hostPort = channel.url
                .removePrefix("udp://")
                .removePrefix("UDP://")
                .removePrefix("rtp://")
                .removePrefix("RTP://")
                .removePrefix("@")
            return "${udpxyBaseUrl.trimEnd('/')}/udp/$hostPort"
        }
        return channel.url
    }

    private fun buildMediaSource(channel: Channel, url: String): MediaSource {
        // 1. Direct Multicast / Unicast UDP MPEG-TS
        if (url.startsWith("udp://", ignoreCase = true) || url.startsWith("rtp://", ignoreCase = true)) {
            val udpFactory = MulticastUdpDataSource.Factory(context)
            val extractorsFactory = DefaultExtractorsFactory()
                .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
                .setConstantBitrateSeekingEnabled(true)
            val item = MediaItem.Builder()
                .setUri(Uri.parse(url))
                .setMimeType(MimeTypes.VIDEO_MP2T)
                .build()
            return ProgressiveMediaSource.Factory(udpFactory, extractorsFactory)
                .createMediaSource(item)
        }

        // 2. RTSP
        if (url.startsWith("rtsp://", ignoreCase = true)) {
            return RtspMediaSource.Factory()
                .setForceUseRtpTcp(true)
                .createMediaSource(MediaItem.fromUri(url))
        }

        // 3. HTTP(S): DASH (MPD) / HLS / Progressive
        val headers = LinkedHashMap<String, String>()
        headers.putAll(channel.headers)
        val ua = channel.userAgent.ifBlank { "Dalvik/2.1.0" }
        headers["User-Agent"] = ua
        if (channel.referrer.isNotBlank()) headers["Referer"] = channel.referrer
        if (channel.origin.isNotBlank()) headers["Origin"] = channel.origin

        val httpFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent(ua)
            .setDefaultRequestProperties(headers)

        val drmProvider = buildDrmSessionManagerProvider(channel, httpFactory)

        val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(url))

        return when {
            channel.isDash -> {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
                val dashFactory = DashMediaSource.Factory(httpFactory)
                if (drmProvider != null) {
                    dashFactory.setDrmSessionManagerProvider(drmProvider)
                }
                dashFactory.createMediaSource(mediaItemBuilder.build())
            }

            url.contains(".m3u8", ignoreCase = true) ||
                    channel.manifestType.equals("hls", ignoreCase = true) -> {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
                val hlsFactory = HlsMediaSource.Factory(httpFactory)
                    .setAllowChunklessPreparation(true)
                if (drmProvider != null) {
                    hlsFactory.setDrmSessionManagerProvider(drmProvider)
                }
                hlsFactory.createMediaSource(mediaItemBuilder.build())
            }

            else -> {
                val defaultFactory = DefaultMediaSourceFactory(httpFactory)
                if (drmProvider != null) {
                    defaultFactory.setDrmSessionManagerProvider(drmProvider)
                }
                defaultFactory.createMediaSource(mediaItemBuilder.build())
            }
        }
    }

    private fun buildDrmSessionManagerProvider(
        channel: Channel,
        httpFactory: OkHttpDataSource.Factory
    ): DrmSessionManagerProvider? {
        if (channel.licenseKey.isBlank()) return null

        if (channel.isClearKey) {
            val key = channel.licenseKey.trim()
            val callback = if (key.startsWith("http://", true) || key.startsWith("https://", true)) {
                HttpMediaDrmCallback(key, httpFactory)
            } else {
                val jwkJson = M3uParser.buildClearKeyJson(key) ?: return null
                LocalMediaDrmCallback(jwkJson.toByteArray(Charsets.UTF_8))
            }
            val drmManager: DrmSessionManager = DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .setMultiSession(false)
                .build(callback)
            return DrmSessionManagerProvider { drmManager }
        }

        if (channel.isWidevine) {
            val callback = HttpMediaDrmCallback(channel.licenseKey.trim(), httpFactory)
            val drmManager: DrmSessionManager = DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .setMultiSession(true)
                .build(callback)
            return DrmSessionManagerProvider { drmManager }
        }

        return null
    }

    fun getCurrentTechInfo(): StreamTechInfo {
        val vFmt = player.videoFormat
        val aFmt = player.audioFormat
        return StreamTechInfo(
            width = vFmt?.width?.takeIf { it > 0 } ?: 0,
            height = vFmt?.height?.takeIf { it > 0 } ?: 0,
            fps = vFmt?.frameRate?.takeIf { it > 0f } ?: 0f,
            videoCodec = shortCodec(vFmt?.sampleMimeType),
            audioCodec = shortCodec(aFmt?.sampleMimeType),
            bitrateKbps = ((vFmt?.bitrate ?: 0) / 1000).coerceAtLeast(0)
        )
    }

    // [v1.0.3] Bổ sung nhận diện đầy đủ nhãn codec âm thanh (MP2, MP1, DTS, FLAC...) cho luồng UDP 8.5Mbps
    private fun shortCodec(mime: String?): String = when (mime) {
        null -> ""
        MimeTypes.VIDEO_H264 -> "H.264"
        MimeTypes.VIDEO_H265 -> "HEVC"
        MimeTypes.VIDEO_VP9 -> "VP9"
        MimeTypes.VIDEO_AV1 -> "AV1"
        MimeTypes.VIDEO_MPEG2 -> "MPEG2"
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_AC3 -> "AC3"
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "EAC3"
        MimeTypes.AUDIO_MPEG -> "MP3"
        MimeTypes.AUDIO_MPEG_L2 -> "MP2"
        MimeTypes.AUDIO_MPEG_L1 -> "MP1"
        MimeTypes.AUDIO_OPUS -> "Opus"
        MimeTypes.AUDIO_DTS -> "DTS"
        MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
        MimeTypes.AUDIO_FLAC -> "FLAC"
        else -> mime.substringAfter("/", "").uppercase().take(8)
    }

    fun getTrackOptions(trackType: @C.TrackType Int): List<TrackOption> {
        val tracks = player.currentTracks
        val result = mutableListOf<TrackOption>()
        val hasManualOverride = trackSelector.parameters.overrides.values.any { it.type == trackType }
        result.add(TrackOption(label = "Tự động (Auto)", groupIndex = -1, trackIndex = -1, isSelected = !hasManualOverride, isAuto = true))

        tracks.groups.forEachIndexed { gIdx, group ->
            if (group.type == trackType) {
                for (tIdx in 0 until group.length) {
                    if (!group.isTrackSupported(tIdx)) continue
                    val fmt: Format = group.getTrackFormat(tIdx)
                    val label = when (trackType) {
                        C.TRACK_TYPE_VIDEO -> {
                            val res = if (fmt.height > 0) "${fmt.width}x${fmt.height}" else "Video ${tIdx + 1}"
                            val fps = if (fmt.frameRate > 0) " ${fmt.frameRate.toInt()}fps" else ""
                            val kbps = if (fmt.bitrate > 0) " (${fmt.bitrate / 1000} kbps)" else ""
                            "$res$fps$kbps"
                        }

                        C.TRACK_TYPE_AUDIO -> {
                            val lang = fmt.language?.uppercase() ?: "Track ${tIdx + 1}"
                            val codec = shortCodec(fmt.sampleMimeType)
                            val ch = if (fmt.channelCount > 0) " ${fmt.channelCount}ch" else ""
                            listOf(lang, codec, ch.trim()).filter { it.isNotEmpty() }.joinToString(" • ")
                        }

                        else -> {
                            fmt.label ?: fmt.language?.uppercase() ?: "Phụ đề ${tIdx + 1}"
                        }
                    }
                    result.add(
                        TrackOption(
                            label = label,
                            groupIndex = gIdx,
                            trackIndex = tIdx,
                            isSelected = hasManualOverride && group.isTrackSelected(tIdx)
                        )
                    )
                }
            }
        }
        return result
    }

    fun selectTrack(trackType: @C.TrackType Int, option: TrackOption) {
        val builder = trackSelector.buildUponParameters()
        if (option.isAuto) {
            builder.clearOverridesOfType(trackType)
            builder.setTrackTypeDisabled(trackType, false)
        } else {
            val groups = player.currentTracks.groups
            if (option.groupIndex in groups.indices) {
                val mediaTrackGroup = groups[option.groupIndex].mediaTrackGroup
                builder.setTrackTypeDisabled(trackType, false)
                builder.setOverrideForType(TrackSelectionOverride(mediaTrackGroup, listOf(option.trackIndex)))
            }
        }
        trackSelector.setParameters(builder.build())
    }

    fun release() {
        player.release()
    }

    companion object {
        fun friendlyError(error: PlaybackException): String {
            return when (error.errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                    "Mất kết nối mạng hoặc luồng không phản hồi"

                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                    "Máy chủ từ chối kết nối (HTTP Error)"

                PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED,
                PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
                PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION ->
                    "Lỗi giải mã DRM / ClearKey"

                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ->
                    "Định dạng luồng không hỗ trợ hoặc link hết hạn"

                else -> error.localizedMessage ?: "Lỗi phát luồng (${error.errorCodeName})"
            }
        }
    }
}
