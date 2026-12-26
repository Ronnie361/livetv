package `is`.live.tv.data.jio

import android.util.Base64
import `is`.live.tv.data.prefs.SettingsStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

object JioApiClient {
    private const val USER_AGENT = "okhttp/4.12.0"
    private const val APP_NAME = "RJIL_JioTV"
    private const val OS = "android"
    private const val DEVICE_TYPE = "phone"
    private const val HOST = "jiotvapi.media.jio.com"

    const val V31_URL =
        "https://jiotvapi.cdn.jio.com/apis/v3.1/getMobileChannelList/get/?langId=6&os=android&devicetype=phone&usertype=JIO&version=422"
    const val V14_URL =
        "https://jiotvapi.cdn.jio.com/apis/v1.4/getMobileChannelList/get/?langId=6&devicetype=phone&os=android&usertype=JIO&version=422"
    private const val DICT_URL =
        "https://jiotvapi.cdn.jio.com/apis/v1.3/dictionary/dictionary?langId=6"

    private const val CHANNEL_CACHE_FILE = "jio_channels_cache_v4.json"
    private const val STREAM_MODE_FILE = "jio_stream_modes.tsv"
    private const val CHANNEL_CACHE_TTL_MS = 24L * 60L * 60L * 1000L
    private const val STREAM_MODE_TTL_MS = 24L * 60L * 60L * 1000L
    private const val ACCESS_TOKEN_REFRESH_LEAD_SEC = 4L * 60L * 60L
    private const val PROACTIVE_RETRY_GAP_MS = 10L * 60L * 1000L
    private const val OWN_STREAM_MEMORY_MS = 15L * 60L * 1000L
    private const val REFUSED_CHANNELS_LIMIT = 4

    private val NOT_IN_PLAN_CODE_REGEX = Regex("\"code\"\\s*:\\s*\"?3012\\b")
    private val EXP_REGEX = Regex("exp=(\\d+)")

    private val JIO_LANG_MAP = mapOf(
        "1" to "Hindi", "2" to "Marathi", "3" to "Punjabi", "4" to "Urdu",
        "5" to "Bengali", "6" to "English", "7" to "Malayalam", "8" to "Tamil",
        "9" to "Gujarati", "10" to "Odia", "11" to "Telugu", "12" to "Bhojpuri",
        "13" to "Kannada", "14" to "Assamese", "15" to "Nepali", "16" to "French"
    )

    private val FALLBACK_CATEGORIES = mapOf(
        "5" to "Entertainment", "6" to "Movies", "7" to "Kids", "8" to "Sports", "9" to "Lifestyle",
        "10" to "Infotainment", "11" to "Religious", "12" to "News", "13" to "Music", "14" to "Regional",
        "15" to "Devotional", "16" to "Business", "17" to "Educational", "18" to "Shopping",
        "19" to "Jio Darshan"
    )

    val V14_ONLY_ALLOWLIST = setOf(
        413, 414, 625, 628, 722, 1691, 2256, 3051, 3476
    )

    private val ZEE_NETWORK_IDS = setOf(
        "153", "165", "167", "185", "413", "414", "442", "445", "464", "472", "484", "487", "488", "504",
        "572", "585", "625", "628", "652", "654", "657", "658", "659", "661", "722", "724", "929", "1351",
        "1358", "1360", "1691", "1745", "1746", "1751", "1839", "2256", "2742", "2757", "3031", "3051",
        "3476", "9030"
    )

    private val refreshLock = Any()

    @Volatile
    private var rejectedAuthToken: String? = null

    @Volatile
    private var lastProactiveRefreshMs = 0L

    private val refusedInARow = Collections.synchronizedSet(LinkedHashSet<String>())
    private val streamModeCache = ConcurrentHashMap<String, String>()
    private val streamModeLearnedAt = ConcurrentHashMap<String, Long>()
    private val ownStreamSince = ConcurrentHashMap<String, Long>()

    // LRU cache of prefetched JioTV stream URLs so zapping skips the geturl round trip
    private class PrefetchEntry(val data: JioStreamData, val authToken: String, val expiresAtSec: Long)
    private val streamUrlPrefetchCache = LinkedHashMap<String, PrefetchEntry>(10, 0.75f, true)
    private const val PREFETCH_MAX_ENTRIES = 8
    private const val PREFETCH_MARGIN_SEC = 20L

    @Synchronized
    private fun takePrefetchedStream(channelId: String, authToken: String): JioStreamData? {
        val e = streamUrlPrefetchCache.remove(channelId) ?: return null
        val nowSec = JioClock.nowMs() / 1000L
        return if (e.authToken == authToken && nowSec < e.expiresAtSec) e.data else null
    }

    @Synchronized
    private fun putPrefetchedStream(channelId: String, data: JioStreamData, authToken: String) {
        val exp = extractTokenExpiryEpochSec(extractHdneaToken(data.streamUrl))
        val nowSec = JioClock.nowMs() / 1000L
        if (exp - PREFETCH_MARGIN_SEC <= nowSec) return
        streamUrlPrefetchCache.remove(channelId)
        streamUrlPrefetchCache[channelId] = PrefetchEntry(data, authToken, exp - PREFETCH_MARGIN_SEC)
        while (streamUrlPrefetchCache.size > PREFETCH_MAX_ENTRIES) {
            streamUrlPrefetchCache.remove(streamUrlPrefetchCache.keys.first())
        }
    }

