package `is`.live.tv.data.jio

import `is`.live.tv.data.lang.ChannelClassifier
import `is`.live.tv.data.lang.LanguageClassifier
import `is`.live.tv.data.model.Channel
import `is`.live.tv.data.model.RawStreamSpec
import `is`.live.tv.data.model.StreamSource
import `is`.live.tv.data.repo.CatalogRepository
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Direct Xiaomi TV+ (com.mitv.tvhome.mitvplus v3.8.3) catalog, EPG, and Pluto bearer token client.
 * Sets isCustomPlaylist = true so JioTV tokens/headers are never sent to external hosts.
 */
object XiaomiTvPlusRepository {
    const val PROVIDER_XIAOMI = "XiaomiTV+"
    const val BASE_URL = "https://mitvplus.global.mi.com"
    const val EPG_PREFIX = "xia:"

    private const val SIGN_TOKEN = "0f9dfa001cba164d7bda671649c50abf"
    private const val HMAC_KEY = "581582928c881b42eedce96331bff5d3"
    private const val XIAOMITV_APPID = 4
    private const val APP_VERSION_CODE = "43"
    const val PLUTO_CP_ID = 950010

    private const val USER_AGENT = "okhttp/4.9.3"
    private const val CACHE_TTL_MS = 12L * 60L * 60L * 1000L
    private const val EPG_TTL_MS = 3L * 60L * 60L * 1000L
    private const val PLUTO_TOKEN_DEFAULT_TTL_MS = 30L * 60L * 1000L

    private val epgCache = ConcurrentHashMap<String, Pair<Long, List<EpgProgram>>>()

    @Volatile
    private var diskCacheDir: File? = null

    @Volatile
    private var diskCacheLoaded: Boolean = false

    @Volatile
    private var cachedPlutoToken: Pair<Long, String>? = null

    val SUPPORTED_API_REGIONS: Set<String> = setOf("in", "us", "gb", "de", "es", "fr", "it", "ca", "au")

    fun isPlutoUrl(url: String): Boolean {
        val low = url.lowercase()
        return low.contains(".pluto.tv/") || low.contains("://pluto.tv/")
    }

