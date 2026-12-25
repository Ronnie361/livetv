package `is`.live.tv.data.lang

import `is`.live.tv.data.repo.CatalogRepository

/**
 * Local rule-based classifier for channel categories and languages across all providers
 * (JioTV, CNCVerse, Samsung TV+, Xiaomi TV+, TCL Channel, and custom playlists).
 * Refines generic or missing metadata (e.g., placing Animax/Naruto in Kids with Japanese audio,
 * business channels in Business, Korean channels with Korean tag, crime/doc channels in Infotainment).
 */
object ChannelClassifier {

    private val GEO_SUFFIX_REGEX = Regex("\\s+(?:india\\s+)?geo\\b", RegexOption.IGNORE_CASE)
    private val PAREN_REGION_REGEX = Regex("\\s*\\([A-Z0-9]{2,6}\\)\\s*$", RegexOption.IGNORE_CASE)
    private val BRACKET_TAG_REGEX = Regex("\\s*\\[[^\\]]+\\]")
    private val RES_TAG_REGEX = Regex("\\s*\\((?:4k|uhd|fhd|hd|sd|\\d{3,4}p)\\)", RegexOption.IGNORE_CASE)

    private val CATEGORY_OVERRIDE_RULES: List<Pair<Regex, String>> = listOf(
        // Kids / Animation (checked early so e.g. Animax/Naruto move out of Entertainment)
        Regex("\\b(animax|naruto|anime|cartoon|nick\\b|nickelodeon|pogo|disney|hungama|sonic\\b|chutti|chintu|kochu|kushi|baby shark|hooray|powerkids|kiddo|epic kids|green gold|jungle book|mr\\.?\\s*bean animated|cbbc|ducktv|sony yay)\\b") to "Kids",
        // Business news before general news
        Regex("\\b(cnbc|zee business|et now|ndtv profit|bloomberg|yahoo finance|market|r business|business)\\b") to "Business",
        // News & talk/current affairs
        Regex("\\b(news|aaj\\s*tak|abp\\b|india tv|zee 24|tv9|ndtv|wion|cnn|bbc\\s*(?:news|world)|republic|times now|mirror now|al\\s*jazeera|euronews|france\\s*24|lallantop|aap ki adalat|samachar|khabar|seithigal|thanthi|puthiya|malai murasu|asianet suvarna|suvarna news|kalinga|kanak|otv\\b|prameya|sakshi|ntv\\b|v6\\b|sansad tv|dd news|dd india|firstpost|rt india|dw\\b)\\b") to "News",
        // Comedy
        Regex("\\b(kings of comedy|comedy nation|comedy king|comedy central|adithya tv|just for laughs|comedy)\\b") to "Comedy",
        // Devotional
        Regex("\\b(bhakti|bhakthi|dharma|aastha|sanskar|satsang|divya|isha|iskcon|svbc|gurbani|simran|shalom|angel tv|god tv|peace of mind|ishwar|sadhna gold|sadhna tv|vedic|darshan|sanatan|hare krsna)\\b") to "Devotional",
        // Sports
        Regex("\\b(sports?|cricket|fifa|nfl|nba|mlb|nhl|golf|tennis|pickleball|billiards?|motorsports?|racing|mma|fight tv|wwe|boxing|red bull|eurosport|ace tv|poker)\\b") to "Sports",
        // Music
        Regex("\\b(music|musix|mtv\\b|9xm|9x\\s*(?:jalwa|jhakaas|tashan)|b4u music|sangeet|k-?pop|k-?music|smtown|trace urban|qwest|concerto|stingray|vevo|balle balle|etv beats|bollyraga|zing\\b|zoom\\b|e24\\b|that's\\s*(?:70s|80s|90s|rock))\\b") to "Music",
        // Infotainment / Crime / Wildlife / Docs
        Regex("\\b(history tv|nat geo|national geographic|discovery|animal planet|docubay|xplore|naturetime|weatherspy|inwild|inwonder|wild flix|wild stuff|go wild|brave wilderness|jack hanna|xxtreme|automotions|wheel world|sansani|crime tak|house of crime|epic crimes?|forensics?|cops\\b|wedotv (?:get factual|big stories)|nasa|science|epic tv|docu|investigation)\\b") to "Infotainment",
        // Lifestyle / Food / Travel
        Regex("\\b(travelxp|food\\s*(?:food|xp|ie)|cook|bake|taste|gusto|tlc\\b|ndtv good\\s*times|goodtimes|fashion|ftv|luxe|yoga|astro tak|gardening|homes under|bon voyage|heritage\\+|infast|life\\+style|time2rlx|k-food|k-travel|inside outside)\\b") to "Lifestyle",
        // Movies
        Regex("\\b(movies?|cinema|cine\\b|films?|bollyflix|bollygold|bollywood|south station|south flix|dishoom|hollywood desi|movie club|action tv|pitaara|thalaivar|tamil gold|epic bhojpuri|b4u kadak|max\\b|pix\\b|mnx|mn\\+|romedy|pictures|talkies|cinemalu|thirai)\\b") to "Movies"
    )

