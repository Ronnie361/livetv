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
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Direct TCL Channel (com.tcl.waterfall.overseas v7.5.1) Waterfall API client.
 * Uses TCL1-HMAC-SHA256 signing against hwlauncher-o.api.leiniao.com (dnum left empty "").
 * Note: liveProgramPage / liveInfoByChannelId return code 999999 without a registered TCL TV dnum,
 * so live channel discovery uses waterfall/tabs + waterfall/columns across active tabs,
 * and EPG falls back cleanly to XMLTV matching in EpgRepository.
 * Sets isCustomPlaylist = true so JioTV tokens/headers are never sent to external hosts.
 */
object TclChannelRepository {
    const val PROVIDER_TCL = "TCLPlus"
    const val BASE_HOST = "hwlauncher-o.api.leiniao.com"
    const val BASE_URL = "https://$BASE_HOST"
    const val APP_ID = "59e85e2e76e444e195c6db2df728751e"
    const val APP_PACKAGE = "com.tcl.waterfall.overseas"
    const val APP_TITLE = "tclchannel"
    const val APP_VERSION = "7.5.1.11.11210.4bce48d"
    const val APP_STORE_URL = "https://play.google.com/store/apps/details?id=$APP_PACKAGE"
    const val ID_PREFIX = "tcl:"

    private const val APP_KEY = "J#mCTzAQEPcG6cpl#qxX@hh0MrxxICyH"
    // Generic public MediaTek MT9653 TCL Asia-Pacific platform string (no personal device serial/dnum).
    private const val DEFAULT_CLIENT_TYPE = "TCL-AP-MT9653-S1"
    private const val CONTENT_TYPE = "application/json;charset=utf-8"
    private const val USER_AGENT = "okhttp/4.9.3"
    private const val CACHE_TTL_MS = 12L * 60L * 60L * 1000L
    private const val MAX_PAGES_PER_TAB = 3
    private const val PAGE_SIZE = 50
    private const val OK_CODE = 100000

    private val rng = SecureRandom()

    internal data class TabInfo(val tabId: Int, val tabName: String, val isWeb: Boolean)

    /** Builds the TCL1-HMAC-SHA256 request headers for a POST path and raw JSON body bytes. */
    internal fun signHeaders(
        path: String,
        bodyBytes: ByteArray,
        timestampSec: String = (System.currentTimeMillis() / 1000L).toString(),
        nonce: String = randomHex(8),
        host: String = BASE_HOST
    ): Map<String, String> {
        val bodyHash = base64NoWrap(sha256(bodyBytes))
        val signedHeaderNames = listOf("content-type", "host", "xtcl-nonce")
        val values = mapOf(
            "content-type" to CONTENT_TYPE,
            "host" to host,
            "xtcl-nonce" to nonce
        )
        val canonicalHeaders = signedHeaderNames.joinToString("") { "$it:${values[it]};" }
        val signedHeaders = signedHeaderNames.joinToString(";")
        val canonicalRequest = "POST\n$path\n\n$canonicalHeaders\n$bodyHash"
        val reqHash = base64NoWrap(sha256(canonicalRequest.toByteArray(Charsets.UTF_8)))
        val stringToSign = "TCL1-HMAC-SHA256\n$timestampSec\n$reqHash"
        val signature = base64NoWrap(hmacSha256(APP_KEY, stringToSign))
        val auth = "TCL1-HMAC-SHA256 Credential=$APP_ID,SignedHeaders=$signedHeaders,Signature=$signature"

        return linkedMapOf(
            "Content-Type" to CONTENT_TYPE,
            "Host" to host,
            "XTCL-App" to APP_PACKAGE,
            "XTCL-Timestamp" to timestampSec,
            "XTCL-nonce" to nonce,
            "XTCL-Authorization" to auth,
            "User-Agent" to USER_AGENT
        )
    }

