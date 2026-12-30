package com.litetv.iptv.data

import android.util.Base64
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.security.MessageDigest

object M3uParser {

    private val ATTR_REGEX = Regex("""([a-zA-Z0-9_-]+)\s*=\s*"([^"]*)"""")

    fun parse(inputStream: InputStream): PlaylistResult {
        val channels = mutableListOf<Channel>()
        val epgUrls = linkedSetOf<String>()

        var currentName = ""
        var currentGroup = "Chung"
        var currentLogo = ""
        var currentTvgId = ""
        var currentChNo = 0
        var currentUserAgent = ""
        var currentReferrer = ""
        var currentOrigin = ""
        var currentHeaders = mutableMapOf<String, String>()
        var currentManifestType = ""
        var currentLicenseType = ""
        var currentLicenseKey = ""
        var hasExtInf = false

        BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
            var rawLine: String?
            while (reader.readLine().also { rawLine = it } != null) {
                val line = rawLine?.trim()?.removePrefix("\uFEFF") ?: continue
                if (line.isEmpty()) continue

                when {
                    line.startsWith("#EXTM3U", ignoreCase = true) -> {
                        val attrs = parseAttributes(line)
                        val urlTvg = attrs["url-tvg"] ?: attrs["x-tvg-url"] ?: attrs["tvg-url"]
                        if (!urlTvg.isNullOrBlank()) {
                            urlTvg.split(",", " ").map { it.trim() }
                                .filter { it.startsWith("http", ignoreCase = true) }
                                .forEach { epgUrls.add(it) }
                        }
                    }

                    line.startsWith("#EXTINF:", ignoreCase = true) -> {
                        hasExtInf = true
                        val commaIdx = findTitleCommaIndex(line)
                        val headerPart = if (commaIdx >= 0) line.substring(0, commaIdx) else line
                        currentName = if (commaIdx >= 0) line.substring(commaIdx + 1).trim() else ""

                        val attrs = parseAttributes(headerPart)
                        currentTvgId = attrs["tvg-id"].orEmpty().trim()
                        currentLogo = attrs["tvg-logo"].orEmpty().trim()
                        currentGroup = attrs["group-title"]?.trim().takeIf { !it.isNullOrEmpty() } ?: "Chung"
                        currentChNo = attrs["tvg-chno"]?.trim()?.toIntOrNull() ?: 0
                        if (currentName.isEmpty()) {
                            currentName = attrs["tvg-name"].orEmpty().trim()
                        }
                    }

                    line.startsWith("#EXTGRP:", ignoreCase = true) -> {
                        val grp = line.substringAfter(":").trim()
                        if (grp.isNotEmpty()) currentGroup = grp
                    }

                    line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                        val opt = line.substringAfter(":").trim()
                        val eqIdx = opt.indexOf('=')
                        if (eqIdx > 0) {
                            val key = opt.substring(0, eqIdx).trim().lowercase()
                            val value = opt.substring(eqIdx + 1).trim()
                            when (key) {
                                "http-user-agent" -> currentUserAgent = value
                                "http-referrer", "http-referer" -> currentReferrer = value
                                "http-origin" -> currentOrigin = value
                            }
                        }
                    }

                    line.startsWith("#KODIPROP:", ignoreCase = true) -> {
                        val prop = line.substringAfter(":").trim()
                        val eqIdx = prop.indexOf('=')
                        if (eqIdx > 0) {
                            val key = prop.substring(0, eqIdx).trim().lowercase()
                            val value = prop.substring(eqIdx + 1).trim()
                            // Tolerates typos like "inpustream.adaptive.manifest_type"
                            when {
                                key.endsWith("manifest_type") -> currentManifestType = value
                                key.endsWith("license_type") -> currentLicenseType = value
                                key.endsWith("license_key") -> currentLicenseKey = value
                                key.endsWith("stream_headers") -> parseStreamHeaders(value, currentHeaders)
                            }
                        }
                    }

                    line.startsWith("#") -> {
                        // Ignore comments / section dividers
                    }

                    else -> {
                        val url = line
                        if (url.contains("://")) {
                            val number = if (currentChNo > 0) currentChNo else channels.size + 1
                            val finalName = currentName.ifBlank { "Kênh $number" }
                            val idSource = if (currentTvgId.isNotBlank()) "${currentTvgId}_$url" else "${finalName}_$url"
                            val id = stableId(idSource)

                            // Extract inline headers appended with |User-Agent=...&Referer=...
                            val cleanUrl: String
                            val pipeIdx = url.indexOf('|')
                            if (pipeIdx > 0 && !url.startsWith("udp://", ignoreCase = true)) {
                                cleanUrl = url.substring(0, pipeIdx).trim()
                                parseStreamHeaders(url.substring(pipeIdx + 1), currentHeaders)
                            } else {
                                cleanUrl = url
                            }

                            if (currentUserAgent.isEmpty()) {
                                currentHeaders.entries.firstOrNull { it.key.equals("User-Agent", true) }
                                    ?.let { currentUserAgent = it.value }
                            }
                            if (currentReferrer.isEmpty()) {
                                currentHeaders.entries.firstOrNull { it.key.equals("Referer", true) }
                                    ?.let { currentReferrer = it.value }
                            }

                            channels.add(
                                Channel(
                                    id = id,
                                    number = number,
                                    name = finalName,
                                    group = currentGroup,
                                    logoUrl = currentLogo,
                                    tvgId = currentTvgId,
                                    url = cleanUrl,
                                    userAgent = currentUserAgent,
                                    referrer = currentReferrer,
                                    origin = currentOrigin,
                                    headers = currentHeaders.toMap(),
                                    manifestType = currentManifestType,
                                    licenseType = currentLicenseType,
                                    licenseKey = currentLicenseKey
                                )
                            )
                        }
                        // Reset per-channel state
                        currentName = ""
                        currentGroup = "Chung"
                        currentLogo = ""
                        currentTvgId = ""
                        currentChNo = 0
                        currentUserAgent = ""
                        currentReferrer = ""
                        currentOrigin = ""
                        currentHeaders = mutableMapOf()
                        currentManifestType = ""
                        currentLicenseType = ""
                        currentLicenseKey = ""
                        hasExtInf = false
                    }
                }
            }
        }

