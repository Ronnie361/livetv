package `is`.live.tv.player

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import `is`.live.tv.data.jio.JioApiClient
import `is`.live.tv.data.jio.JioClock
import `is`.live.tv.data.jio.SamsungTvPlusRepository
import `is`.live.tv.data.model.Channel
import `is`.live.tv.data.model.StreamPreference
import `is`.live.tv.data.prefs.SettingsStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class StreamRecorder(
    private val context: Context,
    private val listener: Listener,
    private val settingsStore: SettingsStore? = null,
    private val activeJioTokenSupplier: (() -> String)? = null
) {

    interface Listener {
        fun onRecordingStarted(channelName: String)
        fun onRecordingProgress(elapsedSeconds: Int, totalBytes: Long)
        fun onRecordingStopped(savedLocation: String)
        fun onRecordingError(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val isRecordingFlag = AtomicBoolean(false)
    private val liveJioToken = AtomicReference("")
    @Volatile private var activeRecordJioId: String? = null
    private var recordingThread: Thread? = null
    private var recStartMs: Long = 0L

    private val timerTickRunnable = object : Runnable {
        override fun run() {
            if (!isRecordingFlag.get()) return
            val elapsed = ((System.currentTimeMillis() - recStartMs) / 1000L).toInt().coerceAtLeast(0)
            listener.onRecordingProgress(elapsed, 0L)
            mainHandler.postDelayed(this, 1_000L)
        }
    }

    internal data class FetchResult(
        val finalUrl: String,
        val bytes: ByteArray?,
        val code: Int,
        val error: String?
    )

    private data class ResolvedHls(
        val videoUrl: String,
        val audioUrl: String?,
        val initialVideoPlaylist: String?,
        val error: String?
    )
    private data class RecordTarget(val candidate: PlaybackCandidate, val jioChannelId: String?)

    fun isRecording(): Boolean = isRecordingFlag.get()

    fun start(channel: Channel, currentCandidate: PlaybackCandidate?) {
        if (!isRecordingFlag.compareAndSet(false, true)) return
        executor.execute {
            recordingThread = Thread.currentThread()
            var outputStream: OutputStream? = null
            var savedLabel = ""
            var mediaStoreUri: android.net.Uri? = null
            val startMs = System.currentTimeMillis()
            recStartMs = startMs
            var totalBytes = 0L
            activeRecordJioId = null
            liveJioToken.set("")

            try {
                val candidates = resolveRecordableHlsCandidates(channel, currentCandidate)
                if (candidates.isEmpty()) {
                    isRecordingFlag.set(false)
                    val msg = if (currentCandidate is PlaybackCandidate.DirectDashClearKey ||
                        currentCandidate is PlaybackCandidate.DirectDashWidevine
                    ) {
                        "No recordable HLS stream for ${channel.name} (channel is DRM DASH only)"
                    } else {
                        "No recordable HLS stream found for ${channel.name}"
                    }
                    mainHandler.post { listener.onRecordingError(msg) }
                    return@execute
                }

                var selectedTarget: RecordTarget? = null
                var selectedResolved: ResolvedHls? = null
                var lastErr: String? = null
                for (candTarget in candidates) {
                    if (!isRecordingFlag.get() || Thread.currentThread().isInterrupted) break
                    activeRecordJioId = candTarget.jioChannelId
                    val seedToken = JioApiClient.extractHdneaToken(candTarget.candidate.url)
                        .ifBlank { activeJioTokenSupplier?.invoke().orEmpty() }
                    if (activeRecordJioId != null && seedToken.isNotBlank()) {
                        liveJioToken.set(seedToken)
                    } else {
                        liveJioToken.set("")
                    }
                    val res = resolveVariantPlaylists(
                        candTarget.candidate.url,
                        candTarget.candidate.userAgent,
                        candTarget.candidate.cookie,
                        candTarget.candidate.headers
                    )
                    if (!res.initialVideoPlaylist.isNullOrBlank()) {
                        selectedTarget = candTarget
                        selectedResolved = res
                        break
                    } else if (!res.error.isNullOrBlank()) {
                        lastErr = res.error
                    }
                }

                if (selectedTarget == null || selectedResolved == null || selectedResolved.initialVideoPlaylist.isNullOrBlank()) {
                    isRecordingFlag.set(false)
                    val suffix = if (!lastErr.isNullOrBlank()) " ($lastErr)" else ""
                    mainHandler.post { listener.onRecordingError("Could not load HLS playlist for ${channel.name}$suffix") }
                    return@execute
                }

                val target = selectedTarget.candidate
                activeRecordJioId = selectedTarget.jioChannelId
                val variantUrl = selectedResolved.videoUrl
                val audioVariantUrl = selectedResolved.audioUrl
                val initialPlaylist = selectedResolved.initialVideoPlaylist
                val isFmp4 = initialPlaylist.contains("#EXT-X-MAP:")
                val safeName = channel.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(32)
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

                mainHandler.post {
                    listener.onRecordingStarted(channel.name)
                    mainHandler.removeCallbacks(timerTickRunnable)
                    mainHandler.postDelayed(timerTickRunnable, 1_000L)
                }

                if (audioVariantUrl != null) {
                    val fileName = "${safeName}_$ts.mp4"
                    val tmpMuxFile = File(context.cacheDir, "rec_mux_${System.currentTimeMillis()}.mp4")
                    try {
                        totalBytes = recordDemuxedWithMuxer(
                            videoPlaylistUrl = variantUrl,
                            audioPlaylistUrl = audioVariantUrl,
                            initialVideoPlaylist = initialPlaylist,
                            target = target,
                            outFile = tmpMuxFile
                        )
                        if (totalBytes > 0L && tmpMuxFile.exists() && tmpMuxFile.length() > 0L) {
                            val opened = openVideoOutput(fileName, "video/mp4")
                            outputStream = opened.first
                            savedLabel = opened.second
                            mediaStoreUri = opened.third
                            FileInputStream(tmpMuxFile).use { fis ->
                                fis.copyTo(outputStream)
                            }
                            outputStream.flush()
                            outputStream.close()
                            outputStream = null
                            totalBytes = tmpMuxFile.length()
                        }
                    } finally {
                        tmpMuxFile.delete()
                    }
                } else {
                    val tmpMuxFile = File(context.cacheDir, "rec_ts_mux_${System.currentTimeMillis()}.mp4")
                    val rawFallbackExt = if (isFmp4) "mp4" else "ts"
                    val rawFallbackMime = if (isFmp4) "video/mp4" else "video/mp2t"
                    val muxRes = recordSinglePlaylistToMp4OrRaw(
                        variantUrl = variantUrl,
                        initialPlaylist = initialPlaylist,
                        target = target,
                        outMp4File = tmpMuxFile,
                        fallbackExt = rawFallbackExt,
                        fallbackMime = rawFallbackMime,
                        baseName = "${safeName}_$ts"
                    )
                    try {
                        if (muxRes.usedMp4 && tmpMuxFile.exists() && tmpMuxFile.length() > 0L) {
                            val fileName = "${safeName}_$ts.mp4"
                            val opened = openVideoOutput(fileName, "video/mp4")
                            outputStream = opened.first
                            savedLabel = opened.second
                            mediaStoreUri = opened.third
                            FileInputStream(tmpMuxFile).use { fis ->
                                fis.copyTo(outputStream)
                            }
                            outputStream.flush()
                            outputStream.close()
                            outputStream = null
                            totalBytes = tmpMuxFile.length()
                        } else {
                            totalBytes = muxRes.rawBytesWritten
                            savedLabel = muxRes.rawLabel
                            mediaStoreUri = muxRes.rawUri
                        }
                    } finally {
                        tmpMuxFile.delete()
                    }
                }

                val finalLabel = if (totalBytes > 0L) savedLabel else "No data recorded"
                mainHandler.post {
                    mainHandler.removeCallbacks(timerTickRunnable)
                    if (totalBytes > 0L) listener.onRecordingStopped(finalLabel)
                    else listener.onRecordingError("Recording stopped with no data captured")
                }
            } catch (_: InterruptedException) {
                val finalLabel = if (totalBytes > 0L) savedLabel else "No data recorded"
                mainHandler.post {
                    mainHandler.removeCallbacks(timerTickRunnable)
                    if (totalBytes > 0L) listener.onRecordingStopped(finalLabel)
                    else listener.onRecordingError("Recording stopped with no data captured")
                }
            } catch (e: Exception) {
                mainHandler.post { mainHandler.removeCallbacks(timerTickRunnable) }
                if (totalBytes > 0L) {
                    val okLabel = savedLabel
                    mainHandler.post { listener.onRecordingStopped(okLabel) }
                } else {
                    mainHandler.post { listener.onRecordingError("Record error: ${e.message ?: "failed"}") }
                }
            } finally {
                isRecordingFlag.set(false)
                activeRecordJioId = null
                liveJioToken.set("")
                recordingThread = null
                mainHandler.post { mainHandler.removeCallbacks(timerTickRunnable) }
                try {
                    outputStream?.flush()
                } catch (_: Exception) {
                }
                try {
                    outputStream?.close()
                } catch (_: Exception) {
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaStoreUri != null) {
                    try {
                        if (totalBytes > 0L) {
                            val doneValues = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                            context.contentResolver.update(mediaStoreUri, doneValues, null, null)
                        } else {
                            context.contentResolver.delete(mediaStoreUri, null, null)
                        }
                    } catch (_: Exception) {
                    }
                } else if (totalBytes > 0L && savedLabel.startsWith("/")) {
                    try {
                        MediaScannerConnection.scanFile(context, arrayOf(savedLabel), null, null)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    fun stop() {
        if (isRecordingFlag.compareAndSet(true, false)) {
            recordingThread?.interrupt()
        }
    }

    fun release() {
        stop()
        executor.shutdownNow()
    }

    private fun resolveRecordableHlsCandidates(channel: Channel, currentCandidate: PlaybackCandidate?): List<RecordTarget> {
        val jioId = channel.jioChannelId.ifBlank {
            channel.sources.firstOrNull { it.jioChannelId.isNotBlank() }?.jioChannelId.orEmpty()
        }
        val out = ArrayList<RecordTarget>()
        val seenUrls = HashSet<String>()
        fun addTarget(cand: PlaybackCandidate, explicitJioId: String?) {
            val u = cand.url.trim()
            if (u.isEmpty() || !seenUrls.add(u)) return
            out.add(RecordTarget(cand, explicitJioId))
        }

        if (currentCandidate is PlaybackCandidate.BridgeProxyHls || currentCandidate is PlaybackCandidate.DirectHls) {
            val isJioUrl = currentCandidate.url.contains("jio.com", ignoreCase = true) && jioId.isNotBlank()
            addTarget(currentCandidate, if (isJioUrl) jioId else null)
        }

        val store = settingsStore
        // 1. Try JioTV official live HLS when logged in & in plan (works even when CNCVerse is off)
        if (store != null && store.jioTvEnabled && store.isJioLoggedIn &&
            jioId.isNotBlank() && jioId !in store.notInPlanChannels
        ) {
            try {
                val res = JioApiClient.getStreamUrl(
                    cacheDir = context.filesDir,
                    settings = store,
                    channelId = jioId,
                    allowRefreshRetry = true,
                    thirdParty = false,
                    useCache = false
                )
                val data = res.getOrNull()
                if (data != null && !data.isMpd && data.streamUrl.isNotBlank()) {
                    val ua = data.headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value.orEmpty()
                    val cookie = data.headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value.orEmpty()
                    val extra = data.headers.filterKeys {
                        !it.equals("User-Agent", true) && !it.equals("Cookie", true)
                    }
                    addTarget(
                        PlaybackCandidate.DirectHls(data.streamUrl, ua, cookie, extra, 0, "JioTV"),
                        jioId
                    )
                }
            } catch (_: Exception) {
            }
        }

        // 2. Fallback to any direct HLS in catalog (FAST / Zee / Custom M3U8 playlists)
        val fallbackHls = StreamResolver.buildDirectCandidates(
            channel = channel,
            notInPlanIds = store?.notInPlanChannels.orEmpty(),
            isJioLoggedIn = store?.isJioLoggedIn ?: false,
            jioEnabled = store?.jioTvEnabled ?: false,
            cncEnabled = store?.cncVerseEnabled ?: true,
            zeeEnabled = store?.zeeRepoEnabled ?: false,
            streamPreference = StreamPreference.HLS_FIRST
        ).filterIsInstance<PlaybackCandidate.DirectHls>()
        for (hls in fallbackHls) {
            val isJioUrl = hls.url.contains("jio.com", ignoreCase = true) && jioId.isNotBlank()
            addTarget(hls, if (isJioUrl) jioId else null)
        }

        // 3. Try decrypted CNCVerse bridge proxy HLS (skip empty addonBase/rawCncId!)
        if ((store?.cncVerseEnabled ?: true) && !channel.isCustomPlaylist) {
            for ((idx, src) in channel.sources.withIndex()) {
                if (src.addonBase.isBlank() || src.rawCncId.isBlank()) continue
                try {
                    val enc = URLEncoder.encode(src.rawCncId, "UTF-8")
                    val body = fetchText("${src.addonBase}/stream/tv/$enc.json", "cnc-tv/1.0", "")
                    if (!body.isNullOrBlank()) {
                        val cands = StreamResolver.parseBridgeStreamResponse(body, idx, src.provider)
                        cands.filterIsInstance<PlaybackCandidate.BridgeProxyHls>().forEach { addTarget(it, null) }
                        cands.filterIsInstance<PlaybackCandidate.DirectHls>().forEach { addTarget(it, null) }
                    }
                } catch (_: Exception) {
                }
            }
        }
        return out
    }

    private fun refreshJioTokenIfNeeded(force: Boolean = false): Boolean {
        val jioId = activeRecordJioId ?: return false
        val store = settingsStore ?: return false
        if (!store.jioTvEnabled || !store.isJioLoggedIn) return false
        val cur = liveJioToken.get()
        if (!force && cur.isNotBlank()) {
            val exp = JioApiClient.extractTokenExpiryEpochSec(cur)
            if (exp <= 0L || (exp - JioClock.nowMs() / 1000L) > 30L) {
                return false
            }
        }
        return try {
            val res = JioApiClient.getStreamUrl(
                cacheDir = context.filesDir,
                settings = store,
                channelId = jioId,
                allowRefreshRetry = true,
                thirdParty = false,
                useCache = false
            )
            val newTok = res.getOrNull()?.streamUrl?.let { JioApiClient.extractHdneaToken(it) }.orEmpty()
            if (newTok.isNotBlank()) {
                liveJioToken.set(newTok)
                true
            } else false
        } catch (_: Exception) {
            false
        }
    }

    private fun rewriteJioUrlAndCookie(url: String, cookie: String): Pair<String, String> {
        if (!url.contains("jio.com", ignoreCase = true) || activeRecordJioId == null) return url to cookie
        val tok = liveJioToken.get()
        if (tok.isBlank()) return url to cookie
        val nextUrl = if (url.contains("__hdnea__=")) {
            val before = url.substringBefore("__hdnea__=")
            val after = url.substringAfter("__hdnea__=")
            val tail = if (after.contains("&")) "&" + after.substringAfter("&") else ""
            "${before}__hdnea__=${tok}${tail}"
        } else {
            val sep = if (url.contains("?")) "&" else "?"
            "${url}${sep}__hdnea__=${tok}"
        }
        return nextUrl to "__hdnea__=$tok"
    }

    private data class SingleRecResult(
        val usedMp4: Boolean,
        val rawBytesWritten: Long,
        val rawLabel: String,
        val rawUri: android.net.Uri?
    )

    private fun recordSinglePlaylistToMp4OrRaw(
        variantUrl: String,
        initialPlaylist: String?,
        target: PlaybackCandidate,
        outMp4File: File,
        fallbackExt: String,
        fallbackMime: String,
        baseName: String
    ): SingleRecResult {
        val muxer: MediaMuxer? = try {
            MediaMuxer(outMp4File.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (_: Exception) {
            null
        }
        var muxerStarted = false
        var muxerFailed = muxer == null
        var outVideoTrack = -1
        var outAudioTrack = -1
        var muxerBasePtsUs = 0L

        var rawStream: OutputStream? = null
        var rawLabel = ""
        var rawUri: android.net.Uri? = null
        var rawBytesWritten = 0L

        val seen = LinkedHashSet<String>()
        var cachedKeyUrl: String? = null
        var cachedKeyBytes: ByteArray? = null
        var initBytes: ByteArray? = null
        var rawWroteInit = false
        var mediaSeq = 0L
        var activeVariantUrl = variantUrl
        var firstPassPlaylist = initialPlaylist
        var isFirstPass = true

        try {
            while (isRecordingFlag.get() && !Thread.currentThread().isInterrupted) {
                refreshJioTokenIfNeeded(force = false)
                val playlist = firstPassPlaylist ?: run {
                    val plRes = fetchResult(activeVariantUrl, target.userAgent, target.cookie, target.headers)
                    if (plRes.bytes != null && plRes.bytes.isNotEmpty()) {
                        activeVariantUrl = plRes.finalUrl
                        String(plRes.bytes, Charsets.UTF_8)
                    } else null
                }
                firstPassPlaylist = null
                if (playlist.isNullOrBlank()) {
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }

                val lines = playlist.lines()
                if (isFirstPass) {
                    val segUrls = lines.asSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() && !it.startsWith("#") }
                        .map { resolveUrl(activeVariantUrl, it) }
                        .toList()
                    if (segUrls.size > 2) {
                        segUrls.dropLast(2).forEach { seen.add(it) }
                    }
                    isFirstPass = false
                }

                var currentKeyMethod: String? = null
                var currentKeyUri: String? = null
                var currentKeyIv: String? = null
                var seqCursor = mediaSeq
                var fetchedAny = false

                for (rawLine in lines) {
                    if (!isRecordingFlag.get()) break
                    val line = rawLine.trim()
                    when {
                        line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                            seqCursor = line.substringAfter(":").trim().toLongOrNull() ?: seqCursor
                            mediaSeq = seqCursor
                        }
                        line.startsWith("#EXT-X-MAP:") -> {
                            val mapUri = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                            if (!mapUri.isNullOrBlank() && initBytes == null) {
                                initBytes = fetchBytes(resolveUrl(activeVariantUrl, mapUri), target.userAgent, target.cookie, target.headers)
                            }
                        }
                        line.startsWith("#EXT-X-KEY:") -> {
                            currentKeyMethod = Regex("""METHOD=([^,]+)""").find(line)?.groupValues?.get(1)?.trim()
                            currentKeyUri = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                            currentKeyIv = Regex("""IV=0x([0-9a-fA-F]+)""").find(line)?.groupValues?.get(1)
                            if (currentKeyMethod != null && currentKeyMethod != "NONE" && currentKeyMethod != "AES-128") {
                                throw IllegalStateException("Encrypted stream ($currentKeyMethod) cannot be recorded")
                            }
                        }
                        line.isNotEmpty() && !line.startsWith("#") -> {
                            val segUrl = resolveUrl(activeVariantUrl, line)
                            if (segUrl !in seen) {
                                seen.add(segUrl)
                                while (seen.size > 500) {
                                    val first = seen.first()
                                    seen.remove(first)
                                }
                                var bytes = fetchBytes(segUrl, target.userAgent, target.cookie, target.headers)
                                if (bytes != null && bytes.isNotEmpty()) {
                                    if (currentKeyMethod == "AES-128" && !currentKeyUri.isNullOrBlank()) {
                                        val absKeyUrl = resolveUrl(activeVariantUrl, currentKeyUri!!)
                                        if (cachedKeyUrl != absKeyUrl || cachedKeyBytes == null) {
                                            cachedKeyBytes = fetchBytes(absKeyUrl, target.userAgent, target.cookie, target.headers)
                                            cachedKeyUrl = absKeyUrl
                                        }
                                        val keyBytes = cachedKeyBytes
                                        if (keyBytes != null && keyBytes.size == 16) {
                                            bytes = decryptAes128(bytes, keyBytes, currentKeyIv, seqCursor)
                                        }
                                    }
                                    if (bytes != null && bytes.isNotEmpty()) {
                                        fetchedAny = true
                                        if (!muxerFailed && muxer != null) {
                                            val segFile = writeTempSegment(initBytes, bytes, "mux")
                                            if (segFile != null) {
                                                try {
                                                    if (!muxerStarted) {
                                                        val vFmt = probeTrackFormat(segFile, "video/")
                                                        val aFmt = probeTrackFormat(segFile, "audio/")
                                                        if (vFmt != null || aFmt != null) {
                                                            if (vFmt != null) outVideoTrack = muxer.addTrack(vFmt)
                                                            if (aFmt != null) outAudioTrack = muxer.addTrack(aFmt)
                                                            muxer.start()
                                                            muxerStarted = true
                                                        } else {
                                                            muxerFailed = true
                                                        }
                                                    }
                                                    if (muxerStarted) {
                                                        muxerBasePtsUs = appendSyncedMuxedSegment(
                                                            segFile, muxer, outVideoTrack, outAudioTrack, muxerBasePtsUs
                                                        )
                                                    }
                                                } catch (_: Exception) {
                                                    if (!muxerStarted) muxerFailed = true
                                                } finally {
                                                    segFile.delete()
                                                }
                                            }
                                        }
                                        if (muxerFailed) {
                                            if (rawStream == null) {
                                                val opened = openVideoOutput("$baseName.$fallbackExt", fallbackMime)
                                                rawStream = opened.first
                                                rawLabel = opened.second
                                                rawUri = opened.third
                                            }
                                            if (!rawWroteInit && initBytes != null && initBytes.isNotEmpty()) {
                                                rawStream?.write(initBytes)
                                                rawBytesWritten += initBytes.size
                                                rawWroteInit = true
                                            }
                                            rawStream?.write(bytes)
                                            rawStream?.flush()
                                            rawBytesWritten += bytes.size
                                        }
                                    }
                                }
                            }
                            seqCursor++
                        }
                    }
                }

                if (!fetchedAny && isRecordingFlag.get()) {
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        } finally {
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            try {
                rawStream?.flush()
                rawStream?.close()
            } catch (_: Exception) {
            }
        }

        return SingleRecResult(
            usedMp4 = !muxerFailed && muxerStarted,
            rawBytesWritten = rawBytesWritten,
            rawLabel = rawLabel,
            rawUri = rawUri
        )
    }

    private fun appendSyncedMuxedSegment(
        file: File,
        muxer: MediaMuxer,
        outVideoTrack: Int,
        outAudioTrack: Int,
        basePtsOffsetUs: Long
    ): Long {
        val extractor = MediaExtractor()
        var segMinPts = Long.MAX_VALUE
        var segMaxPts = 0L
        try {
            extractor.setDataSource(file.absolutePath)
            var inVideoTrack = -1
            var inAudioTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && inVideoTrack < 0) inVideoTrack = i
                else if (mime.startsWith("audio/") && inAudioTrack < 0) inAudioTrack = i
            }
            if (inVideoTrack >= 0 && outVideoTrack >= 0) extractor.selectTrack(inVideoTrack)
            if (inAudioTrack >= 0 && outAudioTrack >= 0) extractor.selectTrack(inAudioTrack)

            val buf = ByteBuffer.allocate(512 * 1024)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val sampleTrack = extractor.sampleTrackIndex
                if (sampleTrack < 0) break
                val size = extractor.readSampleData(buf, 0)
                if (size < 0) break
                val samplePts = extractor.sampleTime
                if (samplePts >= 0L) {
                    if (samplePts < segMinPts) segMinPts = samplePts
                    if (samplePts > segMaxPts) segMaxPts = samplePts
                }
                val relPts = if (segMinPts != Long.MAX_VALUE && samplePts >= segMinPts) {
                    samplePts - segMinPts
                } else 0L
                info.offset = 0
                info.size = size
                info.presentationTimeUs = basePtsOffsetUs + relPts
                info.flags = extractor.sampleFlags

                val targetOut = when (sampleTrack) {
                    inVideoTrack -> outVideoTrack
                    inAudioTrack -> outAudioTrack
                    else -> -1
                }
                if (targetOut >= 0) {
                    muxer.writeSampleData(targetOut, buf, info)
                }
                extractor.advance()
            }
        } catch (_: Exception) {
        } finally {
            extractor.release()
        }
        return if (segMinPts != Long.MAX_VALUE && segMaxPts >= segMinPts) {
            basePtsOffsetUs + (segMaxPts - segMinPts) + 33_333L
        } else {
            basePtsOffsetUs
        }
    }

    private fun recordDemuxedWithMuxer(
        videoPlaylistUrl: String,
        audioPlaylistUrl: String,
        initialVideoPlaylist: String?,
        target: PlaybackCandidate,
        outFile: File
    ): Long {
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        var outVideoTrack = -1
        var outAudioTrack = -1
        var vInitBytes: ByteArray? = null
        var aInitBytes: ByteArray? = null
        val seenVideo = LinkedHashSet<String>()
        val seenAudio = LinkedHashSet<String>()
        var firstPass = true
        var activeVideoUrl = videoPlaylistUrl
        var activeAudioUrl = audioPlaylistUrl
        var firstVideoPl = initialVideoPlaylist
        var totalSamples = 0L
        var videoPtsOffsetUs = 0L
        var audioPtsOffsetUs = 0L

        try {
            while (isRecordingFlag.get() && !Thread.currentThread().isInterrupted) {
                refreshJioTokenIfNeeded(force = false)
                val vPl = firstVideoPl ?: run {
                    val vRes = fetchResult(activeVideoUrl, target.userAgent, target.cookie, target.headers)
                    if (vRes.bytes != null && vRes.bytes.isNotEmpty()) {
                        activeVideoUrl = vRes.finalUrl
                        String(vRes.bytes, Charsets.UTF_8)
                    } else null
                }
                firstVideoPl = null
                val aRes = fetchResult(activeAudioUrl, target.userAgent, target.cookie, target.headers)
                val aPl = if (aRes.bytes != null && aRes.bytes.isNotEmpty()) {
                    activeAudioUrl = aRes.finalUrl
                    String(aRes.bytes, Charsets.UTF_8)
                } else null
                if (vPl.isNullOrBlank() || aPl.isNullOrBlank()) {
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }

                val vSegs = parseSegments(activeVideoUrl, vPl)
                val aSegs = parseSegments(activeAudioUrl, aPl)
                if (vSegs.initUrl != null && vInitBytes == null) {
                    vInitBytes = fetchBytes(vSegs.initUrl, target.userAgent, target.cookie, target.headers)
                }
                if (aSegs.initUrl != null && aInitBytes == null) {
                    aInitBytes = fetchBytes(aSegs.initUrl, target.userAgent, target.cookie, target.headers)
                }

                if (firstPass) {
                    if (vSegs.urls.size > 2) vSegs.urls.dropLast(2).forEach { seenVideo.add(it) }
                    if (aSegs.urls.size > 2) aSegs.urls.dropLast(2).forEach { seenAudio.add(it) }
                    firstPass = false
                }

                val newV = vSegs.urls.filter { it !in seenVideo }
                val newA = aSegs.urls.filter { it !in seenAudio }
                if (newV.isEmpty() && newA.isEmpty()) {
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }

                val pairCount = maxOf(newV.size, newA.size)
                for (idx in 0 until pairCount) {
                    if (!isRecordingFlag.get()) break
                    val vUrl = newV.getOrNull(idx)
                    val aUrl = newA.getOrNull(idx)
                    val vTmp = if (vUrl != null) {
                        seenVideo.add(vUrl)
                        writeTempSegment(vInitBytes, fetchBytes(vUrl, target.userAgent, target.cookie, target.headers), "v")
                    } else null
                    val aTmp = if (aUrl != null) {
                        seenAudio.add(aUrl)
                        writeTempSegment(aInitBytes, fetchBytes(aUrl, target.userAgent, target.cookie, target.headers), "a")
                    } else null

                    try {
                        if (!muxerStarted && vTmp != null && aTmp != null) {
                            val vFmt = probeTrackFormat(vTmp, "video/")
                            val aFmt = probeTrackFormat(aTmp, "audio/")
                            if (vFmt != null && aFmt != null) {
                                outVideoTrack = muxer.addTrack(vFmt)
                                outAudioTrack = muxer.addTrack(aFmt)
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        if (muxerStarted) {
                            if (vTmp != null && outVideoTrack >= 0) {
                                val res = appendSamples(vTmp, "video/", muxer, outVideoTrack, videoPtsOffsetUs)
                                videoPtsOffsetUs = res.first
                                totalSamples += res.second
                            }
                            if (aTmp != null && outAudioTrack >= 0) {
                                val res = appendSamples(aTmp, "audio/", muxer, outAudioTrack, audioPtsOffsetUs)
                                audioPtsOffsetUs = res.first
                                totalSamples += res.second
                            }
                        }
                    } finally {
                        vTmp?.delete()
                        aTmp?.delete()
                    }
                }
            }
        } finally {
            try {
                if (muxerStarted) muxer.stop()
            } catch (_: Exception) {
            }
            try {
                muxer.release()
            } catch (_: Exception) {
            }
        }
        return if (totalSamples > 0L && outFile.exists()) outFile.length() else 0L
    }

    private data class ParsedSegs(val initUrl: String?, val urls: List<String>)

    private fun parseSegments(playlistUrl: String, playlist: String): ParsedSegs {
        var initUrl: String? = null
        val urls = ArrayList<String>()
        for (raw in playlist.lines()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-MAP:") -> {
                    val uri = Regex("""URI="([^"]+)"""").find(line)?.groupValues?.get(1)
                    if (!uri.isNullOrBlank()) initUrl = resolveUrl(playlistUrl, uri)
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    urls.add(resolveUrl(playlistUrl, line))
                }
            }
        }
        return ParsedSegs(initUrl, urls)
    }

    private fun writeTempSegment(initBytes: ByteArray?, segBytes: ByteArray?, prefix: String): File? {
        if (segBytes == null || segBytes.isEmpty()) return null
        val f = File(context.cacheDir, "seg_${prefix}_${System.nanoTime()}.mp4")
        FileOutputStream(f).use { fos ->
            if (initBytes != null && initBytes.isNotEmpty()) fos.write(initBytes)
            fos.write(segBytes)
        }
        return f
    }

    private fun probeTrackFormat(file: File, mimePrefix: String): MediaFormat? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith(mimePrefix) == true) {
                    return fmt
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            extractor.release()
        }
    }

    private fun appendSamples(
        file: File,
        mimePrefix: String,
        muxer: MediaMuxer,
        outTrack: Int,
        ptsOffsetUs: Long
    ): Pair<Long, Int> {
        val extractor = MediaExtractor()
        var lastPtsUs = ptsOffsetUs
        var count = 0
        try {
            extractor.setDataSource(file.absolutePath)
            var trackIdx = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                if (mime?.startsWith(mimePrefix) == true) {
                    trackIdx = i
                    break
                }
            }
            if (trackIdx < 0) return ptsOffsetUs to 0
            extractor.selectTrack(trackIdx)
            val buf = ByteBuffer.allocate(512 * 1024)
            val info = MediaCodec.BufferInfo()
            var basePts = -1L
            while (true) {
                val size = extractor.readSampleData(buf, 0)
                if (size < 0) break
                val samplePts = extractor.sampleTime
                if (basePts < 0L) basePts = samplePts
                val normPts = ptsOffsetUs + (samplePts - basePts).coerceAtLeast(0L)
                info.offset = 0
                info.size = size
                info.presentationTimeUs = normPts
                info.flags = extractor.sampleFlags
                muxer.writeSampleData(outTrack, buf, info)
                lastPtsUs = normPts + 33_333L
                count++
                extractor.advance()
            }
        } catch (_: Exception) {
        } finally {
            extractor.release()
        }
        return lastPtsUs to count
    }

    private fun resolveVariantPlaylists(
        masterUrl: String,
        ua: String,
        cookie: String,
        headers: Map<String, String>
    ): ResolvedHls {
        val masterRes = fetchResult(masterUrl, ua, cookie, headers)
        val masterBytes = masterRes.bytes
        if (masterBytes == null || masterBytes.isEmpty()) {
            return ResolvedHls(masterRes.finalUrl, null, null, masterRes.error ?: "empty response")
        }
        val text = String(masterBytes, Charsets.UTF_8)
        if (!text.contains("#EXTM3U", ignoreCase = true)) {
            return ResolvedHls(masterRes.finalUrl, null, null, "not an HLS playlist")
        }
        // Already a media playlist — reuse fetched body and keep final redirected URL.
        if (!text.contains("#EXT-X-STREAM-INF")) {
            return ResolvedHls(masterRes.finalUrl, null, text, null)
        }

        val (bestUrl, audioUrl) = pickVariantsFromMaster(masterRes.finalUrl, text)
        val variantRes = fetchResult(bestUrl, ua, cookie, headers)
        val variantBytes = variantRes.bytes
        if (variantBytes == null || variantBytes.isEmpty()) {
            return ResolvedHls(variantRes.finalUrl, audioUrl, null, variantRes.error ?: "variant fetch failed")
        }
        val variantText = String(variantBytes, Charsets.UTF_8)
        if (!variantText.contains("#EXTM3U", ignoreCase = true)) {
            return ResolvedHls(variantRes.finalUrl, audioUrl, null, "variant is not an HLS playlist")
        }
        return ResolvedHls(variantRes.finalUrl, audioUrl, variantText, null)
    }

    private fun fetchText(
        url: String,
        ua: String,
        cookie: String,
        headers: Map<String, String> = emptyMap()
    ): String? =
        fetchBytes(url, ua, cookie, headers)?.let { String(it, Charsets.UTF_8) }

    private fun fetchBytes(
        url: String,
        ua: String,
        cookie: String,
        headers: Map<String, String> = emptyMap(),
        allowTokenRetry: Boolean = true
    ): ByteArray? = fetchResult(url, ua, cookie, headers, allowTokenRetry).bytes

    private fun fetchResult(
        url: String,
        ua: String,
        cookie: String,
        headers: Map<String, String> = emptyMap(),
        allowTokenRetry: Boolean = true
    ): FetchResult {
        val cachedRedirect = SamsungTvPlusRepository.getCachedResolvedUrl(url)
        if (cachedRedirect != null && cachedRedirect != url) {
            val fast = fetchResultFollowingRedirects(cachedRedirect, ua, cookie, headers, allowTokenRetry, url)
            if (fast.bytes != null && fast.bytes.isNotEmpty()) return fast
        }
        return fetchResultFollowingRedirects(url, ua, cookie, headers, allowTokenRetry, url)
    }

    private fun fetchResultFollowingRedirects(
        startUrl: String,
        ua: String,
        cookie: String,
        headers: Map<String, String>,
        allowTokenRetry: Boolean,
        originalUrlForTokenRetry: String
    ): FetchResult {
        var currentUrl = rewriteJioUrlAndCookie(startUrl, cookie).first
        var currentCookie = rewriteJioUrlAndCookie(startUrl, cookie).second
        var lastCode = 0
        for (hop in 0..MAX_REDIRECT_HOPS) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 10_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", ua.ifBlank { StreamResolver.JTV_DEFAULT_UA })
                    if (currentCookie.isNotBlank()) setRequestProperty("Cookie", currentCookie)
                    headers.forEach { (k, v) -> setRequestProperty(k, v) }
                }
                val code = conn.responseCode
                lastCode = code
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")?.trim()
                    if (location.isNullOrEmpty()) {
                        return FetchResult(currentUrl, null, code, "HTTP $code redirect missing Location")
                    }
                    val nextUrl = resolveUrl(currentUrl, location)
                    val rewritten = rewriteJioUrlAndCookie(nextUrl, currentCookie)
                    currentUrl = rewritten.first
                    currentCookie = rewritten.second
                    continue
                }
                val finalUrl = conn.url?.toString()?.takeIf { it.isNotBlank() } ?: currentUrl
                if (code in 200..299) {
                    val data = conn.inputStream.use { it.readBytes() }
                    return FetchResult(finalUrl, data, code, null)
                }
                if (code == 403 && allowTokenRetry && activeRecordJioId != null &&
                    finalUrl.contains("jio.com", ignoreCase = true)
                ) {
                    conn.disconnect()
                    conn = null
                    if (refreshJioTokenIfNeeded(force = true)) {
                        return fetchResultFollowingRedirects(
                            originalUrlForTokenRetry,
                            ua,
                            cookie,
                            headers,
                            allowTokenRetry = false,
                            originalUrlForTokenRetry = originalUrlForTokenRetry
                        )
                    }
                }
                return FetchResult(finalUrl, null, code, "HTTP $code")
            } catch (e: Exception) {
                return FetchResult(currentUrl, null, lastCode, e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }
        return FetchResult(currentUrl, null, lastCode, "too many redirects")
    }

    private fun openVideoOutput(fileName: String, mimeType: String): Triple<OutputStream, String, android.net.Uri?> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, mimeType)
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/cnc_tv")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                val os = uri?.let { context.contentResolver.openOutputStream(it) }
                if (uri != null && os != null) {
                    return Triple(os, "Movies/cnc_tv/$fileName", uri)
                }
            } catch (_: Exception) {
                // Fall back to public/app directory on TV firmware with restricted MediaStore
            }
        }
        try {
            @Suppress("DEPRECATION")
            val pubDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "cnc_tv"
            )
            if (pubDir.exists() || pubDir.mkdirs()) {
                val outFile = File(pubDir, fileName)
                return Triple(FileOutputStream(outFile), outFile.absolutePath, null)
            }
        } catch (_: Exception) {
            // Fall back to app-specific external movies directory
        }
        val appMoviesDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir,
            "cnc_tv"
        ).apply { mkdirs() }
        val appOutFile = File(appMoviesDir, fileName)
        return Triple(FileOutputStream(appOutFile), appOutFile.absolutePath, null)
    }

    private fun decryptAes128(data: ByteArray, key: ByteArray, ivHex: String?, seq: Long): ByteArray? {
        return try {
            val iv = if (!ivHex.isNullOrBlank()) {
                val padded = ivHex.padStart(32, '0').takeLast(32)
                ByteArray(16) { i -> padded.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            } else {
                ByteBuffer.allocate(16).putLong(8, seq).array()
            }
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            cipher.doFinal(data)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val MAX_REDIRECT_HOPS = 6

        internal fun resolveUrl(baseUrl: String, ref: String): String {
            val trimmed = ref.trim()
            if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
            return URL(URL(baseUrl), trimmed).toString()
        }

        internal fun pickVariantsFromMaster(baseUrl: String, text: String): Pair<String, String?> {
            var bestBw = -1L
            var bestUrl = baseUrl
            var bestAudioGroup: String? = null
            val audioGroups = HashMap<String, String>()
            val lines = text.lines()

            for (raw in lines) {
                val l = raw.trim()
                if (l.startsWith("#EXT-X-MEDIA:") && l.contains("TYPE=AUDIO")) {
                    val grp = Regex("""GROUP-ID="([^"]+)"""").find(l)?.groupValues?.get(1)
                    val uri = Regex("""URI="([^"]+)"""").find(l)?.groupValues?.get(1)
                    val isDefault = l.contains("DEFAULT=YES")
                    if (!grp.isNullOrBlank() && !uri.isNullOrBlank() && (isDefault || grp !in audioGroups)) {
                        audioGroups[grp] = resolveUrl(baseUrl, uri)
                    }
                }
            }

            for (i in lines.indices) {
                val l = lines[i].trim()
                if (l.startsWith("#EXT-X-STREAM-INF")) {
                    val bw = Regex("""BANDWIDTH=(\d+)""").find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    val audioGrp = Regex("""AUDIO="([^"]+)"""").find(l)?.groupValues?.get(1)
                    val next = lines.drop(i + 1).firstOrNull { it.trim().isNotEmpty() && !it.trim().startsWith("#") }?.trim()
                    if (next != null && bw >= bestBw) {
                        bestBw = bw
                        bestUrl = resolveUrl(baseUrl, next)
                        bestAudioGroup = audioGrp
                    }
                }
            }
            return bestUrl to bestAudioGroup?.let { audioGroups[it] }
        }
    }
}
