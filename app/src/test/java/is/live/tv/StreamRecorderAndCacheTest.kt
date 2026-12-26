package `is`.live.tv

import `is`.live.tv.data.jio.ChannelCatalogMerger
import `is`.live.tv.data.jio.CustomPlaylistRepository
import `is`.live.tv.data.jio.JioChannel
import `is`.live.tv.data.jio.PublicIptvRepository
import `is`.live.tv.data.jio.SamsungTvPlusRepository
import `is`.live.tv.data.jio.TclChannelRepository
import `is`.live.tv.data.jio.XiaomiTvPlusRepository
import `is`.live.tv.data.model.Channel
import `is`.live.tv.data.model.PlaylistConfig
import `is`.live.tv.data.model.RawStreamSpec
import `is`.live.tv.data.model.StreamSource
import `is`.live.tv.player.StreamRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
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
}