        // Re-index cleanly 1..N if no explicit channel numbers
        val indexed = channels.mapIndexed { idx, ch -> ch.copy(number = idx + 1) }
        return PlaylistResult(indexed, epgUrls.toList())
    }

    private fun parseAttributes(line: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (match in ATTR_REGEX.findAll(line)) {
            map[match.groupValues[1].lowercase()] = match.groupValues[2]
        }
        return map
    }

    private fun findTitleCommaIndex(line: String): Int {
        var inQuotes = false
        for (i in line.indices) {
            when (line[i]) {
                '"' -> inQuotes = !inQuotes
                ',' -> if (!inQuotes) return i
            }
        }
        return -1
    }

    private fun parseStreamHeaders(raw: String, out: MutableMap<String, String>) {
        raw.split("&").forEach { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = pair.substring(0, idx).trim()
                val v = pair.substring(idx + 1).trim()
                if (k.isNotEmpty()) out[k] = v
            }
        }
    }

    private fun stableId(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /**
     * Converts ClearKey license_key into standard W3C ClearKey JWK JSON bytes:
     * - Supports already-formatted JSON: {"keys":[...],"type":"temporary"}
     * - Supports hex kid:key (or multiple comma-separated kid1:key1,kid2:key2)
     */
    fun buildClearKeyJson(rawLicenseKey: String): String? {
        val trimmed = rawLicenseKey.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("{")) {
            return trimmed
        }

        val pairs = trimmed.split(",").mapNotNull { entry ->
            val parts = entry.trim().split(":")
            if (parts.size == 2) {
                val kidB64 = hexOrRawToBase64Url(parts[0].trim()) ?: return@mapNotNull null
                val keyB64 = hexOrRawToBase64Url(parts[1].trim()) ?: return@mapNotNull null
                """{"kty":"oct","kid":"$kidB64","k":"$keyB64"}"""
            } else null
        }

        if (pairs.isEmpty()) return null
        return """{"keys":[${pairs.joinToString(",")}],"type":"temporary"}"""
    }

    private fun hexOrRawToBase64Url(value: String): String? {
        val clean = value.replace("-", "").trim()
        // If 32 hex chars (16 bytes) -> decode hex to bytes -> Base64URL without padding
        return if (clean.length % 2 == 0 && clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            val bytes = ByteArray(clean.length / 2)
            for (i in bytes.indices) {
                bytes[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        } else {
            // Assume already Base64URL
            value.replace("+", "-").replace("/", "_").trimEnd('=')
        }
    }
}
