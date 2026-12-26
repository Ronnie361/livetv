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

class EpgRepository(
    private val cacheDir: File,
    private val nativeDayProvider: ((channelId: String, offset: Int, bust: Boolean) -> List<EpgProgram>)? = null
) {

    private val nativeCache = ConcurrentHashMap<String, Pair<Long, List<EpgProgram>>>()
    @Volatile private var inlineEpgMap: Map<String, List<EpgProgram>> = emptyMap()
    @Volatile private var xmltvMap: Map<String, List<EpgProgram>> = emptyMap()
    @Volatile private var xmltvByName: Map<String, List<EpgProgram>> = emptyMap()
    @Volatile private var xmltvLoadedAtMs: Long = 0L
    @Volatile private var samsungEnabled: Boolean = false
    @Volatile private var samsungRegion: String = SamsungTvPlusRepository.DEFAULT_REGION
    @Volatile private var xiaomiRegion: String = "in"
    @Volatile private var indianXmltvEnabled: Boolean = true
    @Volatile private var tclEnabled: Boolean = false
    @Volatile private var tclRegion: String = "in"
    private val xmltvLock = Any()
    private val diskCacheDir: File = File(cacheDir, "epg_native_cache_v1")

    fun setInlinePrograms(map: Map<String, List<EpgProgram>>) {
        inlineEpgMap = map
    }

    fun setXiaomiRegion(region: String) {
        val next = region.trim().lowercase().ifBlank { "in" }
        xiaomiRegion = if (next == "all") "in" else next
    }

    fun setEnabledSources(
        indianXmltv: Boolean,
        samsung: Boolean,
        samsungReg: String,
        tcl: Boolean,
        tclReg: String
    ) {
        val nextSamReg = samsungReg.trim().lowercase().ifBlank { SamsungTvPlusRepository.DEFAULT_REGION }
        val nextTclReg = tclReg.trim().lowercase().ifBlank { "in" }
        if (indianXmltv != indianXmltvEnabled ||
            samsung != samsungEnabled ||
            nextSamReg != samsungRegion ||
            tcl != tclEnabled ||
            nextTclReg != tclRegion
        ) {
            indianXmltvEnabled = indianXmltv
            samsungEnabled = samsung
            samsungRegion = nextSamReg
            tclEnabled = tcl
            tclRegion = nextTclReg
            xmltvLoadedAtMs = 0L
        }
    }

    fun setTclEnabled(enabled: Boolean) {
        if (enabled != tclEnabled) {
            tclEnabled = enabled
            xmltvLoadedAtMs = 0L
        }
    }

    fun setSamsungRegion(region: String) {
        val next = region.trim().lowercase().ifBlank { SamsungTvPlusRepository.DEFAULT_REGION }
        if (next != samsungRegion) {
            samsungRegion = next
            xmltvLoadedAtMs = 0L
        }
    }

    /** Instant in-memory / disk-cache lookup with zero network blocking (great for Timeline EPG Grid). */
    fun getCachedPrograms(
        jioChannelId: String,
        channelName: String,
        nowMs: Long = JioClock.nowMs()
    ): List<EpgProgram> {
        if (jioChannelId.startsWith("sam:")) {
            val rawSamId = jioChannelId.removePrefix("sam:")
            xmltvMap[rawSamId]?.takeIf { it.isNotEmpty() }?.let { return it }
            inlineEpgMap[jioChannelId]?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        if (jioChannelId.startsWith(XiaomiTvPlusRepository.EPG_PREFIX)) {
            XiaomiTvPlusRepository.getCachedEpg(jioChannelId).takeIf { it.isNotEmpty() }?.let { return it }
        }
        var staleNativeFallback: List<EpgProgram>? = null
        if (jioChannelId.isNotBlank() && jioChannelId.all { it.isDigit() }) {
            val mem = nativeCache[jioChannelId]
            val nativeList = if (mem != null && mem.second.isNotEmpty()) {
                mem.second
            } else {
                readDiskCacheEntry(jioChannelId, maxAgeMs = 12L * 3600_000L, nowMs = nowMs)?.let { (savedAtMs, list) ->
                    // Preserve real disk mtime so getNativeProgramsCached still knows when disk cache is stale!
                    nativeCache.putIfAbsent(jioChannelId, savedAtMs to list)
                    list
                }
            }
            if (!nativeList.isNullOrEmpty()) {
                if (hasActiveOrUpcomingCoverage(nativeList, nowMs)) {
                    return nativeList
                }
                staleNativeFallback = nativeList
            }
        }
        val xmltvList = lookupXmltvPrograms(jioChannelId, channelName)
        if (!xmltvList.isNullOrEmpty()) {
            return if (staleNativeFallback != null && hasActiveOrUpcomingCoverage(xmltvList, nowMs)) {
                mergePrograms(xmltvList, staleNativeFallback)
            } else if (staleNativeFallback == null || hasActiveOrUpcomingCoverage(xmltvList, nowMs)) {
                xmltvList
            } else {
                staleNativeFallback
            }
        }
        return staleNativeFallback ?: emptyList()
    }

    private fun lookupXmltvPrograms(jioChannelId: String, channelName: String): List<EpgProgram>? {
        val keyId = jioChannelId.trim()
        if (keyId.isNotEmpty()) {
            (xmltvMap[keyId] ?: xmltvMap["jtv$keyId"] ?: xmltvMap["$keyId.in"])?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val normName = normalizeName(channelName)
        val baseName = normalizeName(ChannelLanguage.detect(channelName).base)
        return xmltvByName[normName]?.takeIf { it.isNotEmpty() }
            ?: xmltvByName[baseName]?.takeIf { it.isNotEmpty() }
    }

    fun getDayProgramsForChannel(
        jioChannelId: String,
        channelName: String,
        preferNativeJio: Boolean,
        nowMs: Long = JioClock.nowMs(),
        allowXmltvLoad: Boolean = true
    ): Pair<List<EpgProgram>, Boolean> {
        // 0. Samsung TV+ XMLTV full schedule takes priority over short inline programs when loaded
        if (jioChannelId.startsWith("sam:")) {
            val rawSamId = jioChannelId.removePrefix("sam:")
            xmltvMap[rawSamId]?.takeIf { it.isNotEmpty() }?.let { return it to false }
            val inline = inlineEpgMap[jioChannelId]
            if (!inline.isNullOrEmpty()) return inline to false
        }

        // 0b. Direct Xiaomi TV+ EPG API (/mitv/epg/channels)
        if (jioChannelId.startsWith(XiaomiTvPlusRepository.EPG_PREFIX)) {
            val xia = XiaomiTvPlusRepository.getEpgForChannel(jioChannelId, region = xiaomiRegion, nowMs = nowMs)
            if (xia.isNotEmpty()) return xia to false
        }

        // 1. Official JioTV native EPG works for ALL numeric Jio IDs (even channels not in plan!)
        var nativeFallback: List<EpgProgram> = emptyList()
        if (preferNativeJio && jioChannelId.isNotBlank() && jioChannelId.all { it.isDigit() }) {
            val native = getNativeProgramsCached(jioChannelId, nowMs)
            if (hasActiveOrUpcomingCoverage(native, nowMs)) {
                return native to true
            }
            nativeFallback = native
        }

        // 2. Fallback to XMLTV feeds (skip synchronous blocking load when invoked by EPG Grid rows)
        if (allowXmltvLoad) {
            ensureXmltvLoaded()
        }
        val list = lookupXmltvPrograms(jioChannelId, channelName)
        if (!list.isNullOrEmpty()) {
            val merged = if (nativeFallback.isNotEmpty()) mergePrograms(nativeFallback, list) else list
            val usedLiveNative = hasActiveOrUpcomingCoverage(nativeFallback, nowMs)
            return merged to usedLiveNative
        }
        if (nativeFallback.isNotEmpty()) {
            return nativeFallback to true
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
        if (cached != null &&
            (nowMs - cached.first) in 0L until NATIVE_CACHE_TTL_MS &&
            hasActiveOrUpcomingCoverage(cached.second, nowMs, minFutureMarginMs = NATIVE_LOOKAHEAD_MARGIN_MS)
        ) {
            return cached.second
        }
        val disk = readDiskCacheEntry(channelId, maxAgeMs = DISK_CACHE_TTL_MS, nowMs = nowMs)
        if (disk != null &&
            (nowMs - disk.first) in 0L until DISK_CACHE_TTL_MS &&
            hasActiveOrUpcomingCoverage(disk.second, nowMs, minFutureMarginMs = NATIVE_LOOKAHEAD_MARGIN_MS)
        ) {
            nativeCache[channelId] = disk.first to disk.second
            return disk.second
        }

        val targetTodayDay = istDay(nowMs)
        val combined = ArrayList<EpgProgram>(96)
        val raw0 = loadNativeDay(channelId, offset = 0, bust = false)
        val day0 = guideDay(raw0)

        var today: List<EpgProgram> = emptyList()
        var yesterday: List<EpgProgram> = emptyList()
        var serverShift = 0

        when {
            raw0.isNotEmpty() && day0 == targetTodayDay -> {
                today = raw0
                yesterday = loadNativeDayValidated(channelId, targetDay = targetTodayDay - 1L, nominalOffset = -1, alreadyFetched = null)
            }
            raw0.isNotEmpty() && day0 == targetTodayDay - 1L -> {
                // JioTV EPG server/CDN still treats yesterday as offset=0 shortly after 00:00 IST.
                yesterday = raw0
                val raw1 = loadNativeDay(channelId, offset = 1, bust = false)
                when (guideDay(raw1)) {
                    targetTodayDay -> {
                        today = raw1
                        serverShift = 1
                    }
                    targetTodayDay + 1L -> {
                        // CDN edge returned stale offset=0 while offset=1 already pointed to tomorrow.
                        val busted0 = loadNativeDay(channelId, offset = 0, bust = true)
                        today = if (guideDay(busted0) == targetTodayDay) busted0 else emptyList()
                        if (raw1.isNotEmpty()) combined.addAll(raw1)
                    }
                    else -> {
                        val busted0 = loadNativeDay(channelId, offset = 0, bust = true)
                        today = if (guideDay(busted0) == targetTodayDay) busted0 else raw1
                    }
                }
            }
            else -> {
                today = loadNativeDayValidated(channelId, targetDay = targetTodayDay, nominalOffset = 0, alreadyFetched = raw0)
                yesterday = loadNativeDayValidated(channelId, targetDay = targetTodayDay - 1L, nominalOffset = -1, alreadyFetched = null)
            }
        }

        combined.addAll(yesterday)
        combined.addAll(today)
        val todayMaxStop = today.maxOfOrNull { it.stopMs } ?: 0L
        if (today.isEmpty() || todayMaxStop < nowMs + FUTURE_LOOKAHEAD_MS) {
            val tomorrow = loadNativeDayValidated(
                channelId = channelId,
                targetDay = targetTodayDay + 1L,
                nominalOffset = 1 + serverShift,
                alreadyFetched = null
            )
            combined.addAll(tomorrow)
        }

        val sorted = combined.distinctBy { "${it.startMs}_${it.title}" }.sortedBy { it.startMs }
        if (sorted.isNotEmpty()) {
            nativeCache[channelId] = nowMs to sorted
            writeDiskCache(channelId, sorted)
            return sorted
        }
        return disk?.second ?: cached?.second ?: emptyList()
    }

    private fun loadNativeDay(channelId: String, offset: Int, bust: Boolean): List<EpgProgram> =
        nativeDayProvider?.invoke(channelId, offset, bust) ?: fetchNativeDay(channelId, offset, bust)

    private fun loadNativeDayValidated(
        channelId: String,
        targetDay: Long,
        nominalOffset: Int,
        alreadyFetched: List<EpgProgram>?
    ): List<EpgProgram> {
        val first = alreadyFetched ?: loadNativeDay(channelId, nominalOffset, bust = false)
        if (first.isNotEmpty() && guideDay(first) == targetDay) return first
        if (alreadyFetched == null && first.isEmpty()) return emptyList()
        val busted = loadNativeDay(channelId, nominalOffset, bust = true)
        val bustedDay = guideDay(busted)
        if (bustedDay == targetDay) return busted
        if (bustedDay == targetDay - 1L) {
            val next = loadNativeDay(channelId, nominalOffset + 1, bust = false)
            if (guideDay(next) == targetDay) return next
        } else if (bustedDay == targetDay + 1L) {
            val prev = loadNativeDay(channelId, nominalOffset - 1, bust = false)
            if (guideDay(prev) == targetDay) return prev
        }
        return if (busted.isNotEmpty() && bustedDay == targetDay) busted else if (first.isNotEmpty() && guideDay(first) == targetDay) first else busted.ifEmpty { first }
    }

    private fun readDiskCache(channelId: String, maxAgeMs: Long = 12L * 3600_000L, nowMs: Long = System.currentTimeMillis()): List<EpgProgram>? =
        readDiskCacheEntry(channelId, maxAgeMs, nowMs)?.second

    private fun readDiskCacheEntry(
        channelId: String,
        maxAgeMs: Long = 12L * 3600_000L,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<Long, List<EpgProgram>>? {
        val f = File(diskCacheDir, "$channelId.json")
        if (!f.exists() || f.length() == 0L) return null
        val mtime = f.lastModified()
        if ((nowMs - mtime) > maxAgeMs) return null
        return try {
            val arr = org.json.JSONArray(f.readText(Charsets.UTF_8))
            val list = buildList(arr.length()) {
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
            if (list.isEmpty()) null else (mtime to list)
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

    /** Preloads merged XMLTV fallback feeds asynchronously, publishing fast guides before large TCL feeds. */
    fun preloadXmltv(onBatchReady: (() -> Unit)? = null) {
        ensureXmltvLoaded(onBatchReady)
    }

    private fun publishXmltv(
        mergedById: HashMap<String, MutableList<EpgProgram>>,
        mergedIdToNames: HashMap<String, MutableList<String>>,
        loadedAtMs: Long,
        onBatchReady: (() -> Unit)?
    ) {
        if (mergedById.isEmpty()) return
        val idSnap = HashMap<String, List<EpgProgram>>(mergedById.size)
        for ((cid, list) in mergedById) {
            idSnap[cid] = list.sortedBy { it.startMs }
        }
        val byName = HashMap<String, List<EpgProgram>>(mergedIdToNames.size)
        for ((cid, names) in mergedIdToNames) {
            val progs = idSnap[cid] ?: continue
            val maxStop = progs.maxOfOrNull { it.stopMs } ?: 0L
            for (n in names) {
                if (n.isEmpty()) continue
                val existing = byName[n]
                val existingMaxStop = existing?.maxOfOrNull { it.stopMs } ?: -1L
                if (existing == null || maxStop > existingMaxStop || (maxStop == existingMaxStop && progs.size > existing.size)) {
                    byName[n] = progs
                }
            }
        }
        xmltvMap = idSnap
        xmltvByName = byName
        xmltvLoadedAtMs = loadedAtMs
        onBatchReady?.invoke()
    }

    private fun ensureXmltvLoaded(onBatchReady: (() -> Unit)? = null) {
        val now = System.currentTimeMillis()
        if (xmltvLoadedAtMs > 0L && (now - xmltvLoadedAtMs) < XMLTV_TTL_MS) return
        synchronized(xmltvLock) {
            if (xmltvLoadedAtMs > 0L && (now - xmltvLoadedAtMs) < XMLTV_TTL_MS) return
            val mergedById = HashMap<String, MutableList<EpgProgram>>(1024)
            val mergedIdToNames = HashMap<String, MutableList<String>>(1024)

            val regionCode = samsungRegion.ifBlank { "in" }
            val tclReg = tclRegion.ifBlank { "in" }
            val needTclIn = tclEnabled && (tclReg == "in" || tclReg == "all")
            val needTclUs = tclEnabled && (tclReg == "us" || tclReg == "ca" || tclReg == "all")
            val needIndian = indianXmltvEnabled || needTclIn

            val fastGroups = mutableListOf<Pair<String, List<String>>>()
            if (samsungEnabled && regionCode != "all") {
                fastGroups.add(
                    "epg_xmltv_samsung_$regionCode.tsv" to listOf(
                        "https://i.mjh.nz/SamsungTVPlus/$regionCode.xml.gz",
                        "https://raw.githubusercontent.com/matthuisman/i.mjh.nz/master/SamsungTVPlus/$regionCode.xml.gz"
                    )
                )
            }
            if (needIndian) {
                fastGroups.add(
                    XMLTV_TATA_CACHE_FILE to listOf(
                        "https://raw.githubusercontent.com/mitthu786/tvepg/main/tataplay/epg.xml.gz"
                    )
                )
                fastGroups.add(
                    XMLTV_JIO_CACHE_FILE to listOf(
                        "https://avkb.short.gy/jioepg.xml.gz",
                        "https://raw.githubusercontent.com/mitthu786/tvepg/main/jiotv/epg.xml.gz"
                    )
                )
            }

            val largeGroups = mutableListOf<Pair<String, List<String>>>()
            if (tclEnabled) {
                largeGroups.add(
                    XMLTV_PLEX_CACHE_FILE to listOf(
                        "https://i.mjh.nz/Plex/all.xml.gz",
                        "https://epgshare01.online/epgshare01/epg_ripper_PLEX1.xml.gz"
                    )
                )
            }
            if (needTclIn) {
                largeGroups.add(
                    XMLTV_EPGSHARE_IN_CACHE_FILE to listOf(
                        "https://epgshare01.online/epgshare01/epg_ripper_IN1.xml.gz"
                    )
                )
            }
            if (needTclUs) {
                largeGroups.add(
                    XMLTV_EPGSHARE_US_CACHE_FILE to listOf(
                        "https://epgshare01.online/epgshare01/epg_ripper_US2.xml.gz"
                    )
                )
            }

            // Reclaim disk space from legacy uncompressed XMLTV dumps and disabled source caches.
            val allGroups = fastGroups + largeGroups
            val activeFiles = allGroups.map { it.first }.toHashSet()
            cleanupUnusedXmltvFiles(activeFiles)

            // 1. Fast offline pass: load ALL existing local TSV caches immediately (0 network wait!)
            var loadedLocalAny = false
            for ((fileName, _) in allGroups) {
                val f = File(cacheDir, fileName)
                if (f.exists() && f.length() > 0L) {
                    parseCompactTsvInto(f, now, mergedById, mergedIdToNames)
                    loadedLocalAny = true
                }
            }
            if (loadedLocalAny && mergedById.isNotEmpty()) {
                publishXmltv(mergedById, mergedIdToNames, now, onBatchReady)
            }

            // 2. Network pass: only download feeds that are missing or stale (> 24h), fast feeds first.
            suspendOrDownload(fastGroups, now, mergedById, mergedIdToNames, onBatchReady)
            suspendOrDownload(largeGroups, now, mergedById, mergedIdToNames, onBatchReady)
            if (mergedById.isEmpty()) {
                xmltvMap = emptyMap()
                xmltvByName = emptyMap()
                xmltvLoadedAtMs = now
            }
        }
    }

    private fun suspendOrDownload(
        groups: List<Pair<String, List<String>>>,
        now: Long,
        mergedById: HashMap<String, MutableList<EpgProgram>>,
        mergedIdToNames: HashMap<String, MutableList<String>>,
        onBatchReady: (() -> Unit)?
    ) {
        var updated = false
        for ((fileName, urls) in groups) {
            val f = File(cacheDir, fileName)
            val stale = !f.exists() || f.length() == 0L || (now - f.lastModified()) > XMLTV_TTL_MS
            if (!stale) continue
            for (feedUrl in urls) {
                if (downloadXmltvCompact(feedUrl, f, now)) {
                    parseCompactTsvInto(f, now, mergedById, mergedIdToNames)
                    updated = true
                    break
                }
            }
        }
        if (updated && mergedById.isNotEmpty()) {
            publishXmltv(mergedById, mergedIdToNames, now, onBatchReady)
        }
    }

    private fun cleanupUnusedXmltvFiles(activeFiles: Set<String>) {
        try {
            cacheDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("epg_xmltv_") && f.name !in activeFiles) {
                    f.delete()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun downloadXmltvCompact(urlStr: String, outFile: File, nowMs: Long): Boolean {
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
                    tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
                        compactXmltvToTsv(input, writer, nowMs)
                    }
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

    private fun parseCompactTsvInto(
        file: File,
        nowMs: Long,
        byId: HashMap<String, MutableList<EpgProgram>>,
        idToNames: HashMap<String, MutableList<String>>
    ) {
        val pastCutoff = nowMs - PAST_WINDOW_MS
        val futureCutoff = nowMs + FUTURE_WINDOW_MS
        try {
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (line.length < 4) continue
                    when (line[0]) {
                        'C' -> {
                            val parts = line.split('\t')
                            if (parts.size >= 3 && parts[1].isNotEmpty() && parts[2].isNotEmpty()) {
                                idToNames.getOrPut(parts[1]) { mutableListOf() }.add(parts[2])
                            }
                        }
                        'P' -> {
                            val parts = line.split('\t', limit = 5)
                            if (parts.size >= 5) {
                                val start = parts[2].toLongOrNull() ?: continue
                                val stop = parts[3].toLongOrNull() ?: continue
                                if (stop > pastCutoff && start < futureCutoff && parts[4].isNotEmpty()) {
                                    byId.getOrPut(parts[1]) { mutableListOf() }
                                        .add(EpgProgram(parts[4], "", start, stop))
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val XMLTV_JIO_CACHE_FILE = "epg_xmltv_cache.tsv"
        private const val XMLTV_TATA_CACHE_FILE = "epg_xmltv_tata.tsv"
        private const val XMLTV_PLEX_CACHE_FILE = "epg_xmltv_plex.tsv"
        private const val XMLTV_EPGSHARE_IN_CACHE_FILE = "epg_xmltv_epgshare_in.tsv"
        private const val XMLTV_EPGSHARE_US_CACHE_FILE = "epg_xmltv_epgshare_us.tsv"
        private const val XMLTV_TTL_MS = 24L * 60L * 60L * 1000L
        private const val PAST_WINDOW_MS = 6L * 3600_000L
        private const val FUTURE_WINDOW_MS = 36L * 3600_000L
        private const val NATIVE_CACHE_TTL_MS = 3L * 60L * 60L * 1000L
        private const val DISK_CACHE_TTL_MS = 3L * 60L * 60L * 1000L
        private const val NATIVE_LOOKAHEAD_MARGIN_MS = 60L * 60_000L
        private const val FUTURE_LOOKAHEAD_MS = 6L * 3600_000L
        private const val CATCHUP_WINDOW_MS = 7L * 24L * 60L * 60L * 1000L
        private const val DAY_MS = 24L * 60L * 60L * 1000L
        private const val IST_OFFSET_MS = (5L * 60L + 30L) * 60L * 1000L
        private val ALNUM_REGEX = Regex("[^a-z0-9]")

        internal fun compactXmltvToTsv(input: InputStream, writer: java.io.BufferedWriter, nowMs: Long) {
            val dateFmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.ENGLISH)
            val pastCutoff = nowMs - PAST_WINDOW_MS
            val futureCutoff = nowMs + FUTURE_WINDOW_MS
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
            val xpp = factory.newPullParser()
            xpp.setInput(input, "UTF-8")
            var event = xpp.eventType
            var curChannelId: String? = null
            var curTag = ""
            var curStart = 0L
            var curStop = 0L
            var curTitle = ""

            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        curTag = xpp.name
                        when (curTag) {
                            "channel" -> curChannelId = xpp.getAttributeValue(null, "id")?.replace('\t', ' ')?.trim()
                            "programme" -> {
                                curChannelId = xpp.getAttributeValue(null, "channel")?.replace('\t', ' ')?.trim()
                                curStart = parseXmltvMillis(xpp.getAttributeValue(null, "start"), dateFmt)
                                curStop = parseXmltvMillis(xpp.getAttributeValue(null, "stop"), dateFmt)
                                curTitle = ""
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
                                        val norm = normalizeName(txt)
                                        if (norm.isNotEmpty()) {
                                            writer.write("C\t$cid\t$norm\n")
                                        }
                                    }
                                }
                                "title" -> if (curTitle.isEmpty()) {
                                    curTitle = txt.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (xpp.name == "programme") {
                            val cid = curChannelId
                            if (!cid.isNullOrBlank() && curTitle.isNotEmpty() &&
                                curStop > pastCutoff && curStart < futureCutoff
                            ) {
                                writer.write("P\t$cid\t$curStart\t$curStop\t$curTitle\n")
                            }
                            curChannelId = null
                        }
                        curTag = ""
                    }
                }
                event = xpp.next()
            }
        }

        internal fun hasActiveOrUpcomingCoverage(
            programs: List<EpgProgram>,
            nowMs: Long,
            minFutureMarginMs: Long = 0L
        ): Boolean {
            if (programs.isEmpty()) return false
            val target = nowMs + minFutureMarginMs
            return programs.any { it.stopMs > target }
        }

        internal fun mergePrograms(primary: List<EpgProgram>, secondary: List<EpgProgram>): List<EpgProgram> {
            if (secondary.isEmpty()) return primary
            if (primary.isEmpty()) return secondary
            val out = LinkedHashMap<Long, EpgProgram>(primary.size + secondary.size)
            for (p in primary) out.putIfAbsent(p.startMs, p)
            for (p in secondary) out.putIfAbsent(p.startMs, p)
            return out.values.sortedBy { it.startMs }
        }

        /**
         * Resolves which programme index to display initially on the playback banner:
         * currently airing programme, or the first upcoming programme during a gap.
         * Returns null when every programme in [programs] ended before [nowMs].
         */
        internal fun resolveLiveOrUpcomingIndex(programs: List<EpgProgram>, nowMs: Long): Int? {
            if (programs.isEmpty()) return null
            val airing = programs.indexOfFirst { nowMs in it.startMs until it.stopMs }
            if (airing >= 0) return airing
            val upcoming = programs.indexOfFirst { it.startMs > nowMs }
            return if (upcoming >= 0) upcoming else null
        }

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
