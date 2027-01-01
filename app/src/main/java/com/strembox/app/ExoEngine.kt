package com.strembox.app

import android.content.Context
import android.net.Uri
import android.view.SurfaceView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.DecoderManager
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.DecoderMode
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import java.io.File

// Second player engine (KING 2026-12-27): ExoPlayer
// (Media3) + NextLib FFmpeg decoders, next to MPV which
// stays the default. NextLib ships FFmpeg libs under the
// same names as MPV's (libavcodec.so etc.), so the vendored
// AAR is renamed same-length (libxvcodec.so, libxedia3ext.so,
// ...) with ELF DT_NEEDED/SONAME and the loadLibrary
// constant patched to match -- the two FFmpeg builds can
// never collide or load each other's libs. See
// app/libs/nextlib-media3ext-x.aar.
//
// This class only drives ExoPlayer; PlayerActivity keeps
// the one seek/position state, overlay UI, progress,
// MediaSession and reconnect policy for both engines.
@OptIn(UnstableApi::class)
class ExoEngine(
    private val ctx: Context,
    private val surfaceView: SurfaceView,
    private val listener: Listener,
) {
    interface Listener {
        fun onExoState(state: Int)
        fun onExoError(message: String, httpCode: Int)
        fun onExoFirstFrame()
        fun onExoVideoSize(width: Int, height: Int, rotation: Int, fps: Double)
        fun onExoTracks(tracks: Tracks)
        fun onExoCues(cues: CueGroup)
        fun onExoSeekProcessed()
    }

    companion object {
        private val cacheSeq = java.util.concurrent.atomic.AtomicInteger(0)
        private val activeCacheDirs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private val cacheCleanupExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "exo-cache-cleanup").apply { isDaemon = true }
        }
    }

    @Volatile private var player: ExoPlayer? = null
    private var playerSwDecoder: Boolean? = null
    private var pendingSeekMs = -1L
    private var prepared = false

    // True when the current source got the MPV-style
    // estimate seek map below (unseekable Matroska).
    // Logged on ready so Player Logs prove which seek
    // system a session used.
    var estimateSeekActive = false
        private set

    // Disk buffer ahead (KING 2026-12-27): Exo's
    // LoadControl bank is RAM samples, so raising it to
    // 2-3 minutes would feed the oom_kill. Instead the
    // RAM bank stays as-is and a prefetcher downloads the
    // next ~180s of a progressive source into a disk
    // SimpleCache; the player reads through CacheDataSource
    // and hits disk instead of the network when it gets
    // there (and on seeks into the banked window). The
    // cache dir is deleted on release (player exit) and
    // cleared stale on first use after a kill.
    // HLS/DASH loads keep the plain factory: caching a
    // playlist through CacheDataSource can serve a stale
    // segment list, so adaptive sources keep the RAM bank
    // only (MPV's disk cache covers adaptive there).
    private var diskCache: SimpleCache? = null
    private var diskCacheDir: File? = null
    private var diskCacheDirName: String = ""
    @Volatile private var prefetchGen = 0
    @Volatile private var prefetchWriter: CacheWriter? = null
    private var prefetchThread: Thread? = null
    @Volatile private var prefetchEndByte = 0L

    // Playback snapshot for the prefetch thread:
    // ExoPlayer may only be touched on its application
    // thread, so the getters below (called from
    // PlayerActivity's ticker on the main thread) refresh
    // these and the prefetch loop reads only volatiles.
    @Volatile private var snapPosMs = 0L
    @Volatile private var snapBufferedMs = 0L
    @Volatile private var snapDurationMs = -1L
    @Volatile private var snapPlayWhenReady = false

    // Live network download speed for the loading mini-indicator.
    private val rxBytes = java.util.concurrent.atomic.AtomicLong(0L)
    private var lastSpeedBytes = 0L
    private var lastSpeedAtMs = 0L
    @Volatile private var snapSpeedBps = 0L
    private val transferListener = object : androidx.media3.datasource.TransferListener {
        override fun onTransferInitializing(
            source: DataSource,
            dataSpec: DataSpec,
            isNetwork: Boolean,
        ) = Unit

        override fun onTransferStart(
            source: DataSource,
            dataSpec: DataSpec,
            isNetwork: Boolean,
        ) = Unit

        override fun onBytesTransferred(
            source: DataSource,
            dataSpec: DataSpec,
            isNetwork: Boolean,
            bytesTransferred: Int,
        ) {
            if (isNetwork && bytesTransferred > 0) {
                rxBytes.addAndGet(bytesTransferred.toLong())
            }
        }

        override fun onTransferEnd(
            source: DataSource,
            dataSpec: DataSpec,
            isNetwork: Boolean,
        ) = Unit
    }

    private fun resetSpeed() {
        rxBytes.set(0L)
        lastSpeedBytes = 0L
        lastSpeedAtMs = 0L
        snapSpeedBps = 0L
    }

    // Seek-stable extractors (KING 2026-12-27, MPV seek
    // benchmark): MPV/FFmpeg seeks almost anything because
    // it estimates byte offsets when an index is missing.
    // Exo's defaults leave several formats unseekable, so
    // turn on every index/estimate path Media3 offers:
    // - constant-bitrate seeking always (MP3/ADTS/AMR/FLAC
    //   approximate seek even when content length, hence
    //   duration, is unknown; seek targets are clamped to
    //   the known duration in PlayerActivity, and an
    //   out-of-range read still surfaces as a load error
    //   into the existing reconnect/source policy)
    // - MP3 index seeking (Xing TOC = precise seek map)
    // - fragmented MP4: merge every sidx + read mfra, so
    //   the seek map covers the whole file, not just the
    //   first fragment index
    // - TS: non-IDR I-slices count as keyframes and access
    //   units are detected from slice headers, so seek
    //   landing works on TS captures without AUD/IDR marks
    // Matroska needs no flag: seek-for-cues is on by
    // default (only FLAG_DISABLE_SEEK_FOR_CUES turns it
    // off), and MP4 edit lists stay honoured like MPV.
    // A container with no index at all (MKV without cues)
    // is unseekable in stock Exo -- EstimateSeekExtractor
    // below gives it the MPV estimate treatment.
    private val baseExtractorsFactory = DefaultExtractorsFactory()
        .setConstantBitrateSeekingAlwaysEnabled(true)
        .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
        .setFragmentedMp4ExtractorFlags(
            FragmentedMp4Extractor.FLAG_MERGE_FRAGMENTED_SIDX or
                FragmentedMp4Extractor.FLAG_READ_MFRA_FOR_SEEK_MAP,
        )
        .setTsExtractorFlags(
            DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS,
        )

    // MPV-style estimate seek (KING 2026-12-27): FFmpeg
    // seeks an index-less MKV by estimating the byte
    // offset from duration + file size, then resyncing
    // to the next cluster. Stock Media3 instead reports
    // SeekMap.Unseekable and every seek restarts at 0.
    // EstimateSeekExtractor reproduces the FFmpeg path:
    // an unseekable Matroska source with known duration
    // and content length gets an estimate SeekMap
    // (byte = length * time / duration), and on seek the
    // input is scanned forward to the next cluster header
    // before the delegate extractor reads, because
    // MatroskaExtractor.seek() only parses cleanly from a
    // cluster boundary (the same alignment cues give).
    // Landing time is approximate on VBR (sample
    // timestamps then report the true position), exactly
    // like MPV estimate seek. If no cluster sync exists
    // within the scan limit, playback restarts from 0
    // instead of feeding garbage to the extractor and
    // killing the source. Other containers keep their
    // stock seek maps: MP4/TS/audio already seek via
    // index/CBR flags above, and a byte estimate without
    // a resync point would break them.
    private val extractorsFactory = ExtractorsFactory {
        val base = baseExtractorsFactory.createExtractors()
        Array<Extractor>(base.size) { EstimateSeekExtractor(base[it]) }
    }

    private class EstimateSeekMap(
        private val durationUs: Long,
        private val contentLength: Long,
    ) : SeekMap {
        override fun isSeekable(): Boolean = true
        override fun isEstimated(): Boolean = true
        override fun getDurationUs(): Long = durationUs
        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            val clamped = timeUs.coerceIn(0L, durationUs)
            val byte = (contentLength.toDouble() * clamped.toDouble() /
                durationUs.toDouble()).toLong()
                .coerceIn(0L, maxOf(0L, contentLength - 1L))
            return SeekMap.SeekPoints(SeekPoint(clamped, byte))
        }
    }

    private inner class EstimateSeekExtractor(
        private val delegate: Extractor,
    ) : Extractor {
        private var contentLength = -1L
        private var estimateActive = false
        private var resyncPending = false

        override fun sniff(input: ExtractorInput): Boolean =
            delegate.sniff(input)

        override fun init(output: ExtractorOutput) {
            delegate.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput =
                    output.track(id, type)

                override fun endTracks() = output.endTracks()

                override fun seekMap(seekMap: SeekMap) {
                    val durationUs = seekMap.durationUs
                    if (delegate is MatroskaExtractor &&
                        seekMap is SeekMap.Unseekable &&
                        durationUs > 0L && contentLength > 0L
                    ) {
                        estimateActive = true
                        estimateSeekActive = true
                        output.seekMap(
                            EstimateSeekMap(durationUs, contentLength),
                        )
                    } else {
                        output.seekMap(seekMap)
                    }
                }
            })
        }

        override fun read(
            input: ExtractorInput,
            seekPosition: PositionHolder,
        ): Int {
            val remaining = input.length
            if (remaining > 0L) {
                val total = input.position + remaining
                if (total > contentLength) contentLength = total
            }
            if (resyncPending) {
                resyncPending = false
                if (!scanForCluster(input)) {
                    delegate.seek(0L, 0L)
                    seekPosition.position = 0L
                    return Extractor.RESULT_SEEK
                }
            }
            return delegate.read(input, seekPosition)
        }

        override fun seek(position: Long, timeUs: Long) {
            resyncPending = estimateActive && position > 0L
            delegate.seek(position, timeUs)
        }

        override fun release() = delegate.release()

        // Scan forward to the next Matroska cluster header
        // (ID 1F43B675 + size varint + a plausible first
        // child element: Timestamp/SimpleBlock/BlockGroup/
        // PrevSize/Position). Peek-only until found, so no
        // bytes are consumed on a miss.
        private fun scanForCluster(input: ExtractorInput): Boolean {
            val buf = ByteArray(64 * 1024)
            var scanned = 0L
            val limit = 16L * 1024L * 1024L
            while (scanned < limit) {
                val remaining = input.length
                val window = if (remaining in 1L until buf.size.toLong()) {
                    remaining.toInt()
                } else {
                    buf.size
                }
                input.resetPeekPosition()
                if (!input.peekFully(buf, 0, window, true)) {
                    input.resetPeekPosition()
                    return false
                }
                val idx = findCluster(buf, window)
                input.resetPeekPosition()
                if (idx >= 0) {
                    if (idx > 0) input.skipFully(idx, true)
                    return true
                }
                if (window < buf.size) return false
                val step = buf.size - 16
                if (!input.skipFully(step, true)) return false
                scanned += step
            }
            return false
        }

        private fun findCluster(buf: ByteArray, length: Int): Int {
            var i = 0
            while (i + 16 <= length) {
                if (buf[i] == 0x1F.toByte() &&
                    buf[i + 1] == 0x43.toByte() &&
                    buf[i + 2] == 0xB6.toByte() &&
                    buf[i + 3] == 0x75.toByte()
                ) {
                    val sizeFirst = buf[i + 4].toInt() and 0xFF
                    if (sizeFirst != 0) {
                        val varintLen =
                            Integer.numberOfLeadingZeros(sizeFirst) - 23
                        val childPos = i + 4 + varintLen
                        if (childPos < length) {
                            val childId = buf[childPos].toInt() and 0xFF
                            if (childId == 0xE7 || childId == 0xA3 ||
                                childId == 0xA0 || childId == 0xAB ||
                                childId == 0xA7
                            ) {
                                return i
                            }
                        }
                    }
                }
                i++
            }
            return -1
        }
    }

    // Load retry like MPV (reconnect=1,
    // reconnect_streamed=1, reconnect_delay_max=5, plus
    // KING's 429 seek backoff 3s/6s/12s): a seek/resume
    // range request that hits 429/408/5xx or a dropped
    // connection retries in place with backoff instead of
    // failing the whole source at once. A definitive 4xx
    // (400/401/403/404/410...) does not retry -- the
    // source is dead, so PlayerActivity's next-source
    // fallback runs immediately, same as MPV's definitive
    // skip. Parser/out-of-range errors keep the default
    // non-retriable behaviour.
    private val loadErrorPolicy = object : DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(
            loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo,
        ): Long {
            var httpCode = 0
            var cause: Throwable? = loadErrorInfo.exception
            while (cause != null) {
                if (cause is HttpDataSource.InvalidResponseCodeException) {
                    httpCode = cause.responseCode
                    break
                }
                cause = cause.cause
            }
            val attempt = (loadErrorInfo.errorCount - 1).coerceAtLeast(0)
            return when {
                httpCode == 429 ->
                    minOf(12_000L, 3_000L shl attempt.coerceAtMost(2))
                httpCode == 408 || httpCode >= 500 ->
                    minOf(5_000L, 1_000L * (attempt + 1))
                httpCode in 400..499 -> C.TIME_UNSET
                else -> super.getRetryDelayMsFor(loadErrorInfo)
            }
        }
    }

    val isAlive: Boolean get() = player != null

    private fun ensurePlayer(swDecoder: Boolean): ExoPlayer {
        player?.let { existing ->
            if (playerSwDecoder == swDecoder) return existing
            // Decoder mode changed (HW/Auto <-> SW): rebuild player so
            // NextRenderersFactory applies the new decoder choice live.
            try {
                existing.clearVideoSurfaceView(surfaceView)
                existing.release()
            } catch (_: Throwable) {
            }
            player = null
            playerSwDecoder = null
            prepared = false
        }
        val renderers = NextRenderersFactory(ctx).apply {
            // Hardware MediaCodec first, NextLib FFmpeg as
            // the fallback for codecs the phone cannot do
            // (AC3/DTS/TrueHD/AV1...). SW pick forces the
            // FFmpeg decoders, like MPV's SW mode.
            setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            setEnableDecoderFallback(true)
            if (swDecoder) {
                setDecoderManager(DecoderManager(DecoderMode.FFMPEG, DecoderMode.FFMPEG))
            }
        }
        // Seek-friendly buffer bounded by RAM ceiling so high-bitrate
        // 4K streams cannot ignore targetBufferBytes and trigger oom_kill.
        // Progressive streams bank extra ahead on disk via SimpleCache.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(10_000, 35_000, 1_500, 3_000)
            .setBackBuffer(8_000, true)
            .setTargetBufferBytes(32 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val exo = ExoPlayer.Builder(ctx, renderers)
            .setLoadControl(loadControl)
            .build()
        exo.setWakeMode(C.WAKE_MODE_NETWORK)
        // Audio focus stays with PlayerActivity (one policy
        // for both engines); Exo must not fight it.
        exo.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            false,
        )
        exo.setHandleAudioBecomingNoisy(false)
        exo.setVideoSurfaceView(surfaceView)
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                listener.onExoState(state)
            }

            override fun onPlayerError(error: PlaybackException) {
                var httpCode = 0
                var cause: Throwable? = error
                while (cause != null) {
                    if (cause is HttpDataSource.InvalidResponseCodeException) {
                        httpCode = cause.responseCode
                        break
                    }
                    cause = cause.cause
                }
                listener.onExoError(
                    error.message ?: error.errorCodeName,
                    httpCode,
                )
            }

            override fun onRenderedFirstFrame() {
                listener.onExoFirstFrame()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                listener.onExoVideoSize(
                    videoSize.width,
                    videoSize.height,
                    videoSize.unappliedRotationDegrees,
                    0.0,
                )
            }

            override fun onTracksChanged(tracks: Tracks) {
                listener.onExoTracks(tracks)
            }

            override fun onCues(cueGroup: CueGroup) {
                listener.onExoCues(cueGroup)
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    listener.onExoSeekProcessed()
                }
            }
        })
        player = exo
        playerSwDecoder = swDecoder
        return exo
    }

    // Load (or reload) a source at a remembered position:
    // resume, source/episode switch, reconnect and the
    // seek-fail recovery reload all land here, so the start
    // position is set on the media item itself -- the first
    // range request already asks for the right byte range,
    // no play-from-0-then-seek flash.
    fun load(
        url: String,
        headers: Map<String, String>,
        userAgent: String,
        startMs: Long,
        playWhenReady: Boolean,
        swDecoder: Boolean,
        externalSubs: List<Triple<String, String, String>>,
    ) {
        estimateSeekActive = false
        resetSpeed()
        cancelPrefetch()
        val exo = ensurePlayer(swDecoder)
        // MPV network-timeout=20 benchmark: a dead seek
        // range request must fail into the retry policy in
        // 20s of no data, not hang on the shared client's
        // longer read timeout. Range requests themselves
        // are Exo's own (seek load = Range header; a host
        // answering 200 instead of 206 is skipped forward
        // by the data source).
        // OkHttpDataSource.Factory has no timeout setters;
        // timeouts live on the OkHttpClient, so derive one
        // off the shared client (pool/dispatcher/DNS stay
        // shared, only the timeouts differ).
        val httpClient = DnsSettings.client(ctx).newBuilder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val httpFactory = OkHttpDataSource.Factory(httpClient)
            .setUserAgent(userAgent)
            .setDefaultRequestProperties(headers)
            .setTransferListener(transferListener)
        val upstreamFactory = DefaultDataSource.Factory(ctx, httpFactory)
        // Disk cache for progressive remote sources only (skip adaptive
        // playlists and local torrent loopback proxies to avoid double caching).
        val lowerUrl = url.lowercase()
        val host = Uri.parse(url).host?.lowercase()
        val isLoopback = host == "127.0.0.1" || host == "localhost"
        val adaptive = ".m3u8" in lowerUrl || ".mpd" in lowerUrl
        val cache = if (adaptive || isLoopback) null else ensureDiskCache()
        val dataSourceFactory: DataSource.Factory = if (cache != null) {
            CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        } else {
            upstreamFactory
        }
        val item = MediaItem.Builder()
            .setUri(Uri.parse(url))
            .setSubtitleConfigurations(
                externalSubs.map { (subUrl, lang, mime) ->
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUrl))
                        .setMimeType(mime)
                        .setLanguage(lang)
                        .setLabel(lang)
                        .build()
                },
            )
            .build()
        // Subtitles OFF until a panel pick, same rule as MPV.
        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .build()
        val effectiveStartMs = when {
            startMs > 0L -> startMs
            pendingSeekMs >= 0L -> pendingSeekMs
            else -> 0L
        }
        exo.setMediaSource(
            DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
                .setLoadErrorHandlingPolicy(loadErrorPolicy)
                .createMediaSource(item),
            effectiveStartMs,
        )
        pendingSeekMs = -1L
        prepared = true
        exo.playWhenReady = playWhenReady
        exo.prepare()
        if (cache != null) startPrefetch(url, upstreamFactory)
    }

    private fun ensureDiskCache(): SimpleCache? {
        diskCache?.let { return it }
        return try {
            // Remove stale cache dirs left by killed sessions without
            // touching any dir still owned by another live ExoEngine.
            ctx.cacheDir.listFiles()?.forEach { f ->
                if (f.isDirectory &&
                    (f.name == "exo-stream-cache" || f.name.startsWith("exo-stream-cache-")) &&
                    f.name !in activeCacheDirs
                ) {
                    runCatching { f.deleteRecursively() }
                }
            }
            val dirName = "exo-stream-cache-${cacheSeq.incrementAndGet()}-${System.nanoTime()}"
            val dir = File(ctx.cacheDir, dirName)
            dir.deleteRecursively()
            dir.mkdirs()
            activeCacheDirs.add(dirName)
            val cache = try {
                SimpleCache(
                    dir,
                    LeastRecentlyUsedCacheEvictor(512L * 1024L * 1024L),
                    StandaloneDatabaseProvider(ctx),
                )
            } catch (t: Throwable) {
                activeCacheDirs.remove(dirName)
                runCatching { dir.deleteRecursively() }
                throw t
            }
            diskCacheDirName = dirName
            diskCacheDir = dir
            diskCache = cache
            PlayerLogs.log("EXO", "disk cache ready")
            cache
        } catch (t: Throwable) {
            PlayerLogs.log(
                "EXO",
                "disk cache unavailable: ${t.javaClass.simpleName}",
            )
            null
        }
    }

    // Prefetch the next ~180s into the disk cache. Byte
    // window is estimated from content length / duration
    // (VBR landing is approximate, same as estimate seek;
    // the loop tops the window up as position advances).
    // Downloads in 16MiB slices and only while the RAM
    // bank is healthy (>10s ahead), so the prefetcher
    // never starves the playing stream on a throttled
    // host. CacheWriter skips already-cached spans.
    private fun startPrefetch(url: String, upstreamFactory: DataSource.Factory) {
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return
        val host = uri.host?.lowercase()
        if (host == "127.0.0.1" || host == "localhost") return
        val cache = diskCache ?: return
        val gen = ++prefetchGen
        prefetchEndByte = 0L
        val thread = Thread {
            var loggedNoLength = false
            var failCount = 0
            var nextTryAtMs = 0L
            while (gen == prefetchGen && player != null) {
                try {
                    Thread.sleep(3_000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (gen != prefetchGen) break
                if (player == null) break
                if (failCount >= 5) break
                if (System.currentTimeMillis() < nextTryAtMs) continue
                val durationMs = snapDurationMs
                if (durationMs <= 0L) continue
                val contentLength = ContentMetadata.getContentLength(
                    cache.getContentMetadata(uri.toString()),
                )
                if (contentLength <= 0L) {
                    if (!loggedNoLength) {
                        loggedNoLength = true
                        PlayerLogs.log(
                            "EXO",
                            "disk prefetch skipped: no content length",
                        )
                    }
                    continue
                }
                val posMs = snapPosMs.coerceAtLeast(0L)
                val bufferedAheadMs = snapBufferedMs - posMs
                if (bufferedAheadMs < 10_000L && snapPlayWhenReady) continue
                val windowEndMs = minOf(durationMs, posMs + 180_000L)
                if (windowEndMs - posMs < 30_000L) continue
                val byteStart = contentLength * posMs / durationMs
                val byteEnd = minOf(
                    contentLength,
                    contentLength * windowEndMs / durationMs,
                )
                if (byteEnd <= prefetchEndByte + 4L * 1024L * 1024L) continue
                var cursor = maxOf(byteStart, prefetchEndByte)
                while (cursor < byteEnd && gen == prefetchGen) {
                    if (player == null) break
                    if (snapBufferedMs - snapPosMs < 10_000L &&
                        snapPlayWhenReady
                    ) {
                        break
                    }
                    val slice = minOf(16L * 1024L * 1024L, byteEnd - cursor)
                    // CacheWriter takes a CacheDataSource that
                    // writes to the cache, not the cache itself
                    // (Media3 API); same factory shape as the
                    // player's data source above.
                    val writer = CacheWriter(
                        CacheDataSource.Factory()
                            .setCache(cache)
                            .setUpstreamDataSourceFactory(upstreamFactory)
                            .setFlags(
                                CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR,
                            )
                            .createDataSource(),
                        DataSpec.Builder()
                            .setUri(uri)
                            .setPosition(cursor)
                            .setLength(slice)
                            .build(),
                        null,
                        null,
                    )
                    prefetchWriter = writer
                    try {
                        writer.cache()
                        failCount = 0
                        nextTryAtMs = 0L
                    } catch (t: Throwable) {
                        failCount++
                        val backoffMs = minOf(60_000L, 5_000L shl (failCount - 1).coerceAtMost(3))
                        nextTryAtMs = System.currentTimeMillis() + backoffMs
                        if (gen == prefetchGen) {
                            PlayerLogs.log(
                                "EXO",
                                "disk prefetch failed ($failCount/5): " +
                                    t.javaClass.simpleName,
                            )
                        }
                        break
                    } finally {
                        if (prefetchWriter === writer) prefetchWriter = null
                    }
                    cursor += slice
                    prefetchEndByte = cursor
                }
                if (cursor >= byteEnd) {
                    PlayerLogs.log(
                        "EXO",
                        "disk prefetch banked aheadSec=" +
                            ((windowEndMs - posMs) / 1000L),
                    )
                }
            }
        }
        thread.isDaemon = true
        thread.name = "exo-disk-prefetch"
        thread.setUncaughtExceptionHandler { _, t ->
            PlayerLogs.log(
                "EXO",
                "disk prefetch stopped: ${t.javaClass.simpleName}",
            )
        }
        prefetchThread = thread
        thread.start()
    }

    private fun cancelPrefetch() {
        prefetchGen++
        try {
            prefetchWriter?.cancel()
        } catch (_: Throwable) {
        }
        prefetchWriter = null
        prefetchEndByte = 0L
    }

    // Every seek situation, one place:
    // - in-buffer / small seek: EXACT frame, instant.
    // - far out-of-buffer seek: CLOSEST_SYNC keyframe, so
    //   the host gets one range request at a keyframe
    //   instead of exact-frame decode from far behind
    //   (the MPV far-seek lesson, KING log 2026-12-25).
    // - seek while paused: lands and shows the frame,
    //   stays paused.
    // - seek while buffering: replaces the pending target.
    // - seek after ENDED back into the title: seeks and
    //   resumes if it was playing.
    // - seek before prepare / to 0 / past the end: clamped
    //   and remembered, never lost.
    fun seekTo(targetMs: Long, inBuffer: Boolean, farSeek: Boolean) {
        val exo = player
        if (exo == null || !prepared) {
            pendingSeekMs = maxOf(0L, targetMs)
            return
        }
        val duration = exo.duration
        val clamped = if (duration > 0L) {
            targetMs.coerceIn(0L, duration)
        } else {
            maxOf(0L, targetMs)
        }
        // Explicit setter call: the Java getter is non-null
        // and the setter nullable, so Kotlin exposes
        // seekParameters as a read-only val.
        exo.setSeekParameters(
            if (farSeek && !inBuffer) {
                SeekParameters.CLOSEST_SYNC
            } else {
                SeekParameters.EXACT
            },
        )
        // Far seek: the disk bank window moves with the
        // target; cancel the in-flight slice and let the
        // prefetch loop re-window from the new position.
        if (farSeek && !inBuffer) {
            try {
                prefetchWriter?.cancel()
            } catch (_: Throwable) {
            }
            prefetchEndByte = 0L
        }
        val wasEnded = exo.playbackState == Player.STATE_ENDED
        exo.seekTo(clamped)
        if (wasEnded && clamped < duration) {
            exo.playWhenReady = true
        }
    }

    fun setPlayWhenReady(play: Boolean) {
        player?.playWhenReady = play
    }

    fun applyPrefs(speed: Float, muted: Boolean) {
        val exo = player ?: return
        exo.setPlaybackSpeed(speed.coerceIn(0.25f, 3.0f))
        exo.volume = if (muted) 0f else 1f
    }

    fun positionMs(): Long {
        val exo = player ?: return -1L
        snapPosMs = exo.currentPosition.coerceAtLeast(0L)
        snapPlayWhenReady = exo.playWhenReady
        return snapPosMs
    }

    fun durationMs(): Long {
        val d = player?.duration ?: return -1L
        snapDurationMs = if (d == C.TIME_UNSET) -1L else d
        return snapDurationMs
    }

    fun bufferedMs(): Long {
        val exo = player ?: return -1L
        snapBufferedMs = exo.bufferedPosition.coerceAtLeast(0L)
        return snapBufferedMs
    }

    fun speedBps(): Long {
        if (player == null) return 0L
        val now = android.os.SystemClock.elapsedRealtime()
        val total = rxBytes.get()
        if (lastSpeedAtMs == 0L) {
            lastSpeedAtMs = now
            lastSpeedBytes = total
            return snapSpeedBps
        }
        val dt = now - lastSpeedAtMs
        if (dt >= 400L) {
            val delta = (total - lastSpeedBytes).coerceAtLeast(0L)
            val inst = (delta * 1000L) / dt
            snapSpeedBps = if (snapSpeedBps <= 0L) inst else (snapSpeedBps * 3L + inst * 7L) / 10L
            lastSpeedBytes = total
            lastSpeedAtMs = now
        }
        return snapSpeedBps
    }

    fun playbackState(): Int = player?.playbackState ?: Player.STATE_IDLE

    // Whether the extractor produced a seek map for this
    // source (estimate map counts). Logged on ready/seek
    // so an unseekable container (no cues/index, host
    // without range) is proven from Player Logs, not
    // guessed.
    fun isSeekable(): Boolean = player?.isCurrentWindowSeekable == true

    fun tracks(): Tracks? = player?.currentTracks

    // Panel picks. A null override restores Auto.
    fun selectTrack(type: Int, group: Tracks.Group?, trackIndex: Int) {
        val exo = player ?: return
        val builder = exo.trackSelectionParameters.buildUpon()
        if (type == C.TRACK_TYPE_TEXT) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, group == null)
        }
        if (group == null) {
            builder.clearOverridesOfType(type)
        } else {
            builder.setOverrideForType(
                TrackSelectionOverride(group.mediaTrackGroup, trackIndex),
            )
        }
        exo.trackSelectionParameters = builder.build()
    }

    // Auto quality cap (display/1080p), same rule as MPV:
    // adaptive HLS/DASH must not pull 4K onto a 1080p
    // phone. A manual height pick overrides one track.
    fun setAutoQualityCap(maxHeight: Int) {
        val exo = player ?: return
        // Guard: setting parameters re-fires onTracksChanged,
        // which calls back here -- no-op when already capped.
        val current = exo.trackSelectionParameters
        if (current.maxVideoHeight == maxHeight &&
            current.overrides.keys.none { it.type == C.TRACK_TYPE_VIDEO }
        ) {
            return
        }
        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .setMaxVideoSize(Int.MAX_VALUE, maxHeight)
            .build()
    }

    fun stop() {
        cancelPrefetch()
        resetSpeed()
        val exo = player ?: return
        exo.stop()
        exo.clearMediaItems()
        prepared = false
        pendingSeekMs = -1L
    }

    fun release() {
        // Player exit: stop prefetch and release the player immediately,
        // then wait for the prefetch thread and remove this instance's
        // disk cache off the main thread so exit never stalls or races.
        cancelPrefetch()
        val pf = prefetchThread
        prefetchThread = null
        player?.let { exo ->
            exo.clearVideoSurfaceView(surfaceView)
            exo.release()
        }
        player = null
        playerSwDecoder = null
        prepared = false
        val cacheToRelease = diskCache
        val dirToDelete = diskCacheDir
        val dirName = diskCacheDirName
        diskCache = null
        diskCacheDir = null
        diskCacheDirName = ""
        if (pf != null || cacheToRelease != null || dirToDelete != null) {
            cacheCleanupExec.execute {
                try {
                    pf?.interrupt()
                    pf?.join(22_000L)
                } catch (_: Throwable) {
                }
                try {
                    cacheToRelease?.release()
                } catch (_: Throwable) {
                }
                try {
                    if (pf?.isAlive != true) {
                        dirToDelete?.deleteRecursively()
                        if (dirName.isNotEmpty()) activeCacheDirs.remove(dirName)
                        PlayerLogs.log("EXO", "disk cache deleted")
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }
}
