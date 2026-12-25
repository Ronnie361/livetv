package `is`.live.tv.data.jio

import `is`.live.tv.data.lang.LanguageClassifier
import `is`.live.tv.data.model.Channel

/**
 * Collapses multi-language dub families across merged JioTV/CNCVerse/ZeeRepo channels
 * (e.g. "Sonic Hindi", "Sonic Tamil", "Sonic Telugu" -> "Sonic";
 *  "Star Sports 1 Hindi", "Star Sports 1 Tamil" -> "Star Sports 1")
 * while keeping distinct regional channels in Entertainment/Movies/News/Music/Devotional separate.
 */
object ChannelLanguage {

    private val QUALITY_MARKERS = setOf("HD", "SD", "FHD", "UHD", "4K", "HD+")
    private val COLLAPSE_CATEGORIES = setOf("sports", "infotainment", "kids", "lifestyle")

    private val LANG_TOKENS = mapOf(
        "hindi" to "Hindi",
        "english" to "English", "eng" to "English",
        "tamil" to "Tamil",
        "telugu" to "Telugu",
        "kannada" to "Kannada",
        "malayalam" to "Malayalam",
        "bengali" to "Bengali", "bangla" to "Bengali",
        "marathi" to "Marathi",
        "gujarati" to "Gujarati",
        "punjabi" to "Punjabi",
        "odia" to "Odia", "oriya" to "Odia",
        "assamese" to "Assamese",
        "bhojpuri" to "Bhojpuri",
        "urdu" to "Urdu",
        "nepali" to "Nepali"
    )

    data class LangInfo(val base: String, val language: String?)

    fun detect(name: String): LangInfo {
        val parts = name.trim().split(Regex("\\s+")).toMutableList()
        if (parts.size < 2) return LangInfo(name.trim(), null)

        var quality: String? = null
        if (parts.last().uppercase() in QUALITY_MARKERS) {
            quality = parts.removeAt(parts.lastIndex)
        }
        if (parts.size < 2) return LangInfo(name.trim(), null)

        val lang = LANG_TOKENS[parts.last().lowercase()]
        if (lang != null) {
            parts.removeAt(parts.lastIndex)
            val base = (parts + listOfNotNull(quality)).joinToString(" ")
            return LangInfo(base, lang)
        }
        return LangInfo(name.trim(), null)
    }

    fun collapse(channels: List<Channel>): List<Channel> {
        val buckets = channels.groupBy { ch ->
            if (ch.isCustomPlaylist) "custom:${ch.number}"
            else "${detect(ch.name).base.lowercase()}|${ch.category.lowercase()}"
        }

        val out = ArrayList<Channel>(channels.size)
        for ((_, members) in buckets) {
            if (members.size < 2 || members.first().isCustomPlaylist) {
                out.addAll(members)
                continue
            }
            val category = members.first().category.lowercase()
            val tagged = members.map { it to detect(it.name) }
            val langCount = tagged.count { it.second.language != null }
            if (category !in COLLAPSE_CATEGORIES || langCount < 2) {
                out.addAll(members)
                continue
            }

            // Representative = un-suffixed feed, else Hindi, else English, else lowest channel number
            val repPair = tagged.firstOrNull { it.second.language == null }
                ?: tagged.firstOrNull { it.second.language.equals("Hindi", ignoreCase = true) }
                ?: tagged.firstOrNull { it.second.language.equals("English", ignoreCase = true) }
                ?: tagged.minBy { it.first.number }
            val rep = repPair.first
            val baseName = repPair.second.base

            val combinedSources = tagged.flatMap { (ch, info) ->
                val tag = info.language ?: ch.languages.firstOrNull().orEmpty()
                ch.sources.map { src ->
                    if (src.languageTag.isBlank() && tag.isNotBlank()) src.copy(languageTag = tag) else src
                }
            }.distinctBy { "${it.provider}:${it.rawCncId}:${it.jioChannelId}:${it.languageTag}" }

            val combinedLanguages = tagged.flatMap { (ch, info) ->
                buildList {
                    info.language?.let(::add)
                    addAll(ch.languages)
                }
            }.distinct().ifEmpty { listOf("Others") }

            val anyCatchup = members.any { it.isCatchup }
            val mergedBusiness = if (members.any { it.businessType != "premium" }) {
                members.firstOrNull { it.businessType != "premium" && it.businessType.isNotBlank() }?.businessType.orEmpty()
            } else {
                rep.businessType
            }

            out.add(
                rep.copy(
                    name = baseName,
                    normalizedName = LanguageClassifier.normalizeKey(baseName),
                    languages = combinedLanguages,
                    sources = combinedSources,
                    isCatchup = anyCatchup,
                    businessType = mergedBusiness,
                    poster = rep.poster.ifBlank { members.firstOrNull { it.poster.isNotBlank() }?.poster.orEmpty() }
                )
            )
        }
        return out.sortedWith(compareBy<Channel> { it.number }.thenBy { it.name })
    }
}
