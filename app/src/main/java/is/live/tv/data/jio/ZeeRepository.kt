package `is`.live.tv.data.jio

import `is`.live.tv.data.repo.CncPayloadDecoder
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

object ZeeRepository {
    val LIVE_COOKIE_URLS = listOf(
        "https://allinonereborn2.online/jtv-fetch/jstarcookie/cookie2.json",
        "https://allinonereborn2.online/jtv-fetch/jstarcookie/cookie.json"
    )
    const val LIVE_COOKIE_URL = "https://allinonereborn2.online/jtv-fetch/jstarcookie/cookie2.json"
    const val ZEE_M3U_URL = "https://raw.githubusercontent.com/rathee-ashish/zee-playlist/main/zee.m3u"
    const val SONY_M3U_URL = "https://vk-playlist.pages.dev/sony.m3u"

    private const val COOKIE_CACHE_FILE = "jio_live_tokens.json"
    private const val ZEE_M3U_CACHE_FILE = "jio_zee_playlist.m3u"
    private const val SONY_M3U_CACHE_FILE = "jio_sony_playlist.m3u"
    private const val DEAD_LINK_TTL_MS = 10L * 60L * 1000L

    private val background = Executors.newSingleThreadExecutor()
    private val HEX_128 = Regex("^[0-9a-fA-F]{32}$")
    private val EXP_REGEX = Regex("exp=(\\d+)")
    private val ALNUM_REGEX = Regex("[^a-z0-9]")

    data class LiveTokenInfo(
        val streamUrl: String,
        val cookie: String,
        val expiryEpochSec: Long
    )

    data class ZeeChannelMeta(
        val channelId: Int,
        val cleanName: String,
        val group: String,
        val language: String,
        val stbNumber: Int = 0,
        val logoUrl: String = ""
    )

    private val liveTokensMap = ConcurrentHashMap<String, LiveTokenInfo>()
    private val zeeChannelsMap = ConcurrentHashMap<String, ZeeChannel>()
    private val deadStreamUrls = ConcurrentHashMap<String, Long>()

    @Volatile
    private var lastExpiredRefreshMs = 0L

    @Volatile
    private var lastAheadRefreshMs = 0L

    @Volatile
    private var lastFeedTimestamp: String = ""

    @Volatile
    private var lastFreshTokenCount: Int = 0

    @Volatile
    private var lastTotalTokenCount: Int = 0