    fun loadChannels(
        cacheDir: File,
        region: String = "all",
        forceNetwork: Boolean = false,
        cacheOnly: Boolean = false
    ): List<Channel> {
        val zone = mapRegionToZone(region)
        val cacheFile = File(cacheDir, "tcl_api_channels_${zone.lowercase()}.json")
        val stale = !cacheFile.exists() || cacheFile.length() == 0L ||
            (System.currentTimeMillis() - cacheFile.lastModified()) > CACHE_TTL_MS

        if (cacheOnly) {
            return readCachedChannels(cacheFile)
        }
        if (!forceNetwork && !stale) {
            val cached = readCachedChannels(cacheFile)
            if (cached.isNotEmpty()) return cached
        }

        val fetched = fetchAllLiveChannels(zone)
        if (fetched.isNotEmpty()) {
            runCatching { writeCachedChannels(cacheFile, fetched) }
            return fetched
        }
        return readCachedChannels(cacheFile)
    }

    private fun mapRegionToZone(region: String): String = when (region.trim().lowercase()) {
        "in" -> "IN"
        "gb", "uk" -> "GB"
        "ca" -> "CA"
        "au" -> "AU"
        "de" -> "DE"
        "es" -> "ES"
        "fr" -> "FR"
        "it" -> "IT"
        "eu" -> "DE"
        else -> "US"
    }

    private fun baseRequestJson(zone: String): JSONObject = JSONObject().apply {
        put("appPackage", APP_PACKAGE)
        put("appTitle", APP_TITLE)
        put("appVersion", APP_VERSION)
        put("clientType", DEFAULT_CLIENT_TYPE)
        put("dnum", "")
        put("language", "en")
        put("languageTag", "en-US")
        put("perRecStatus", 0)
        put("supportPay", 0)
        put("sysVersion", "12")
        put("versionSupport", 16383)
        put("zone", zone)
    }

    private fun currentTimeZoneString(): String {
        val offsetMin = TimeZone.getDefault().rawOffset / 60_000
        val sign = if (offsetMin >= 0) "+" else "-"
        val absMin = kotlin.math.abs(offsetMin)
        val hrs = absMin / 60
        val mins = absMin % 60
        return String.format("GMT%s%02d:%02d", sign, hrs, mins)
    }

    private fun fetchAllLiveChannels(zone: String): List<Channel> {
        val tabsBody = baseRequestJson(zone).apply {
            put("mode", "standard")
            put("templateId", 1)
            put("timeZone", currentTimeZoneString())
        }
        val tabsResp = httpPost("/api/v4/waterfall/tabs", tabsBody.toString()) ?: return emptyList()
        val tabs = parseTabsResponse(tabsResp)
        if (tabs.isEmpty()) return emptyList()

        val nowMs = System.currentTimeMillis()
        val byKey = LinkedHashMap<String, Channel>()
        for (tab in tabs) {
            if (tab.isWeb || tab.tabId <= 0) continue
            for (page in 1..MAX_PAGES_PER_TAB) {
                val colsBody = baseRequestJson(zone).apply {
                    put("tabId", tab.tabId)
                    put("tabName", tab.tabName)
                    put("flag", 1)
                    put("pageNum", page)
                    put("pageSize", PAGE_SIZE)
                    put("mode", "standard")
                    put("flopImage", 0)
                }
                val colsResp = httpPost("/api/v4/waterfall/columns", colsBody.toString()) ?: break
                val (columnCount, channels) = parseColumnsResponse(colsResp, zone, nowMs)
                for (ch in channels) {
                    val key = ChannelCatalogMerger.canonicalKey(ch.name).ifBlank { ch.jioChannelId.ifBlank { ch.normalizedName } }
                    val existing = byKey[key]
                    if (existing == null || (existing.poster.isBlank() && ch.poster.isNotBlank())) {
                        byKey[key] = ch
                    }
                }
                if (columnCount < PAGE_SIZE) break
            }
        }
        return byKey.values.toList()
    }

