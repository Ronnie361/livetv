package `is`.live.tv.data.jio

import `is`.live.tv.data.lang.LanguageClassifier
import `is`.live.tv.data.model.Channel
import `is`.live.tv.data.model.PlaylistConfig
import `is`.live.tv.data.model.RawStreamSpec
import `is`.live.tv.data.model.StreamSource
import `is`.live.tv.data.repo.CatalogRepository
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object CustomPlaylistRepository {
    const val PROVIDER_CUSTOM = "OwnPlaylist"
    const val FIRST_NUMBER = 50_000
    const val BLOCK_SIZE = 5_000
    const val MAX_PLAYLISTS = 10
    private const val MAX_CHANNELS_PER_PLAYLIST = 2_500
    private const val CACHE_TTL_MS = 12L * 60L * 60L * 1000L

    fun loadAll(
        cacheDir: File,
        playlists: List<PlaylistConfig>,
        forceNetwork: Boolean = false,
        cacheOnly: Boolean = false
    ): List<Channel> {
        val enabled = playlists.filter { it.enabled && it.url.isNotBlank() }
        if (enabled.isEmpty()) return emptyList()

        // Cleanup removed playlist cache files
        val keep = playlists.map { "custom_pl_${it.id}.m3u" }.toHashSet()
        cacheDir.listFiles { f -> f.name.startsWith("custom_pl_") && f.name !in keep }?.forEach { it.delete() }

        val out = ArrayList<Channel>()
        for (pl in enabled) {
            out.addAll(loadOne(cacheDir, pl, forceNetwork, cacheOnly))
        }
        return out
    }

    private fun loadOne(
        cacheDir: File,
        pl: PlaylistConfig,
        forceNetwork: Boolean,
        cacheOnly: Boolean
    ): List<Channel> {
        val cacheFile = File(cacheDir, "custom_pl_${pl.id}.m3u")
        val stale = !cacheFile.exists() || (System.currentTimeMillis() - cacheFile.lastModified()) > CACHE_TTL_MS
        val text = if (!cacheOnly && (forceNetwork || stale)) {
            downloadM3u(pl.url.trim())?.also {
                ZeeRepository.writeFileAtomically(cacheFile, it)
            } ?: cacheFile.takeIf { it.exists() }?.readText(Charsets.UTF_8).orEmpty()
        } else {
            cacheFile.takeIf { it.exists() }?.readText(Charsets.UTF_8).orEmpty()
        }
        if (text.isBlank()) return emptyList()

        val entries = ZeeRepository.parseM3u(text, raw = true).take(MAX_CHANNELS_PER_PLAYLIST)
        val baseNum = FIRST_NUMBER + (pl.block.coerceIn(0, MAX_PLAYLISTS - 1) * BLOCK_SIZE)
        return entries.mapIndexed { idx, zc ->
            val num = baseNum + idx + 1
            val jwk = if (zc.licenseKey.isNotEmpty()) {
                when {
                    zc.licenseKey.trim().startsWith("http", true) -> zc.licenseKey.substringBefore('|').trim()
                    zc.licenseKey.trim().startsWith("{") && "\"keys\"" in zc.licenseKey -> "jwk:${zc.licenseKey.trim()}"
                    else -> ZeeRepository.clearKeyToJwkJson(zc.licenseKey).let { if (it.isNotEmpty()) "jwk:$it" else "" }
                }
            } else ""
            val headers = LinkedHashMap<String, String>()
            if (zc.referer.isNotEmpty()) headers["Referer"] = zc.referer
            if (zc.origin.isNotEmpty()) headers["Origin"] = zc.origin
            val lang = zc.language.ifBlank { "Others" }
            val cat = CatalogRepository.normalizeCategory(zc.group.ifBlank { pl.name })
            val name = zc.name.ifBlank { "${pl.name} ${idx + 1}" }
            Channel(
                number = num,
                name = name,
                normalizedName = LanguageClassifier.normalizeKey("${pl.id}:$name:$idx"),
                category = cat,
                languages = listOf(lang),
                isHd = CatalogRepository.isHdName(name),
                poster = zc.logoUrl,
                sources = listOf(
                    StreamSource(
                        addonBase = "",
                        rawCncId = "",
                        provider = pl.name.ifBlank { PROVIDER_CUSTOM },
                        streams = listOf(
                            RawStreamSpec(
                                url = zc.streamUrl,
                                title = name,
                                poster = zc.logoUrl,
                                nation = cat,
                                licenseUrl = jwk,
                                userAgent = zc.userAgent,
                                cookie = zc.cookie,
                                headers = headers
                            )
                        )
                    )
                ),
                isCustomPlaylist = true
            )
        }
    }

    private fun downloadM3u(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 20_000
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (body.contains("#EXTM3U") || body.contains("#EXTINF")) body else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
