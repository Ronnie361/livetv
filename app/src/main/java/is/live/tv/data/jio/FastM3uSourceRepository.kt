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
 * Unified loader for Xiaomi TV+ and TCL Channel.
 * Queries the direct APIs first (with live metadata, macro substitution, and Xiaomi EPG IDs),
 * then supplements or falls back to the public apsattv.com FAST M3U playlists.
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
        "gb" to "United Kingdom",
        "de" to "Germany",
        "es" to "Spain",
        "fr" to "France",
        "it" to "Italy",
        "ca" to "Canada",
        "au" to "Australia",
        "eu" to "Europe"
    )

    fun regionLabel(code: String): String =
        REGIONS.firstOrNull { it.first.equals(code, ignoreCase = true) }?.second ?: code.uppercase()

    fun loadXiaomiChannels(
        cacheDir: File,
        forceNetwork: Boolean = false,
        region: String = "all",
        cacheOnly: Boolean = false
    ): List<Channel> {
        val direct = XiaomiTvPlusRepository.loadChannels(
            cacheDir,
            region = region,
            forceNetwork = forceNetwork,
            cacheOnly = cacheOnly
        )
        val fallback = filterByRegion(
            loadFeed(cacheDir, XIAOMI_URL, XIAOMI_CACHE, PROVIDER_XIAOMI, forceNetwork, cacheOnly),
            region
        )
        return mergePreferPrimary(direct, fallback)
    }

    fun loadTclChannels(
        cacheDir: File,
        forceNetwork: Boolean = false,
        region: String = "all",
        cacheOnly: Boolean = false
    ): List<Channel> {
        val direct = TclChannelRepository.loadChannels(
            cacheDir,
            region = region,
            forceNetwork = forceNetwork,
            cacheOnly = cacheOnly
        )
        val fallback = filterByRegion(
            loadFeed(cacheDir, TCL_URL, TCL_CACHE, PROVIDER_TCL, forceNetwork, cacheOnly),
            region
        )
        return mergePreferPrimary(direct, fallback)
    }

    internal fun mergePreferPrimary(primary: List<Channel>, secondary: List<Channel>): List<Channel> {
        if (primary.isEmpty()) return secondary
        if (secondary.isEmpty()) return primary
        val merged = LinkedHashMap<String, Channel>(primary.size + secondary.size)
        for (ch in primary) {
            val key = ChannelCatalogMerger.canonicalKey(ch.name).ifEmpty { ch.normalizedName }
            merged.putIfAbsent(key, ch)
        }
        for (ch in secondary) {
            val key = ChannelCatalogMerger.canonicalKey(ch.name).ifEmpty { ch.normalizedName }
            val existing = merged[key]
            if (existing == null) {
                merged[key] = ch
            } else {
                // Keep direct API stream first, and append fallback URL only if distinct
                val existingUrls = existing.sources.flatMap { it.streams }.map { it.url.substringBefore('?') }.toSet()
                val newStreams = ch.sources.flatMap { it.streams }.filter { it.url.substringBefore('?') !in existingUrls }
                if (newStreams.isNotEmpty()) {
                    val primarySrc = existing.sources.first()
                    val updatedPrimary = primarySrc.copy(streams = primarySrc.streams + newStreams)
                    merged[key] = existing.copy(
                        poster = existing.poster.ifBlank { ch.poster },
                        sources = listOf(updatedPrimary) + existing.sources.drop(1)
                    )
                }
            }
        }
        return merged.values.toList()
    }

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
                "de" -> url.contains("-de-") || url.contains("_de_") || name.contains("(de)")
                "es" -> url.contains("-es-") || url.contains("_es_") || name.contains("(es)")
                "fr" -> url.contains("-fr-") || url.contains("_fr_") || name.contains("(fr)")
                "it" -> url.contains("-it-") || url.contains("_it_") || name.contains("(it)")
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
        forceNetwork: Boolean,
        cacheOnly: Boolean
    ): List<Channel> {
        val file = File(cacheDir, cacheName)
        val stale = !file.exists() || file.length() == 0L ||
            (System.currentTimeMillis() - file.lastModified()) > CACHE_TTL_MS
        val raw = if (!cacheOnly && (forceNetwork || stale)) {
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
            val streamUrl = when {
                !FastUrlMacroReplacer.hasUnresolvedMacros(item.streamUrl) -> item.streamUrl
                provider == PROVIDER_XIAOMI -> FastUrlMacroReplacer.replaceForXiaomi(
                    url = item.streamUrl,
                    channelTitle = cleanName,
                    contentId = item.id,
                    contentGenre = group
                )
                provider == PROVIDER_TCL -> FastUrlMacroReplacer.replaceForTcl(
                    url = item.streamUrl,
                    channelTitle = cleanName,
                    contentId = item.id,
                    contentGenre = group
                )
                else -> item.streamUrl
            }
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
                                    url = streamUrl,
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