    // Static channel metadata lookup (no expiring URLs, tokens, or keys)
    private val CHANNEL_METADATA = mapOf(
        // Zee Channels
        "zeetvhd" to ZeeChannelMeta(167, "Zee TV HD", "Entertainment", "Hindi", 104),
        "zeecinemahd" to ZeeChannelMeta(165, "Zee Cinema HD", "Movies", "Hindi", 204),
        "zeetalkies" to ZeeChannelMeta(153, "Zee Talkies", "Movies", "Marathi", 853),
        "andpictureshd" to ZeeChannelMeta(185, "And Pictures HD", "Movies", "Hindi", 208),
        "andpictures" to ZeeChannelMeta(1839, "And Pictures", "Movies", "Hindi", 207),
        "zeeyuva" to ZeeChannelMeta(414, "Zee Yuva", "Entertainment", "Marathi", 858),
        "zee24taas" to ZeeChannelMeta(442, "Zee 24 Taas", "News", "Marathi", 9005),
        "zeemarathi" to ZeeChannelMeta(445, "Zee Marathi", "Entertainment", "Marathi", 851),
        "andtvhd" to ZeeChannelMeta(472, "And TV HD", "Entertainment", "Hindi", 110),
        "zeecinema" to ZeeChannelMeta(484, "Zee Cinema", "Movies", "Hindi", 203),
        "zeeaction" to ZeeChannelMeta(488, "Zee Action", "Movies", "Hindi", 213),
        "zeebollywood" to ZeeChannelMeta(487, "Zee Bollywood", "Movies", "Hindi", 211),
        "zeenews" to ZeeChannelMeta(504, "Zee News", "News", "Hindi", 1007),
        "zeeuttarpradeshuttarakhand" to ZeeChannelMeta(572, "Zee UP UK", "News", "Hindi", 1020),
        "zeeupuk" to ZeeChannelMeta(572, "Zee UP UK", "News", "Hindi", 1020),
        "zing" to ZeeChannelMeta(585, "Zing", "Music", "Hindi", 453),
        "zeebharat" to ZeeChannelMeta(652, "Zee Bharat", "News", "Hindi", 1022),
        "zeepunjabharyanahimachalpradesh" to ZeeChannelMeta(654, "Zee Punjab Haryana HP", "News", "Punjabi", 9029),
        "zeepunjabharyanahp" to ZeeChannelMeta(654, "Zee Punjab Haryana HP", "News", "Punjabi", 9029),
        "zeemadhyapradeshchattisgarh" to ZeeChannelMeta(658, "Zee MP Chattisgarh", "News", "Hindi", 1017),
        "zeempchattisgarh" to ZeeChannelMeta(658, "Zee MP Chattisgarh", "News", "Hindi", 1017),
        "zeebusiness" to ZeeChannelMeta(657, "Zee Business", "Business", "Hindi", 1011),
        "zeebiharjharkhand" to ZeeChannelMeta(661, "Zee Bihar Jharkhand", "News", "Bhojpuri", 9015),
        "zeerajasthannews" to ZeeChannelMeta(659, "Zee Rajasthan", "News", "Hindi", 1019),
        "zeerajasthan" to ZeeChannelMeta(659, "Zee Rajasthan", "News", "Hindi", 1019),
        "zeedelhincrharyana" to ZeeChannelMeta(724, "Zee Delhi NCR Haryana", "News", "Hindi", 1051),
        "zeetalkieshd" to ZeeChannelMeta(1358, "Zee Talkies HD", "Movies", "Marathi", 854),
        "zeemarathihd" to ZeeChannelMeta(1360, "Zee Marathi HD", "Entertainment", "Marathi", 852),
        "zeetv" to ZeeChannelMeta(1351, "Zee TV", "Entertainment", "Hindi", 103),
        "zeeclassic" to ZeeChannelMeta(1691, "Zee Classic", "Movies", "Hindi", 217),
        "zeebiskope" to ZeeChannelMeta(1745, "Zee Biskope", "Movies", "Bhojpuri", 878),
        "zeepowerhd" to ZeeChannelMeta(1746, "Zee Power HD", "Movies", "Kannada"),
        "zeepunjabi" to ZeeChannelMeta(1751, "Zee Punjabi", "Entertainment", "Punjabi"),
        "zeezesthd" to ZeeChannelMeta(2757, "Zee Zest HD", "Lifestyle", "English"),
        "zeethirai" to ZeeChannelMeta(2256, "Zee Thirai", "Movies", "Tamil", 922),
        "zeethiraihd" to ZeeChannelMeta(3051, "Zee Thirai HD", "Movies", "Tamil", 923),

        // Star Sports Channels
        "starsportsselect1hd" to ZeeChannelMeta(460, "Star Sports Select 1 HD", "Sports", "English", 410),
        "starsportsselect1" to ZeeChannelMeta(1123, "Star Sports Select 1", "Sports", "English", 409),
        "starsportsselect2hd" to ZeeChannelMeta(461, "Star Sports Select 2 HD", "Sports", "English", 412),
        "starsportsselect2" to ZeeChannelMeta(1114, "Star Sports Select 2", "Sports", "English", 411),
        "starsports1hd" to ZeeChannelMeta(1106, "Star Sports 1 HD", "Sports", "English", 402),
        "starsports1" to ZeeChannelMeta(1142, "Star Sports 1", "Sports", "English", 401),
        "starsports1hindihd" to ZeeChannelMeta(1108, "Star Sports 1 Hindi HD", "Sports", "Hindi", 404),
        "starsports1hindi" to ZeeChannelMeta(362, "Star Sports 1 Hindi", "Sports", "Hindi", 403),
        "starsports2hd" to ZeeChannelMeta(1109, "Star Sports 2 HD", "Sports", "English", 406),
        "starsports2" to ZeeChannelMeta(1141, "Star Sports 2", "Sports", "English", 405),
        "starsports2hindihd" to ZeeChannelMeta(1984, "Star Sports 2 Hindi HD", "Sports", "Hindi"),
        "starsports2hindi" to ZeeChannelMeta(1985, "Star Sports 2 Hindi", "Sports", "Hindi"),
        "starsports3" to ZeeChannelMeta(1389, "Star Sports 3", "Sports", "Hindi", 407),
        "starsportskhel" to ZeeChannelMeta(1998, "Star Sports Khel", "Sports", "Hindi"),
        "starsports1tamilhd" to ZeeChannelMeta(3277, "Star Sports 1 Tamil HD", "Sports", "Tamil"),
        "starsports1tamil" to ZeeChannelMeta(1124, "Star Sports 1 Tamil", "Sports", "Tamil", 413),
        "starsports1teluguhd" to ZeeChannelMeta(3278, "Star Sports 1 Telugu HD", "Sports", "Telugu"),
        "starsports1telugu" to ZeeChannelMeta(1651, "Star Sports 1 Telugu", "Sports", "Telugu", 414),
        "starsports1kannada" to ZeeChannelMeta(1650, "Star Sports 1 Kannada", "Sports", "Kannada", 415),
        "starsports2kannada" to ZeeChannelMeta(1122, "Star Sports 2 Kannada", "Sports", "Kannada"),
        "starsports2tamilhd" to ZeeChannelMeta(3273, "Star Sports 2 Tamil HD", "Sports", "Tamil"),
        "starsports2tamil" to ZeeChannelMeta(2853, "Star Sports 2 Tamil", "Sports", "Tamil"),
        "starsports2teluguhd" to ZeeChannelMeta(3274, "Star Sports 2 Telugu HD", "Sports", "Telugu"),
        "starsports2telugu" to ZeeChannelMeta(2852, "Star Sports 2 Telugu", "Sports", "Telugu"),

        // Sony Sports
        "sonysportsten1hd" to ZeeChannelMeta(162, "Sony Ten 1 HD", "Sports", "English", 422),
        "sonyten1hd" to ZeeChannelMeta(162, "Sony Ten 1 HD", "Sports", "English", 422),
        "ten1hd" to ZeeChannelMeta(162, "Sony Ten 1 HD", "Sports", "English", 422),
        "sonysportsten1" to ZeeChannelMeta(514, "Sony Ten 1", "Sports", "English", 421),
        "sonyten1" to ZeeChannelMeta(514, "Sony Ten 1", "Sports", "English", 421),
        "ten1sd" to ZeeChannelMeta(514, "Sony Ten 1", "Sports", "English", 421),
        "ten1" to ZeeChannelMeta(514, "Sony Ten 1", "Sports", "English", 421),
        "sonysportsten2hd" to ZeeChannelMeta(891, "Sony Ten 2 HD", "Sports", "English", 424),
        "sonyten2hd" to ZeeChannelMeta(891, "Sony Ten 2 HD", "Sports", "English", 424),
        "ten2hd" to ZeeChannelMeta(891, "Sony Ten 2 HD", "Sports", "English", 424),
        "sonysportsten2" to ZeeChannelMeta(523, "Sony Ten 2", "Sports", "English", 423),
        "sonyten2" to ZeeChannelMeta(523, "Sony Ten 2", "Sports", "English", 423),
        "ten2sd" to ZeeChannelMeta(523, "Sony Ten 2", "Sports", "English", 423),
        "ten2" to ZeeChannelMeta(523, "Sony Ten 2", "Sports", "English", 423),
        "sonysportsten3hd" to ZeeChannelMeta(892, "Sony Ten 3 HD Hindi", "Sports", "Hindi", 426),
        "sonyten3hd" to ZeeChannelMeta(892, "Sony Ten 3 HD Hindi", "Sports", "Hindi", 426),
        "sonyten3hdhindi" to ZeeChannelMeta(892, "Sony Ten 3 HD Hindi", "Sports", "Hindi", 426),
        "ten3hd" to ZeeChannelMeta(892, "Sony Ten 3 HD Hindi", "Sports", "Hindi", 426),
        "sonysportsten3" to ZeeChannelMeta(524, "Sony Ten 3 Hindi", "Sports", "Hindi", 425),
        "sonyten3" to ZeeChannelMeta(524, "Sony Ten 3 Hindi", "Sports", "Hindi", 425),
        "sonyten3hindi" to ZeeChannelMeta(524, "Sony Ten 3 Hindi", "Sports", "Hindi", 425),
        "ten3sd" to ZeeChannelMeta(524, "Sony Ten 3 Hindi", "Sports", "Hindi", 425),
        "ten3" to ZeeChannelMeta(524, "Sony Ten 3 Hindi", "Sports", "Hindi", 425),
        "sonysportsten4hd" to ZeeChannelMeta(1772, "Sony Ten 4 HD Tamil", "Sports", "Tamil", 428),
        "sonyten4hd" to ZeeChannelMeta(1772, "Sony Ten 4 HD Tamil", "Sports", "Tamil", 428),
        "ten4hd" to ZeeChannelMeta(1772, "Sony Ten 4 HD Tamil", "Sports", "Tamil", 428),
        "sonysportsten4" to ZeeChannelMeta(1774, "Sony Ten 4 Tamil", "Sports", "Tamil", 427),
        "sonyten4" to ZeeChannelMeta(1774, "Sony Ten 4 Tamil", "Sports", "Tamil", 427),
        "ten4sd" to ZeeChannelMeta(1774, "Sony Ten 4 Tamil", "Sports", "Tamil", 427),
        "ten4" to ZeeChannelMeta(1774, "Sony Ten 4 Tamil", "Sports", "Tamil", 427),
        "sonysportsten5hd" to ZeeChannelMeta(155, "Sony Ten 5 HD", "Sports", "English", 430),
        "sonyten5hd" to ZeeChannelMeta(155, "Sony Ten 5 HD", "Sports", "English", 430),
        "sonysixhd" to ZeeChannelMeta(155, "Sony Ten 5 HD", "Sports", "English", 430),
        "ten5hd" to ZeeChannelMeta(155, "Sony Ten 5 HD", "Sports", "English", 430),
        "sonysportsten5" to ZeeChannelMeta(525, "Sony Ten 5", "Sports", "English", 429),
        "sonyten5" to ZeeChannelMeta(525, "Sony Ten 5", "Sports", "English", 429),
        "sonysix" to ZeeChannelMeta(525, "Sony Ten 5", "Sports", "English", 429),
        "sonysixsd" to ZeeChannelMeta(525, "Sony Ten 5", "Sports", "English", 429),
        "ten5" to ZeeChannelMeta(525, "Sony Ten 5", "Sports", "English", 429),
        "ddsports" to ZeeChannelMeta(204, "DD Sports", "Sports", "Hindi", 400),

        // Sony Entertainment & Movies
        "sethd" to ZeeChannelMeta(291, "SET HD", "Entertainment", "Hindi", 108),
        "set" to ZeeChannelMeta(1396, "SET", "Entertainment", "Hindi", 107),
        "setsd" to ZeeChannelMeta(1396, "SET", "Entertainment", "Hindi", 107),
        "sonysabhd" to ZeeChannelMeta(471, "Sony SAB HD", "Entertainment", "Hindi", 114),
        "sabhd" to ZeeChannelMeta(471, "Sony SAB HD", "Entertainment", "Hindi", 114),
        "sonysab" to ZeeChannelMeta(154, "Sony SAB", "Entertainment", "Hindi", 113),
        "sab" to ZeeChannelMeta(154, "Sony SAB", "Entertainment", "Hindi", 113),
        "sabsd" to ZeeChannelMeta(154, "Sony SAB", "Entertainment", "Hindi", 113),
        "sonypal" to ZeeChannelMeta(474, "Sony Pal", "Entertainment", "Hindi", 116),
        "sonypalsd" to ZeeChannelMeta(474, "Sony Pal", "Entertainment", "Hindi", 116),
        "sonyaath" to ZeeChannelMeta(697, "Sony Aath", "Entertainment", "Bengali", 824),
        "sonyaathsd" to ZeeChannelMeta(697, "Sony Aath", "Entertainment", "Bengali", 824),
        "sonymarathi" to ZeeChannelMeta(1146, "Sony Marathi", "Entertainment", "Marathi", 859),
        "sonymarathisd" to ZeeChannelMeta(1146, "Sony Marathi", "Entertainment", "Marathi", 859),
        "sonymaxhd" to ZeeChannelMeta(476, "Sony Max HD", "Movies", "Hindi", 202),
        "sonymax" to ZeeChannelMeta(289, "Sony Max SD", "Movies", "Hindi", 201),
        "sonymaxsd" to ZeeChannelMeta(289, "Sony Max SD", "Movies", "Hindi", 201),
        "sonymax2" to ZeeChannelMeta(483, "Sony MAX2", "Movies", "Hindi", 212),
        "max2" to ZeeChannelMeta(483, "Sony MAX2", "Movies", "Hindi", 212),
        "sonywah" to ZeeChannelMeta(1393, "Sony Wah", "Movies", "Hindi", 214),
        "sonypixhd" to ZeeChannelMeta(762, "Sony Pix HD", "Movies", "English", 252),
        "pixhd" to ZeeChannelMeta(762, "Sony Pix HD", "Movies", "English", 252),
        "sonybbcearthhd" to ZeeChannelMeta(852, "Sony BBC Earth HD", "Infotainment", "English", 752),
        "bbcearthhd" to ZeeChannelMeta(852, "Sony BBC Earth HD", "Infotainment", "English", 752),
        "sonyyay" to ZeeChannelMeta(872, "Sony Yay Hindi", "Kids", "Hindi", 654),
        "sonyyaysd" to ZeeChannelMeta(872, "Sony Yay Hindi", "Kids", "Hindi", 654)
    )