    @Synchronized
    fun invalidatePrefetch(channelId: String) {
        streamUrlPrefetchCache.remove(channelId)
    }

    fun warmUpConnections() {
        Thread {
            listOf(
                "https://jiotvapi.media.jio.com/",
                "https://jiotvbpkmob.cdn.jio.com/",
                "https://jiotvmblive.cdn.jio.com/"
            ).forEach { u ->
                try {
                    val c = (URL(u).openConnection() as HttpURLConnection).apply {
                        requestMethod = "HEAD"
                        connectTimeout = 4_000
                        readTimeout = 4_000
                    }
                    try {
                        c.responseCode
                        JioClock.learn(c.date)
                    } finally {
                        c.disconnect()
                    }
                } catch (_: Exception) {
                }
            }
        }.apply {
            isDaemon = true
            name = "jtv-warmup"
        }.start()
    }

    fun prefetchStreamUrl(cacheDir: File, settings: SettingsStore, channelId: String) {
        val auth = settings.jioAuthData ?: return
        synchronized(this) {
            val e = streamUrlPrefetchCache[channelId]
            val nowSec = JioClock.nowMs() / 1000L
            if (e != null && e.authToken == auth.authToken && nowSec < e.expiresAtSec) return
        }
        val data = getStreamUrl(
            cacheDir = cacheDir,
            settings = settings,
            channelId = channelId,
            allowRefreshRetry = false,
            thirdParty = settings.zeeRepoEnabled,
            useCache = false
        ).getOrNull() ?: return
        putPrefetchedStream(channelId, data, auth.authToken)
    }

    @Volatile
    private var streamModesLoaded = false

    private class RefreshRejectedException(message: String) : Exception(message)

    fun isNotInPlanBody(body: String): Boolean =
        body.contains("No eligible plans", ignoreCase = true) || NOT_IN_PLAN_CODE_REGEX.containsMatchIn(body)

    fun extractHdneaToken(url: String): String {
        val marker = "__hdnea__="
        val i = url.indexOf(marker)
        if (i < 0) return ""
        return url.substring(i + marker.length)
            .substringBefore("&")
            .substringBefore(";")
            .trim()
    }

    fun extractTokenExpiryEpochSec(token: String): Long =
        EXP_REGEX.find(token)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

    fun isStreamTokenExpired(url: String, nowSec: Long = JioClock.nowMs() / 1000L): Boolean =
        extractTokenExpiryEpochSec(extractHdneaToken(url)) in 1..nowSec

    fun jwtExpirySec(token: String): Long = try {
        val part = token.split(".").getOrNull(1) ?: ""
        val json = String(Base64.decode(part, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP), Charsets.UTF_8)
        JSONObject(json).optLong("exp", 0L)
    } catch (_: Exception) {
        0L
    }

    private fun readResponseBody(conn: HttpURLConnection, isError: Boolean = false): String {
        val isGzip = "gzip".equals(conn.contentEncoding, ignoreCase = true)
        val raw = if (isError) (conn.errorStream ?: conn.inputStream) else conn.inputStream
        val stream = if (isGzip && raw != null) GZIPInputStream(raw) else raw
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
    }

