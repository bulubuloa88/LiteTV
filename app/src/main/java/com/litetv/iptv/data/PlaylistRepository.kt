package com.litetv.iptv.data

import android.content.Context
import android.net.Uri
import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

class PlaylistRepository(
    private val context: Context,
    private val client: OkHttpClient
) {
    private val cacheDir = File(context.filesDir, "playlists").apply { mkdirs() }

    suspend fun loadPlaylist(source: PlaylistSource, forceRefresh: Boolean = false): PlaylistResult =
        withContext(Dispatchers.IO) {
            when (source.type) {
                PlaylistSource.SourceType.ASSET -> {
                    context.assets.open(source.uri).use { M3uParser.parse(it) }
                }

                PlaylistSource.SourceType.FILE -> {
                    val uri = Uri.parse(source.uri)
                    val stream: InputStream? = if (uri.scheme == "content") {
                        context.contentResolver.openInputStream(uri)
                    } else {
                        val file = File(source.uri.removePrefix("file://"))
                        if (file.exists()) FileInputStream(file) else null
                    }
                    stream?.use { M3uParser.parse(it) }
                        ?: throw IllegalStateException("Không thể mở file playlist: ${source.uri}")
                }

                PlaylistSource.SourceType.URL -> {
                    val cacheFile = File(cacheDir, "${source.id}.m3u")
                    if (!forceRefresh && cacheFile.exists() && cacheFile.length() > 0) {
                        val ageMs = System.currentTimeMillis() - cacheFile.lastModified()
                        if (ageMs < 6 * 60 * 60 * 1000L) {
                            return@withContext FileInputStream(cacheFile).use { M3uParser.parse(it) }
                        }
                    }
                    try {
                        val req = Request.Builder()
                            .url(source.uri)
                            .header("User-Agent", "Dalvik/2.1.0")
                            .build()
                        client.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) error("HTTP ${resp.code}")
                            val bodyBytes = resp.body?.bytes() ?: error("Empty response")
                            cacheFile.writeBytes(bodyBytes)
                            bodyBytes.inputStream().use { M3uParser.parse(it) }
                        }
                    } catch (e: Exception) {
                        if (cacheFile.exists() && cacheFile.length() > 0) {
                            FileInputStream(cacheFile).use { M3uParser.parse(it) }
                        } else {
                            throw e
                        }
                    }
                }
            }
        }

    fun copyImportedFile(uri: Uri, targetId: String): File {
        val dest = File(cacheDir, "$targetId.m3u")
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        } ?: throw IllegalStateException("Không thể đọc file đã chọn")
        return dest
    }

    fun deletePlaylistCache(id: String) {
        runCatching {
            File(cacheDir, "$id.m3u").takeIf { it.exists() }?.delete()
        }
    }

    fun scanLocalM3uFiles(): List<File> {
        val found = mutableListOf<File>()
        val dirs = listOfNotNull(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            File(Environment.getExternalStorageDirectory(), "IPTV"),
            Environment.getExternalStorageDirectory()
        )
        dirs.forEach { dir ->
            if (dir.exists() && dir.isDirectory && dir.canRead()) {
                dir.listFiles()?.forEach { file ->
                    if (file.isFile && (file.name.endsWith(".m3u", true) || file.name.endsWith(".m3u8", true))) {
                        if (found.none { it.absolutePath == file.absolutePath }) {
                            found.add(file)
                        }
                    }
                }
            }
        }
        return found.sortedByDescending { it.lastModified() }
    }
}