    fun getTokenHealthSummary(): String {
        val ts = if (lastFeedTimestamp.isNotBlank()) " · feed: $lastFeedTimestamp" else ""
        return when {
            lastTotalTokenCount == 0 -> "Not fetched yet$ts"
            lastFreshTokenCount == 0 -> "All $lastTotalTokenCount cached tokens expired$ts"
            else -> "$lastFreshTokenCount / $lastTotalTokenCount tokens fresh$ts"
        }
    }

    fun loadZeeChannels(cacheDir: File, network: Boolean = true): List<JioChannel> {
        val zeeContent = fetchM3uContent(cacheDir, ZEE_M3U_URL, ZEE_M3U_CACHE_FILE, network)
        val sonyContent = fetchM3uContent(cacheDir, SONY_M3U_URL, SONY_M3U_CACHE_FILE, network)
        val tokensJson = readLiveTokensJson(cacheDir, network)

        val combined = ArrayList<ZeeChannel>()
        if (zeeContent.isNotBlank()) combined.addAll(parseM3u(zeeContent))
        if (sonyContent.isNotBlank()) combined.addAll(parseM3u(sonyContent))

        val newMap = LinkedHashMap<String, ZeeChannel>()
        for (zc in combined) {
            newMap[zc.id] = zc
            newMap[zc.channelNumber.toString()] = zc
            newMap["zee_${zc.channelNumber}"] = zc
        }
        zeeChannelsMap.putAll(newMap)

        applyLiveTokens(tokensJson)

        val channels = ArrayList<JioChannel>()
        val seen = HashSet<Int>()
        for (zc in zeeChannelsMap.values) {
            if (!seen.add(zc.channelNumber)) continue
            val jwk = if (zc.licenseKey.isNotEmpty()) clearKeyToJwkJson(zc.licenseKey) else ""
            channels.add(
                JioChannel(
                    id = zc.id,
                    name = zc.name,
                    logoUrl = zc.logoUrl,
                    group = zc.group,
                    channelNumber = zc.channelNumber,
                    language = zc.language,
                    isDrm = jwk.isNotEmpty(),
                    stbNumber = zc.stbNumber,
                    streamUrl = zc.streamUrl,
                    licenseUrl = if (jwk.isNotEmpty()) "jwk:$jwk" else "",
                    isThirdParty = true
                )
            )
        }
        channels.sortBy { it.channelNumber }
        return channels
    }