    private val LANGUAGE_HINT_RULES: List<Pair<Regex, List<String>>> = listOf(
        Regex("\\b(animax|naruto|nhk world|nhk\\b|japanese|j-?pop)\\b") to listOf("Japanese", "English"),
        Regex("\\b(korean tv|cj enm|smtown|k-?pop|k-?music|k-?reality|k-?food|arirang|kbs\\b|rakuten viki|yg tv)\\b") to listOf("Korean", "English"),
        Regex("\\b(tv5\\s*monde|france\\s*24)\\b") to listOf("French", "English"),
        Regex("\\b(tamil|tamizh|thirai|seithigal|thanthi|puthiya|malai murasu|thalaivar|kalaignar|jaya|polimer|vijay\\b|adithya|sun tv|sun music|ktv\\b|chutti)\\b") to listOf("Tamil"),
        Regex("\\b(telugu|cinemalu|maa\\b|etv\\b|gemini|sakshi|ntv\\b|abn\\b|v6\\b|t news|t sat|kushi)\\b") to listOf("Telugu"),
        Regex("\\b(kannada|suvarna|udaya|chandana|siri\\b|chintu|public tv|power tv|vistara)\\b") to listOf("Kannada"),
        Regex("\\b(malayalam|keralam|asianet|mazhavil|manorama|kairali|mathrubhumi|surya|amrita|kaumudy|kochu|safari tv|reporter tv|janam)\\b") to listOf("Malayalam"),
        Regex("\\b(marathi|pravah|majha|taas|saam|lokshahi|pudhari|talkies|jhakaas|gomantak)\\b") to listOf("Marathi"),
        Regex("\\b(bengali|bangla|jalsha|ananda|ghanta|aath|kolkata|rupashi|sangeet bangla)\\b") to listOf("Bengali"),
        Regex("\\b(gujarati|gujarat|asmita|girnar|kalak|sandesh|mantavya|vande gujarat|bajar)\\b") to listOf("Gujarati"),
        Regex("\\b(punjabi|panjab|punjab|sanjha|ptc\\b|tashan|pitaara|balle balle|gtc news|gurbani)\\b") to listOf("Punjabi"),
        Regex("\\b(odia|oriya|kalinga|kanak|tarang|sarthak|otv\\b|prameya|alankar|sidharth)\\b") to listOf("Odia"),
        Regex("\\b(bhojpuri|biskope|mahua|anjan|oscar movies)\\b") to listOf("Bhojpuri"),
        Regex("\\b(assamese|assam|asom|prag|pratidin|jonack|rang\\b|ramdhenu|dy\\s*365|nd\\s*24)\\b") to listOf("Assamese"),
        Regex("\\b(urdu|kashir|munsif|salaam|tehzeeb)\\b") to listOf("Urdu"),
        Regex("\\b(nepali|nepal)\\b") to listOf("Nepali"),
        Regex("\\b(haryanvi)\\b") to listOf("Haryanvi"),
        Regex("\\b(aaj\\s*tak|abp news|zee news|zee business|zee cinema|zee tv|zee bharat|zee bollywood|zee classic|zee action|zee cine classic|zee horror|zee comedy|zee dil se|india tv|india daily|tv9 bharatvarsh|news18 india|news 18 up|news 18 madhya|news 18 uttarakhand|news 18 rajasthan|news 18 bihar|news state|times now navbharat|ndtv india|republic bharat|news nation|good news today|news24|cnbc awaaz|et now swadesh|lallantop|sansani|crime tak|bollyflix|bollygold|b4u|9xm|9x jalwa|music india|epic bharat|epic tv|dishoom|hollywood desi|bhakti|dharma|divya|aastha|sanskar|satsang|shemaroo|sony pal|sony sab|sony max|sony wah|colors rishtey|star plus|star bharat|star utsav|star gold|and\\s*tv|&tv|&pictures|hindi)\\b") to listOf("Hindi")
    )

