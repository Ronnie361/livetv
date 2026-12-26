package `is`.live.tv.data.jio

import `is`.live.tv.data.model.Channel
import `is`.live.tv.data.model.RawStreamSpec
import `is`.live.tv.data.model.StreamSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class TclAndXiaomiRepositoryTest {

    @Test
    fun tcl_base64NoWrap_matches_rfc4648_vectors() {
        val cases = listOf(
            "" to "",
            "f" to "Zg==",
            "fo" to "Zm8=",
            "foo" to "Zm9v",
            "foob" to "Zm9vYg==",
            "fooba" to "Zm9vYmE=",
            "foobar" to "Zm9vYmFy"
        )
        for ((input, expected) in cases) {
            assertEquals(expected, TclChannelRepository.base64NoWrap(input.toByteArray(Charsets.UTF_8)))
        }
        val binary = ByteArray(48) { (it * 7 + 3).toByte() }
        assertEquals(
            Base64.getEncoder().encodeToString(binary),
            TclChannelRepository.base64NoWrap(binary)
        )
    }

    @Test
    fun tcl_signHeaders_produces_exact_tcl1_hmac_sha256_authorization() {
        val path = "/api/v4/waterfall/tabs"
        val body = """{"dnum":"","zone":"IN"}""".toByteArray(Charsets.UTF_8)
        val ts = "1700000000"
        val nonce = "0123456789abcdef"
        val host = TclChannelRepository.BASE_HOST
        val ct = "application/json;charset=utf-8"

        val headers = TclChannelRepository.signHeaders(
            path = path,
            bodyBytes = body,
            timestampSec = ts,
            nonce = nonce,
            host = host
        )

        val b64 = Base64.getEncoder()
        val bodyHash = b64.encodeToString(MessageDigest.getInstance("SHA-256").digest(body))
        val canonHeaders = "content-type:$ct;host:$host;xtcl-nonce:$nonce;"
        val canonReq = "POST\n$path\n\n$canonHeaders\n$bodyHash"
        val reqHash = b64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(canonReq.toByteArray(Charsets.UTF_8))
        )
        val sts = "TCL1-HMAC-SHA256\n$ts\n$reqHash"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec("J#mCTzAQEPcG6cpl#qxX@hh0MrxxICyH".toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val expectedSig = b64.encodeToString(mac.doFinal(sts.toByteArray(Charsets.UTF_8)))

        assertEquals(TclChannelRepository.APP_PACKAGE, headers["XTCL-App"])
        assertEquals(ts, headers["XTCL-Timestamp"])
        assertEquals(nonce, headers["XTCL-nonce"])
        assertEquals(ct, headers["Content-Type"])
        assertEquals(host, headers["Host"])
        assertEquals("okhttp/4.9.3", headers["User-Agent"])
        assertEquals(
            "TCL1-HMAC-SHA256 Credential=${TclChannelRepository.APP_ID},SignedHeaders=content-type;host;xtcl-nonce,Signature=$expectedSig",
            headers["XTCL-Authorization"]
        )
    }

    @Test
    fun tcl_parseTabs_and_columns_extract_live_channels_and_replace_macros() {
        val tabsJson = """
            {
              "code": 100000,
              "msg": "success",
              "data": {
                "waterFallTabs": [
                  {"tabId": 35037, "tabName": "Home", "isWeb": false},
                  {"tabId": 99999, "tabName": "WebTab", "isWeb": true}
                ]
              }
            }
        """.trimIndent()
        val tabs = TclChannelRepository.parseTabsResponse(tabsJson)
        assertEquals(2, tabs.size)
        assertFalse(tabs[0].isWeb)
        assertTrue(tabs[1].isWeb)

        val colsJson = """
            {
              "code": 100000,
              "data": {
                "columns": [
                  {
                    "columnId": 706,
                    "title": "Live Streaming Now",
                    "blocks": [
                      {
                        "resources": [
                          {
                            "videoId": "vid1",
                            "title": ["News World", "24/7 global news"],
                            "genres": "News",
                            "languageTag": {"index": 4, "value": "English"},
                            "classificationTag": {"value": "UA 7+"},
                            "onFocusPoster": "https://img.example/nw.webp",
                            "livePlayAction": "https://cdn.example/live.m3u8?app_bundle={{APP_BUNDLE}}&did={{DID}}&dnt={{DNT}}&us_privacy={{US_PRIVACY}}&cb={{CACHEBUSTER}}&os={{OPERATING_SYSTEM}}&w={{playerWidth}}&h={{playerHeight}}"
                          },
                          {
                            "videoId": "vid1",
                            "title": ["News World Duplicate"],
                            "livePlayAction": "https://cdn.example/dup.m3u8"
                          },
                          {
                            "videoId": "vid2",
                            "title": ["", ""],
                            "resTitle": "",
                            "genres": "Sports",
                            "outFocusPoster": "https://img.example/sp.jpg",
                            "livePlayAction": "https://cdn.example/sp.m3u8?channel_name=SportsCast+Africa&app_name={{appName}}&app_pkg={{appPackage}}&ip={{ipAddr}}"
                          }
                        ]
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()
        val (colCount, channels) = TclChannelRepository.parseColumnsResponse(colsJson, zone = "IN", nowMs = 1700000000000L)
        assertEquals(1, colCount)
        assertEquals(2, channels.size)

        val nw = channels[0]
        assertEquals("News World", nw.name)
        assertEquals("News", nw.category)
        assertEquals("tcl:vid1", nw.jioChannelId)
        assertEquals("https://img.example/nw.webp", nw.poster)
        assertTrue(nw.isCustomPlaylist)
        val nwUrl = nw.sources[0].streams[0].url
        assertFalse(FastUrlMacroReplacer.hasUnresolvedMacros(nwUrl))
        assertTrue(nwUrl.contains("app_bundle=com.tcl.waterfall.overseas"))
        assertTrue(nwUrl.contains("dnt=1"))
        assertTrue(nwUrl.contains("did=00000000-0000-0000-0000-000000000000"))
        assertTrue(nwUrl.contains("us_privacy=1YNN"))
        assertTrue(nwUrl.contains("os=android"))
        assertTrue(nwUrl.contains("w=1920&h=1080"))

        val sp = channels[1]
        assertEquals("SportsCast Africa", sp.name)
        assertEquals("Sports", sp.category)
        assertFalse(FastUrlMacroReplacer.hasUnresolvedMacros(sp.sources[0].streams[0].url))

        // Unrecognized TCL column titles without genres must fall back to Entertainment, not leak as new sections
        val weirdColJson = """
            {
              "code": 100000,
              "data": {
                "columns": [
                  {
                    "title": "TV5 MONDE",
                    "blocks": [{"resources": [{"videoId": "v3", "title": ["Monde Live"], "genres": "", "livePlayAction": "https://cdn.example/m.m3u8"}]}]
                  },
                  {
                    "title": "Thriller on Live",
                    "blocks": [{"resources": [{"videoId": "v4", "title": ["Edge Live"], "genres": "", "livePlayAction": "https://cdn.example/e.m3u8"}]}]
                  }
                ]
              }
            }
        """.trimIndent()
        val (_, weirdChannels) = TclChannelRepository.parseColumnsResponse(weirdColJson, zone = "IN")
        assertEquals("Entertainment", weirdChannels[0].category)
        assertEquals("Movies", weirdChannels[1].category)

        assertTrue(TclChannelRepository.parseTabsResponse("""{"code":999999,"msg":"err"}""").isEmpty())
    }

    @Test
    fun xiaomi_opaque_signature_matches_hmac_sha1_lower_hex() {
        val pq = "/mitv/guide?region=in&app=4&codever=43"
        val expectedMsg = "$pq&token=0f9dfa001cba164d7bda671649c50abf"
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec("581582928c881b42eedce96331bff5d3".toByteArray(Charsets.UTF_8), "HmacSHA1"))
        val expectedHex = mac.doFinal(expectedMsg.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        assertEquals(expectedHex, XiaomiTvPlusRepository.computeOpaqueSignature(pq))
        val signed = XiaomiTvPlusRepository.buildSignedUrl(
            "/mitv/guide",
            listOf("region" to "in", "app" to "4", "codever" to "43")
        )
        assertEquals("https://mitvplus.global.mi.com$pq&opaque=$expectedHex", signed)
    }

    @Test
    fun xiaomi_parseGuide_epg_and_pluto_token_work() {
        val guideJson = """
            {
              "status": 0,
              "data": {
                "blocks": [
                  {
                    "title": "Popular",
                    "channels": [
                      {
                        "id": 66149,
                        "title": "Aajtak",
                        "source": 950003,
                        "genres": ["News"],
                        "playurl": "https://amagi.example/pl.m3u8?app_bundle={app_bundle}&did={device_id}&is_lat={is_lat}&dnt={is_lat}&cb={{CACHEBUSTER}}",
                        "images": {
                          "icon": {"link": "https://img.example/aaj-icon.webp"},
                          "poster": {"link": "https://img.example/aaj-poster.webp"}
                        }
                      },
                      {
                        "id": 66149,
                        "title": "Aajtak Dup",
                        "playurl": "https://amagi.example/dup.m3u8"
                      },
                      {
                        "id": 77001,
                        "title": "Pluto Demo",
                        "source": 950010,
                        "genres": [],
                        "playurl": "https://service-stitcher.clusters.pluto.tv/v1/stitch/embed/hls/channel/123/master.m3u8?did=%7BDEVICE_ID%7D&dnt=%7BDNT%7D&dt=%5BDEVICE_TYPE%5D&j=[DEVICE_TYPE]&app_bundle=REPLACE_ME&gdpr_consent=REPLACEME",
                        "images": {
                          "poster": {"link": "https://img.example/pluto.webp"}
                        }
                      }
                    ]
                  }
                ]
              }
            }
        """.trimIndent()
        val channels = XiaomiTvPlusRepository.parseGuideResponse(guideJson, region = "in", nowMs = 1700000000000L)
        assertEquals(2, channels.size)

        val aaj = channels[0]
        assertEquals("xia:66149", aaj.jioChannelId)
        assertEquals("https://img.example/aaj-icon.webp", aaj.poster)
        assertTrue(aaj.isCustomPlaylist)
        val aajUrl = aaj.sources[0].streams[0].url
        assertFalse(FastUrlMacroReplacer.hasUnresolvedMacros(aajUrl))
        assertTrue(aajUrl.contains("app_bundle=com.mitv.tvhome.mitvplus"))
        assertTrue(aajUrl.contains("is_lat=1"))

        val pluto = channels[1]
        val plutoSpec = pluto.sources[0].streams[0]
        assertTrue(XiaomiTvPlusRepository.isPlutoUrl(plutoSpec.url))
        assertEquals("1", plutoSpec.headers["plutotv-device-dnt"])
        assertFalse(FastUrlMacroReplacer.hasUnresolvedMacros(plutoSpec.url))
        assertTrue(plutoSpec.url.contains("dt=tv"))
        assertTrue(plutoSpec.url.contains("j=3"))
        assertTrue(plutoSpec.url.contains("app_bundle=com.mitv.tvhome.mitvplus"))

        val epgJson = """
            {
              "status": 0,
              "data": {
                "blocks": [
                  {
                    "id": 66149,
                    "items": [
                      {"original_id": "p2", "title": "Show 2", "short_description": "Second", "real_start_timestamp": 1700003600, "real_end_timestamp": 1700007200},
                      {"original_id": "p1", "title": "Show 1", "long_description": "First long", "real_start_timestamp": 1700000000, "real_end_timestamp": 1700003600}
                    ]
                  }
                ]
              }
            }
        """.trimIndent()
        val epg = XiaomiTvPlusRepository.parseEpgResponse(epgJson)
        val list = epg["66149"]
        assertNotNull(list)
        assertEquals(2, list!!.size)
        assertEquals("Show 1", list[0].title)
        assertEquals("First long", list[0].description)
        assertEquals(1700000000000L, list[0].startMs)
        assertEquals(1700003600000L, list[0].stopMs)

        val tok = XiaomiTvPlusRepository.parsePlutoTokenResponse(
            """{"status":0,"data":{"exp":1700003600,"token":"abc.def.ghi"}}""",
            nowMs = 1700000000000L
        )
        assertNotNull(tok)
        assertEquals("abc.def.ghi", tok!!.second)
        assertEquals(1700003540000L, tok.first)
        assertNull(XiaomiTvPlusRepository.parsePlutoTokenResponse("""{"status":13}""", nowMs = 1700000000000L))
    }

    @Test
    fun mergePreferPrimary_keeps_direct_first_and_appends_unique_fallback() {
        val direct = listOf(
            Channel(
                number = 0,
                name = "Aaj Tak",
                normalizedName = "xiaomi:aajtak",
                category = "News",
                languages = listOf("Hindi"),
                isHd = false,
                poster = "",
                sources = listOf(
                    StreamSource(
                        addonBase = "",
                        rawCncId = "",
                        provider = FastM3uSourceRepository.PROVIDER_XIAOMI,
                        streams = listOf(RawStreamSpec("https://direct.example/aaj.m3u8?cb=1", "Aaj Tak", "", "News", "", "", "", emptyMap())),
                        jioChannelId = "xia:66149"
                    )
                ),
                jioChannelId = "xia:66149",
                isCustomPlaylist = true
            )
        )
        val fallback = listOf(
            Channel(
                number = 0,
                name = "Aaj Tak",
                normalizedName = "xiaomitv+:aajtak",
                category = "News",
                languages = listOf("Hindi"),
                isHd = false,
                poster = "https://fallback.example/aaj.png",
                sources = listOf(
                    StreamSource(
                        addonBase = "",
                        rawCncId = "",
                        provider = FastM3uSourceRepository.PROVIDER_XIAOMI,
                        streams = listOf(RawStreamSpec("https://fallback.example/aaj.m3u8", "Aaj Tak", "", "News", "", "", "", emptyMap()))
                    )
                ),
                isCustomPlaylist = true
            ),
            Channel(
                number = 0,
                name = "Extra Channel",
                normalizedName = "xiaomitv+:extra",
                category = "Entertainment",
                languages = listOf("English"),
                isHd = false,
                poster = "",
                sources = listOf(
                    StreamSource(
                        addonBase = "",
                        rawCncId = "",
                        provider = FastM3uSourceRepository.PROVIDER_XIAOMI,
                        streams = listOf(RawStreamSpec("https://fallback.example/extra.m3u8", "Extra Channel", "", "Entertainment", "", "", "", emptyMap()))
                    )
                ),
                isCustomPlaylist = true
            )
        )

        val merged = FastM3uSourceRepository.mergePreferPrimary(direct, fallback)
        assertEquals(2, merged.size)
        val aaj = merged.first { it.name == "Aaj Tak" }
        assertEquals("xia:66149", aaj.jioChannelId)
        assertEquals("https://fallback.example/aaj.png", aaj.poster)
        assertEquals(2, aaj.sources[0].streams.size)
        assertEquals("https://direct.example/aaj.m3u8?cb=1", aaj.sources[0].streams[0].url)
        assertEquals("https://fallback.example/aaj.m3u8", aaj.sources[0].streams[1].url)
    }

    @Test
    fun catalog_merger_preserves_extra_jioChannelId_when_existing_blank() {
        val cncOnly = Channel(
            number = 1001,
            name = "Aaj Tak",
            normalizedName = "aaj tak",
            category = "News",
            languages = listOf("Hindi"),
            isHd = false,
            poster = "",
            sources = listOf(
                StreamSource(
                    addonBase = "https://cnc.example",
                    rawCncId = "cnc:aaj",
                    provider = "JioTvPlus",
                    streams = listOf(RawStreamSpec("https://cnc.example/aaj.m3u8", "Aaj Tak", "", "News", "", "", "", emptyMap()))
                )
            )
        )
        val xiaomi = Channel(
            number = 0,
            name = "Aaj Tak",
            normalizedName = "xiaomi:aajtak",
            category = "News",
            languages = listOf("Hindi"),
            isHd = false,
            poster = "https://img.example/aaj.webp",
            sources = listOf(
                StreamSource(
                    addonBase = "",
                    rawCncId = "",
                    provider = XiaomiTvPlusRepository.PROVIDER_XIAOMI,
                    streams = listOf(RawStreamSpec("https://amagi.example/aaj.m3u8", "Aaj Tak", "", "News", "", "", "", emptyMap())),
                    jioChannelId = "xia:66149"
                )
            ),
            jioChannelId = "xia:66149",
            isCustomPlaylist = true
        )

        val merged = ChannelCatalogMerger.merge(
            cncChannels = listOf(cncOnly),
            jioChannels = emptyList(),
            isJioLoggedIn = false,
            notInPlanIds = emptySet(),
            extraChannels = listOf(xiaomi)
        )
        val aaj = merged.first { it.name == "Aaj Tak" }
        assertEquals("xia:66149", aaj.jioChannelId)
        assertEquals(2, aaj.sources.size)
    }

    @Test
    fun tcl_language_normalization_and_seo_title_cleaning_drop_bogus_english_tags() {
        val clf = `is`.live.tv.data.lang.ChannelClassifier
        assertEquals("Aaj Tak", clf.cleanSourceTitle("Aaj Tak: Free Live News Streaming and TV Newscast at आजतक लाइव टीवी"))
        assertEquals("India Today Live TV", clf.cleanSourceTitle("India Today Live TV: Free Live TV, Live News Streaming"))
        assertEquals("Telugu", clf.normalizeLanguage("TE"))
        assertEquals("Gujarati", clf.normalizeLanguage("GU"))
        assertEquals("Bengali", clf.normalizeLanguage("BN"))
        assertEquals("Punjabi", clf.normalizeLanguage("PA"))
        assertEquals("Kannada", clf.normalizeLanguage("KN"))
        assertEquals("Marathi", clf.normalizeLanguage("Maratha language"))

        assertEquals(listOf("Kannada"), clf.refineLanguages("TV9 Kannada", "News", listOf("English")))
        assertEquals(listOf("French"), clf.refineLanguages("TV5 MONDE Info", "News", listOf("English")))
        assertEquals(listOf("Bengali"), clf.refineLanguages("Zee 24Ghanta", "News", listOf("Hindi")))
        assertEquals(listOf("Hindi"), clf.refineLanguages("Zee Biz", "Business", listOf("English")))
        assertEquals("Business", clf.refineCategory("Zee Biz", "Entertainment"))
        assertEquals(listOf("Filipino"), clf.refineLanguages("Abante Teleradyo", "News", listOf("English")))
        assertEquals(listOf("Italian"), clf.refineLanguages("Movieitaly Channel", "Movies", listOf("English")))
        assertEquals(listOf("Spanish"), clf.refineLanguages("Toon Goggles en Español", "Kids", listOf("English")))
    }

    @Test
    fun hiding_unavailable_cncverse_keeps_jio_official_and_fast_channels_intact() {
        val cncOnly = Channel(
            number = 5001, name = "CNC Only", normalizedName = "cnc only",
            category = "Entertainment", languages = listOf("Hindi"), isHd = false, poster = "",
            sources = listOf(StreamSource("https://cnc.example", "cnc:1", "JioTvPlus", listOf(RawStreamSpec("https://cnc.example/1.m3u8", "CNC Only", "", "Entertainment", "", "", "", emptyMap()))))
        )
        val cncShared = Channel(
            number = 173, name = "Aaj Tak", normalizedName = "aaj tak",
            category = "News", languages = listOf("Hindi"), isHd = false, poster = "",
            sources = listOf(StreamSource("https://cnc.example", "cnc:aaj", "JioTvPlus", listOf(RawStreamSpec("https://cnc.example/aaj.m3u8", "Aaj Tak", "", "News", "", "", "", emptyMap()))))
        )
        val jioAaj = JioChannel(id = "173", name = "Aaj Tak", logoUrl = "", group = "News", channelNumber = 173, language = "Hindi")
        val jioOnly = JioChannel(id = "174", name = "ABP News", logoUrl = "", group = "News", channelNumber = 174, language = "Hindi")

        val merged = ChannelCatalogMerger.merge(
            cncChannels = listOf(cncOnly, cncShared),
            jioChannels = listOf(jioAaj, jioOnly),
            isJioLoggedIn = true,
            notInPlanIds = emptySet(),
            jioEnabled = true,
            cncEnabled = false
        )
        assertTrue(merged.none { it.name == "CNC Only" })
        assertTrue(merged.any { it.name == "Aaj Tak" && it.sources.any { s -> s.provider == "JioTV" } })
        assertTrue(merged.any { it.name == "ABP News" && it.sources.any { s -> s.provider == "JioTV" } })
    }
}
