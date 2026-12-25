package `is`.live.tv.data.repo

import `is`.live.tv.data.model.RawStreamSpec
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

object CncPayloadDecoder {

    private val B64_LOOKUP = IntArray(256) { -1 }.apply {
        for (c in 'A'..'Z') this[c.code] = c - 'A'
        for (c in 'a'..'z') this[c.code] = c - 'a' + 26
        for (c in '0'..'9') this[c.code] = c - '0' + 52
        this['+'.code] = 62
        this['-'.code] = 62
        this['/'.code] = 63
        this['_'.code] = 63
    }

    fun decode(rawId: String): Pair<String, List<RawStreamSpec>>? {
        if (!rawId.startsWith("cnc:")) return null
        val b64Part = rawId.substring(4)
        val decodedBytes = decodeBase64Flexible(b64Part) ?: return null
        val decodedStr = String(decodedBytes, Charsets.UTF_8)
        val sepIdx = decodedStr.indexOf("::")
        if (sepIdx <= 0) return null

        val provider = decodedStr.substring(0, sepIdx).trim()
        val jsonText = decodedStr.substring(sepIdx + 2).trim()
        if (provider.isEmpty() || jsonText.isEmpty()) return null

        return try {
            val parsed = JSONTokener(jsonText).nextValue()
            val specs = when (parsed) {
                is JSONArray -> buildList(parsed.length()) {
                    for (i in 0 until parsed.length()) {
                        val obj = parsed.optJSONObject(i) ?: continue
                        parseSpec(obj)?.let(::add)
                    }
                }
                is JSONObject -> listOfNotNull(parseSpec(parsed))
                else -> emptyList()
            }
            if (specs.isEmpty()) null else Pair(provider, specs)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseSpec(obj: JSONObject): RawStreamSpec? {
        val url = obj.optString("url", "").trim()
        if (url.isEmpty()) return null
        val headersObj = obj.optJSONObject("headers")
        val headers = if (headersObj != null && headersObj.length() > 0) {
            buildMap(headersObj.length()) {
                val keys = headersObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = headersObj.optString(k, "")
                    if (v.isNotEmpty()) put(k, v)
                }
            }
        } else {
            emptyMap()
        }
        val drmKeysObj = obj.optJSONObject("drmKeys")
        val drmKeys = if (drmKeysObj != null && drmKeysObj.length() > 0) {
            buildMap(drmKeysObj.length()) {
                val keys = drmKeysObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next().trim()
                    val v = drmKeysObj.optString(k, "").trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) put(k, v)
                }
            }
        } else {
            emptyMap()
        }
        return RawStreamSpec(
            url = url,
            title = obj.optString("title", ""),
            poster = obj.optString("poster", ""),
            nation = obj.optString("nation", ""),
            licenseUrl = obj.optString("licenseUrl", ""),
            userAgent = obj.optString("userAgent", ""),
            cookie = obj.optString("cookie", ""),
            headers = headers,
            key = obj.optString("key", "").trim(),
            keyId = obj.optString("keyid", obj.optString("keyId", "")).trim(),
            drmKeys = drmKeys
        )
    }

    private val HEX_128_REGEX = Regex("^[0-9a-fA-F]{32}$")

    fun buildClearKeyJwkJson(drmKeys: Map<String, String>, keyId: String = "", key: String = ""): String {
        val pairs = LinkedHashMap<String, String>()
        for ((k, v) in drmKeys) {
            val ck = k.trim()
            val cv = v.trim()
            if (HEX_128_REGEX.matches(ck) && HEX_128_REGEX.matches(cv)) {
                pairs[ck] = cv
            }
        }
        if (pairs.isEmpty()) {
            val ck = keyId.trim()
            val cv = key.trim()
            if (HEX_128_REGEX.matches(ck) && HEX_128_REGEX.matches(cv)) {
                pairs[ck] = cv
            }
        }
        if (pairs.isEmpty()) return ""
        return pairsToClearKeyJwkJson(pairs.entries.map { it.key to it.value })
    }

    fun pairsToClearKeyJwkJson(pairs: List<Pair<String, String>>): String {
        val entries = pairs.mapNotNull { (kidHex, keyHex) ->
            val ck = kidHex.trim()
            val cv = keyHex.trim()
            if (!HEX_128_REGEX.matches(ck) || !HEX_128_REGEX.matches(cv)) return@mapNotNull null
            val kidB64 = encodeBase64UrlNoPad(hexToBytes(ck))
            val kB64 = encodeBase64UrlNoPad(hexToBytes(cv))
            """{"kty":"oct","kid":"$kidB64","k":"$kB64"}"""
        }
        if (entries.isEmpty()) return ""
        return """{"keys":[${entries.joinToString(",")}],"type":"temporary"}"""
    }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i ->
            ((Character.digit(hex[2 * i], 16) shl 4) + Character.digit(hex[2 * i + 1], 16)).toByte()
        }

    private const val B64_URL_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    internal fun encodeBase64UrlNoPad(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(((bytes.size * 4) + 2) / 3)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val hasB1 = i + 1 < bytes.size
            val hasB2 = i + 2 < bytes.size
            val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(B64_URL_CHARS[(triple ushr 18) and 0x3F])
            sb.append(B64_URL_CHARS[(triple ushr 12) and 0x3F])
            if (hasB1) sb.append(B64_URL_CHARS[(triple ushr 6) and 0x3F])
            if (hasB2) sb.append(B64_URL_CHARS[triple and 0x3F])
            i += 3
        }
        return sb.toString()
    }

    /**
     * Pure-Kotlin Base64 decoder supporting standard (+/) and URL-safe (-_) alphabets
     * with or without '=' padding, compatible with Android API 24+ and JVM unit tests.
     */
    internal fun decodeBase64Flexible(input: String): ByteArray? {
        val cleanLen = input.indexOf('=').let { if (it >= 0) it else input.length }
        if (cleanLen == 0) return null
        val out = ByteArray((cleanLen * 3) / 4)
        var outIdx = 0
        var buffer = 0
        var bitsLeft = 0

        for (i in 0 until cleanLen) {
            val ch = input[i]
            if (ch == '\n' || ch == '\r' || ch == ' ') continue
            val code = ch.code
            if (code >= 256) return null
            val v = B64_LOOKUP[code]
            if (v < 0) return null
            buffer = (buffer shl 6) or v
            bitsLeft += 6
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                if (outIdx < out.size) {
                    out[outIdx++] = ((buffer shr bitsLeft) and 0xFF).toByte()
                }
            }
        }
        return if (outIdx == out.size) out else out.copyOf(outIdx)
    }
}