    fun cleanSourceTitle(raw: String): String =
        raw.replace(BRACKET_TAG_REGEX, "")
            .replace(RES_TAG_REGEX, "")
            .replace(GEO_SUFFIX_REGEX, "")
            .replace(PAREN_REGION_REGEX, "")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun refineCategory(name: String, rawCategory: String): String {
        val normalized = CatalogRepository.normalizeCategory(rawCategory)
        val n = name.lowercase().replace("&", " and ")
        // Always allow specific override rules to fix generic buckets (Entertainment / Others / Playlist)
        // or promote Business / Kids / Comedy / Devotional / Infotainment accurately.
        val isGeneric = normalized.equals("Entertainment", true) ||
            normalized.equals("Others", true) ||
            normalized.equals("Playlist", true) ||
            normalized.isBlank()
        for ((regex, cat) in CATEGORY_OVERRIDE_RULES) {
            if (regex.containsMatchIn(n)) {
                if (isGeneric) return cat
                // Promote clear cross-category misplacements even when source supplied a non-generic group
                if (cat == "Business" && normalized == "News") return cat
                if (cat == "Kids" && (normalized == "Entertainment" || normalized == "Movies")) return cat
                if (cat == "Comedy" && normalized == "Entertainment") return cat
                if (cat == "Infotainment" && normalized == "Entertainment") return cat
                return normalized
            }
        }
        return if (normalized.isBlank() || normalized.equals("Playlist", true)) "Entertainment" else normalized
    }

    fun refineLanguages(name: String, rawCategory: String, existingLanguages: List<String>): List<String> {
        val n = name.lowercase()
        val combined = "$n ${rawCategory.lowercase()}"
        val cleanedExisting = existingLanguages.filter { it.isNotBlank() && !it.equals("Others", true) }

        // Specific multi-language / foreign tags take priority when source defaulted to English/Others
        for ((regex, langs) in LANGUAGE_HINT_RULES) {
            if (regex.containsMatchIn(combined)) {
                val isDefaultOnly = cleanedExisting.isEmpty() ||
                    (cleanedExisting.size == 1 && (cleanedExisting[0].equals("English", true) || cleanedExisting[0].equals("IN", true)))
                if (isDefaultOnly || langs.first() in listOf("Japanese", "Korean", "French")) {
                    return (langs + cleanedExisting.filterNot { it.equals("IN", true) }).distinct()
                }
            }
        }
        if (cleanedExisting.isNotEmpty() && !(cleanedExisting.size == 1 && cleanedExisting[0].equals("IN", true))) {
            return cleanedExisting
        }
        val catLow = rawCategory.lowercase()
        return when {
            catLow.contains("hindi") -> listOf("Hindi")
            catLow.contains("tamil") -> listOf("Tamil")
            catLow.contains("telugu") -> listOf("Telugu")
            catLow.contains("malayalam") -> listOf("Malayalam")
            catLow.contains("kannada") -> listOf("Kannada")
            catLow.contains("bengali") || catLow.contains("bangla") -> listOf("Bengali")
            catLow.contains("marathi") -> listOf("Marathi")
            catLow.contains("gujarati") -> listOf("Gujarati")
            catLow.contains("punjabi") -> listOf("Punjabi")
            catLow.contains("odia") -> listOf("Odia")
            catLow.contains("bhojpuri") -> listOf("Bhojpuri")
            catLow.contains("english") -> listOf("English")
            else -> listOf("English")
        }
    }
}
