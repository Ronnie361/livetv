package `is`.live.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamStatsTest {

    @Test
    fun formats_bitrate_fps_and_codecs_cleanly() {
        assertEquals("—", StreamStats.formatBitrate(0))
        assertEquals("128 kbps", StreamStats.formatBitrate(128_000))
        assertEquals("4.82 Mbps", StreamStats.formatBitrate(4_820_000))

        assertEquals("50", StreamStats.formatFps(50.0f))
        assertEquals("29.9", StreamStats.formatFps(29.94f))

        assertEquals("H.264", StreamStats.friendlyCodec("video/avc", "avc1.640028"))
        assertEquals("HEVC", StreamStats.friendlyCodec("video/hevc", "hvc1.1.6.L120"))
        assertEquals("AAC", StreamStats.friendlyCodec("audio/mp4a-latm", "mp4a.40.2"))
        assertEquals("DD+", StreamStats.friendlyCodec("audio/eac3", "ec-3"))
    }

    @Test
    fun formats_summary_lines_with_quality_bitrate_buffer_and_dropped_frames() {
        val stats = StreamStats(
            channelName = "Star Sports 1 HD",
            provider = "JioTV",
            streamType = "DASH",
            isDrm = true,
            width = 1920,
            height = 1080,
            frameRate = 50f,
            videoBitrateBps = 5_200_000,
            videoCodec = "H.264",
            audioBitrateBps = 128_000,
            audioCodec = "AAC",
            audioChannels = 2,
            audioSampleRateHz = 48_000,
            audioLanguage = "hi",
            bandwidthEstimateBps = 24_500_000L,
            bufferAheadMs = 11_400L,
            liveOffsetMs = 4_200L,
            droppedFrames = 3,
            playbackStateLabel = "Playing"
        )
        val lines = stats.formatSummaryLines()
        assertEquals(5, lines.size)
        assertTrue(lines[0].contains("JioTV · DASH · DRM"))
        assertTrue(lines[0].contains("[Playing]"))
        assertEquals("Video: 1920×1080 @ 50 fps (H.264)", lines[1])
        assertEquals("Bitrate: 5.20 Mbps  |  Est. BW: 24.50 Mbps", lines[2])
        assertEquals("Audio: 128 kbps · AAC · 2ch · 48 kHz · hi", lines[3])
        assertEquals("Buffer: 11.4s  |  Live: -4.2s  |  Dropped: 3", lines[4])
    }
}
