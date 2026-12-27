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
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.DecoderManager
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.DecoderMode
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory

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

    private var player: ExoPlayer? = null
    private var pendingSeekMs = -1L
    private var prepared = false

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
    // A container with no index at all (e.g. MKV without
    // cues) is still unseekable in Exo -- that is logged
    // via isSeekable() instead of guessed around.
    private val extractorsFactory = DefaultExtractorsFactory()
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
        player?.let { return it }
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
        // Seek-friendly buffer: a healthy forward bank so
        // in-buffer seeks land instantly, plus a retained
        // back buffer so small backward seeks do not
        // re-download. Time thresholds win over byte size
        // so a high-bitrate source still banks seconds,
        // not just megabytes.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 50_000, 1_500, 3_000)
            .setBackBuffer(10_000, true)
            .setTargetBufferBytes(48 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(true)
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
        val exo = ensurePlayer(swDecoder)
        // MPV network-timeout=20 benchmark: a dead seek
        // range request must fail into the retry policy in
        // 20s of no data, not hang on the shared client's
        // longer read timeout. Range requests themselves
        // are Exo's own (seek load = Range header; a host
        // answering 200 instead of 206 is skipped forward
        // by the data source).
        val httpFactory = OkHttpDataSource.Factory(DnsSettings.client(ctx))
            .setUserAgent(userAgent)
            .setDefaultRequestProperties(headers)
            .setConnectTimeoutMillis(15_000)
            .setReadTimeoutMillis(20_000)
        val dataSourceFactory = DefaultDataSource.Factory(ctx, httpFactory)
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
        exo.setMediaSource(
            DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
                .setLoadErrorHandlingPolicy(loadErrorPolicy)
                .createMediaSource(item),
            maxOf(0L, startMs),
        )
        pendingSeekMs = -1L
        prepared = true
        exo.playWhenReady = playWhenReady
        exo.prepare()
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

    fun positionMs(): Long = player?.currentPosition?.coerceAtLeast(0L) ?: -1L

    fun durationMs(): Long {
        val d = player?.duration ?: return -1L
        return if (d == C.TIME_UNSET) -1L else d
    }

    fun bufferedMs(): Long = player?.bufferedPosition?.coerceAtLeast(0L) ?: -1L

    fun playbackState(): Int = player?.playbackState ?: Player.STATE_IDLE

    // Whether the extractor produced a seek map for this
    // source. Logged on ready/seek so an unseekable
    // container (no cues/index, host without range) is
    // proven from Player Logs, not guessed.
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
        val exo = player ?: return
        exo.stop()
        exo.clearMediaItems()
        prepared = false
        pendingSeekMs = -1L
    }

    fun release() {
        player?.let { exo ->
            exo.clearVideoSurfaceView(surfaceView)
            exo.release()
        }
        player = null
        prepared = false
    }
}
