package `is`.live.tv

import `is`.live.tv.data.jio.ChannelCatalogMerger
import `is`.live.tv.data.jio.CustomPlaylistRepository
import `is`.live.tv.data.jio.JioApiClient
import `is`.live.tv.data.jio.JioChannel
import `is`.live.tv.data.jio.PublicIptvRepository
import `is`.live.tv.data.jio.SamsungTvPlusRepository
import `is`.live.tv.data.jio.TclChannelRepository
import `is`.live.tv.data.jio.XiaomiTvPlusRepository
import `is`.live.tv.data.lang.LanguageClassifier
import `is`.live.tv.data.model.Channel
import `is`.live.tv.data.model.PlaylistConfig
import `is`.live.tv.data.model.RawStreamSpec
import `is`.live.tv.data.model.StreamSource
import `is`.live.tv.data.prefs.SettingsStore
import `is`.live.tv.data.repo.CatalogRepository
import `is`.live.tv.data.repo.HttpStreamFetcher
import `is`.live.tv.player.PlaybackCandidate
import `is`.live.tv.player.StreamRecorder
import `is`.live.tv.player.StreamResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.Base64
import kotlin.io.path.createTempDirectory

class StreamRecorderAndCacheTest {

    @Test
    fun resolveUrlResolvesParentRelativeVariantAgainstRedirectedBase() {
        val redirectedBase = "https://cdn.example.net/v1/master/abc/pb-xyz/samsung_athd.m3u8?aws.sessionId=1"
        val rel = "../../../manifest/abc/pb-xyz/def-123/0.m3u8"
        assertEquals(
            "https://cdn.example.net/v1/manifest/abc/pb-xyz/def-123/0.m3u8",
            StreamRecorder.resolveUrl(redirectedBase, rel)
        )
    }

