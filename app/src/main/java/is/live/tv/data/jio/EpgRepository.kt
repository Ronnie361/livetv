package `is`.live.tv.data.jio

import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

data class EpgSlotTriple(
    val previous: EpgProgram?,
    val current: EpgProgram?,
    val next: EpgProgram?,
    val fromNativeJio: Boolean
)

class EpgRepository(private val cacheDir: File) {

    private val nativeCache = ConcurrentHashMap<String, Pair<Long, List<EpgProgram>>>()
    @Volatile private var inlineEpgMap: Map<String, List<EpgProgram>> = emptyMap()
    @Volatile private var xmltvMap: Map<String, List<EpgProgram>> = emptyMap()
    @Volatile private var xmltvByName: Map<String, List<EpgProgram>> = emptyMap()
    @Volatile private var xmltvLoadedAtMs: Long = 0L
    @Volatile private var samsungRegion: String = SamsungTvPlusRepository.DEFAULT_REGION
    private val xmltvLock = Any()
    private val diskCacheDir: File = File(cacheDir, "epg_native_cache_v1")

    fun setInlinePrograms(map: Map<String, List<EpgProgram>>) {
        inlineEpgMap = map
    }

    fun setSamsungRegion(region: String) {
        val next = region.trim().lowercase().ifBlank { SamsungTvPlusRepository.DEFAULT_REGION }
        if (next != samsungRegion) {
            samsungRegion = next
            xmltvLoadedAtMs = 0L
        }
    }

