package `is`.live.tv.data.jio

import java.net.URLEncoder
import java.security.SecureRandom

/**
 * Substitutes FAST/SSAI ad and device macros in TCL Channel and Xiaomi TV+ playback URLs.
 * Uses privacy-preserving defaults (DNT/LAT enabled, zeroed advertising ID, no tracking IP).
 */
object FastUrlMacroReplacer {
    private const val ZERO_ID = "00000000-0000-0000-0000-000000000000"
    private val rng = SecureRandom()

    private val DOUBLE_BRACE_REGEX = Regex("\\{\\{([^}]+)\\}\\}")
    private val SINGLE_BRACE_REGEX = Regex("\\{([^}]+)\\}")
    private val ENC_BRACE_REGEX = Regex("%7[Bb]([^%&]+)%7[Dd]")
    private val ENC_BRACKET_REGEX = Regex("%5[Bb]([^%&]+)%5[Dd]")
    private val BRACKET_REGEX = Regex("\\[([^\\]]+)\\]")
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]")

    private val REPLACE_ME_KV_APP_BUNDLE = Regex("(app_bundle=)REPLACE_?ME", RegexOption.IGNORE_CASE)
    private val REPLACE_ME_KV_APP_NAME = Regex("(app_name=)REPLACE_?ME", RegexOption.IGNORE_CASE)
    private val REPLACE_ME_KV_DID = Regex("(did=|device_id=)REPLACE_?ME", RegexOption.IGNORE_CASE)
    private val REPLACE_ME_KV_IFA_TYPE = Regex("(ifa_type=)REPLACE_?ME", RegexOption.IGNORE_CASE)
    private val REPLACE_ME_KV_LAT = Regex("(is_lat=|dnt=)REPLACE_?ME", RegexOption.IGNORE_CASE)
    private val REPLACE_ME_KV_ZERO = Regex("(gdpr=|coppa=)REPLACE_?ME", RegexOption.IGNORE_CASE)
    private val REPLACE_ME_KV_EMPTY = Regex("(gdpr_consent=|consent=|us_privacy=|custom_\\d+=)REPLACE_?ME", RegexOption.IGNORE_CASE)
    private val REPLACE_ME_BARE = Regex("REPLACE_?ME", RegexOption.IGNORE_CASE)

    data class Context(
        val appBundle: String,
        val appName: String,
        val appStoreUrl: String,
        val appDomain: String,
        val appVersion: String,
        val deviceMake: String,
        val deviceModel: String,
        val userAgent: String = "okhttp/4.9.3",
        val channelTitle: String = "",
        val contentId: String = "",
        val contentGenre: String = "",
        val language: String = "en",
        val country: String = "IN",
        val rating: String = "",
        val width: Int = 1920,
        val height: Int = 1080
    )

    fun hasUnresolvedMacros(url: String): Boolean {
        if (url.isEmpty()) return false
        return url.contains('{') ||
            url.contains('[') ||
            url.contains("%7B", ignoreCase = true) ||
            url.contains("%5B", ignoreCase = true) ||
            url.contains("REPLACE_ME", ignoreCase = true) ||
            url.contains("REPLACEME", ignoreCase = true) ||
            url.contains("REPLACE_WITH_URL_ENCODED_URL", ignoreCase = true)
    }

    fun replaceForXiaomi(
        url: String,
        channelTitle: String = "",
        contentId: String = "",
        contentGenre: String = "",
        language: String = "en",
        country: String = "IN",
        nowMs: Long = System.currentTimeMillis()
    ): String = replace(
        url = url,
        ctx = Context(
            appBundle = "com.mitv.tvhome.mitvplus",
            appName = "xiaomitv",
            appStoreUrl = "http://global.e.mi.com/",
            appDomain = "http://global.e.mi.com/",
            appVersion = "3.8.3",
            deviceMake = "Xiaomi",
            deviceModel = "MiTV",
            channelTitle = channelTitle,
            contentId = contentId,
            contentGenre = contentGenre,
            language = language,
            country = country.uppercase()
        ),
        nowMs = nowMs
    )

    fun replaceForTcl(
        url: String,
        channelTitle: String = "",
        contentId: String = "",
        contentGenre: String = "",
        language: String = "en",
        country: String = "US",
        rating: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): String = replace(
        url = url,
        ctx = Context(
            appBundle = TclChannelRepository.APP_PACKAGE,
            appName = TclChannelRepository.APP_TITLE,
            appStoreUrl = TclChannelRepository.APP_STORE_URL,
            appDomain = "https://www.tcl.com/",
            appVersion = TclChannelRepository.APP_VERSION,
            deviceMake = "TCL",
            deviceModel = "AndroidTV",
            channelTitle = channelTitle,
            contentId = contentId,
            contentGenre = contentGenre,
            language = language,
            country = country.uppercase(),
            rating = rating
        ),
        nowMs = nowMs
    )

    fun replace(
        url: String,
        ctx: Context,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        if (!hasUnresolvedMacros(url)) return url

        val ts = (nowMs / 1000L).toString()
        val cb = nowMs.toString()
        val nonce = randomHex(8)
        val table = buildLookupTable(ctx, cb, ts, nonce)

        var out = url
        out = DOUBLE_BRACE_REGEX.replace(out) { m -> lookup(table, m.groupValues[1]) }
        out = SINGLE_BRACE_REGEX.replace(out) { m -> lookup(table, m.groupValues[1]) }
        out = ENC_BRACE_REGEX.replace(out) { m -> lookup(table, m.groupValues[1]) }
        out = ENC_BRACKET_REGEX.replace(out) { m ->
            val key = normalizeKey(m.groupValues[1])
            if (key == "devicetype") "tv" else lookup(table, key)
        }
        out = BRACKET_REGEX.replace(out) { m ->
            val key = normalizeKey(m.groupValues[1])
            if (key == "devicetype") "3" else lookup(table, key)
        }

        // Handle Amagi REPLACE_ME / REPLACEME / REPLACE_WITH_URL_ENCODED_URL tokens
        out = out.replace("REPLACE_WITH_URL_ENCODED_URL", urlEncode(ctx.appStoreUrl))
        out = REPLACE_ME_KV_APP_BUNDLE.replace(out) { m -> m.groupValues[1] + urlEncode(ctx.appBundle) }
        out = REPLACE_ME_KV_APP_NAME.replace(out) { m -> m.groupValues[1] + urlEncode(ctx.appName) }
        out = REPLACE_ME_KV_DID.replace(out) { m -> m.groupValues[1] + ZERO_ID }
        out = REPLACE_ME_KV_IFA_TYPE.replace(out) { m -> m.groupValues[1] + "aaid" }
        out = REPLACE_ME_KV_LAT.replace(out) { m -> m.groupValues[1] + "1" }
        out = REPLACE_ME_KV_ZERO.replace(out) { m -> m.groupValues[1] + "0" }
        out = REPLACE_ME_KV_EMPTY.replace(out) { m -> m.groupValues[1] }
        out = REPLACE_ME_BARE.replace(out, "")
        return out
    }

    private fun buildLookupTable(
        ctx: Context,
        cb: String,
        ts: String,
        nonce: String
    ): Map<String, String> {
        val encBundle = urlEncode(ctx.appBundle)
        val encName = urlEncode(ctx.appName)
        val encStore = urlEncode(ctx.appStoreUrl)
        val encDomain = urlEncode(ctx.appDomain)
        val encVersion = urlEncode(ctx.appVersion)
        val encMake = urlEncode(ctx.deviceMake)
        val encModel = urlEncode(ctx.deviceModel)
        val encUa = urlEncode(ctx.userAgent)
        val encTitle = urlEncode(ctx.channelTitle)
        val encId = urlEncode(ctx.contentId)
        val encGenre = urlEncode(ctx.contentGenre)
        val encLang = urlEncode(ctx.language)
        val encCountry = urlEncode(ctx.country)
        val encRating = urlEncode(ctx.rating)
        val w = ctx.width.toString()
        val h = ctx.height.toString()

        return mapOf(
            "appbundle" to encBundle,
            "apppackage" to encBundle,
            "appname" to encName,
            "appstoreurl" to encStore,
            "appversion" to encVersion,
            "appcat" to "IAB1",
            "appcategory" to "Entertainment",
            "appdomain" to encDomain,
            "domain" to encDomain,
            "deviceid" to ZERO_ID,
            "did" to ZERO_ID,
            "ifatype" to "aaid",
            "dnt" to "1",
            "islat" to "1",
            "lat" to "",
            "lon" to "",
            "gdpr" to "0",
            "gdprconsent" to "",
            "consent" to "",
            "usprivacy" to "1YNN",
            "coppa" to "0",
            "devicemake" to encMake,
            "devicemodel" to encModel,
            "devicepartner" to encMake,
            "devicetype" to "tv",
            "platform" to "androidtv",
            "operatingsystem" to "android",
            "devicewidth" to w,
            "deviceheight" to h,
            "playerwidth" to w,
            "playerheight" to h,
            "width" to w,
            "height" to h,
            "w" to w,
            "h" to h,
            "cachebuster" to cb,
            "cb" to cb,
            "nonce" to nonce,
            "timestamp" to ts,
            "useragent" to encUa,
            "ip" to "",
            "ipaddr" to "",
            "country" to encCountry,
            "language" to encLang,
            "devicelanguage" to encLang,
            "contentlanguage" to encLang,
            "contentid" to encId,
            "contenttitle" to encTitle,
            "channelname" to encTitle,
            "contentgenre" to encGenre,
            "contentcat" to "Live",
            "contentepisode" to "",
            "contentseason" to "",
            "contentseries" to "",
            "livestream" to "1",
            "duration" to "0",
            "iabcategory" to "IAB1",
            "rating" to encRating,
            "schain" to "",
            "networkname" to encName,
            "tuid" to "",
            "custom" to ""
        )
    }

    private fun lookup(table: Map<String, String>, rawKey: String): String =
        table[normalizeKey(rawKey)].orEmpty()

    private fun normalizeKey(rawKey: String): String =
        rawKey.trim().lowercase().replace(NON_ALNUM_REGEX, "")

    internal fun urlEncode(value: String): String =
        if (value.isEmpty()) "" else URLEncoder.encode(value, "UTF-8").replace("+", "%20")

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
}