    @Test
    fun pickVariantsFromMasterSelectsHighestBandwidthAndDefaultAudio() {
        val redirectedBase = "https://cdn.example.net/v1/master/abc/pb-xyz/samsung_athd.m3u8"
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="eng",DEFAULT=NO,URI="../../../audio/eng.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="hin",DEFAULT=YES,URI="../../../audio/hin.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,AUDIO="aud"
            ../../../manifest/abc/pb-xyz/low/0.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3200000,RESOLUTION=1920x1080,AUDIO="aud"
            ../../../manifest/abc/pb-xyz/high/0.m3u8
        """.trimIndent()
        val (video, audio) = StreamRecorder.pickVariantsFromMaster(redirectedBase, master)
        assertEquals("https://cdn.example.net/v1/manifest/abc/pb-xyz/high/0.m3u8", video)
        assertEquals("https://cdn.example.net/v1/audio/hin.m3u8", audio)
    }

    @Test
    fun cacheOnlyReturnsEmptyImmediatelyWhenNoCacheExists() {
        val dir = createTempDirectory("cache_only_test").toFile()
        try {
            val pls = listOf(PlaylistConfig("p1", "Test", "https://nonexistent.invalid/list.m3u", true, 0))
            assertTrue(CustomPlaylistRepository.loadAll(dir, pls, forceNetwork = false, cacheOnly = true).isEmpty())
            assertTrue(SamsungTvPlusRepository.loadChannels(dir, "in", forceNetwork = false, cacheOnly = true).isEmpty())
            assertTrue(XiaomiTvPlusRepository.loadChannels(dir, "in", forceNetwork = false, cacheOnly = true).isEmpty())
            assertTrue(TclChannelRepository.loadChannels(dir, "in", forceNetwork = false, cacheOnly = true).isEmpty())
            assertTrue(PublicIptvRepository.loadChannels(dir, "in", forceNetwork = false, cacheOnly = true).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cacheOnlyReadsStaleExistingCustomPlaylistWithoutNetwork() {
        val dir = createTempDirectory("cache_only_stale").toFile()
        try {
            val file = File(dir, "custom_pl_p1.m3u")
            file.writeText(
                """
                #EXTM3U
                #EXTINF:-1 group-title="News",Sample News
                https://example.invalid/live.m3u8
                """.trimIndent()
            )
            file.setLastModified(1_000L) // very stale
            val pls = listOf(PlaylistConfig("p1", "Test", "https://nonexistent.invalid/list.m3u", true, 0))
            val loaded = CustomPlaylistRepository.loadAll(dir, pls, forceNetwork = false, cacheOnly = true)
            assertEquals(1, loaded.size)
            assertEquals("Sample News", loaded.first().name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun tataPlayNumberingPrioritizesOfficialLcnOverJioIdsWithoutCollisions() {
        val jioA = JioChannel(
            id = "173",
            name = "Aaj Tak HD",
            logoUrl = "",
            group = "News",
            channelNumber = 508, // collides with Aaj Tak HD's Tata Play LCN if Tata Play didn't run first
            language = "Hindi"
        )
        val jioOther = JioChannel(
            id = "900",
            name = "Other News",
            logoUrl = "",
            group = "News",
            channelNumber = 508,
            language = "Hindi"
        )
        val fastStar = Channel(
            number = 0,
            name = "Star Plus HD",
            normalizedName = "starplushd",
            category = "Entertainment",
            languages = listOf("Hindi"),
            isHd = true,
            poster = "",
            sources = listOf(StreamSource("", "", "SamsungTV+", listOf(RawStreamSpec("https://example.invalid/s.m3u8", "Star Plus HD", "", "Entertainment", "", "", "", emptyMap())))),
            isCustomPlaylist = true
        )
        val merged = ChannelCatalogMerger.merge(
            cncChannels = emptyList(),
            jioChannels = listOf(jioA, jioOther),
            isJioLoggedIn = true,
            notInPlanIds = emptySet(),
            extraChannels = listOf(fastStar),
            tataPlayNumbers = mapOf("aajtakhd" to 508, "starplushd" to 115)
        )
        val byName = merged.associateBy { it.name }
        assertEquals(508, byName["Aaj Tak HD"]?.number)
        assertEquals(115, byName["Star Plus HD"]?.number)
        assertTrue((byName["Other News"]?.number ?: 0) != 508)
    }

    @Test
    fun tataPlayNumberingAppliesAfterCollapsingDubFamilies() {
        val cnHindi = JioChannel("816", "Cartoon Network Hindi", "", "Kids", 816, "Hindi")
        val cnTamil = JioChannel("817", "Cartoon Network Tamil", "", "Kids", 817, "Tamil")
        val cnTelugu = JioChannel("166", "Cartoon Network Telugu", "", "Kids", 166, "Telugu")
        val merged = ChannelCatalogMerger.merge(
            cncChannels = emptyList(),
            jioChannels = listOf(cnHindi, cnTamil, cnTelugu),
            isJioLoggedIn = true,
            notInPlanIds = emptySet(),
            tataPlayNumbers = mapOf("cartoonnetwork" to 667)
        )
        val cn = merged.firstOrNull { it.name == "Cartoon Network" }
        assertEquals(667, cn?.number)
    }

    @Test
    fun mergedSnapshotRoundTripsAllFieldsAndRejectsMismatchedFingerprint() {
        val dir = createTempDirectory("merged_snapshot_test").toFile()
        try {
            val repo = CatalogRepository(File(dir, "catalog_cache.json"), LanguageClassifier("{}"))
            val snapFile = File(dir, "merged_fast_cache_v1.json")
            val channel = Channel(
                number = 115,
                name = "SET HD",
                normalizedName = "sethd",
                category = "Entertainment",
                languages = listOf("Hindi"),
                isHd = true,
                poster = "https://img.invalid/set.png",
                sources = listOf(
                    StreamSource(
                        addonBase = "https://cncverse.dpdns.org/u/test",
                        rawCncId = "cnc:JioTvPlus::e30",
                        provider = "JioTvPlus",
                        streams = listOf(
                            RawStreamSpec(
                                url = "https://sxcce.dpdns.org/jpf/m/SET_HD.m3u8",
                                title = "SET HD",
                                poster = "",
                                nation = "Entertainment",
                                licenseUrl = "",
                                userAgent = "UA",
                                cookie = "__hdnea__=st=100~exp=9999999999~acl=/*~hmac=deadbeef",
                                headers = mapOf("Origin" to "https://example.invalid")
                            )
                        ),
                        jioChannelId = "414",
                        languageTag = "Hindi",
                        isCatchup = true
                    )
                ),
                jioChannelId = "414",
                businessType = "free",
                isCatchup = true,
                isCustomPlaylist = false
            )

            repo.saveMergedSnapshot(snapFile, "fp-v6-abc", listOf(channel))
            assertNull(repo.loadMergedSnapshot(snapFile, "fp-v6-other"))

            val loaded = repo.loadMergedSnapshot(snapFile, "fp-v6-abc")
            assertNotNull(loaded)
            assertEquals(1, loaded!!.size)
            val rest = loaded.first()
            assertEquals(115, rest.number)
            assertEquals("414", rest.jioChannelId)
            assertEquals("free", rest.businessType)
            assertTrue(rest.isCatchup)
            assertEquals("Hindi", rest.sources.first().languageTag)
            assertTrue(rest.sources.first().isCatchup)
            assertEquals("__hdnea__=st=100~exp=9999999999~acl=/*~hmac=deadbeef", rest.sources.first().streams.first().cookie)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun streamResolverRewritesHdneaTokenAndDetectsMarginExpiry() {
        val oldTok = "st=1000~exp=2000~acl=/*~hmac=oldsig"
        val newTok = "st=3000~exp=9999999999~acl=/*~hmac=newsig"

        assertEquals(oldTok, JioApiClient.extractHdneaToken("__hdnea__=$oldTok; Path=/; HttpOnly"))
        assertTrue(StreamResolver.isTokenExpiringSoon("https://cdn.jio.com/a.ts?__hdnea__=$oldTok", marginSec = 90L, nowSec = 1950L))
        assertFalse(StreamResolver.isTokenExpiringSoon("https://cdn.jio.com/a.ts?__hdnea__=$newTok", marginSec = 90L, nowSec = 1950L))

        val cand = PlaybackCandidate.DirectHls(
            url = "https://sxcce.dpdns.org/jpf/m/SET_HD.m3u8",
            userAgent = "UA",
            cookie = "__hdnea__=$oldTok",
            headers = emptyMap(),
            sourceIndex = 0,
            provider = "JioTvPlus"
        )
        val healed = StreamResolver.applyHdneaTokenToCandidate(cand, newTok)
        assertEquals("https://sxcce.dpdns.org/jpf/m/SET_HD.m3u8", healed.url)
        assertEquals("__hdnea__=$newTok", healed.cookie)

        val jioCand = PlaybackCandidate.DirectDashClearKey(
            url = "https://jiotvmblive.cdn.jio.com/bpk-tv/Set_HD.mpd?__hdnea__=$oldTok&foo=bar",
            licenseUrl = "",
            userAgent = "UA",
            cookie = "__hdnea__=$oldTok",
            headers = emptyMap(),
            sourceIndex = 0,
            provider = "JioTvPlus"
        )
        val healedJio = StreamResolver.applyHdneaTokenToCandidate(jioCand, newTok)
        assertEquals("https://jiotvmblive.cdn.jio.com/bpk-tv/Set_HD.mpd?__hdnea__=$newTok&foo=bar", healedJio.url)
        assertEquals("__hdnea__=$newTok", healedJio.cookie)
    }

    @Test
    fun catalogRepositoryFetchFreshCncChannelUpdatesTokenAndStreams() {
        val base = "https://cnc-mock.invalid/u/test"
        val freshExp = (System.currentTimeMillis() / 1000L) + 7200L
        val freshTok = "st=100~exp=$freshExp~acl=/*~hmac=fresh123"
        val innerJson = """
            [
              {
                "url": "https://sxcce.dpdns.org/jpf/m/SET_HD.m3u8",
                "title": "SET HD",
                "userAgent": "UA",
                "cookie": "__hdnea__=$freshTok"
              }
            ]
        """.trimIndent()
        val rawCncId = "cnc:" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString("JioTvPlus::$innerJson".toByteArray(Charsets.UTF_8))

        val manifestJson = """{"catalogs":[{"type":"tv","id":"cnc_JioTvPlus_tv"}]}"""
        val catalogJson = """{"metas":[{"id":"$rawCncId","name":"SET HD"}]}"""

        val fetcher = object : HttpStreamFetcher {
            override fun openStream(url: String): InputStream {
                val payload = when (url) {
                    "$base/manifest.json" -> manifestJson
                    "$base/catalog/tv/cnc_JioTvPlus_tv.json" -> catalogJson
                    else -> throw IllegalArgumentException("Unexpected URL: $url")
                }
                return ByteArrayInputStream(payload.toByteArray(Charsets.UTF_8))
            }
        }

        try {
            CatalogRepository.clearLatestCncTokens()
            val fresh = CatalogRepository.fetchFreshCncChannel(
                addonBase = base,
                targetName = "SET HD",
                targetNormalizedName = "sethd",
                preferredProvider = "JioTvPlus",
                fetcher = fetcher
            )
            assertNotNull(fresh)
            assertEquals(freshTok, fresh!!.wildcardToken)
            assertEquals(freshTok, CatalogRepository.getLatestCncToken(base))
            assertEquals(1, fresh.specs.size)
            assertEquals("https://sxcce.dpdns.org/jpf/m/SET_HD.m3u8", fresh.specs.first().url)
        } finally {
            CatalogRepository.clearLatestCncTokens()
        }
    }

    @Test
    fun xiaomiAndTclExperimentalLabelsArePresentInSourceOrder() {
        assertTrue(SettingsStore.SOURCE_ORDER_LABELS["XiaomiTV+"]?.contains("Experimental") == true)
        assertTrue(SettingsStore.SOURCE_ORDER_LABELS["TCLPlus"]?.contains("Experimental") == true)
    }

    @Test
    fun xiaomiDiskEpgCachePersistsAndClearsCleanly() {
        val dir = createTempDirectory("xiaomi_epg_disk").toFile()
        try {
            XiaomiTvPlusRepository.clearEpgCache(dir)
            val nowMs = System.currentTimeMillis()
            val cacheFile = File(dir, "xiaomi_epg_cache.json")
            cacheFile.writeText(
                """{"savedAt":$nowMs,"channels":{"65855":[{"t":"Morning News","d":"Live","s":${nowMs - 60_000},"e":${nowMs + 600_000}}]}}"""
            )
            XiaomiTvPlusRepository.preloadDiskEpg(dir)
            val programs = XiaomiTvPlusRepository.getCachedEpg("xia:65855")
            assertEquals(1, programs.size)
            assertEquals("Morning News", programs.first().title)

            XiaomiTvPlusRepository.clearEpgCache(dir)
            assertTrue(XiaomiTvPlusRepository.getCachedEpg("xia:65855").isEmpty())
            assertFalse(cacheFile.exists())
        } finally {
            XiaomiTvPlusRepository.clearEpgCache(dir)
            dir.deleteRecursively()
        }
    }
}
