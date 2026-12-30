package com.litetv.iptv.tv

import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.tvprovider.media.tv.Channel
import androidx.tvprovider.media.tv.ChannelLogoUtils
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import com.litetv.iptv.R
import com.litetv.iptv.data.AppPrefs
import com.litetv.iptv.data.EpgRepository
import com.litetv.iptv.data.RecentChannelRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Manages the Android TV Home Screen Preview Channel ("Kênh đã xem gần đây" or "Kênh Yêu thích")
 * similar to OTT Navigator. Clicking a card deep-links directly into MainActivity
 * and immediately tunes to that channel.
 */
object TvHomeChannelManager {

    private const val INTERNAL_CHANNEL_ID = "litetv_recent_channels"
    private const val MAX_HOME_PROGRAMS = 15

    fun syncHomeChannelAsync(
        context: Context,
        prefs: AppPrefs,
        epgRepository: EpgRepository? = null,
        requestBrowsable: Boolean = false
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                syncHomeChannel(appContext, prefs, epgRepository, requestBrowsable)
            }
        }
    }

    fun syncHomeChannel(
        context: Context,
        prefs: AppPrefs,
        epgRepository: EpgRepository? = null,
        requestBrowsable: Boolean = false
    ): Long {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return -1L

        val isFavorites = prefs.homeChannelSource == AppPrefs.HOME_SOURCE_FAVORITES
        val channelTitle = if (isFavorites) {
            "Kênh Yêu thích"
        } else {
            context.getString(R.string.home_channel_title)
        }
        val channelDesc = if (isFavorites) {
            "Danh sách kênh IPTV yêu thích trên LiteTV"
        } else {
            context.getString(R.string.home_channel_desc)
        }

        val channelId = getOrCreateChannel(context, prefs, channelTitle, channelDesc, requestBrowsable)
        if (channelId <= 0L) return -1L

        val records: List<RecentChannelRecord> = if (isFavorites) {
            prefs.getFavoriteRecords().take(MAX_HOME_PROGRAMS)
        } else {
            prefs.getRecentChannels().take(MAX_HOME_PROGRAMS)
        }

        // Replace preview programs in this channel cleanly
        runCatching {
            context.contentResolver.delete(
                TvContractCompat.buildPreviewProgramsUriForChannel(channelId),
                null,
                null
            )
        }

        records.forEachIndexed { index, record ->
            val currentEpg = epgRepository?.getCurrentProgram(record.tvgId)
            val description = currentEpg?.title ?: record.group
            val deepLink = Uri.parse("litetv://play?id=${Uri.encode(record.id)}")
            val posterUri = if (record.logoUrl.startsWith("http", ignoreCase = true)) {
                Uri.parse(record.logoUrl)
            } else {
                Uri.parse("android.resource://${context.packageName}/${R.drawable.tv_banner}")
            }

            val program = PreviewProgram.Builder()
                .setChannelId(channelId)
                .setType(TvContractCompat.PreviewPrograms.TYPE_CHANNEL)
                .setTitle(record.name)
                .setDescription(description)
                .setPosterArtUri(posterUri)
                .setPosterArtAspectRatio(TvContractCompat.PreviewPrograms.ASPECT_RATIO_16_9)
                .setIntentUri(deepLink)
                .setInternalProviderId(record.id)
                .setLive(true)
                .setWeight(MAX_HOME_PROGRAMS - index)
                .build()

            runCatching {
                context.contentResolver.insert(
                    TvContractCompat.PreviewPrograms.CONTENT_URI,
                    program.toContentValues()
                )
            }
        }

        return channelId
    }

    private fun getOrCreateChannel(
        context: Context,
        prefs: AppPrefs,
        displayName: String,
        description: String,
        requestBrowsable: Boolean
    ): Long {
        val appLink = Uri.parse("litetv://play")
        val updatedChannel = Channel.Builder()
            .setType(TvContractCompat.Channels.TYPE_PREVIEW)
            .setDisplayName(displayName)
            .setDescription(description)
            .setAppLinkIntentUri(appLink)
            .setInternalProviderId(INTERNAL_CHANNEL_ID)
            .build()

        val savedId = prefs.tvHomeChannelId
        if (savedId > 0L && channelExists(context, savedId)) {
            runCatching {
                context.contentResolver.update(
                    TvContractCompat.buildChannelUri(savedId),
                    updatedChannel.toContentValues(),
                    null,
                    null
                )
            }
            if (requestBrowsable) {
                runCatching { TvContractCompat.requestChannelBrowsable(context, savedId) }
            }
            return savedId
        }

        findExistingChannelId(context)?.let { existingId ->
            prefs.tvHomeChannelId = existingId
            runCatching {
                context.contentResolver.update(
                    TvContractCompat.buildChannelUri(existingId),
                    updatedChannel.toContentValues(),
                    null,
                    null
                )
            }
            if (requestBrowsable) {
                runCatching { TvContractCompat.requestChannelBrowsable(context, existingId) }
            }
            return existingId
        }

        val uri = runCatching {
            context.contentResolver.insert(
                TvContractCompat.Channels.CONTENT_URI,
                updatedChannel.toContentValues()
            )
        }.getOrNull() ?: return -1L

        val channelId = ContentUris.parseId(uri)
        if (channelId > 0L) {
            prefs.tvHomeChannelId = channelId
            storeChannelLogo(context, channelId)
            runCatching { TvContractCompat.requestChannelBrowsable(context, channelId) }
        }
        return channelId
    }

    private fun channelExists(context: Context, channelId: Long): Boolean {
        val uri = TvContractCompat.buildChannelUri(channelId)
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(TvContractCompat.Channels._ID),
                null,
                null,
                null
            )?.use { it.moveToFirst() } ?: false
        }.getOrDefault(false)
    }

    private fun findExistingChannelId(context: Context): Long? {
        return runCatching {
            context.contentResolver.query(
                TvContractCompat.Channels.CONTENT_URI,
                arrayOf(
                    TvContractCompat.Channels._ID,
                    TvContractCompat.Channels.COLUMN_INTERNAL_PROVIDER_ID
                ),
                null,
                null,
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val internalId = cursor.getString(1)
                    if (internalId == INTERNAL_CHANNEL_ID) {
                        return@use cursor.getLong(0)
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun storeChannelLogo(context: Context, channelId: Long) {
        runCatching {
            val drawable = ContextCompat.getDrawable(context, R.drawable.ic_launcher_tv) ?: return
            val bmp = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            ChannelLogoUtils.storeChannelLogo(context, channelId, bmp)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == TvContractCompat.ACTION_INITIALIZE_PROGRAMS
        ) {
            val prefs = AppPrefs(context.applicationContext)
            TvHomeChannelManager.syncHomeChannelAsync(context.applicationContext, prefs)
        }
    }
}