    fun isZeeChannel(channelId: String): Boolean =
        zeeChannelsMap.containsKey(channelId) || zeeChannelsMap.containsKey(channelId.removePrefix("zee_"))

    fun hasAnyFreshToken(): Boolean {
        val nowSec = JioClock.nowMs() / 1000L
        return liveTokensMap.values.any { it.expiryEpochSec > nowSec + 120L }
    }

    fun markDead(streamUrl: String?) {
        val base = streamUrl?.substringBefore('?')?.takeIf { it.isNotBlank() } ?: return
        deadStreamUrls[base] = System.currentTimeMillis()
    }

    fun isStreamDead(streamUrl: String?): Boolean {
        val base = streamUrl?.substringBefore('?')?.takeIf { it.isNotBlank() } ?: return false
        val at = deadStreamUrls[base] ?: return false
        if ((System.currentTimeMillis() - at) > DEAD_LINK_TTL_MS) {
            deadStreamUrls.remove(base)
            return false
        }
        return true
    }

    fun hasFreshStream(channelId: String): Boolean {
        val cleanId = channelId.removePrefix("zee_")
        val zc = zeeChannelsMap[channelId] ?: zeeChannelsMap[cleanId] ?: return false
        if (isStreamDead(zc.streamUrl)) return false
        return !isTokenExpired(zc.streamUrl, zc.cookie)
    }

