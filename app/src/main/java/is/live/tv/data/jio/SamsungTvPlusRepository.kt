package `is`.live.tv.data.jio

import `is`.live.tv.data.lang.ChannelClassifier
import `is`.live.tv.data.lang.LanguageClassifier
import `is`.live.tv.data.model.Channel
import `is`.live.tv.data.model.RawStreamSpec
import `is`.live.tv.data.model.StreamSource
import `is`.live.tv.data.repo.CatalogRepository
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

/**
 * Samsung TV Plus catalog & inline guide loader, ported from habitual69/livTvee's Samsung.kt.
 * Uses i.mjh.nz (with GitHub mirror fallback), never leaks JioTV tokens or headers.
 */
object SamsungTvPlusRepository {
    const val PROVIDER_SAMSUNG = "SamsungTV+"
    const val FIRST_NUMBER = 80_000
    const val DEFAULT_REGION = "in"
    private const val DEFAULT_SLUG = "stvp-{id}"
    private const val DEFAULT_STREAM_UA = "okhttp/4.12.0"
    private const val CACHE_FILE = "samsung_channels_cache.json"
    private const val CACHE_TTL_MS = 12L * 60L * 60L * 1000L
    private const val REDIRECT_CACHE_TTL_MS = 15L * 60L * 1000L

    private val CHANNELS_URLS = listOf(
        "https://i.mjh.nz/SamsungTVPlus/.channels.json.gz",
        "https://raw.githubusercontent.com/matthuisman/i.mjh.nz/master/SamsungTVPlus/.channels.json.gz"
    )

    private val redirectCache = ConcurrentHashMap<String, Pair<Long, String>>()

    @Volatile
    private var discoveredRegions: List<Pair<String, String>> = listOf(
        "in" to "India",
        "us" to "United States",
        "gb" to "United Kingdom",
        "ca" to "Canada",
        "at" to "Austria",
        "ch" to "Switzerland",
        "de" to "Germany",
        "es" to "Spain",
        "fr" to "France",
        "it" to "Italy",
        "kr" to "South Korea",
        "all" to "All Regions"
    )

    fun getAvailableRegions(): List<Pair<String, String>> = discoveredRegions

    /** Fast lookup for cached jmp2.uk -> CDN redirect target (avoids 3-5s DNS+302 stall). */
    fun getCachedResolvedUrl(url: String): String? {
        if (!url.contains("jmp2.uk/")) return null
        val entry = redirectCache[url] ?: return null
        return if ((System.currentTimeMillis() - entry.first) < REDIRECT_CACHE_TTL_MS) entry.second else {
            redirectCache.remove(url)
            null
        }
    }

    /** Resolves and caches a jmp2.uk 302 redirect target off the main thread. */
    fun resolveAndCacheRedirect(url: String): String? {
        if (!url.contains("jmp2.uk/")) return null
        getCachedResolvedUrl(url)?.let { return it }
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = false
                connectTimeout = 5_000
                readTimeout = 5_000
                setRequestProperty("User-Agent", DEFAULT_STREAM_UA)
            }
            val code = conn.responseCode
            val loc = if (code in 300..399) conn.getHeaderField("Location") else null
            if (!loc.isNullOrBlank() && loc.startsWith("http")) {
                redirectCache[url] = System.currentTimeMillis() to loc
                loc
            } else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    val POPULAR_REGIONS = listOf(
        "in" to "India",
        "us" to "United States",
        "gb" to "United Kingdom",
        "ca" to "Canada",
        "at" to "Austria",
        "ch" to "Switzerland",
        "de" to "Germany",
        "es" to "Spain",
        "fr" to "France",
        "it" to "Italy",
        "kr" to "South Korea",
        "all" to "All Regions"
    )

    data class ParseResult(
        val channels: List<Channel>,
        val inlineEpg: Map<String, List<EpgProgram>>,
        val availableRegions: List<Pair<String, String>>
    )