    /** Signs a relative path+query (e.g. "/mitv/guide?region=in&app=4&codever=43") with HmacSHA1 ?opaque=. */
    internal fun computeOpaqueSignature(pathAndQuery: String): String {
        val message = "$pathAndQuery&token=$SIGN_TOKEN"
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(HMAC_KEY.toByteArray(Charsets.UTF_8), "HmacSHA1"))
        val digest = mac.doFinal(message.toByteArray(Charsets.UTF_8))
        return toLowerHex(digest)
    }

    internal fun buildSignedUrl(path: String, params: List<Pair<String, String>>): String {
        val query = params.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val pathAndQuery = if (query.isEmpty()) path else "$path?$query"
        val opaque = computeOpaqueSignature(pathAndQuery)
        val sep = if (pathAndQuery.contains('?')) "&" else "?"
        return "$BASE_URL$pathAndQuery${sep}opaque=$opaque"
    }

    fun loadChannels(
        cacheDir: File,
        region: String = "all",
        forceNetwork: Boolean = false,
        cacheOnly: Boolean = false
    ): List<Channel> {
        diskCacheDir = cacheDir
        ensureDiskEpgLoaded(cacheDir)
        val norm = region.trim().lowercase().ifBlank { "all" }
        val apiRegions = when (norm) {
            "all" -> listOf("in", "us", "gb")
            "eu" -> listOf("de", "es", "fr", "it")
            in SUPPORTED_API_REGIONS -> listOf(norm)
            else -> listOf("in")
        }
        val byCanonOrId = LinkedHashMap<String, Channel>()
        for (reg in apiRegions) {
            val raw = loadGuideJson(cacheDir, reg, forceNetwork, cacheOnly) ?: continue
            val parsed = parseGuideResponse(raw, reg)
            for (ch in parsed) {
                val idKey = ch.jioChannelId.ifBlank { ch.normalizedName }
                if (idKey !in byCanonOrId) {
                    byCanonOrId[idKey] = ch
                }
            }
        }
        return byCanonOrId.values.toList()
    }

    fun preloadDiskEpg(cacheDir: File) {
        diskCacheDir = cacheDir
        ensureDiskEpgLoaded(cacheDir)
    }

    fun getCachedEpg(rawChannelId: String): List<EpgProgram> {
        diskCacheDir?.let { ensureDiskEpgLoaded(it) }
        val id = rawChannelId.removePrefix(EPG_PREFIX).trim()
        if (id.isEmpty()) return emptyList()
        val entry = epgCache[id] ?: return emptyList()
        return entry.second
    }

    fun clearEpgCache(cacheDir: File? = diskCacheDir) {
        epgCache.clear()
        cachedPlutoToken = null
        diskCacheLoaded = false
        cacheDir?.let { runCatching { File(it, "xiaomi_epg_cache.json").delete() } }
    }

    fun getEpgForChannel(
        rawChannelId: String,
        region: String = "in",
        nowMs: Long = System.currentTimeMillis()
    ): List<EpgProgram> {
        val id = rawChannelId.removePrefix(EPG_PREFIX).trim()
        if (id.isEmpty() || !id.all { it.isDigit() }) return emptyList()
        val cached = epgCache[id]
        if (cached != null &&
            (nowMs - cached.first) in 0L until EPG_TTL_MS &&
            EpgRepository.hasActiveOrUpcomingCoverage(cached.second, nowMs, minFutureMarginMs = 20L * 60_000L)
        ) {
            return cached.second
        }
        val fetched = fetchEpgBatch(listOf(id), region, nowMs)
        return fetched[id] ?: cached?.second.orEmpty()
    }

    fun fetchEpgBatch(
        channelIds: List<String>,
        region: String = "in",
        nowMs: Long = System.currentTimeMillis()
    ): Map<String, List<EpgProgram>> {
        val cleanIds = channelIds
            .map { it.removePrefix(EPG_PREFIX).trim() }
            .filter { it.isNotEmpty() && it.all { c -> c.isDigit() } }
            .distinct()
        if (cleanIds.isEmpty()) return emptyMap()

        val normRegion = when (val r = region.trim().lowercase()) {
            in SUPPORTED_API_REGIONS -> r
            "eu" -> "de"
            else -> "in"
        }
        val startTimeSec = ((nowMs / 1000L) / 1800L) * 1800L
        val out = LinkedHashMap<String, List<EpgProgram>>()
        for (chunk in cleanIds.chunked(20)) {
            val url = buildSignedUrl(
                path = "/mitv/epg/channels",
                params = listOf(
                    "id" to chunk.joinToString(","),
                    "startTime" to startTimeSec.toString(),
                    "region" to normRegion,
                    "app" to XIAOMITV_APPID.toString(),
                    "codever" to APP_VERSION_CODE
                )
            )
            val body = httpGet(url) ?: continue
            val parsed = parseEpgResponse(body)
            for ((cid, progs) in parsed) {
                epgCache[cid] = nowMs to progs
                out[cid] = progs
            }
        }
        if (out.isNotEmpty()) {
            diskCacheDir?.let { saveDiskEpgCache(it, nowMs) }
        }
        return out
    }

    @Synchronized
    private fun ensureDiskEpgLoaded(cacheDir: File) {
        if (diskCacheLoaded) return
        diskCacheLoaded = true
        val file = File(cacheDir, "xiaomi_epg_cache.json")
        if (!file.exists() || file.length() == 0L) return
        val nowMs = System.currentTimeMillis()
        if ((nowMs - file.lastModified()) > EPG_TTL_MS) return
        try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val savedAt = root.optLong("savedAt", file.lastModified())
            if ((nowMs - savedAt) > EPG_TTL_MS) return
            val mapObj = root.optJSONObject("channels") ?: return
            val cutoff = nowMs - 3_600_000L
            val keys = mapObj.keys()
            while (keys.hasNext()) {
                val cid = keys.next()
                val arr = mapObj.optJSONArray(cid) ?: continue
                val list = ArrayList<EpgProgram>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val title = o.optString("t", "").trim()
                    val s = o.optLong("s", 0L)
                    val e = o.optLong("e", 0L)
                    if (title.isNotEmpty() && s > 0L && e > cutoff && e > s) {
                        list.add(EpgProgram(title, o.optString("d", ""), s, e))
                    }
                }
                if (list.isNotEmpty()) {
                    epgCache.putIfAbsent(cid, savedAt to list)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun saveDiskEpgCache(cacheDir: File, nowMs: Long) {
        try {
            val channelsObj = JSONObject()
            for ((cid, pair) in epgCache) {
                val arr = JSONArray()
                for (p in pair.second) {
                    arr.put(JSONObject().apply {
                        put("t", p.title)
                        if (p.description.isNotEmpty()) put("d", p.description)
                        put("s", p.startMs)
                        put("e", p.stopMs)
                    })
                }
                if (arr.length() > 0) channelsObj.put(cid, arr)
            }
            val root = JSONObject().apply {
                put("savedAt", nowMs)
                put("channels", channelsObj)
            }
            ZeeRepository.writeFileAtomically(File(cacheDir, "xiaomi_epg_cache.json"), root.toString())
        } catch (_: Exception) {
        }
    }

    /** Fetches and caches Xiaomi's public Pluto TV bearer token from GET /mitv/pluto/token. */
    fun getPlutoBearerToken(
        forceRefresh: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        val cached = cachedPlutoToken
        if (!forceRefresh && cached != null && nowMs < cached.first) {
            return cached.second
        }
        val url = buildSignedUrl(
            path = "/mitv/pluto/token",
            params = listOf(
                "region" to "in",
                "app" to XIAOMITV_APPID.toString(),
                "codever" to APP_VERSION_CODE
            )
        )
        val body = httpGet(url) ?: return cached?.second
        val parsed = parsePlutoTokenResponse(body, nowMs) ?: return cached?.second
        cachedPlutoToken = parsed
        return parsed.second
    }

    private fun loadGuideJson(
        cacheDir: File,
        region: String,
        forceNetwork: Boolean,
        cacheOnly: Boolean
    ): String? {
        val file = File(cacheDir, "xiaomi_guide_${region}.json")
        val stale = !file.exists() || file.length() == 0L ||
            (System.currentTimeMillis() - file.lastModified()) > CACHE_TTL_MS
        val raw = if (!cacheOnly && (forceNetwork || stale)) {
            val url = buildSignedUrl(
                path = "/mitv/guide",
                params = listOf(
                    "region" to region,
                    "app" to XIAOMITV_APPID.toString(),
                    "codever" to APP_VERSION_CODE,
                    "dlg" to "en",
                    "ptf" to "androidtv",
                    "ostype" to "android",
                    "devicetype" to "tv"
                )
            )
            httpGet(url)?.takeIf { it.contains("\"blocks\"") }?.also { text ->
                runCatching { ZeeRepository.writeFileAtomically(file, text) }
            } ?: readFile(file)
        } else {
            readFile(file)
        }
        return raw.takeIf { it.isNotBlank() }
    }

    internal fun parseGuideResponse(
        json: String,
        region: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<Channel> {
        val root = try {
            JSONObject(json)
        } catch (_: Exception) {
            return emptyList()
        }
        if (root.optInt("status", -1) != 0) return emptyList()
        val blocks = root.optJSONObject("data")?.optJSONArray("blocks") ?: return emptyList()

        val seenIds = HashSet<String>()
        val out = ArrayList<Channel>()
        val regionUpper = region.trim().uppercase().ifBlank { "IN" }

        for (bi in 0 until blocks.length()) {
            val block = blocks.optJSONObject(bi) ?: continue
            val blockTitle = block.optString("title", "").trim()
            val items = block.optJSONArray("channels") ?: block.optJSONArray("items") ?: continue
            for (ci in 0 until items.length()) {
                val obj = items.optJSONObject(ci) ?: continue
                val rawUrl = obj.optString("playurl", "").trim()
                if (!rawUrl.startsWith("http://", true) && !rawUrl.startsWith("https://", true)) continue

                val idInt = obj.optInt("id", 0)
                val idStr = if (idInt > 0) idInt.toString() else obj.optString("original_id", "").trim()
                if (idStr.isEmpty() || !seenIds.add(idStr)) continue

                val rawTitle = obj.optString("title", "").trim()
                    .ifBlank { obj.optString("topTitle", "").trim() }
                if (rawTitle.isEmpty()) continue
                val cleanName = ChannelClassifier.cleanSourceTitle(rawTitle).ifBlank { rawTitle }

                val genreList = obj.optJSONArray("genres")
                val rawGenres = buildList {
                    if (genreList != null) {
                        for (gi in 0 until genreList.length()) {
                            val g = genreList.optString(gi, "").trim()
                            if (g.isNotEmpty()) add(g)
                        }
                    }
                }
                val rawCat = rawGenres.firstOrNull().orEmpty()
                    .ifBlank { obj.optString("category", "").trim() }
                    .ifBlank { obj.optString("genre", "").trim() }
                    .ifBlank {
                        when {
                            blockTitle.equals("Popular", true) ||
                                blockTitle.equals("For You", true) ||
                                blockTitle.startsWith("New on", true) ||
                                blockTitle.startsWith("Best on", true) ||
                                blockTitle.equals("Recent", true) ||
                                blockTitle.equals("Favorite", true) -> "Entertainment"
                            blockTitle.contains("Devotion", true) -> "Devotional"
                            blockTitle.contains("Regional News", true) -> "News"
                            blockTitle.contains("Kids", true) -> "Kids"
                            else -> blockTitle
                        }
                    }
                val category = ChannelClassifier.refineCategory(cleanName, rawCat)
                val languages = ChannelClassifier.refineLanguages(cleanName, "$rawCat $blockTitle", emptyList())

                val poster = extractBestImage(obj.optJSONObject("images"))
                val playUrl = FastUrlMacroReplacer.replaceForXiaomi(
                    url = rawUrl,
                    channelTitle = cleanName,
                    contentId = idStr,
                    contentGenre = rawGenres.joinToString(","),
                    language = "en",
                    country = regionUpper,
                    nowMs = nowMs
                )
                val epgKey = if (idInt > 0) "$EPG_PREFIX$idInt" else "$EPG_PREFIX$idStr"
                val normKey = LanguageClassifier.normalizeKey("xiaomi:$cleanName")
                val isPluto = obj.optInt("source", 0) == PLUTO_CP_ID || isPlutoUrl(playUrl)
                val streamHeaders = if (isPluto) mapOf("plutotv-device-dnt" to "1") else emptyMap()

                out.add(
                    Channel(
                        number = 0,
                        name = cleanName,
                        normalizedName = normKey,
                        category = category,
                        languages = languages,
                        isHd = CatalogRepository.isHdName(rawTitle),
                        poster = poster,
                        sources = listOf(
                            StreamSource(
                                addonBase = "",
                                rawCncId = "",
                                provider = PROVIDER_XIAOMI,
                                streams = listOf(
                                    RawStreamSpec(
                                        url = playUrl,
                                        title = cleanName,
                                        poster = poster,
                                        nation = category,
                                        licenseUrl = "",
                                        userAgent = USER_AGENT,
                                        cookie = "",
                                        headers = streamHeaders
                                    )
                                ),
                                jioChannelId = epgKey
                            )
                        ),
                        jioChannelId = epgKey,
                        isCustomPlaylist = true
                    )
                )
            }
        }
        return out
    }

    internal fun parseEpgResponse(json: String): Map<String, List<EpgProgram>> {
        val root = try {
            JSONObject(json)
        } catch (_: Exception) {
            return emptyMap()
        }
        if (root.optInt("status", -1) != 0) return emptyMap()
        val blocks = root.optJSONObject("data")?.optJSONArray("blocks") ?: return emptyMap()
        val out = LinkedHashMap<String, List<EpgProgram>>(blocks.length())
        for (i in 0 until blocks.length()) {
            val block = blocks.optJSONObject(i) ?: continue
            val cid = block.opt("id")?.toString()?.trim().orEmpty()
            if (cid.isEmpty()) continue
            val items = block.optJSONArray("items") ?: continue
            val progs = ArrayList<EpgProgram>(items.length())
            for (j in 0 until items.length()) {
                val item = items.optJSONObject(j) ?: continue
                val title = item.optString("title", "").trim()
                val startSec = item.optLong("real_start_timestamp", 0L)
                val endSec = item.optLong("real_end_timestamp", 0L)
                if (title.isEmpty() || startSec <= 0L || endSec <= startSec) continue
                val desc = item.optString("long_description", "").trim()
                    .ifBlank { item.optString("short_description", "").trim() }
                progs.add(
                    EpgProgram(
                        title = title,
                        description = desc,
                        startMs = startSec * 1000L,
                        stopMs = endSec * 1000L,
                        showId = item.optString("original_id", "").ifBlank { null }
                    )
                )
            }
            if (progs.isNotEmpty()) {
                out[cid] = progs.sortedBy { it.startMs }
            }
        }
        return out
    }

    internal fun parsePlutoTokenResponse(json: String, nowMs: Long): Pair<Long, String>? {
        return try {
            val root = JSONObject(json)
            if (root.optInt("status", -1) != 0) return null
            val data = root.optJSONObject("data") ?: return null
            val token = data.optString("token", "").trim()
            if (token.isEmpty()) return null
            val expRaw = data.optLong("exp", 0L)
            val expMs = when {
                expRaw <= 0L -> nowMs + PLUTO_TOKEN_DEFAULT_TTL_MS
                expRaw < 100_000_000_000L -> (expRaw * 1000L) - 60_000L
                else -> expRaw - 60_000L
            }.coerceAtLeast(nowMs + 60_000L)
            expMs to token
        } catch (_: Exception) {
            null
        }
    }

    private fun extractBestImage(images: JSONObject?): String {
        if (images == null) return ""
        val keys = listOf("icon", "icon_focus", "poster", "poster_hr", "background", "thumbnail")
        for (k in keys) {
            val v = images.opt(k)
            val link = when (v) {
                is JSONObject -> v.optString("link", "").trim()
                is String -> v.trim()
                else -> ""
            }
            if (link.startsWith("http://", true) || link.startsWith("https://", true)) return link
        }
        return ""
    }

    private fun httpGet(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun readFile(file: File): String = try {
        if (file.exists() && file.length() > 0L) file.readText(Charsets.UTF_8) else ""
    } catch (_: Exception) {
        ""
    }

    private fun toLowerHex(bytes: ByteArray): String {
        val hex = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }
}
