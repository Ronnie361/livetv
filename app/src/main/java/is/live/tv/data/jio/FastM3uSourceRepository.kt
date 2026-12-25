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
 * Loader for public FAST M3U playlists (Xiaomi TV+ and TCL Channel) hosted at apsattv.com.
 * Sets isCustomPlaylist = true so JioTV tokens/headers are never sent to external hosts.
 */
object FastM3uSourceRepository {
    const val PROVIDER_XIAOMI = "XiaomiTV+"
    const val PROVIDER_TCL = "TCLPlus"

    const val XIAOMI_URL = "https://www.apsattv.com/xiaomi.m3u"
    const val TCL_URL = "https://www.apsattv.com/tclplus.m3u"

    private const val XIAOMI_CACHE = "xiaomi_channels_cache.m3u"
    private const val TCL_CACHE = "tclplus_channels_cache.m3u"
    private const val CACHE_TTL_MS = 12L * 60L * 60L * 1000L

    val REGIONS: List<Pair<String, String>> = listOf(
        "all" to "All Regions",
        "in" to "India",
        "us" to "United States",
        "eu" to "Europe",
        "gb" to "United Kingdom",
        "ca" to "Canada",
        "au" to "Australia"
    )

    fun regionLabel(code: String): String =
        REGIONS.firstOrNull { it.first.equals(code, ignoreCase = true) }?.second ?: code.uppercase()

    fun loadXiaomiChannels(cacheDir: File, forceNetwork: Boolean = false, region: String = "all"): List<Channel> =
        filterByRegion(loadFeed(cacheDir, XIAOMI_URL, XIAOMI_CACHE, PROVIDER_XIAOMI, forceNetwork), region)

    fun loadTclChannels(cacheDir: File, forceNetwork: Boolean = false, region: String = "all"): List<Channel> =
        filterByRegion(loadFeed(cacheDir, TCL_URL, TCL_CACHE, PROVIDER_TCL, forceNetwork), region)

    private fun filterByRegion(channels: List<Channel>, region: String): List<Channel> {
        val code = region.trim().lowercase().ifBlank { "all" }
        if (code == "all") return channels
        return channels.filter { ch ->
            val url = ch.sources.firstOrNull()?.streams?.firstOrNull()?.url?.lowercase().orEmpty()
            val name = ch.name.lowercase()
            when (code) {
                "in" -> url.contains("-in-") || url.contains("_in_") || url.contains("india") ||
                    url.contains("country=in") || url.contains("samsungin") ||
                    ch.languages.any { it in INDIAN_LANGS }
                "us" -> url.contains("-us-") || url.contains("_us_") || url.contains("northamerica") ||
                    url.contains("-na-") || url.contains("country=us") || name.contains("(us)")
                "eu" -> url.contains("-eu-") || url.contains("_eu_") || url.contains("europe") ||
                    url.contains("it-") || url.contains("-fr-") || url.contains("-es-") || url.contains("-de-")
                "gb" -> url.contains("-gb-") || url.contains("-uk-") || url.contains("_uk_") || name.contains("(uk)")
                "ca" -> url.contains("-ca-") || url.contains("_ca_") || name.contains("(ca)")
                "au" -> url.contains("-au-") || url.contains("_au_") || name.contains("(au)")
                else -> true
            }
        }
    }

    private val INDIAN_LANGS = setOf(
        "Hindi", "Tamil", "Telugu", "Kannada", "Malayalam", "Marathi",
        "Bengali", "Gujarati", "Punjabi", "Odia", "Bhojpuri", "Assamese", "Urdu"
    )

    private fun loadFeed(
        cacheDir: File,
        urlStr: String,
        cacheName: String,
        provider: String,
        forceNetwork: Boolean
    ): List<Channel> {
        val file = File(cacheDir, cacheName)
        val stale = !file.exists() || file.length() == 0L ||
            (System.currentTimeMillis() - file.lastModified()) > CACHE_TTL_MS
        val raw = if (forceNetwork || stale) {
            download(urlStr)?.also { text ->
                runCatching { ZeeRepository.writeFileAtomically(file, text) }
            } ?: readFile(file)
        } else {
            readFile(file)
        }
        if (raw.isBlank()) return emptyList()
        return parseM3u(raw, provider)
    }

    private fun download(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 25_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (AndroidTV)")
            }
            if (conn.responseCode !in 200..299) return null
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                .trimStart('\uFEFF')
            if (text.contains("#EXTM3U")) text else null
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

    internal fun parseM3u(raw: String, provider: String): List<Channel> {
        val parsed = ZeeRepository.parseM3u(raw.trimStart('\uFEFF'), raw = true)
        val out = ArrayList<Channel>(parsed.size)
        for (item in parsed) {
            val rawName = item.name.trim()
            if (rawName.isEmpty() || item.streamUrl.isBlank()) continue
            val cleanName = ChannelClassifier.cleanSourceTitle(rawName).ifBlank { rawName }
            val rawGroup = if (item.group.isNotBlank() && !item.group.equals("Playlist", true)) {
                item.group
            } else {
                inferCategory(cleanName)
            }
            val group = ChannelClassifier.refineCategory(cleanName, rawGroup)
            val baseLangs = if (item.language.isNotBlank() && !item.language.equals("Others", true)) {
                listOf(item.language)
            } else emptyList()
            val langs = ChannelClassifier.refineLanguages(cleanName, rawGroup, baseLangs)
            val normKey = LanguageClassifier.normalizeKey("${provider.lowercase()}:$cleanName")
            out.add(
                Channel(
                    number = 0, // Assigned cleanly by ChannelCatalogMerger (1..9999)
                    name = cleanName,
                    normalizedName = normKey,
                    category = group,
                    languages = langs,
                    isHd = cleanName.contains("HD", ignoreCase = true) || cleanName.contains("4K", ignoreCase = true),
                    poster = item.logoUrl,
                    sources = listOf(
                        StreamSource(
                            addonBase = "",
                            rawCncId = "",
                            provider = provider,
                            streams = listOf(
                                RawStreamSpec(
                                    url = item.streamUrl,
                                    title = cleanName,
                                    poster = item.logoUrl,
                                    nation = group,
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

    internal fun inferCategory(name: String): String =
        ChannelClassifier.refineCategory(name, "Entertainment")
}
