package com.litetv.iptv

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.litetv.iptv.data.AppPrefs
import com.litetv.iptv.data.EpgRepository
import com.litetv.iptv.data.PlaylistRepository
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class LiteTvApp : Application(), ImageLoaderFactory {

    lateinit var okHttpClient: OkHttpClient
        private set
    lateinit var prefs: AppPrefs
        private set
    lateinit var playlistRepository: PlaylistRepository
        private set
    lateinit var epgRepository: EpgRepository
        private set

    override fun onCreate() {
        super.onCreate()
        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()

        prefs = AppPrefs(this)
        playlistRepository = PlaylistRepository(this, okHttpClient)
        epgRepository = EpgRepository(this, okHttpClient)
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient(okHttpClient)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.15)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("logo_cache"))
                    .maxSizeBytes(32L * 1024 * 1024)
                    .build()
            }
            .crossfade(false)
            .build()
    }
}