    /** Instant in-memory / disk-cache lookup with zero network blocking (great for Timeline EPG Grid). */
    fun getCachedPrograms(jioChannelId: String, channelName: String): List<EpgProgram> {
        if (jioChannelId.startsWith("sam:")) {
            val rawSamId = jioChannelId.removePrefix("sam:")
            xmltvMap[rawSamId]?.takeIf { it.isNotEmpty() }?.let { return it }
            inlineEpgMap[jioChannelId]?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        if (jioChannelId.isNotBlank() && jioChannelId.all { it.isDigit() }) {
            nativeCache[jioChannelId]?.second?.takeIf { it.isNotEmpty() }?.let { return it }
            readDiskCache(jioChannelId)?.takeIf { it.isNotEmpty() }?.let {
                nativeCache[jioChannelId] = System.currentTimeMillis() to it
                return it
            }
        }
        val keyId = jioChannelId.trim()
        if (keyId.isNotEmpty()) {
            (xmltvMap[keyId] ?: xmltvMap["jtv$keyId"] ?: xmltvMap["$keyId.in"])?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val normName = normalizeName(channelName)
        val baseName = normalizeName(ChannelLanguage.detect(channelName).base)
        return xmltvByName[normName] ?: xmltvByName[baseName] ?: emptyList()
    }

    fun getDayProgramsForChannel(
        jioChannelId: String,
        channelName: String,
        preferNativeJio: Boolean,
        nowMs: Long = JioClock.nowMs()
    ): Pair<List<EpgProgram>, Boolean> {
        // 0. Samsung TV+ XMLTV full schedule takes priority over short inline programs when loaded
        if (jioChannelId.startsWith("sam:")) {
            val rawSamId = jioChannelId.removePrefix("sam:")
            xmltvMap[rawSamId]?.takeIf { it.isNotEmpty() }?.let { return it to false }
            val inline = inlineEpgMap[jioChannelId]
            if (!inline.isNullOrEmpty()) return inline to false
        }

        // 1. Official JioTV native EPG works for ALL numeric Jio IDs (even channels not in plan!)
        if (preferNativeJio && jioChannelId.isNotBlank() && jioChannelId.all { it.isDigit() }) {
            val native = getNativeProgramsCached(jioChannelId, nowMs)
            if (native.isNotEmpty()) {
                return native to true
            }
        }

        // 2. Fallback to mitthu786/tvepg & tsneh-tvepg.vercel.app XMLTV feeds
        ensureXmltvLoaded()
        val keyId = jioChannelId.trim()
        val listById = if (keyId.isNotEmpty()) xmltvMap[keyId] ?: xmltvMap["jtv$keyId"] ?: xmltvMap["$keyId.in"] else null
        val normName = normalizeName(channelName)
        val baseName = normalizeName(ChannelLanguage.detect(channelName).base)
        val list = listById ?: xmltvByName[normName] ?: xmltvByName[baseName]
        if (!list.isNullOrEmpty()) {
            return list to false
        }
        return emptyList<EpgProgram>() to false
    }

    fun getProgramsForChannel(
        jioChannelId: String,
        channelName: String,
        preferNativeJio: Boolean,
        nowMs: Long = JioClock.nowMs()
    ): EpgSlotTriple {
        val (list, fromNative) = getDayProgramsForChannel(jioChannelId, channelName, preferNativeJio, nowMs)
        return pickTriple(list, nowMs, fromNative)
    }

    private fun getNativeProgramsCached(channelId: String, nowMs: Long): List<EpgProgram> {
        val cached = nativeCache[channelId]
        if (cached != null && (nowMs - cached.first) in 0L until NATIVE_CACHE_TTL_MS) {
            return cached.second
        }
        val disk = readDiskCache(channelId, maxAgeMs = DISK_CACHE_TTL_MS, nowMs = nowMs)
        if (!disk.isNullOrEmpty()) {
            nativeCache[channelId] = nowMs to disk
            return disk
        }
        val combined = ArrayList<EpgProgram>(64)
        val today = getNativeDayValidated(channelId, offset = 0, nowMs = nowMs)
        val yesterday = getNativeDayValidated(channelId, offset = -1, nowMs = nowMs)
        combined.addAll(yesterday)
        combined.addAll(today)
        if (today.isEmpty() || today.maxOf { it.stopMs } < nowMs + 2 * 3600_000L) {
            combined.addAll(getNativeDayValidated(channelId, offset = 1, nowMs = nowMs))
        }
        val sorted = combined.distinctBy { "${it.startMs}_${it.title}" }.sortedBy { it.startMs }
        if (sorted.isNotEmpty()) {
            nativeCache[channelId] = nowMs to sorted
            writeDiskCache(channelId, sorted)
        }
        return sorted
    }

    private fun readDiskCache(channelId: String, maxAgeMs: Long = 12L * 3600_000L, nowMs: Long = System.currentTimeMillis()): List<EpgProgram>? {
        val f = File(diskCacheDir, "$channelId.json")
        if (!f.exists() || f.length() == 0L) return null
        if ((nowMs - f.lastModified()) > maxAgeMs) return null
        return try {
            val arr = org.json.JSONArray(f.readText(Charsets.UTF_8))
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val title = o.optString("t", "").trim()
                    val s = o.optLong("s", 0L)
                    val e = o.optLong("e", 0L)
                    if (title.isEmpty() || s <= 0L || e <= s) continue
                    add(
                        EpgProgram(
                            title = title,
                            description = o.optString("d", ""),
                            startMs = s,
                            stopMs = e,
                            srno = o.optString("sr", "").ifBlank { null },
                            showId = o.optString("id", "").ifBlank { null },
                            showtime = o.optString("st", "").ifBlank { null },
                            catchup = o.optBoolean("c", false)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun writeDiskCache(channelId: String, list: List<EpgProgram>) {
        try {
            diskCacheDir.mkdirs()
            val arr = org.json.JSONArray()
            for (p in list) {
                arr.put(JSONObject().apply {
                    put("t", p.title)
                    if (p.description.isNotEmpty()) put("d", p.description)
                    put("s", p.startMs)
                    put("e", p.stopMs)
                    p.srno?.let { put("sr", it) }
                    p.showId?.let { put("id", it) }
                    p.showtime?.let { put("st", it) }
                    if (p.catchup) put("c", true)
                })
            }
            ZeeRepository.writeFileAtomically(File(diskCacheDir, "$channelId.json"), arr.toString())
        } catch (_: Exception) {
        }
    }

    private fun getNativeDayValidated(channelId: String, offset: Int, nowMs: Long): List<EpgProgram> {
        val day = istDay(nowMs) + offset
        val first = fetchNativeDay(channelId, offset, bust = false)
        if (first.isEmpty() || guideDay(first) == day) return first
        val busted = fetchNativeDay(channelId, offset, bust = true)
        if (guideDay(busted) == day) return busted
        if (guideDay(busted) == day - 1) {
            val next = fetchNativeDay(channelId, offset + 1, bust = false)
            if (guideDay(next) == day) return next
        }
        return first
    }

    private fun fetchNativeDay(channelId: String, offset: Int, bust: Boolean): List<EpgProgram> {
        var conn: HttpURLConnection? = null
        return try {
            val buster = if (bust) "&_=${System.currentTimeMillis()}" else ""
            val url = URL("https://jiotvapi.cdn.jio.com/apis/v1.3/getepg/get?offset=$offset&channel_id=$channelId&langId=6$buster")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 8_000
                setRequestProperty("User-Agent", "okhttp/4.12.0")
                setRequestProperty("appname", "RJIL_JioTV")
                setRequestProperty("os", "android")
                setRequestProperty("devicetype", "phone")
            }
            if (conn.responseCode !in 200..299) return emptyList()
            JioClock.learn(conn.date)
            val isGzip = "gzip".equals(conn.contentEncoding, ignoreCase = true)
            val stream = if (isGzip) GZIPInputStream(conn.inputStream) else conn.inputStream
            val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val arr = JSONObject(text).optJSONArray("epg") ?: return emptyList()
            val out = ArrayList<EpgProgram>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val title = obj.optString("showname", "").trim()
                val startMs = obj.optLong("startEpoch", 0L)
                val stopMs = obj.optLong("endEpoch", 0L)
                if (title.isEmpty() || startMs <= 0L || stopMs <= 0L) continue
                out.add(
                    EpgProgram(
                        title = title,
                        description = obj.optString("description", "").trim(),
                        startMs = startMs,
                        stopMs = stopMs,
                        srno = if (obj.has("srno") && !obj.isNull("srno")) obj.optString("srno", "").ifBlank { null } else null,
                        showId = if (obj.has("showId") && !obj.isNull("showId")) obj.optString("showId", "").ifBlank { null } else null,
                        showtime = if (obj.has("showtime") && !obj.isNull("showtime")) obj.optString("showtime", "").ifBlank { null } else null,
                        catchup = obj.optBoolean("isCatchupAvailable", false)
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        } finally {
            conn?.disconnect()
        }
    }

    /** Preloads merged XMLTV fallback feeds asynchronously so logged-out / non-Jio EPG is instant. */
    fun preloadXmltv() {
        ensureXmltvLoaded()
    }

    private fun ensureXmltvLoaded() {
        val now = System.currentTimeMillis()
        if (xmltvMap.isNotEmpty() && (now - xmltvLoadedAtMs) < XMLTV_TTL_MS) return
        synchronized(xmltvLock) {
            if (xmltvMap.isNotEmpty() && (now - xmltvLoadedAtMs) < XMLTV_TTL_MS) return
            val mergedById = HashMap<String, MutableList<EpgProgram>>(1024)
            val mergedIdToNames = HashMap<String, MutableList<String>>(1024)

            // Load Jio XMLTV group (first working URL) + general mitthu786/tvepg feed so
            // channels work even when not signed in to JioTV or when JioTV source is disabled.
            val regionCode = samsungRegion.ifBlank { "in" }
            val feedGroups = mutableListOf(
                XMLTV_JIO_CACHE_FILE to listOf(
                    "https://avkb.short.gy/jioepg.xml.gz",
                    "https://raw.githubusercontent.com/mitthu786/tvepg/main/jiotv/epg.xml.gz"
                ),
                XMLTV_ALL_CACHE_FILE to listOf(
                    "https://raw.githubusercontent.com/mitthu786/tvepg/main/epg.xml.gz",
                    "https://avkb.short.gy/epg.xml.gz"
                ),
                XMLTV_TATA_CACHE_FILE to listOf(
                    "https://raw.githubusercontent.com/mitthu786/tvepg/main/tataplay/epg.xml.gz"
                )
            )
            if (regionCode != "all") {
                feedGroups.add(
                    "epg_xmltv_samsung_$regionCode.xml" to listOf(
                        "https://i.mjh.nz/SamsungTVPlus/$regionCode.xml.gz",
                        "https://raw.githubusercontent.com/matthuisman/i.mjh.nz/master/SamsungTVPlus/$regionCode.xml.gz"
                    )
                )
            }
            for ((fileName, urls) in feedGroups) {
                val f = File(cacheDir, fileName)
                val stale = !f.exists() || f.length() == 0L || (now - f.lastModified()) > XMLTV_TTL_MS
                if (stale) {
                    for (feedUrl in urls) {
                        if (downloadXmltv(feedUrl, f)) break
                    }
                }
                if (f.exists() && f.length() > 0L) {
                    parseXmltvInto(f, now, mergedById, mergedIdToNames)
                }
            }
            if (mergedById.isNotEmpty()) {
                mergedById.values.forEach { it.sortBy { p -> p.startMs } }
                val byName = HashMap<String, List<EpgProgram>>(mergedIdToNames.size)
                for ((cid, names) in mergedIdToNames) {
                    val progs = mergedById[cid] ?: continue
                    for (n in names) {
                        if (n.isNotEmpty() && n !in byName) {
                            byName[n] = progs
                        }
                    }
                }
                xmltvMap = mergedById
                xmltvByName = byName
                xmltvLoadedAtMs = now
            }
        }
    }

    private fun downloadXmltv(urlStr: String, outFile: File): Boolean {
        var current = urlStr
        var redirects = 0
        var conn: HttpURLConnection? = null
        return try {
            while (redirects < 5) {
                val c = (URL(current).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = 8_000
                    readTimeout = 20_000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
                val code = c.responseCode
                if (code == 301 || code == 302 || code == 307 || code == 308) {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    if (loc.isNullOrBlank()) return false
                    current = if (loc.startsWith("http")) loc else URL(URL(current), loc).toString()
                    redirects++
                } else {
                    conn = c
                    break
                }
            }
            val finalConn = conn ?: return false
            if (finalConn.responseCode !in 200..299) return false
            val buffered = BufferedInputStream(finalConn.inputStream)
            buffered.mark(2)
            val b1 = buffered.read()
            val b2 = buffered.read()
            buffered.reset()
            val stream: InputStream = if (b1 == 0x1f && b2 == 0x8b) GZIPInputStream(buffered) else buffered
            outFile.parentFile?.mkdirs()
            val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
            try {
                stream.use { input ->
                    tmp.outputStream().use { out -> input.copyTo(out) }
                }
                if (tmp.length() > 0L) {
                    if (!tmp.renameTo(outFile)) {
                        tmp.copyTo(outFile, overwrite = true)
                    }
                    true
                } else false
            } finally {
                tmp.delete()
            }
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseXmltvInto(
        file: File,
        nowMs: Long,
        byId: HashMap<String, MutableList<EpgProgram>>,
        idToNames: HashMap<String, MutableList<String>>
    ) {
        val dateFmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.ENGLISH)
        val pastCutoff = nowMs - 6 * 3600_000L
        val futureCutoff = nowMs + 12 * 3600_000L
        try {
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
            val xpp = factory.newPullParser()
            FileInputStream(file).use { fis ->
                xpp.setInput(fis, "UTF-8")
                var event = xpp.eventType
                var curChannelId: String? = null
                var curTag = ""
                var curStart = 0L
                var curStop = 0L
                var curTitle = ""
                var curDesc = ""

                while (event != XmlPullParser.END_DOCUMENT) {
                    when (event) {
                        XmlPullParser.START_TAG -> {
                            curTag = xpp.name
                            when (curTag) {
                                "channel" -> curChannelId = xpp.getAttributeValue(null, "id")
                                "programme" -> {
                                    curChannelId = xpp.getAttributeValue(null, "channel")
                                    curStart = parseXmltvMillis(xpp.getAttributeValue(null, "start"), dateFmt)
                                    curStop = parseXmltvMillis(xpp.getAttributeValue(null, "stop"), dateFmt)
                                    curTitle = ""
                                    curDesc = ""
                                }
                            }
                        }
                        XmlPullParser.TEXT -> {
                            val txt = xpp.text?.trim().orEmpty()
                            if (txt.isNotEmpty()) {
                                when (curTag) {
                                    "display-name" -> {
                                        val cid = curChannelId
                                        if (!cid.isNullOrBlank()) {
                                            idToNames.getOrPut(cid) { mutableListOf() }.add(normalizeName(txt))
                                        }
                                    }
                                    "title" -> if (curTitle.isEmpty()) curTitle = txt
                                    "desc" -> if (curDesc.isEmpty()) curDesc = txt
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            if (xpp.name == "programme") {
                                val cid = curChannelId
                                if (!cid.isNullOrBlank() && curTitle.isNotEmpty() &&
                                    curStop > pastCutoff && curStart < futureCutoff
                                ) {
                                    byId.getOrPut(cid) { mutableListOf() }
                                        .add(EpgProgram(curTitle, curDesc, curStart, curStop))
                                }
                                curChannelId = null
                            }
                            curTag = ""
                        }
                    }
                    event = xpp.next()
                }
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val XMLTV_JIO_CACHE_FILE = "epg_xmltv_cache.xml"
        private const val XMLTV_ALL_CACHE_FILE = "epg_xmltv_all.xml"
        private const val XMLTV_TATA_CACHE_FILE = "epg_xmltv_tata.xml"
        private const val XMLTV_TTL_MS = 12L * 60L * 60L * 1000L
        private const val NATIVE_CACHE_TTL_MS = 3L * 60L * 60L * 1000L
        private const val DISK_CACHE_TTL_MS = 3L * 60L * 60L * 1000L
        private const val CATCHUP_WINDOW_MS = 7L * 24L * 60L * 60L * 1000L
        private const val DAY_MS = 24L * 60L * 60L * 1000L
        private const val IST_OFFSET_MS = (5L * 60L + 30L) * 60L * 1000L
        private val ALNUM_REGEX = Regex("[^a-z0-9]")

        internal fun istDay(ms: Long): Long = Math.floorDiv(ms + IST_OFFSET_MS, DAY_MS)

        internal fun guideDay(programs: List<EpgProgram>): Long? =
            programs.sortedBy { it.startMs }.getOrNull(programs.size / 2)?.let { istDay(it.startMs) }

        // Multi-source XMLTV feeds (mitthu786/tvepg & avkb.short.gy/jioepg.xml.gz)
        val XMLTV_FALLBACK_URLS = listOf(
            "https://avkb.short.gy/jioepg.xml.gz",
            "https://raw.githubusercontent.com/mitthu786/tvepg/main/jiotv/epg.xml.gz",
            "https://raw.githubusercontent.com/mitthu786/tvepg/main/epg.xml.gz",
            "https://raw.githubusercontent.com/mitthu786/tvepg/main/tataplay/epg.xml.gz",
            "https://avkb.short.gy/epg.xml.gz"
        )

        fun isReplayable(channelIsCatchup: Boolean, p: EpgProgram?, nowMs: Long = JioClock.nowMs()): Boolean =
            p != null && channelIsCatchup && p.catchup && !p.srno.isNullOrBlank() &&
                p.startMs <= nowMs && p.stopMs > p.startMs && (nowMs - p.startMs) <= CATCHUP_WINDOW_MS

        internal fun pickTriple(programs: List<EpgProgram>, nowMs: Long, fromNative: Boolean): EpgSlotTriple {
            if (programs.isEmpty()) return EpgSlotTriple(null, null, null, fromNative)
            val curIdx = programs.indexOfFirst { nowMs in it.startMs until it.stopMs }
            return if (curIdx >= 0) {
                EpgSlotTriple(
                    previous = programs.getOrNull(curIdx - 1),
                    current = programs[curIdx],
                    next = programs.getOrNull(curIdx + 1),
                    fromNativeJio = fromNative
                )
            } else {
                val prev = programs.lastOrNull { it.stopMs <= nowMs }
                val next = programs.firstOrNull { it.startMs > nowMs }
                EpgSlotTriple(prev, null, next, fromNative)
            }
        }

        internal fun parseXmltvMillis(value: String?, fmt: SimpleDateFormat): Long {
            if (value.isNullOrBlank()) return 0L
            return try {
                fmt.parse(value)?.time ?: 0L
            } catch (_: Exception) {
                0L
            }
        }

        internal fun normalizeName(s: String): String =
            `is`.live.tv.data.lang.ChannelClassifier.cleanSourceTitle(s)
                .lowercase().replace("&", "and").replace(ALNUM_REGEX, "")
    }
}