    @Volatile
    private var cachedInlineEpg: Map<String, List<EpgProgram>> = emptyMap()

    fun getInlineEpg(): Map<String, List<EpgProgram>> = cachedInlineEpg

    fun loadChannels(
        cacheDir: File,
        region: String = DEFAULT_REGION,
        forceNetwork: Boolean = false,
        cacheOnly: Boolean = false
    ): List<Channel> {
        val cacheFile = File(cacheDir, CACHE_FILE)
        val stale = !cacheFile.exists() || cacheFile.length() == 0L ||
            (System.currentTimeMillis() - cacheFile.lastModified()) > CACHE_TTL_MS

        val jsonText: String = if (!cacheOnly && (forceNetwork || stale)) {
            downloadCatalogJson()?.also { text ->
                try {
                    ZeeRepository.writeFileAtomically(cacheFile, text)
                } catch (_: Exception) {
                }
            } ?: readCachedText(cacheFile)
        } else {
            readCachedText(cacheFile)
        }

        if (jsonText.isBlank()) return emptyList()
        return try {
            val parsed = parseCatalog(jsonText, region)
            cachedInlineEpg = parsed.inlineEpg
            if (parsed.availableRegions.isNotEmpty()) {
                val sorted = parsed.availableRegions
                    .sortedWith(compareBy<Pair<String, String>> { it.first != "in" }.thenBy { it.second })
                discoveredRegions = sorted + ("all" to "All Regions")
            }
            parsed.channels
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun readCachedText(file: File): String = try {
        if (file.exists() && file.length() > 0L) file.readText(Charsets.UTF_8) else ""
    } catch (_: Exception) {
        ""
    }

    private fun downloadCatalogJson(): String? {
        for (urlStr in CHANNELS_URLS) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10_000
                    readTimeout = 25_000
                    instanceFollowRedirects = true
                    setRequestProperty("Accept", "application/gzip, application/octet-stream, */*")
                    setRequestProperty("User-Agent", DEFAULT_STREAM_UA)
                }
                if (conn.responseCode !in 200..299) continue
                val buffered = BufferedInputStream(conn.inputStream)
                buffered.mark(2)
                val b1 = buffered.read()
                val b2 = buffered.read()
                buffered.reset()
                val stream: InputStream = if (b1 == 0x1f && b2 == 0x8b) GZIPInputStream(buffered) else buffered
                val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                if (text.contains("\"channels\"")) return text
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    internal fun parseCatalog(json: String, regionFilter: String): ParseResult {
        val root = JSONObject(json)
        val hasRegionsObj = root.optJSONObject("regions") != null
        val slug = root.optString("slug", "").ifBlank { DEFAULT_SLUG }
        val headersObj = root.optJSONObject("headers")
        val catalogHeaders = LinkedHashMap<String, String>()
        var defaultUa = DEFAULT_STREAM_UA
        if (headersObj != null) {
            val keys = headersObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = headersObj.optString(k, "").trim()
                if (v.isEmpty()) continue
                if (k.equals("User-Agent", ignoreCase = true)) defaultUa = v
                else catalogHeaders[k] = v
            }
        }

        val regionsRoot = if (hasRegionsObj) root.getJSONObject("regions") else root
        val filter = regionFilter.trim().lowercase().ifBlank { DEFAULT_REGION }
        val regionKeys = regionsRoot.keys().asSequence().toList()
        val regionsList = ArrayList<Pair<String, String>>()
        val rawEntries = ArrayList<Pair<Int, Channel>>()
        val inlineEpg = HashMap<String, List<EpgProgram>>()
        val usedNumbers = HashSet<Int>()
        var fallbackSeq = 1

        for (code in regionKeys) {
            val regionObj = regionsRoot.optJSONObject(code) ?: continue
            val chMapObj = regionObj.optJSONObject("channels") ?: continue
            val regionName = regionObj.optString("name", "").ifBlank { code.uppercase() }
            regionsList.add(code to regionName)
            if (filter != "all" && !code.equals(filter, ignoreCase = true)) continue

            val chKeys = chMapObj.keys().asSequence().toList()
            for (key in chKeys) {
                val ch = chMapObj.optJSONObject(key) ?: continue
                val name = ch.optString("name", key).trim().ifEmpty { key }
                val rawUrl = ch.optString("url", "").trim()
                val streamUrl = rawUrl.ifBlank { "https://jmp2.uk/${slug.replace("{id}", key)}" }
                val licenseUrl = ch.optString("license_url", "").trim()
                val logo = ch.optString("logo", "").trim()
                val rawGroup = ch.optString("group", "Entertainment").ifBlank { "Entertainment" }
                val cat = ChannelClassifier.refineCategory(name, rawGroup)
                val normKey = LanguageClassifier.normalizeKey("sam:$code:$key:$name")
                val epgKey = "sam:$key"

                val progsArr = ch.optJSONArray("programs")
                if (progsArr != null && progsArr.length() > 0) {
                    val starts = ArrayList<Pair<Long, String>>(progsArr.length())
                    for (i in 0 until progsArr.length()) {
                        val pArr = progsArr.optJSONArray(i) ?: continue
                        val rawStart = pArr.optLong(0, 0L)
                        if (rawStart <= 0L) continue
                        val startMs = if (rawStart < 100_000_000_000L) rawStart * 1000L else rawStart
                        val title = pArr.optString(1, "").trim()
                        if (title.isNotEmpty()) starts.add(startMs to title)
                    }
                    if (starts.isNotEmpty()) {
                        inlineEpg[epgKey] = starts.mapIndexed { idx, (startMs, title) ->
                            val endMs = starts.getOrNull(idx + 1)?.first ?: (startMs + 3_600_000L)
                            EpgProgram(title = title, startMs = startMs, stopMs = endMs)
                        }
                    }
                }

                val baseLangs = if (filter == "all") listOf(code.uppercase()) else listOf("English")
                val languages = ChannelClassifier.refineLanguages(name, rawGroup, baseLangs)
                val channel = Channel(
                    number = 0, // Assigned cleanly in 1..9999 by ChannelCatalogMerger
                    name = name,
                    normalizedName = normKey,
                    category = cat,
                    languages = languages,
                    isHd = CatalogRepository.isHdName(name),
                    poster = logo,
                    sources = listOf(
                        StreamSource(
                            addonBase = "",
                            rawCncId = "",
                            provider = PROVIDER_SAMSUNG,
                            streams = listOf(
                                RawStreamSpec(
                                    url = streamUrl,
                                    title = name,
                                    poster = logo,
                                    nation = cat,
                                    licenseUrl = licenseUrl,
                                    userAgent = defaultUa,
                                    cookie = "",
                                    headers = catalogHeaders
                                )
                            ),
                            jioChannelId = epgKey
                        )
                    ),
                    jioChannelId = epgKey,
                    isCustomPlaylist = true
                )
                rawEntries.add(ch.optInt("chno", 0) to channel)
            }
        }

        regionsList.sortBy { it.second }
        val sorted = rawEntries.sortedWith(compareBy<Pair<Int, Channel>> { it.first <= 0 }.thenBy { it.first }.thenBy { it.second.name })
            .map { it.second }
        return ParseResult(sorted, inlineEpg, regionsList)
    }

    @Suppress("unused")
    internal fun readLocalGzipJson(file: File): String {
        val buffered = BufferedInputStream(FileInputStream(file))
        buffered.mark(2)
        val b1 = buffered.read()
        val b2 = buffered.read()
        buffered.reset()
        val stream: InputStream = if (b1 == 0x1f && b2 == 0x8b) GZIPInputStream(buffered) else buffered
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
}