    internal fun parseTabsResponse(json: String): List<TabInfo> {
        val root = try {
            JSONObject(json)
        } catch (_: Exception) {
            return emptyList()
        }
        if (root.optInt("code", -1) != OK_CODE) return emptyList()
        val tabs = root.optJSONObject("data")?.optJSONArray("waterFallTabs") ?: return emptyList()
        val out = ArrayList<TabInfo>(tabs.length())
        for (i in 0 until tabs.length()) {
            val t = tabs.optJSONObject(i) ?: continue
            val tabId = t.optInt("tabId", 0)
            if (tabId <= 0) continue
            val tabName = t.optString("tabName", "").trim()
                .ifBlank { t.optString("title", "").trim() }
            val isWeb = t.optBoolean("isWeb", false)
            out.add(TabInfo(tabId = tabId, tabName = tabName, isWeb = isWeb))
        }
        return out
    }

    internal fun parseColumnsResponse(
        json: String,
        zone: String = "US",
        nowMs: Long = System.currentTimeMillis()
    ): Pair<Int, List<Channel>> {
        val root = try {
            JSONObject(json)
        } catch (_: Exception) {
            return 0 to emptyList()
        }
        if (root.optInt("code", -1) != OK_CODE) return 0 to emptyList()
        val data = root.optJSONObject("data") ?: return 0 to emptyList()
        val columns = data.optJSONArray("columns") ?: data.optJSONArray("list") ?: return 0 to emptyList()

        val seenIds = HashSet<String>()
        val seenNames = HashSet<String>()
        val out = ArrayList<Channel>()
        for (ci in 0 until columns.length()) {
            val col = columns.optJSONObject(ci) ?: continue
            val colTitle = col.optString("title", "").trim()
                .ifBlank { col.optString("name", "").trim() }
            val blocks = col.optJSONArray("blocks") ?: continue
            for (bi in 0 until blocks.length()) {
                val block = blocks.optJSONObject(bi) ?: continue
                val resources = block.optJSONArray("resources") ?: continue
                for (ri in 0 until resources.length()) {
                    val res = resources.optJSONObject(ri) ?: continue
                    val rawAction = res.optString("livePlayAction", "").trim()
                    if (!rawAction.startsWith("http://", true) && !rawAction.startsWith("https://", true)) continue

                    val videoId = res.optString("videoId", "").trim()
                        .ifBlank { res.optString("id", "").trim() }
                    val rawTitle = extractTitle(res, rawAction)
                    if (rawTitle.isEmpty()) continue
                    val cleanName = ChannelClassifier.cleanSourceTitle(rawTitle).ifBlank { rawTitle }
                    val canonKey = ChannelCatalogMerger.canonicalKey(cleanName).ifBlank { rawTitle.lowercase() }
                    if ((videoId.isNotEmpty() && !seenIds.add(videoId)) || !seenNames.add(canonKey)) continue
                    val rawGenres = res.optString("genres", "").trim()
                    val firstGenre = rawGenres.split(',').firstOrNull()?.trim().orEmpty()
                    val rawCat = firstGenre.ifBlank {
                        when {
                            colTitle.contains("Movie", true) ||
                                colTitle.contains("Film", true) ||
                                colTitle.contains("Cinema", true) ||
                                colTitle.contains("Horror", true) ||
                                colTitle.contains("Thriller", true) ||
                                colTitle.contains("Love", true) ||
                                colTitle.contains("Romance", true) -> "Movies"
                            colTitle.contains("Kids", true) ||
                                colTitle.contains("Child", true) ||
                                colTitle.contains("Cartoon", true) ||
                                colTitle.contains("Anime", true) -> "Kids"
                            colTitle.contains("News", true) -> "News"
                            colTitle.contains("Sport", true) -> "Sports"
                            colTitle.contains("Music", true) -> "Music"
                            colTitle.contains("Docu", true) ||
                                colTitle.contains("Fact", true) ||
                                colTitle.contains("Crime", true) ||
                                colTitle.contains("Wild", true) -> "Infotainment"
                            colTitle.contains("Comedy", true) -> "Comedy"
                            colTitle.contains("Food", true) ||
                                colTitle.contains("Travel", true) ||
                                colTitle.contains("Lifestyle", true) -> "Lifestyle"
                            colTitle.contains("Business", true) -> "Business"
                            else -> "Entertainment"
                        }
                    }
                    val category = ChannelClassifier.refineCategory(cleanName, rawCat)
                    val langValue = ChannelClassifier.normalizeLanguage(extractLanguageTag(res.opt("languageTag")))
                    val baseLangs = if (langValue.isNotBlank()) listOf(langValue) else emptyList()
                    val languages = ChannelClassifier.refineLanguages(cleanName, rawCat, baseLangs)
                    val poster = extractBestPoster(res)
                    val rating = extractRatingTag(res.opt("classificationTag"))
                    val playUrl = FastUrlMacroReplacer.replaceForTcl(
                        url = rawAction,
                        channelTitle = cleanName,
                        contentId = videoId,
                        contentGenre = rawGenres.ifBlank { category },
                        language = mapLanguageCode(langValue),
                        country = zone,
                        rating = rating,
                        nowMs = nowMs
                    )
                    val idKey = if (videoId.isNotBlank()) "$ID_PREFIX$videoId" else ""
                    val normKey = LanguageClassifier.normalizeKey("tcl:$cleanName")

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
                                    provider = PROVIDER_TCL,
                                    streams = listOf(
                                        RawStreamSpec(
                                            url = playUrl,
                                            title = cleanName,
                                            poster = poster,
                                            nation = category,
                                            licenseUrl = "",
                                            userAgent = USER_AGENT,
                                            cookie = "",
                                            headers = emptyMap()
                                        )
                                    ),
                                    jioChannelId = idKey
                                )
                            ),
                            jioChannelId = idKey,
                            isCustomPlaylist = true
                        )
                    )
                }
            }
        }
        return columns.length() to out
    }

    private fun extractTitle(res: JSONObject, actionUrl: String): String {
        val titleField = res.opt("title")
        if (titleField is JSONArray) {
            val first = titleField.optString(0, "").trim()
            if (first.isNotEmpty()) return first
        } else if (titleField is String && titleField.isNotBlank()) {
            return titleField.trim()
        }
        val resTitle = res.optString("resTitle", "").trim()
        if (resTitle.isNotEmpty()) return resTitle
        return extractQueryParam(actionUrl, "channel_name")
            .ifBlank { extractQueryParam(actionUrl, "content_title") }
    }

    private fun extractLanguageTag(value: Any?): String = when (value) {
        is JSONObject -> value.optString("value", "").trim()
        is String -> value.trim()
        else -> ""
    }

    private fun extractRatingTag(value: Any?): String = when (value) {
        is JSONObject -> value.optString("value", "").trim()
        is String -> value.trim()
        else -> ""
    }

    private fun extractBestPoster(res: JSONObject): String {
        for (key in listOf("onFocusPoster", "outFocusPoster", "poster", "focusPosterUrl", "backgroundUrl")) {
            val v = res.optString(key, "").trim()
            if (v.startsWith("http://", true) || v.startsWith("https://", true)) return v
        }
        return ""
    }

    private fun extractQueryParam(url: String, key: String): String {
        val qIdx = url.indexOf('?')
        if (qIdx < 0 || qIdx + 1 >= url.length) return ""
        val query = url.substring(qIdx + 1)
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            if (pair.substring(0, eq).equals(key, ignoreCase = true)) {
                return runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8").trim() }
                    .getOrDefault(pair.substring(eq + 1).trim())
            }
        }
        return ""
    }

    private fun mapLanguageCode(language: String): String = when (language.trim().lowercase()) {
        "hindi" -> "hi"
        "spanish" -> "es"
        "french" -> "fr"
        "german" -> "de"
        "italian" -> "it"
        "portuguese" -> "pt"
        "korean" -> "ko"
        "japanese" -> "ja"
        "tamil" -> "ta"
        "telugu" -> "te"
        else -> "en"
    }

    private fun writeCachedChannels(file: File, channels: List<Channel>) {
        val arr = JSONArray()
        for (ch in channels) {
            val sp = ch.sources.firstOrNull()?.streams?.firstOrNull() ?: continue
            arr.put(JSONObject().apply {
                put("id", ch.jioChannelId)
                put("n", ch.name)
                put("nk", ch.normalizedName)
                put("c", ch.category)
                put("l", JSONArray(ch.languages))
                put("hd", ch.isHd)
                put("p", ch.poster)
                put("u", sp.url)
            })
        }
        ZeeRepository.writeFileAtomically(file, arr.toString())
    }

    private fun readCachedChannels(file: File): List<Channel> {
        if (!file.exists() || file.length() == 0L) return emptyList()
        return try {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("n", "").trim()
                    val url = o.optString("u", "").trim()
                    if (name.isEmpty() || url.isEmpty()) continue
                    val id = o.optString("id", "")
                    val poster = o.optString("p", "")
                    val cat = o.optString("c", "Entertainment")
                    val langsArr = o.optJSONArray("l")
                    val rawLangs = buildList {
                        if (langsArr != null) {
                            for (j in 0 until langsArr.length()) {
                                val lv = langsArr.optString(j, "").trim()
                                if (lv.isNotEmpty()) add(lv)
                            }
                        }
                    }
                    val cleanName = ChannelClassifier.cleanSourceTitle(name).ifBlank { name }
                    val langs = ChannelClassifier.refineLanguages(cleanName, cat, rawLangs)
                    add(
                        Channel(
                            number = 0,
                            name = cleanName,
                            normalizedName = o.optString("nk", LanguageClassifier.normalizeKey("tcl:$cleanName")),
                            category = ChannelClassifier.refineCategory(cleanName, cat),
                            languages = langs,
                            isHd = o.optBoolean("hd", false),
                            poster = poster,
                            sources = listOf(
                                StreamSource(
                                    addonBase = "",
                                    rawCncId = "",
                                    provider = PROVIDER_TCL,
                                    streams = listOf(
                                        RawStreamSpec(
                                            url = url,
                                            title = cleanName,
                                            poster = poster,
                                            nation = cat,
                                            licenseUrl = "",
                                            userAgent = USER_AGENT,
                                            cookie = "",
                                            headers = emptyMap()
                                        )
                                    ),
                                    jioChannelId = id
                                )
                            ),
                            jioChannelId = id,
                            isCustomPlaylist = true
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun httpPost(path: String, jsonBody: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
            val headers = signHeaders(path, bodyBytes)
            conn = (URL("$BASE_URL$path").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8_000
                readTimeout = 15_000
                for ((k, v) in headers) {
                    setRequestProperty(k, v)
                }
                setFixedLengthStreamingMode(bodyBytes.size)
            }
            conn.outputStream.use { it.write(bodyBytes) }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hmacSha256(key: String, message: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8))
    }

    private fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        rng.nextBytes(bytes)
        val chars = "0123456789abcdef"
        val out = CharArray(byteCount * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = chars[v ushr 4]
            out[i * 2 + 1] = chars[v and 0x0F]
        }
        return String(out)
    }

    /** Pure-Kotlin RFC 4648 Base64 NO_WRAP encoder (compatible with minSdk 24 and JVM tests). */
    internal fun base64NoWrap(input: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val sb = StringBuilder(((input.size + 2) / 3) * 4)
        var i = 0
        while (i < input.size) {
            val b0 = input[i].toInt() and 0xFF
            val hasB1 = i + 1 < input.size
            val hasB2 = i + 2 < input.size
            val b1 = if (hasB1) input[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) input[i + 2].toInt() and 0xFF else 0

            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(alphabet[(triple ushr 18) and 0x3F])
            sb.append(alphabet[(triple ushr 12) and 0x3F])
            sb.append(if (hasB1) alphabet[(triple ushr 6) and 0x3F] else '=')
            sb.append(if (hasB2) alphabet[triple and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }
}
