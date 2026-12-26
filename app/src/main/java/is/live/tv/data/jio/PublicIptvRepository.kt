package `is`.live.tv.data.jio

import `is`.live.tv.data.lang.ChannelClassifier
import `is`.live.tv.data.lang.LanguageClassifier
import `is`.live.tv.data.model.Channel
import `is`.live.tv.data.model.RawStreamSpec
import `is`.live.tv.data.model.StreamSource
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Loader for community-maintained public free-to-air playlists from iptv-org.
 * Supports per-country feeds (e.g. `in`, `us`, `gb`) and the global `all` index.
 */
object PublicIptvRepository {
    const val PROVIDER_IPTV_ORG = "PublicIPTV"
    const val DEFAULT_REGION = "in"
    private const val CACHE_TTL_MS = 12L * 60L * 60L * 1000L
    private const val MAX_GLOBAL_CHANNELS = 3_000

    val REGIONS: List<Pair<String, String>> = listOf(
        "in" to "India",
        "us" to "United States",
        "gb" to "United Kingdom",
        "ca" to "Canada",
        "au" to "Australia",
        "jp" to "Japan",
        "kr" to "South Korea",
        "de" to "Germany",
        "fr" to "France",
        "es" to "Spain",
        "it" to "Italy",
        "br" to "Brazil",
        "mx" to "Mexico",
        "ae" to "United Arab Emirates",
        "sg" to "Singapore",
        "pk" to "Pakistan",
        "bd" to "Bangladesh",
        "np" to "Nepal",
        "lk" to "Sri Lanka",
        "id" to "Indonesia",
        "ph" to "Philippines",
        "my" to "Malaysia",
        "th" to "Thailand",
        "vn" to "Vietnam",
        "za" to "South Africa",
        "ng" to "Nigeria",
        "tr" to "Turkey",
        "ru" to "Russia",
        "nl" to "Netherlands",
        "se" to "Sweden",
        "ch" to "Switzerland",
        "at" to "Austria",
        "pl" to "Poland",
        "pt" to "Portugal",
        "ar" to "Argentina",
        "all" to "All Regions"
    )

    fun regionLabel(code: String): String =
        REGIONS.firstOrNull { it.first.equals(code, ignoreCase = true) }?.second ?: code.uppercase()

    fun playlistUrl(region: String): String {
        val code = region.trim().lowercase().ifBlank { DEFAULT_REGION }
        return if (code == "all") {
            "https://iptv-org.github.io/iptv/index.m3u"
        } else {
            "https://iptv-org.github.io/iptv/countries/$code.m3u"
        }
    }

    fun loadChannels(
        cacheDir: File,
        region: String = DEFAULT_REGION,
        forceNetwork: Boolean = false,
        cacheOnly: Boolean = false
    ): List<Channel> {
        val code = region.trim().lowercase().ifBlank { DEFAULT_REGION }
        val file = File(cacheDir, "iptv_org_$code.m3u")
        val stale = !file.exists() || file.length() == 0L ||
            (System.currentTimeMillis() - file.lastModified()) > CACHE_TTL_MS
        val raw = if (!cacheOnly && (forceNetwork || stale)) {
            download(playlistUrl(code))?.also { text ->
                runCatching { ZeeRepository.writeFileAtomically(file, text) }
            } ?: readFile(file)
        } else {
            readFile(file)
        }
        if (raw.isBlank()) return emptyList()
        val parsed = parseM3u(raw, code)
        return if (code == "all") parsed.take(MAX_GLOBAL_CHANNELS) else parsed
    }

    internal fun parseM3u(raw: String, region: String): List<Channel> {
        val entries = ZeeRepository.parseM3u(raw.trimStart('\uFEFF'), raw = true)
        val out = ArrayList<Channel>(entries.size)
        for (item in entries) {
            val rawName = item.name.trim()
            if (rawName.isEmpty() || item.streamUrl.isBlank()) continue
            val cleanName = ChannelClassifier.cleanSourceTitle(rawName).ifBlank { rawName }
            val rawGroup = item.group.split(';').firstOrNull()?.trim().orEmpty()
                .ifBlank { "Entertainment" }
            val cat = ChannelClassifier.refineCategory(cleanName, rawGroup)
            val defaultLangs = when {
                item.language.isNotBlank() && !item.language.equals("Others", true) -> listOf(item.language)
                region == "all" -> emptyList()
                else -> emptyList()
            }
            val langs = ChannelClassifier.refineLanguages(cleanName, rawGroup, defaultLangs)
            val normKey = LanguageClassifier.normalizeKey("iptvorg:$region:$cleanName")
            val isHd = cleanName.contains("HD", ignoreCase = true) ||
                rawName.contains("1080p", ignoreCase = true) ||
                rawName.contains("720p", ignoreCase = true) ||
                rawName.contains("4K", ignoreCase = true)

            out.add(
                Channel(
                    number = 0, // Assigned stably by ChannelCatalogMerger
                    name = cleanName,
                    normalizedName = normKey,
                    category = cat,
                    languages = langs,
                    isHd = isHd,
                    poster = item.logoUrl,
                    sources = listOf(
                        StreamSource(
                            addonBase = "",
                            rawCncId = "",
                            provider = PROVIDER_IPTV_ORG,
                            streams = listOf(
                                RawStreamSpec(
                                    url = item.streamUrl,
                                    title = cleanName,
                                    poster = item.logoUrl,
                                    nation = cat,
                                    licenseUrl = "",
                                    userAgent = item.userAgent,
                                    cookie = item.cookie,
                                    headers = buildMap {
                                        if (item.referer.isNotBlank()) put("Referer", item.referer)
                                        if (item.origin.isNotBlank()) put("Origin", item.origin)
                                    }
                                )
                            ),
                            jioChannelId = item.id
                        )
                    ),
                    isCustomPlaylist = true
                )
            )
        }
        return out
    }

    private fun download(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 25_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "LiveTV/1.0 (AndroidTV)")
            }
            if (conn.responseCode !in 200..299) return null
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                .trimStart('\uFEFF')
            if (text.contains("#EXTM3U") || text.contains("#EXTINF")) text else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun readFile(file: File): String = try {
        if (file.exists() && file.length() > 0L) file.readText(Charsets.UTF_8).trimStart('\uFEFF') else ""
    } catch (_: Exception) {
        ""
    }
}
