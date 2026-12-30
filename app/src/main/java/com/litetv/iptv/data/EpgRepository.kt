package com.litetv.iptv.data

import android.content.Context
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

class EpgRepository(
    private val context: Context,
    private val client: OkHttpClient
) {
    private val programsByChannel = ConcurrentHashMap<String, List<EpgProgram>>()
    private val cacheFile = File(context.cacheDir, "epg_cache.xml")

    @Volatile
    var isLoaded: Boolean = false
        private set

    fun getCurrentProgram(tvgId: String, nowMs: Long = System.currentTimeMillis()): EpgProgram? {
        if (tvgId.isBlank()) return null
        val list = programsByChannel[tvgId.lowercase()] ?: return null
        return list.firstOrNull { nowMs in it.startMs until it.endMs }
    }

    fun getNextProgram(tvgId: String, nowMs: Long = System.currentTimeMillis()): EpgProgram? {
        if (tvgId.isBlank()) return null
        val list = programsByChannel[tvgId.lowercase()] ?: return null
        return list.firstOrNull { it.startMs >= nowMs }
    }

    fun getUpcomingPrograms(tvgId: String, nowMs: Long = System.currentTimeMillis(), limit: Int = 8): List<EpgProgram> {
        if (tvgId.isBlank()) return emptyList()
        val list = programsByChannel[tvgId.lowercase()] ?: return emptyList()
        return list.filter { it.endMs > nowMs }.take(limit)
    }

    suspend fun loadEpg(urls: List<String>, forceRefresh: Boolean = false): Int = withContext(Dispatchers.IO) {
        if (urls.isEmpty()) return@withContext 0

        if (!forceRefresh && cacheFile.exists() && cacheFile.length() > 0) {
            val ageMs = System.currentTimeMillis() - cacheFile.lastModified()
            if (ageMs < 6 * 60 * 60 * 1000L) {
                runCatching {
                    FileInputStream(cacheFile).use { parseXmltv(it) }
                    isLoaded = true
                    return@withContext programsByChannel.size
                }
            }
        }

        val targetUrl = urls.first()
        try {
            val req = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", "Dalvik/2.1.0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("EPG HTTP ${resp.code}")
                val body = resp.body ?: error("Empty EPG")
                val rawStream = BufferedInputStream(body.byteStream())
                val isGzip = targetUrl.endsWith(".gz", ignoreCase = true) || isGzipStream(rawStream)
                val xmlStream: InputStream = if (isGzip) GZIPInputStream(rawStream) else rawStream

                // Save unpacked XML to cache then parse
                cacheFile.outputStream().use { out -> xmlStream.copyTo(out) }
                FileInputStream(cacheFile).use { parseXmltv(it) }
                isLoaded = true
                return@withContext programsByChannel.size
            }
        } catch (_: Exception) {
            if (cacheFile.exists() && cacheFile.length() > 0) {
                runCatching {
                    FileInputStream(cacheFile).use { parseXmltv(it) }
                    isLoaded = true
                }
            }
            return@withContext programsByChannel.size
        }
    }

    private fun isGzipStream(stream: BufferedInputStream): Boolean {
        stream.mark(2)
        val b1 = stream.read()
        val b2 = stream.read()
        stream.reset()
        return b1 == 0x1f && b2 == 0x8b
    }

    private fun parseXmltv(inputStream: InputStream) {
        val now = System.currentTimeMillis()
        val windowStart = now - 2 * 60 * 60 * 1000L
        val windowEnd = now + 18 * 60 * 60 * 1000L

        val tempMap = HashMap<String, MutableList<EpgProgram>>()
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(inputStream, "UTF-8")

        var eventType = parser.eventType
        var currentChannelId = ""
        var currentStart = 0L
        var currentStop = 0L
        var currentTitle = ""
        var currentDesc = ""
        var inProgramme = false
        var keepCurrent = false

        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "programme" -> {
                            inProgramme = true
                            currentChannelId = parser.getAttributeValue(null, "channel")?.trim()?.lowercase().orEmpty()
                            currentStart = parseXmltvTime(parser.getAttributeValue(null, "start"))
                            currentStop = parseXmltvTime(parser.getAttributeValue(null, "stop"))
                            currentTitle = ""
                            currentDesc = ""
                            keepCurrent = currentChannelId.isNotEmpty() &&
                                    currentStop > windowStart &&
                                    currentStart < windowEnd &&
                                    currentStop > currentStart
                        }

                        "title" -> if (inProgramme && keepCurrent && currentTitle.isEmpty()) {
                            currentTitle = runCatching { parser.nextText().trim() }.getOrDefault("")
                        }

                        "desc" -> if (inProgramme && keepCurrent && currentDesc.isEmpty()) {
                            currentDesc = runCatching { parser.nextText().trim() }.getOrDefault("")
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "programme" && inProgramme) {
                        if (keepCurrent && currentTitle.isNotEmpty()) {
                            val list = tempMap.getOrPut(currentChannelId) { mutableListOf() }
                            list.add(
                                EpgProgram(
                                    channelId = currentChannelId,
                                    title = currentTitle,
                                    description = currentDesc,
                                    startMs = currentStart,
                                    endMs = currentStop
                                )
                            )
                        }
                        inProgramme = false
                        keepCurrent = false
                    }
                }
            }
            eventType = parser.next()
        }

        programsByChannel.clear()
        tempMap.forEach { (k, v) ->
            v.sortBy { it.startMs }
            programsByChannel[k] = v
        }
    }

    private fun parseXmltvTime(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        val cleaned = raw.trim()
        return try {
            val fmt = if (cleaned.length >= 19) {
                SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
            } else {
                SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
                }
            }
            fmt.parse(cleaned)?.time ?: 0L
        } catch (_: Exception) {
            try {
                SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
                }.parse(cleaned.take(14))?.time ?: 0L
            } catch (_: Exception) {
                0L
            }
        }
    }
}