    fun isTokenExpired(streamUrl: String?, cookie: String?, marginSec: Long = 120L): Boolean {
        val token = when {
            !streamUrl.isNullOrEmpty() && streamUrl.contains("__hdnea__=") ->
                streamUrl.substringAfter("__hdnea__=").substringBefore("&")
            !cookie.isNullOrEmpty() && cookie.contains("__hdnea__=") ->
                cookie.substringAfter("__hdnea__=").substringBefore(";")
            else -> return false
        }
        val expSec = EXP_REGEX.find(token)?.groupValues?.get(1)?.toLongOrNull() ?: return false
        val nowSec = JioClock.nowMs() / 1000L
        return nowSec >= (expSec - marginSec)
    }

    internal fun tokenFits(zc: ZeeChannel, tokenUrl: String): Boolean =
        zc.isMpd && zc.streamUrl.substringBefore('?') == tokenUrl.substringBefore('?')

    fun fetchLiveTokens(cacheDir: File): Int = applyLiveTokens(readLiveTokensJson(cacheDir, network = true))

    private fun countFreshTokensInJson(rawJson: String): Int {
        val nowSec = JioClock.nowMs() / 1000L
        return try {
            val root = JSONObject(rawJson)
            var fresh = 0
            listOf("successful_results", "failed_results").forEach { key ->
                val arr = root.optJSONArray(key) ?: return@forEach
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val furl = item.optJSONObject("error_details")?.optString("final_url").takeIf { !it.isNullOrEmpty() }
                        ?: item.optString("final_url", "")
                    if (!furl.contains("__hdnea__=")) continue
                    val exp = EXP_REGEX.find(furl)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    if (exp > nowSec + 120L) fresh++
                }
            }
            fresh
        } catch (_: Exception) {
            0
        }
    }

    private fun readLiveTokensJson(cacheDir: File, network: Boolean): String? {
        val file = File(cacheDir, COOKIE_CACHE_FILE)
        val cachedFresh = if (file.exists() && (System.currentTimeMillis() - file.lastModified()) < 20L * 60_000L) {
            runCatching { file.readText(Charsets.UTF_8) }.getOrNull()?.takeIf { countFreshTokensInJson(it) >= 100 }
        } else null
        if (!network && cachedFresh != null) return cachedFresh
        if (network) {
            var bestJson: String? = null
            var bestFresh = -1
            for (urlStr in LIVE_COOKIE_URLS) {
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 6_000
                        readTimeout = 12_000
                        requestMethod = "GET"
                        setRequestProperty("User-Agent", "Mozilla/5.0")
                    }
                    if (conn.responseCode in 200..299) {
                        val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        if (raw.isNotBlank()) {
                            val fresh = countFreshTokensInJson(raw)
                            if (fresh > bestFresh) {
                                bestFresh = fresh
                                bestJson = raw
                            }
                            if (fresh >= 100) break
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    conn?.disconnect()
                }
            }
            if (!bestJson.isNullOrBlank()) {
                try {
                    writeFileAtomically(file, bestJson)
                } catch (_: Exception) {
                }
                return bestJson
            }
        }
        return try {
            if (file.exists()) file.readText(Charsets.UTF_8) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun applyLiveTokens(rawJson: String?): Int {
        if (rawJson.isNullOrBlank()) return 0
        var count = 0
        var total = 0
        var fresh = 0
        val nowSec = JioClock.nowMs() / 1000L
        try {
            val root = JSONObject(rawJson)
            lastFeedTimestamp = root.optString("timestamp", "")
            val items = ArrayList<JSONObject>()
            listOf("failed_results", "successful_results").forEach { key ->
                val arr = root.optJSONArray(key) ?: return@forEach
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let(items::add)
                }
            }
            for (item in items) {
                val cid = item.optString("channel_id", "")
                if (cid.isEmpty()) continue
                val errDetails = item.optJSONObject("error_details")
                val furl = errDetails?.optString("final_url").takeIf { !it.isNullOrEmpty() }
                    ?: item.optString("final_url", "")
                if (!furl.contains("__hdnea__=")) continue
                val token = furl.substringAfter("__hdnea__=").substringBefore("&")
                val cookieStr = "__hdnea__=$token"
                val expSec = EXP_REGEX.find(token)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                total++
                if (expSec > nowSec) fresh++
                liveTokensMap[furl.substringBefore('?')] = LiveTokenInfo(furl, cookieStr, expSec)
            }
            for (existing in zeeChannelsMap.values.distinct()) {
                val tok = liveTokensMap[existing.streamUrl.substringBefore('?')] ?: continue
                if (!tokenFits(existing, tok.streamUrl) || tok.streamUrl == existing.streamUrl) continue
                val existingExp = EXP_REGEX.find(existing.streamUrl)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                if (existingExp > 0L && tok.expiryEpochSec in 1L until existingExp) continue
                val updated = existing.copy(streamUrl = tok.streamUrl, cookie = tok.cookie)
                zeeChannelsMap[existing.id] = updated
                zeeChannelsMap[existing.channelNumber.toString()] = updated
                zeeChannelsMap["zee_${existing.channelNumber}"] = updated
                count++
            }
        } catch (_: Exception) {
        }
        lastTotalTokenCount = total
        lastFreshTokenCount = fresh
        return count
    }

    /**
     * Resolves a ZeeRepository stream dynamically with fresh headers & cookies.
     * Returns null immediately if its `__hdnea__` token is expired (so callers fall straight
     * through to JioTV or CNCVerse without wasting seconds on a guaranteed HTTP 403).
     */
    fun getStreamDataForChannel(
        cacheDir: File,
        channelId: String,
        forceRefresh: Boolean = false
    ): JioStreamData? {
        val cleanId = channelId.removePrefix("zee_")
        var zc = zeeChannelsMap[channelId] ?: zeeChannelsMap[cleanId]
        if (zc == null) {
            loadZeeChannels(cacheDir, network = true)
            zc = zeeChannelsMap[channelId] ?: zeeChannelsMap[cleanId]
        }
        if (zc == null) return null

        val expired = isTokenExpired(zc.streamUrl, zc.cookie)
        val isManagedToken = zc.streamUrl.contains("jiotvpllive.cdn.jio.com") || zc.cookie.contains("__hdnea__=")
        val now = System.currentTimeMillis()
        if (isManagedToken && !expired && !forceRefresh &&
            (now - lastAheadRefreshMs) > 5 * 60_000L &&
            isTokenExpired(zc.streamUrl, zc.cookie, marginSec = 20 * 60L)
        ) {
            lastAheadRefreshMs = now
            background.execute {
                try {
                    fetchLiveTokens(cacheDir)
                } catch (_: Exception) {
                }
            }
        }
        if (isManagedToken && (forceRefresh || (expired && (now - lastExpiredRefreshMs) > 60_000L))) {
            if (!forceRefresh) lastExpiredRefreshMs = now
            fetchLiveTokens(cacheDir)
            zc = zeeChannelsMap[channelId] ?: zeeChannelsMap[cleanId] ?: zc
            val liveTok = liveTokensMap[zc.streamUrl.substringBefore('?')]
            if (liveTok != null && liveTok.streamUrl != zc.streamUrl && tokenFits(zc, liveTok.streamUrl)) {
                zc = zc.copy(streamUrl = liveTok.streamUrl, cookie = liveTok.cookie)
                zeeChannelsMap[zc.id] = zc
                zeeChannelsMap[zc.channelNumber.toString()] = zc
                zeeChannelsMap["zee_${zc.channelNumber}"] = zc
            }
        }

        // Reject still-expired or recently-dead stream immediately instead of triggering a slow 403/500
        if (isTokenExpired(zc.streamUrl, zc.cookie) || isStreamDead(zc.streamUrl)) {
            return null
        }

        val jwkJson = if (zc.licenseKey.isNotEmpty()) clearKeyToJwkJson(zc.licenseKey) else ""
        val headers = LinkedHashMap<String, String>()
        if (zc.userAgent.isNotEmpty()) headers["User-Agent"] = zc.userAgent
        if (zc.referer.isNotEmpty()) headers["Referer"] = zc.referer
        if (zc.origin.isNotEmpty()) headers["Origin"] = zc.origin
        if (zc.cookie.isNotEmpty()) headers["Cookie"] = zc.cookie

        return JioStreamData(
            streamUrl = zc.streamUrl,
            licenseUrl = if (jwkJson.isNotEmpty()) "jwk:$jwkJson" else "",
            isMpd = zc.isMpd,
            headers = headers,
            licenseHeaders = headers,
            via = "ZeeRepo"
        )
    }

    private fun fetchM3uContent(
        cacheDir: File,
        urlStr: String,
        cacheFileName: String,
        network: Boolean
    ): String {
        val file = File(cacheDir, cacheFileName)
        if (network) {
            try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5_000
                    readTimeout = 6_000
                    requestMethod = "GET"
                }
                try {
                    if (conn.responseCode in 200..299) {
                        val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        if (text.contains("#EXTM3U")) {
                            writeFileAtomically(file, text)
                            return text
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (_: Exception) {
            }
        }
        return try {
            if (file.exists()) {
                val text = file.readText(Charsets.UTF_8)
                if (text.contains("#EXTM3U")) text else ""
            } else ""
        } catch (_: Exception) {
            ""
        }
    }

    fun parseM3u(m3uContent: String, raw: Boolean = false): List<ZeeChannel> {
        val list = ArrayList<ZeeChannel>()
        var currentId = ""
        var currentName = ""
        var currentLogo = ""
        var currentGroupTitle = ""
        var currentLangTag = ""
        var currentLicenseKey = ""
        var currentUserAgent = ""
        var currentReferer = ""
        var currentOrigin = ""
        var currentCookie = ""
        var currentManifestType = ""
        var currentChno = 0
        var index = 1

        for (rawLine in m3uContent.lines()) {
            val line = rawLine.trim()
            when {
                line.startsWith("#EXTINF:") -> {
                    currentId = parseTagValue(line, "tvg-id")
                    currentChno = parseTagValue(line, "tvg-chno").toIntOrNull() ?: 0
                    currentName = parseTagValue(line, "tvg-name").ifEmpty {
                        line.substringAfterLast(",").trim()
                    }
                    currentLogo = parseTagValue(line, "tvg-logo")
                    currentGroupTitle = parseTagValue(line, "group-title")
                    currentLangTag = parseTagValue(line, "tvg-language")
                }
                line.startsWith("#KODIPROP:inputstream.adaptive.license_key=", ignoreCase = true) -> {
                    currentLicenseKey = line.substringAfter("=")
                }
                line.startsWith("#KODIPROP:inputstream.adaptive.manifest_type=", ignoreCase = true) -> {
                    currentManifestType = line.substringAfter("=")
                }
                line.startsWith("#EXTVLCOPT:http-user-agent=", ignoreCase = true) -> {
                    currentUserAgent = line.substringAfter("=").filter { it != '"' }.trim()
                }
                line.startsWith("#EXTVLCOPT:http-referrer=", ignoreCase = true) ||
                    line.startsWith("#EXTVLCOPT:http-referer=", ignoreCase = true) -> {
                    currentReferer = line.substringAfter("=").trim()
                }
                line.startsWith("#EXTVLCOPT:http-origin=", ignoreCase = true) -> {
                    currentOrigin = line.substringAfter("=").trim()
                }
                line.startsWith("#EXTVLCOPT:http-extra-headers=Origin:", ignoreCase = true) -> {
                    currentOrigin = line.substringAfter("Origin:").trim()
                }
                line.startsWith("#EXTVLCOPT:http-cookie=", ignoreCase = true) -> {
                    currentCookie = line.substringAfter("=").trim()
                }
                line.startsWith("#EXTHTTP:", ignoreCase = true) -> {
                    val jsonStr = line.substringAfter(":")
                    parseJsonKey(jsonStr, "cookie").ifEmpty { parseJsonKey(jsonStr, "Cookie") }
                        .takeIf { it.isNotEmpty() }?.let { currentCookie = it }
                    parseJsonKey(jsonStr, "Referer").takeIf { it.isNotEmpty() }?.let { currentReferer = it }
                    parseJsonKey(jsonStr, "Origin").takeIf { it.isNotEmpty() }?.let { currentOrigin = it }
                    parseJsonKey(jsonStr, "User-Agent").takeIf { it.isNotEmpty() }?.let { currentUserAgent = it }
                }
                line.startsWith("http://") || line.startsWith("https://") -> {
                    var cleanUrl = line
                    if (cleanUrl.contains("|")) {
                        val parts = cleanUrl.split("|", limit = 2)
                        cleanUrl = parts[0]
                        pipeHeaders(parts.getOrNull(1).orEmpty(), decode = raw).forEach { (k, v) ->
                            when (k) {
                                "cookie" -> currentCookie = v
                                "referer", "referrer" -> currentReferer = v
                                "origin" -> currentOrigin = v
                                "user-agent" -> currentUserAgent = v
                            }
                        }
                    }
                    if (cleanUrl.endsWith("?")) cleanUrl = cleanUrl.dropLast(1)
                    cleanUrl = cleanUrl.replace("://jiotvpllive.cdn.jio.com//bpk-tv/", "://jiotvpllive.cdn.jio.com/bpk-tv/")
                    if (!cleanUrl.contains("__hdnea__") && currentCookie.contains("__hdnea__=")) {
                        val token = currentCookie.substringAfter("__hdnea__=")
                        cleanUrl += if (cleanUrl.contains("?")) "&__hdnea__=$token" else "?__hdnea__=$token"
                    }

                    val isJioCdn = cleanUrl.contains("jiotvpllive.cdn.jio.com") || cleanUrl.contains("jio.com")
                    val finalUa = currentUserAgent.ifEmpty {
                        if (isJioCdn) "@shoebbro" else "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"
                    }
                    val finalRef = currentReferer.ifEmpty { if (isJioCdn) "https://www.jiotv.com/" else "" }
                    val finalOrigin = currentOrigin.ifEmpty { if (isJioCdn) "https://www.jiotv.com" else "" }

                    val keyByName = currentName.lowercase().replace(ALNUM_REGEX, "")
                    val keyById = currentId.lowercase().replace(ALNUM_REGEX, "")
                    val meta = if (raw) null else (CHANNEL_METADATA[keyByName] ?: CHANNEL_METADATA[keyById])
                    val channelIdNum = meta?.channelId ?: currentId.toIntOrNull() ?: (9000 + index)
                    val finalName = meta?.cleanName ?: currentName.ifEmpty { "Channel $index" }
                    val finalGroup = meta?.group ?: currentGroupTitle.ifEmpty { if (raw) "Playlist" else "Sports" }
                    val finalLang = meta?.language ?: currentLangTag.ifEmpty { if (raw) "Others" else "Hindi" }
                    val finalStb = if (raw) currentChno else (meta?.stbNumber ?: 0)
                    val finalLogo = when {
                        meta?.logoUrl?.isNotEmpty() == true -> meta.logoUrl
                        currentLogo.isNotEmpty() && !currentLogo.contains("sonypicturesnetworks.com") -> currentLogo
                        else -> meta?.logoUrl ?: currentLogo
                    }

                    list.add(
                        ZeeChannel(
                            id = if (raw) currentId else channelIdNum.toString(),
                            name = finalName,
                            logoUrl = finalLogo,
                            group = finalGroup,
                            channelNumber = channelIdNum,
                            streamUrl = cleanUrl,
                            cookie = currentCookie,
                            userAgent = finalUa,
                            referer = finalRef,
                            origin = finalOrigin,
                            licenseKey = currentLicenseKey,
                            isMpd = currentManifestType.equals("mpd", ignoreCase = true) || cleanUrl.contains(".mpd"),
                            language = finalLang,
                            stbNumber = finalStb
                        )
                    )

                    currentId = ""
                    currentName = ""
                    currentLogo = ""
                    currentGroupTitle = ""
                    currentLangTag = ""
                    currentLicenseKey = ""
                    currentUserAgent = ""
                    currentReferer = ""
                    currentOrigin = ""
                    currentCookie = ""
                    currentManifestType = ""
                    currentChno = 0
                    index++
                }
            }
        }
        return list
    }

    internal fun pipeHeaders(params: String, decode: Boolean): List<Pair<String, String>> =
        params.split("&").mapNotNull { entry ->
            val eq = entry.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val key = entry.substring(0, eq).trim().lowercase()
            val rawVal = entry.substring(eq + 1).trim()
            val value = if (decode) {
                runCatching { java.net.URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
            } else rawVal
            if (key.isEmpty() || value.isEmpty()) null else key to value
        }

    internal fun validClearKeyPairs(clearKeyStr: String): List<Pair<String, String>> =
        clearKeyStr.split(",").mapNotNull { pair ->
            val parts = pair.trim().split(":").map { it.trim() }
            if (parts.size == 2 && HEX_128.matches(parts[0]) && HEX_128.matches(parts[1])) {
                parts[0] to parts[1]
            } else {
                null
            }
        }

    fun clearKeyToJwkJson(clearKeyStr: String): String {
        val pairs = validClearKeyPairs(clearKeyStr)
        if (pairs.isEmpty()) return ""
        return CncPayloadDecoder.pairsToClearKeyJwkJson(pairs)
    }

    private fun parseTagValue(line: String, tagName: String): String {
        val pattern = "$tagName=\""
        val idx = line.indexOf(pattern)
        if (idx == -1) return ""
        val start = idx + pattern.length
        val end = line.indexOf("\"", start)
        return if (end != -1) line.substring(start, end) else ""
    }

    private fun parseJsonKey(jsonStr: String, key: String): String {
        val pattern = "\"$key\""
        val keyIdx = jsonStr.indexOf(pattern)
        if (keyIdx == -1) return ""
        val colonIdx = jsonStr.indexOf(":", keyIdx + pattern.length)
        if (colonIdx == -1) return ""
        val firstQuote = jsonStr.indexOf("\"", colonIdx + 1)
        if (firstQuote == -1) return ""
        val secondQuote = jsonStr.indexOf("\"", firstQuote + 1)
        return if (secondQuote != -1) jsonStr.substring(firstQuote + 1, secondQuote) else ""
    }

    internal fun writeFileAtomically(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        try {
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
            }
        } finally {
            tmp.delete()
        }
    }
}