    fun sendOtp(mobile: String): Result<Unit> {
        var conn: HttpURLConnection? = null
        return try {
            val digits = mobile.filter { it.isDigit() }.takeLast(10)
            if (digits.length != 10) return Result.failure(IllegalArgumentException("Enter a 10-digit Jio mobile number"))
            val formatted = "+91$digits"
            val b64Mobile = Base64.encodeToString(formatted.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

            conn = (URL("https://jiotvapi.media.jio.com/userservice/apis/v1/loginotp/send").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                requestMethod = "POST"
                setRequestProperty("user-agent", USER_AGENT)
                setRequestProperty("os", OS)
                setRequestProperty("host", HOST)
                setRequestProperty("devicetype", DEVICE_TYPE)
                setRequestProperty("appname", APP_NAME)
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
            }
            val body = JSONObject().put("number", b64Mobile).toString()
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(body)
                it.flush()
            }
            val code = conn.responseCode
            JioClock.learn(conn.date)
            if (code in 200..299 || code == 204) {
                Result.success(Unit)
            } else {
                val err = readResponseBody(conn, isError = true)
                val msg = runCatching { JSONObject(err).optString("message") }.getOrNull().orEmpty()
                Result.failure(IllegalStateException(msg.ifBlank { "Failed to send OTP (HTTP $code)" }))
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    fun verifyOtp(mobile: String, otp: String): Result<JioAuthData> {
        var conn: HttpURLConnection? = null
        return try {
            val digits = mobile.filter { it.isDigit() }.takeLast(10)
            val cleanOtp = otp.filter { it.isDigit() }
            if (digits.length != 10) return Result.failure(IllegalArgumentException("Enter a 10-digit Jio mobile number"))
            if (cleanOtp.length < 4) return Result.failure(IllegalArgumentException("Enter the OTP code"))

            val formatted = "+91$digits"
            val b64Mobile = Base64.encodeToString(formatted.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val androidId = UUID.randomUUID().toString()

            conn = (URL("https://jiotvapi.media.jio.com/userservice/apis/v1/loginotp/verify").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                requestMethod = "POST"
                setRequestProperty("user-agent", USER_AGENT)
                setRequestProperty("os", OS)
                setRequestProperty("host", HOST)
                setRequestProperty("devicetype", DEVICE_TYPE)
                setRequestProperty("appname", APP_NAME)
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
            }
            val body = JSONObject().apply {
                put("number", b64Mobile)
                put("otp", cleanOtp)
                put("deviceInfo", JSONObject().apply {
                    put("consumptionDeviceName", "unknown sdk_google_atv_x86")
                    put("info", JSONObject().apply {
                        put("type", "android")
                        put("platform", JSONObject().apply { put("name", "generic_x86") })
                        put("androidId", androidId)
                    })
                })
            }.toString()

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(body)
                it.flush()
            }
            val code = conn.responseCode
            JioClock.learn(conn.date)
            if (code in 200..299) {
                val json = JSONObject(readResponseBody(conn, isError = false))
                if (json.has("ssoToken")) {
                    val user = json.optJSONObject("sessionAttributes")?.optJSONObject("user")
                    val auth = JioAuthData(
                        ssoToken = json.optString("ssoToken", ""),
                        authToken = json.optString("authToken", ""),
                        crmid = user?.optString("subscriberId", "") ?: "",
                        uniqueId = user?.optString("unique", "") ?: "",
                        deviceId = json.optString("deviceId", ""),
                        userId = user?.optString("uid", "") ?: "",
                        refreshToken = json.optString("refreshToken", "")
                    )
                    rejectedAuthToken = null
                    refusedInARow.clear()
                    Result.success(auth)
                } else {
                    Result.failure(IllegalStateException(json.optString("message", "OTP verification failed")))
                }
            } else {
                val err = readResponseBody(conn, isError = true)
                val msg = runCatching { JSONObject(err).optString("message") }.getOrNull().orEmpty()
                Result.failure(IllegalStateException(msg.ifBlank { "Invalid OTP (HTTP $code)" }))
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    fun ensureFreshAccessToken(settings: SettingsStore): JioAuthData? {
        val auth = settings.jioAuthData ?: return null
        val exp = jwtExpirySec(auth.authToken)
        val nowMs = JioClock.nowMs()
        if (exp > 0L && (exp - nowMs / 1000L) < ACCESS_TOKEN_REFRESH_LEAD_SEC &&
            (nowMs - lastProactiveRefreshMs) > PROACTIVE_RETRY_GAP_MS
        ) {
            lastProactiveRefreshMs = nowMs
            refreshCredentials(settings, failedAuthToken = auth.authToken)
            return settings.jioAuthData ?: auth
        }
        return auth
    }

    fun refreshCredentials(settings: SettingsStore, failedAuthToken: String? = null): Result<Boolean> {
        synchronized(refreshLock) {
            if (failedAuthToken != null) {
                val cur = settings.jioAuthData
                if (cur != null && cur.authToken != failedAuthToken) {
                    return Result.success(true)
                }
            }
            val current = settings.jioAuthData ?: return Result.failure(IllegalStateException("Not logged in"))
            if (current.authToken == rejectedAuthToken) {
                return Result.failure(RefreshRejectedException("Jio already rejected this sign-in"))
            }
            val refreshed = refreshToken(settings, current)
            if (refreshed.exceptionOrNull() is RefreshRejectedException) {
                val recovered = recoverSession(current, settings.jioMobile)
                if (recovered != null) {
                    settings.jioAuthData = recovered
                    rejectedAuthToken = null
                    return Result.success(true)
                }
                rejectedAuthToken = current.authToken
            }
            return refreshed
        }
    }

    private fun refreshToken(settings: SettingsStore, authData: JioAuthData): Result<Boolean> {
        if (authData.ssoToken.isEmpty()) return Result.failure(IllegalStateException("No SSO token"))
        if (authData.refreshToken.isEmpty()) {
            return Result.failure(RefreshRejectedException("No refresh token — sign in again"))
        }
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://auth.media.jio.com/tokenservice/apis/v1/refreshtoken?langId=6").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                requestMethod = "POST"
                setRequestProperty("ssotoken", authData.ssoToken)
                setRequestProperty("accesstoken", authData.authToken)
                setRequestProperty("appName", APP_NAME)
                setRequestProperty("os", OS)
                setRequestProperty("devicetype", DEVICE_TYPE)
                setRequestProperty("deviceId", authData.deviceId)
                setRequestProperty("uniqueId", authData.uniqueId)
                setRequestProperty("versionCode", "422")
                setRequestProperty("user-agent", USER_AGENT)
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
            }
            val body = JSONObject().apply {
                put("appName", APP_NAME)
                put("deviceId", authData.deviceId)
                put("refreshToken", authData.refreshToken)
                put("uniqueId", authData.uniqueId)
            }.toString()
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(body)
                it.flush()
            }
            val code = conn.responseCode
            JioClock.learn(conn.date)
            if (code in 200..299) {
                val json = JSONObject(readResponseBody(conn, isError = false))
                val newSso = json.optString("ssoToken", "")
                val newAuth = json.optString("authToken", "")
                val newRefresh = json.optString("refreshToken", "")
                if (newSso.isNotEmpty() || newAuth.isNotEmpty()) {
                    settings.jioAuthData = authData.copy(
                        ssoToken = newSso.ifEmpty { authData.ssoToken },
                        authToken = newAuth.ifEmpty { authData.authToken },
                        refreshToken = newRefresh.ifEmpty { authData.refreshToken }
                    )
                    return Result.success(true)
                }
            }
            val err = readResponseBody(conn, isError = true)
            val msg = runCatching { JSONObject(err).optString("message") }.getOrNull().orEmpty()
            if (code in 400..499) Result.failure(RefreshRejectedException("Refresh rejected ($code): $msg"))
            else Result.failure(IllegalStateException("Refresh failed ($code)"))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun recoverSession(auth: JioAuthData, mobile: String): JioAuthData? {
        if (mobile.isBlank() || auth.ssoToken.isBlank()) return null
        return try {
            var ssoToken = auth.ssoToken
            (URL("https://tv.media.jio.com/apis/v2.0/loginotp/refresh?langId=6").openConnection() as HttpURLConnection).run {
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("devicetype", DEVICE_TYPE)
                setRequestProperty("versionCode", "422")
                setRequestProperty("os", OS)
                setRequestProperty("user-agent", USER_AGENT)
                setRequestProperty("ssoToken", auth.ssoToken)
                setRequestProperty("uniqueid", auth.uniqueId)
                setRequestProperty("deviceid", auth.deviceId)
                try {
                    if (responseCode in 200..299) {
                        JSONObject(readResponseBody(this)).optString("ssoToken")
                            .takeIf { it.isNotEmpty() }?.let { ssoToken = it }
                    }
                } finally {
                    disconnect()
                }
            }

            val formatted = if (mobile.startsWith("+91")) mobile else "+91$mobile"
            val conn = (URL("https://jiotvapi.media.jio.com/userservice/apis/v1/loginotp/exchangetoken").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("ssotoken", ssoToken)
                setRequestProperty("appname", APP_NAME)
                setRequestProperty("deviceid", auth.deviceId)
                setRequestProperty("devicetype", DEVICE_TYPE)
                setRequestProperty("os", OS)
                setRequestProperty("subscriberid", auth.crmid)
                setRequestProperty("persistentRefreshToken", "true")
                setRequestProperty("versionCode", "422")
                setRequestProperty("user-agent", USER_AGENT)
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
            }
            try {
                val body = JSONObject().put(
                    "number",
                    Base64.encodeToString(formatted.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                ).toString()
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
                if (conn.responseCode !in 200..299) return null
                val json = JSONObject(readResponseBody(conn))
                val newAuth = json.optString("authToken", "")
                if (newAuth.isEmpty()) return null
                auth.copy(
                    ssoToken = ssoToken,
                    authToken = newAuth,
                    refreshToken = json.optString("refreshToken", "").ifEmpty { auth.refreshToken },
                    userId = json.optString("userId", "").ifEmpty { auth.userId },
                    crmid = json.optString("subscriberId", "").ifEmpty { auth.crmid }
                )
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    fun readChannelCache(cacheDir: File, includeZee: Boolean = true): List<JioChannel> {
        val file = File(cacheDir, CHANNEL_CACHE_FILE)
        val jioList = ArrayList<JioChannel>()
        if (file.exists() && file.length() > 0L) {
            try {
                val arr = JSONArray(file.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "")
                    if (id.isEmpty()) continue
                    if (o.optBoolean("isThirdParty", false)) continue
                    jioList.add(
                        JioChannel(
                            id = id,
                            name = o.optString("name", ""),
                            logoUrl = o.optString("logoUrl", ""),
                            group = o.optString("group", "Others"),
                            channelNumber = o.optInt("channelNumber", 0),
                            language = o.optString("language", "Others"),
                            isDrm = o.optBoolean("isDrm", false),
                            isCatchup = o.optBoolean("isCatchup", false),
                            stbNumber = o.optInt("stbNumber", 0),
                            isPremium = o.optBoolean("isPremium", false),
                            planType = o.optString("planType", ""),
                            businessType = o.optString("businessType", ""),
                            streamUrl = o.optString("streamUrl", ""),
                            licenseUrl = o.optString("licenseUrl", ""),
                            isThirdParty = false
                        )
                    )
                }
            } catch (_: Exception) {
            }
        }
        val zee = if (includeZee) {
            try {
                ZeeRepository.loadZeeChannels(cacheDir, network = false)
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }
        return if (includeZee) jioList + zee else jioList
    }

    fun getMobileChannelList(
        cacheDir: File,
        forceNetwork: Boolean = false,
        includeZee: Boolean = true
    ): Result<List<JioChannel>> {
        val cacheFile = File(cacheDir, CHANNEL_CACHE_FILE)
        if (!forceNetwork && cacheFile.exists() &&
            (System.currentTimeMillis() - cacheFile.lastModified()) < CHANNEL_CACHE_TTL_MS
        ) {
            val cached = readChannelCache(cacheDir, includeZee = includeZee)
            if (cached.isNotEmpty()) return Result.success(cached)
        }

        val categoryMap = fetchCategoryDictionary().ifEmpty { FALLBACK_CATEGORIES }
        val pool = Executors.newFixedThreadPool(if (includeZee) 3 else 2)
        val v31Future = pool.submit<Map<Int, JioChannel>> { parseChannelListUrl(V31_URL, categoryMap) }
        val v14Future = pool.submit<Map<Int, JioChannel>> { parseChannelListUrl(V14_URL, categoryMap) }
        val zeeFuture = if (includeZee) {
            pool.submit<List<JioChannel>> {
                try {
                    ZeeRepository.loadZeeChannels(cacheDir, network = true)
                } catch (_: Exception) {
                    emptyList()
                }
            }
        } else null

        val v31 = try {
            v31Future.get(20, TimeUnit.SECONDS)
        } catch (_: Exception) {
            emptyMap()
        }
        val v14 = try {
            v14Future.get(20, TimeUnit.SECONDS)
        } catch (_: Exception) {
            emptyMap()
        }
        val zee = try {
            zeeFuture?.get(20, TimeUnit.SECONDS).orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        pool.shutdownNow()

        val jioOnlyMap = LinkedHashMap<Int, JioChannel>(v31.size + V14_ONLY_ALLOWLIST.size)
        jioOnlyMap.putAll(v31)
        for ((id, ch) in v14) {
            if (id !in jioOnlyMap && id in V14_ONLY_ALLOWLIST) {
                jioOnlyMap[id] = ch
            }
        }
        val jioOnly = jioOnlyMap.values.sortedBy { it.channelNumber }
        val combined = if (includeZee) jioOnly + zee else jioOnly

        if (v31.isEmpty()) {
            val stale = readChannelCache(cacheDir, includeZee = includeZee)
            if (stale.isNotEmpty()) return Result.success(stale)
            if (combined.isEmpty()) return Result.failure(IllegalStateException("Failed to load JioTV channel list"))
            return Result.success(combined)
        }

        // Persist ONLY JioTV channels so toggling ZeeRepo ON/OFF never contaminates the cache
        try {
            val arr = JSONArray()
            for (ch in jioOnly) {
                arr.put(JSONObject().apply {
                    put("id", ch.id)
                    put("name", ch.name)
                    put("logoUrl", ch.logoUrl)
                    put("group", ch.group)
                    put("channelNumber", ch.channelNumber)
                    put("language", ch.language)
                    put("isDrm", ch.isDrm)
                    put("isCatchup", ch.isCatchup)
                    put("stbNumber", ch.stbNumber)
                    put("isPremium", ch.isPremium)
                    put("planType", ch.planType)
                    put("businessType", ch.businessType)
                })
            }
            ZeeRepository.writeFileAtomically(cacheFile, arr.toString())
        } catch (_: Exception) {
        }

        return Result.success(combined)
    }

    private fun fetchCategoryDictionary(): Map<String, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(DICT_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 10_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (conn.responseCode !in 200..299) return emptyMap()
            val obj = JSONObject(readResponseBody(conn))
            val catObj = obj.optJSONObject("channelCategoryMapping") ?: return emptyMap()
            buildMap {
                val keys = catObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = catObj.optString(k, "").trim()
                    if (v.isNotEmpty()) put(k, if (v.equals("Business News", true)) "Business" else v)
                }
            }
        } catch (_: Exception) {
            emptyMap()
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseChannelListUrl(urlStr: String, categoryMap: Map<String, String>): Map<Int, JioChannel> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (conn.responseCode !in 200..299) return emptyMap()
            val arr = JSONObject(readResponseBody(conn)).optJSONArray("result") ?: return emptyMap()
            val out = LinkedHashMap<Int, JioChannel>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optInt("channel_id", 0)
                if (id <= 0 || id in out) continue
                val catId = o.optString("channelCategoryId", o.optInt("channelCategoryId", 0).toString())
                val langId = o.optString("channelLanguageId", o.optInt("channelLanguageId", 0).toString())
                val logo = o.optString("logoUrl", "")
                val rawGroup = categoryMap[catId] ?: "Others"
                out[id] = JioChannel(
                    id = id.toString(),
                    name = o.optString("channel_name", "Unknown").trim().ifEmpty { "Unknown" },
                    logoUrl = if (logo.startsWith("http")) logo else "https://jiotvimages.cdn.jio.com/dare_images/images/$logo",
                    group = if (rawGroup.equals("Business News", true)) "Business" else rawGroup,
                    channelNumber = id,
                    language = JIO_LANG_MAP[langId] ?: "Others",
                    isDrm = o.optBoolean("isDrm", false),
                    isCatchup = o.optBoolean("isCatchupAvailable", false),
                    stbNumber = o.optInt("stbChannelNumber", 0).coerceAtLeast(0),
                    isPremium = o.optBoolean("is_premium", false),
                    planType = o.optString("plan_type", ""),
                    businessType = o.optString("business_type", "")
                )
            }
            out
        } catch (_: Exception) {
            emptyMap()
        } finally {
            conn?.disconnect()
        }
    }

    private fun ensureStreamModesLoaded(cacheDir: File) {
        if (streamModesLoaded) return
        synchronized(streamModeCache) {
            if (streamModesLoaded) return
            try {
                val f = File(cacheDir, STREAM_MODE_FILE)
                if (f.exists()) {
                    val now = System.currentTimeMillis()
                    f.forEachLine(Charsets.UTF_8) { line ->
                        val parts = line.split('\t')
                        val at = parts.getOrNull(2)?.toLongOrNull() ?: return@forEachLine
                        val mode = parts.getOrNull(1) ?: return@forEachLine
                        if ((mode == "mpd" || mode == "hls") && (now - at) in 0 until STREAM_MODE_TTL_MS) {
                            streamModeCache.putIfAbsent(parts[0], mode)
                            streamModeLearnedAt.putIfAbsent(parts[0], at)
                        }
                    }
                }
            } catch (_: Exception) {
            }
            streamModesLoaded = true
        }
    }

    private fun rememberStreamMode(cacheDir: File, channelId: String, mode: String) {
        streamModeCache[channelId] = mode
        streamModeLearnedAt[channelId] = System.currentTimeMillis()
        try {
            synchronized(streamModeCache) {
                val text = buildString {
                    streamModeCache.forEach { (id, m) ->
                        append(id).append('\t').append(m).append('\t')
                            .append(streamModeLearnedAt[id] ?: System.currentTimeMillis()).append('\n')
                    }
                }
                ZeeRepository.writeFileAtomically(File(cacheDir, STREAM_MODE_FILE), text)
            }
        } catch (_: Exception) {
        }
    }

    private fun manifestAlive(url: String, headers: Map<String, String>): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3_500
                readTimeout = 4_000
                requestMethod = "GET"
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            if (conn.responseCode !in 200..299) return false
            val buf = ByteArray(256)
            val n = conn.inputStream.use { it.read(buf) }
            if (n <= 0) return false
            val text = String(buf, 0, n, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
            text.startsWith("#EXTM3U") || text.startsWith("<?xml") || text.startsWith("<MPD")
        } catch (_: Exception) {
            true
        } finally {
            conn?.disconnect()
        }
    }

    internal fun encodeUriComponent(s: String): String =
        URLEncoder.encode(s, "UTF-8")
            .replace("+", "%20").replace("%21", "!").replace("%27", "'")
            .replace("%28", "(").replace("%29", ")").replace("%7E", "~")

    internal fun buildGetUrlBody(channelId: String, catchup: CatchupParams?): String {
        val enc = ::encodeUriComponent
        return if (catchup != null) {
            "stream_type=Catchup&channel_id=${enc(channelId)}&srno=${enc(catchup.srno)}" +
                "&programId=${enc(catchup.programId)}&begin=${catchup.beginMs}&end=${catchup.endMs}" +
                "&showtime=${enc(catchup.showtime)}"
        } else {
            "stream_type=Live&channel_id=${enc(channelId)}"
        }
    }

    fun getStreamUrl(
        cacheDir: File,
        settings: SettingsStore,
        channelId: String,
        allowRefreshRetry: Boolean = true,
        thirdParty: Boolean = settings.zeeRepoEnabled,
        useCache: Boolean = true,
        catchup: CatchupParams? = null
    ): Result<JioStreamData> {
        val ownOnly = catchup != null || !thirdParty ||
            (ownStreamSince[channelId]?.let { (System.currentTimeMillis() - it) < OWN_STREAM_MEMORY_MS } == true)

        // 1. Check in-memory prefetched URL first (live only, skips geturl round trip on zap)
        if (catchup == null && useCache && !ownOnly) {
            settings.jioAuthData?.let { curAuth ->
                takePrefetchedStream(channelId, curAuth.authToken)?.let { cached ->
                    return Result.success(cached)
                }
            }
        }

        // 2. Skip Jio geturl if already known not in plan (live only)
        if (catchup == null && channelId in settings.notInPlanChannels) {
            return Result.failure(JioChannelNotInPlanException())
        }

        // 3. JioTV authenticated geturl
        val authData = (if (allowRefreshRetry) ensureFreshAccessToken(settings) else settings.jioAuthData)
            ?: return Result.failure(JioSessionExpiredException("Not signed in to JioTV"))

        ensureStreamModesLoaded(cacheDir)
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://jiotvapi.media.jio.com/playback/apis/v1.1/geturl").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5_000
                readTimeout = 7_000
                setRequestProperty("Host", HOST)
                setRequestProperty("Appkey", "NzNiMDhlYzQyNjJm")
                setRequestProperty("Devicetype", DEVICE_TYPE)
                setRequestProperty("Os", OS)
                setRequestProperty("Deviceid", authData.deviceId)
                setRequestProperty("Osversion", "13")
                setRequestProperty("Dm", "Google Pixel 5")
                setRequestProperty("Uniqueid", authData.deviceId)
                setRequestProperty("Usergroup", "tvYR7NSNn7rymo3F")
                setRequestProperty("Languageid", "6")
                setRequestProperty("Userid", authData.userId)
                setRequestProperty("Sid", "892898ba-f9de-4572-b6c2-e717b0ad")
                setRequestProperty("Crmid", authData.crmid)
                setRequestProperty("Isott", "false")
                setRequestProperty("Channel_id", channelId)
                setRequestProperty("channelid", channelId)
                setRequestProperty("Langid", "6")
                setRequestProperty("srno", catchup?.srno ?: java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }.format(java.util.Date(JioClock.nowMs())))
                setRequestProperty("ssoToken", authData.ssoToken)
                setRequestProperty("Accesstoken", authData.authToken)
                setRequestProperty("Subscriberid", authData.crmid)
                setRequestProperty("analyticsId", authData.deviceId)
                setRequestProperty("Lbcookie", "1")
                setRequestProperty("Versioncode", "422")
                setRequestProperty("user-agent", USER_AGENT)
                setRequestProperty("Connection", "keep-alive")
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                doOutput = true
            }
            val body = buildGetUrlBody(channelId, catchup)
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(body)
                it.flush()
            }
            val code = conn.responseCode
            JioClock.learn(conn.date)

            if ((code == 401 || code == 419) && allowRefreshRetry) {
                val refreshRes = refreshCredentials(settings, failedAuthToken = authData.authToken)
                if (refreshRes.isSuccess) {
                    return getStreamUrl(cacheDir, settings, channelId, allowRefreshRetry = false, thirdParty = thirdParty, useCache = false, catchup = catchup)
                }
                if (refreshRes.exceptionOrNull() is RefreshRejectedException) {
                    return Result.failure(JioSessionExpiredException("JioTV session expired — sign in again in Settings"))
                }
            } else if (code == 401 || code == 419) {
                return Result.failure(JioSessionExpiredException("JioTV session expired — sign in again in Settings"))
            }

            if (code == 403) {
                val errBody = runCatching { readResponseBody(conn, isError = true) }.getOrDefault("")
                if (catchup != null && (catchup.programId != catchup.srno || catchup.showtime != "000000")) {
                    // Some Jio/Sony catch-up entries reject showId or colons in showtime; retry using livTvee format
                    return getStreamUrl(
                        cacheDir = cacheDir,
                        settings = settings,
                        channelId = channelId,
                        allowRefreshRetry = false,
                        thirdParty = false,
                        useCache = false,
                        catchup = catchup.copy(programId = catchup.srno, showtime = "000000")
                    )
                }
                if (isNotInPlanBody(errBody)) {
                    if (catchup == null) settings.addNotInPlanChannel(channelId)
                    return Result.failure(JioChannelNotInPlanException())
                }
                if (catchup == null) refusedInARow.add(channelId)
                if (catchup == null && refusedInARow.size >= REFUSED_CHANNELS_LIMIT && allowRefreshRetry) {
                    if (refreshCredentials(settings, failedAuthToken = authData.authToken).isSuccess) {
                        return getStreamUrl(cacheDir, settings, channelId, allowRefreshRetry = false, thirdParty = thirdParty, useCache = false)
                    }
                    return Result.failure(JioAllChannelsRefusedException("Jio refused ${refusedInARow.size} channels (HTTP 403)"))
                }
                return Result.failure(JioChannelBlockedException("Jio refused channel $channelId (HTTP 403)"))
            }

            if (code !in 200..299) {
                return Result.failure(IllegalStateException("JioTV geturl HTTP $code"))
            }

            refusedInARow.clear()
            val json = JSONObject(readResponseBody(conn, isError = false))
            val hlsUrl = json.optString("result", "")
            val mpdObj = json.optJSONObject("mpd")
            val mpdUrl = mpdObj?.optString("result", "").orEmpty()
            val mpdKey = mpdObj?.optString("key", "").orEmpty()

            fun probeHeaders(u: String): Map<String, String> = buildMap {
                put("User-Agent", "plaYtv/7.1.8 (Linux;Android 8.1.0) ExoPlayerLib/2.11.7")
                if (u.contains("__hdnea__")) put("Cookie", "__hdnea__" + u.substringAfter("__hdnea__"))
            }

            val hlsUsable = hlsUrl.startsWith("http")
            var useMpd = mpdUrl.isNotEmpty()
            if (catchup != null && hlsUsable && !hlsUrl.contains("paywall", ignoreCase = true)) {
                val hlsAlive = manifestAlive(hlsUrl, probeHeaders(hlsUrl))
                useMpd = !hlsAlive && mpdUrl.isNotEmpty()
            }
            if (catchup == null && hlsUsable && channelId in ZEE_NETWORK_IDS) useMpd = false

            if (catchup == null && useMpd) {
                val mode = streamModeCache[channelId]
                if (mode == "hls" && hlsUsable) {
                    useMpd = false
                } else if (mode == null) {
                    // Probe DASH and HLS in parallel so cold zaps wait for 1 round trip instead of 2
                    val probePool = Executors.newFixedThreadPool(2)
                    val mFuture = probePool.submit<Boolean> { manifestAlive(mpdUrl, probeHeaders(mpdUrl)) }
                    val hFuture = probePool.submit<Boolean> { hlsUsable && manifestAlive(hlsUrl, probeHeaders(hlsUrl)) }
                    val mpdOk = runCatching { mFuture.get(5, TimeUnit.SECONDS) }.getOrDefault(true)
                    val hlsOk = runCatching { hFuture.get(5, TimeUnit.SECONDS) }.getOrDefault(false)
                    probePool.shutdownNow()
                    if (mpdOk) {
                        rememberStreamMode(cacheDir, channelId, "mpd")
                    } else if (hlsOk) {
                        rememberStreamMode(cacheDir, channelId, "hls")
                        useMpd = false
                    } else {
                        return Result.failure(JioChannelUnavailableException("Channel offline on JioTV"))
                    }
                }
            } else if (catchup == null && hlsUsable && streamModeCache[channelId] == null) {
                if (!manifestAlive(hlsUrl, probeHeaders(hlsUrl))) {
                    return Result.failure(JioChannelUnavailableException("Channel offline on JioTV"))
                }
                rememberStreamMode(cacheDir, channelId, "hls")
            }

            val streamUrl = if (useMpd) mpdUrl else hlsUrl
            if (streamUrl.isBlank() || isStreamTokenExpired(streamUrl)) {
                return Result.failure(JioChannelUnavailableException("Stream link missing or expired"))
            }
            val hdneaToken = extractHdneaToken(streamUrl)
            val cookieStr = if (hdneaToken.isNotBlank()) "__hdnea__=$hdneaToken" else ""

            val licSrno = java.text.SimpleDateFormat("yyMMddHHmmss", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }.format(java.util.Date(JioClock.nowMs())) + "000"
            val licenseHeaders = LinkedHashMap<String, String>().apply {
                put("User-Agent", "plaYtv/7.1.8 (Linux;Android 8.1.0) ExoPlayerLib/2.11.7")
                put("appName", APP_NAME)
                put("appkey", "NzNiMDhlYzQyNjJm")
                put("x-platform", OS)
                put("os", OS)
                put("devicetype", DEVICE_TYPE)
                put("osVersion", "13")
                put("srno", licSrno)
                put("channelid", channelId)
                put("channel_id", channelId)
                put("usergroup", "tvYR7NSNn7rymo3F")
                put("usertype", "JIO")
                put("lbcookie", "1")
                put("languageid", "6")
                put("isott", "false")
                put("versionCode", "422")
                put("Content-Type", "application/octet-stream")
                put("Accept", "*/*")
                put("ssoToken", authData.ssoToken)
                put("Accesstoken", authData.authToken)
                put("subscriberid", authData.crmid)
                put("userId", authData.userId)
                put("uniqueId", authData.uniqueId)
                put("crmid", authData.crmid)
                put("deviceid", authData.deviceId)
                if (cookieStr.isNotEmpty()) put("Cookie", cookieStr)
            }

            // Full Jio auth + key headers matching livTvee's JioPlayback.cdnHeaders/keyHeaders
            // so HLS AES-128 key requests (tv.media.jio.com) never fail with HTTP 403 on catch-up.
            val streamHeaders = LinkedHashMap<String, String>().apply {
                put("User-Agent", "plaYtv/7.1.8 (Linux;Android 8.1.0) ExoPlayerLib/2.11.7")
                put("appkey", "NzNiMDhlYzQyNjJm")
                put("appname", APP_NAME)
                put("x-platform", OS)
                put("os", OS)
                put("osversion", "13")
                put("devicetype", DEVICE_TYPE)
                put("versioncode", "422")
                put("usergroup", "tvYR7NSNn7rymo3F")
                put("usertype", "JIO")
                put("lbcookie", "1")
                put("languageid", "6")
                put("isott", "false")
                put("channel_id", channelId)
                put("channelid", channelId)
                put("srno", catchup?.srno ?: java.text.SimpleDateFormat("yyMMddHHmmss", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }.format(java.util.Date(JioClock.nowMs())) + "000")
                put("accesstoken", authData.authToken)
                put("ssoToken", authData.ssoToken)
                put("userId", authData.userId)
                put("uniqueId", authData.uniqueId)
                put("crmid", authData.crmid)
                put("subscriberid", authData.crmid)
                put("deviceid", authData.deviceId)
                if (cookieStr.isNotEmpty()) put("Cookie", cookieStr)
            }

            if (ownOnly && ZeeRepository.isZeeChannel(channelId)) {
                ownStreamSince[channelId] = System.currentTimeMillis()
            }

            Result.success(
                JioStreamData(
                    streamUrl = streamUrl,
                    licenseUrl = if (useMpd) mpdKey else "",
                    isMpd = useMpd,
                    headers = streamHeaders,
                    licenseHeaders = licenseHeaders,
                    via = when {
                        catchup != null -> "JioTV Catchup"
                        useMpd -> "JioTV DASH"
                        else -> "JioTV HLS"
                    },
                    isCatchup = catchup != null
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }
}
