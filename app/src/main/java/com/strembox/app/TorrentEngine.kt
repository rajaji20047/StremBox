package com.strembox.app

import android.content.Context
import android.net.Uri
import org.libtorrent4j.AlertListener
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.alerts.AddTorrentAlert
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.MetadataReceivedAlert
import org.libtorrent4j.alerts.TorrentErrorAlert
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * Self-contained built-in BitTorrent streaming engine (libtorrent4j + loopback HTTP Range proxy).
 *
 * Design goals:
 * - Lazy: zero threads, sockets, or memory allocated until a magnet: link is actually played.
 * - Isolated: lives entirely in this file; remove cleanly if P2P playback is not wanted.
 * - Clean disk: downloads into cacheDir/torrents/ and wipes all data on stop/destroy.
 * - Safe proxy: binds strictly to 127.0.0.1 ephemeral port with a random per-session path token.
 */
object TorrentEngine {

    private val VIDEO_EXTS = setOf(
        "mkv", "mp4", "m4v", "avi", "webm", "mov", "ts", "wmv", "flv", "mpg", "mpeg",
    )

    private val FALLBACK_TRACKERS = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://explodie.org:6969/announce",
        "udp://exodus.desync.com:6969/announce",
    )

    private val sessionLock = Any()
    private val genCounter = AtomicInteger(0)
    private val lastStatusAtMs = AtomicLong(0L)

    @Volatile private var activeGen = 0
    @Volatile private var activeMagnet = ""
    @Volatile private var activeHttpUrl = ""
    @Volatile private var session: SessionManager? = null
    @Volatile private var listener: AlertListener? = null
    @Volatile private var handle: TorrentHandle? = null
    @Volatile private var torrentInfo: TorrentInfo? = null
    @Volatile private var saveDir: File? = null
    @Volatile private var targetFile: File? = null
    @Volatile private var fileIndex = -1
    @Volatile private var fileOffset = 0L
    @Volatile private var fileSize = 0L
    @Volatile private var firstPiece = 0
    @Volatile private var lastPiece = 0
    @Volatile private var pieceLength = 0L
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var proxyToken = ""
    private var proxyPool: java.util.concurrent.ExecutorService? = null

    private val proxyReady = AtomicBoolean(false)
    private val cleanupExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "torrent-cleanup").apply { isDaemon = true }
    }

    private fun torrentsRoot(ctx: Context): File = File(ctx.cacheDir, "torrents")

    fun isMagnet(url: String?): Boolean =
        url != null && url.trim().startsWith("magnet:", ignoreCase = true)

    fun activeProxyUrlFor(magnet: String): String? =
        if (activeMagnet == magnet && activeHttpUrl.isNotBlank() && proxyReady.get()) activeHttpUrl else null

    /**
     * Start streaming a magnet URI. All callbacks run on background threads; caller posts to UI.
     */
    fun start(
        ctx: Context,
        rawMagnet: String,
        onStatus: (String) -> Unit,
        onReady: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        val magnet = augmentTrackers(rawMagnet.trim())
        val requestedIdx = parseSelectOnlyIndex(rawMagnet)
        val gen = genCounter.incrementAndGet()
        activeGen = gen
        val appCtx = ctx.applicationContext

        Thread({
            try {
                // Tear down any previous session and stale cache first.
                stopLocked(appCtx, onlyIfGen = -1, deleteRoot = true)
                if (gen != activeGen) return@Thread

                val root = torrentsRoot(appCtx).apply { mkdirs() }
                val workDir = File(root, "s$gen").apply { mkdirs() }
                saveDir = workDir
                activeMagnet = rawMagnet
                proxyReady.set(false)
                lastStatusAtMs.set(0L)

                onStatus("Starting P2P engine…")

                val settings = SettingsPack.defaultSettings().apply {
                    setEnableDht(true)
                    setEnableLsd(true)
                    connectionsLimit(80)
                    activeDownloads(2)
                    activeLimit(4)
                    uploadRateLimit(256 * 1024)
                    alertQueueSize(500)
                }
                val params = SessionParams(settings).apply {
                    // POSIX disk I/O keeps RSS low and ensures pieces are immediately readable.
                    setPosixDiskIO()
                }
                val sm = SessionManager()
                val readyFired = AtomicBoolean(false)
                val failed = AtomicBoolean(false)
                val al = object : AlertListener {
                    override fun types(): IntArray = intArrayOf(
                        AlertType.ADD_TORRENT.swig(),
                        AlertType.METADATA_RECEIVED.swig(),
                        AlertType.TORRENT_ERROR.swig(),
                    )

                    override fun alert(alert: Alert<*>) {
                        if (gen != activeGen) return
                        when (alert) {
                            is AddTorrentAlert -> {
                                val err = alert.error()
                                if (err.isError) {
                                    if (failed.compareAndSet(false, true)) {
                                        PlayerLogs.log("TORRENT", "add error: ${err.message}")
                                        onError("Torrent error: ${err.message}")
                                    }
                                    return
                                }
                                handle = alert.handle()
                                PlayerLogs.log("TORRENT", "magnet added, waiting metadata")
                            }
                            is MetadataReceivedAlert -> {
                                if (!readyFired.compareAndSet(false, true)) return
                                val h = alert.handle()
                                handle = h
                                try {
                                    val info = h.torrentFile() ?: error("Empty torrent metadata")
                                    val localUrl = setupFileAndProxy(gen, h, info, workDir, requestedIdx)
                                    activeHttpUrl = localUrl
                                    proxyReady.set(true)
                                    PlayerLogs.log(
                                        "TORRENT",
                                        "ready fileIdx=$fileIndex sizeMb=${fileSize / (1024 * 1024)} " +
                                            "pieces=${lastPiece - firstPiece + 1}",
                                    )
                                    onReady(localUrl)
                                } catch (t: Throwable) {
                                    failed.set(true)
                                    PlayerLogs.log("TORRENT", "metadata setup fail: ${t.message}")
                                    onError(t.message ?: "Torrent metadata failed")
                                }
                            }
                            is TorrentErrorAlert -> {
                                PlayerLogs.log("TORRENT", "error: ${alert.error().message}")
                            }
                        }
                    }
                }

                synchronized(sessionLock) {
                    if (gen != activeGen) return@Thread
                    session = sm
                    listener = al
                    sm.addListener(al)
                    sm.start(params)
                    sm.download(magnet, workDir, TorrentFlags.SEQUENTIAL_DOWNLOAD)
                }

                // Poll status and enforce a 75s metadata deadline.
                val metaStart = System.currentTimeMillis()
                while (gen == activeGen && !failed.get()) {
                    val h = handle
                    val st = runCatching { h?.status() }.getOrNull()
                    if (st != null) {
                        val now = System.currentTimeMillis()
                        if (now - lastStatusAtMs.get() >= 1500L) {
                            lastStatusAtMs.set(now)
                            val rateKb = st.downloadPayloadRate() / 1024
                            val speed = if (rateKb >= 1024) {
                                String.format(Locale.US, "%.1f MB/s", rateKb / 1024.0)
                            } else {
                                "$rateKb KB/s"
                            }
                            val msg = if (!readyFired.get()) {
                                "Fetching metadata · ${st.numPeers()} peers"
                            } else {
                                "P2P · $speed · ${st.numPeers()} peers (${st.numSeeds()} seeds)"
                            }
                            onStatus(msg)
                        }
                    }
                    if (!readyFired.get() && System.currentTimeMillis() - metaStart > 75_000L) {
                        if (failed.compareAndSet(false, true)) {
                            PlayerLogs.log("TORRENT", "metadata timeout after 75s")
                            onError("Torrent metadata timed out — try another source")
                        }
                        break
                    }
                    Thread.sleep(500L)
                }
            } catch (t: InterruptedException) {
                // Stopped normally.
            } catch (t: Throwable) {
                if (gen == activeGen) {
                    PlayerLogs.log("TORRENT", "start fail: ${t.javaClass.simpleName}: ${t.message}")
                    onError("P2P error: ${t.message ?: t.javaClass.simpleName}")
                }
            }
        }, "torrent-start-$gen").apply {
            isDaemon = true
            start()
        }
    }

    private fun setupFileAndProxy(
        gen: Int,
        h: TorrentHandle,
        info: TorrentInfo,
        workDir: File,
        requestedIdx: Int?,
    ): String {
        val fs = info.files()
        val count = fs.numFiles()
        require(count > 0) { "Torrent has no files" }

        val picked = pickVideoFileIndex(info, requestedIdx)
        val rawPath = fs.filePath(picked)
        val resolved = File(workDir, rawPath)
        val rootCanon = workDir.canonicalPath
        val fileCanon = resolved.canonicalPath
        require(fileCanon == rootCanon || fileCanon.startsWith(rootCanon + File.separator)) {
            "Invalid file path in torrent"
        }

        val size = fs.fileSize(picked)
        require(size > 0L) { "Selected torrent file is empty" }
        val offset = fs.fileOffset(picked)
        val pLen = info.pieceLength().toLong()
        require(pLen > 0L) { "Invalid piece length" }

        val fPiece = (offset / pLen).toInt()
        val lPiece = ((offset + size - 1L) / pLen).toInt()

        torrentInfo = info
        fileIndex = picked
        targetFile = resolved
        fileOffset = offset
        fileSize = size
        pieceLength = pLen
        firstPiece = fPiece
        lastPiece = lPiece

        // Download only the selected video file.
        val prios = Array(count) { i -> if (i == picked) Priority.DEFAULT else Priority.IGNORE }
        h.prioritizeFiles(prios)
        h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        runCatching { h.resume() }

        // Warm head (headers/first frames) + tail (MKV cues / MP4 moov atom) pieces immediately.
        for (p in fPiece..min(fPiece + 5, lPiece)) {
            runCatching {
                h.piecePriority(p, Priority.TOP_PRIORITY)
                h.setPieceDeadline(p, (p - fPiece) * 200)
            }
        }
        for (p in max(fPiece, lPiece - 1)..lPiece) {
            runCatching {
                h.piecePriority(p, Priority.TOP_PRIORITY)
                h.setPieceDeadline(p, 500)
            }
        }

        // Start loopback HTTP Range proxy.
        val token = UUID.randomUUID().toString().replace("-", "")
        val ext = resolved.extension.lowercase(Locale.ROOT).takeIf { it in VIDEO_EXTS } ?: "mkv"
        val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newFixedThreadPool(6) { r ->
            Thread(r, "torrent-http").apply { isDaemon = true }
        }
        proxyToken = token
        serverSocket = ss
        proxyPool = pool

        val acceptThread = Thread({
            while (gen == activeGen && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
                try {
                    pool.execute { handleHttpClient(gen, client, token, ext) }
                } catch (_: Throwable) {
                    runCatching { client.close() }
                }
            }
        }, "torrent-accept-$gen").apply {
            isDaemon = true
            start()
        }
        acceptThread.priority = Thread.NORM_PRIORITY

        return "http://127.0.0.1:${ss.localPort}/t/$token/video.$ext"
    }

    private fun handleHttpClient(gen: Int, socket: Socket, expectedToken: String, ext: String) {
        socket.use { s ->
            try {
                s.soTimeout = 15_000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase(Locale.ROOT)
                val path = parts[1].substringBefore('?')
                if (method != "GET" && method != "HEAD") return
                if (!path.startsWith("/t/$expectedToken/")) {
                    s.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    return
                }

                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    }
                }

                val total = fileSize
                if (total <= 0L) return

                var start = 0L
                var end = total - 1L
                var isPartial = false

                if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
                    val spec = rangeHeader.substring(6).substringBefore(',').trim()
                    val dash = spec.indexOf('-')
                    if (dash >= 0) {
                        val sPart = spec.substring(0, dash).trim()
                        val ePart = spec.substring(dash + 1).trim()
                        if (sPart.isEmpty() && ePart.isNotEmpty()) {
                            val suffix = ePart.toLongOrNull() ?: 0L
                            start = max(0L, total - suffix)
                        } else {
                            start = sPart.toLongOrNull() ?: 0L
                            if (ePart.isNotEmpty()) end = min(total - 1L, ePart.toLongOrNull() ?: (total - 1L))
                        }
                        isPartial = true
                    }
                }

                if (start >= total || start > end || start < 0L) {
                    val resp = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$total\r\n" +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n"
                    s.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                    return
                }

                val len = end - start + 1L
                val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
                val header = buildString {
                    append(if (isPartial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                    append("Content-Type: ${mimeForExt(ext)}\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Length: $len\r\n")
                    if (isPartial) append("Content-Range: bytes $start-$end/$total\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(header.toByteArray(Charsets.ISO_8859_1))
                out.flush()
                if (method == "HEAD") return

                streamRange(gen, s, out, start, len)
            } catch (_: Throwable) {
                // Client disconnected during seek/close.
            }
        }
    }

    private fun streamRange(gen: Int, socket: Socket, out: BufferedOutputStream, startPos: Long, totalBytes: Long) {
        val info = torrentInfo ?: return
        val h = handle ?: return
        val file = targetFile ?: return
        val pLen = pieceLength
        val fOff = fileOffset
        val lPiece = lastPiece

        var pos = startPos
        var remaining = totalBytes
        val buf = ByteArray(64 * 1024)
        var raf: RandomAccessFile? = null
        var lastPrioPiece = -1

        try {
            while (remaining > 0L && gen == activeGen && !socket.isClosed) {
                val absPos = fOff + pos
                val pIdx = (absPos / pLen).toInt()
                if (pIdx != lastPrioPiece) {
                    prioritizeWindow(h, pIdx, lPiece)
                    lastPrioPiece = pIdx
                }

                if (!waitForPiece(gen, socket, h, file, pIdx)) break

                if (raf == null) {
                    raf = RandomAccessFile(file, "r")
                }
                val pieceStartAbs = pIdx.toLong() * pLen
                val pieceEndAbs = min(pieceStartAbs + info.pieceSize(pIdx).toLong(), fOff + fileSize)
                val leftInPiece = max(1L, pieceEndAbs - absPos)
                val toRead = min(remaining, min(leftInPiece, buf.size.toLong())).toInt()

                raf.seek(pos)
                val n = raf.read(buf, 0, toRead)
                if (n <= 0) {
                    Thread.sleep(100L)
                    continue
                }
                out.write(buf, 0, n)
                pos += n
                remaining -= n
                if (remaining == 0L || n < buf.size) out.flush()
            }
            out.flush()
        } finally {
            runCatching { raf?.close() }
        }
    }

    private fun prioritizeWindow(h: TorrentHandle, curPiece: Int, maxPiece: Int) {
        val topEnd = min(curPiece + 3, maxPiece)
        for (p in curPiece..topEnd) {
            if (!runCatching { h.havePiece(p) }.getOrDefault(true)) {
                runCatching {
                    h.piecePriority(p, Priority.TOP_PRIORITY)
                    h.setPieceDeadline(p, (p - curPiece) * 200)
                }
            }
        }
        val warmEnd = min(curPiece + 14, maxPiece)
        for (p in (topEnd + 1)..warmEnd) {
            if (!runCatching { h.havePiece(p) }.getOrDefault(true)) {
                runCatching { h.piecePriority(p, Priority.SIX) }
            }
        }
    }

    private fun waitForPiece(gen: Int, socket: Socket, h: TorrentHandle, file: File, pieceIdx: Int): Boolean {
        var lastBump = 0L
        while (gen == activeGen && !socket.isClosed) {
            val hasPiece = runCatching { h.havePiece(pieceIdx) }.getOrDefault(false)
            if (hasPiece && file.isFile) return true
            val now = System.currentTimeMillis()
            if (now - lastBump >= 2000L) {
                lastBump = now
                runCatching {
                    h.piecePriority(pieceIdx, Priority.TOP_PRIORITY)
                    h.setPieceDeadline(pieceIdx, 0)
                }
            }
            Thread.sleep(120L)
        }
        return false
    }

    private fun pickVideoFileIndex(info: TorrentInfo, requestedIdx: Int?): Int {
        val fs = info.files()
        val count = fs.numFiles()
        if (requestedIdx != null && requestedIdx in 0 until count) {
            val name = fs.fileName(requestedIdx).lowercase(Locale.ROOT)
            val ext = name.substringAfterLast('.', "")
            if (ext in VIDEO_EXTS && fs.fileSize(requestedIdx) > 1024L * 1024L) {
                return requestedIdx
            }
        }
        var bestVideo = -1
        var bestVideoSize = -1L
        var bestAny = 0
        var bestAnySize = -1L
        for (i in 0 until count) {
            val sz = fs.fileSize(i)
            if (sz > bestAnySize) {
                bestAnySize = sz
                bestAny = i
            }
            val ext = fs.fileName(i).lowercase(Locale.ROOT).substringAfterLast('.', "")
            if (ext in VIDEO_EXTS && sz > bestVideoSize) {
                bestVideoSize = sz
                bestVideo = i
            }
        }
        return if (bestVideo >= 0) bestVideo else bestAny
    }

    private fun parseSelectOnlyIndex(magnet: String): Int? = runCatching {
        val q = magnet.substringAfter('?', "")
        if (q.isEmpty()) return@runCatching null
        for (part in q.split('&')) {
            if (part.startsWith("so=", ignoreCase = true)) {
                val raw = Uri.decode(part.substring(3)).substringBefore(',').substringBefore('-').trim()
                return@runCatching raw.toIntOrNull()
            }
        }
        null
    }.getOrNull()

    private fun augmentTrackers(magnet: String): String {
        val trCount = magnet.split("&tr=").size - 1
        if (trCount >= 3) return magnet
        val sb = StringBuilder(magnet)
        for (tr in FALLBACK_TRACKERS) {
            if (!magnet.contains(Uri.encode(tr)) && !magnet.contains(tr)) {
                sb.append("&tr=").append(Uri.encode(tr))
            }
        }
        return sb.toString()
    }

    private fun mimeForExt(ext: String): String = when (ext) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "ts" -> "video/mp2t"
        else -> "video/x-matroska"
    }

    /** Non-blocking cleanup for onDestroy() / source switches. */
    fun stopAsync(ctx: Context) {
        val appCtx = ctx.applicationContext
        val stopGen = genCounter.incrementAndGet()
        activeGen = stopGen
        proxyReady.set(false)
        activeMagnet = ""
        activeHttpUrl = ""
        cleanupExec.execute {
            stopLocked(appCtx, onlyIfGen = stopGen, deleteRoot = true)
        }
    }

    private fun stopLocked(ctx: Context, onlyIfGen: Int, deleteRoot: Boolean) {
        synchronized(sessionLock) {
            if (onlyIfGen > 0 && activeGen != onlyIfGen) return
            proxyReady.set(false)
            activeHttpUrl = ""
            activeMagnet = ""

            runCatching { serverSocket?.close() }
            serverSocket = null
            runCatching { proxyPool?.shutdownNow() }
            proxyPool = null

            val sm = session
            val al = listener
            val h = handle
            session = null
            listener = null
            handle = null
            torrentInfo = null
            targetFile = null
            fileIndex = -1
            fileSize = 0L

            if (sm != null) {
                if (al != null) runCatching { sm.removeListener(al) }
                if (h != null && runCatching { h.isValid }.getOrDefault(false)) {
                    runCatching { sm.remove(h, SessionHandle.DELETE_FILES) }
                }
                runCatching { sm.stop() }
            }
            if (deleteRoot) {
                runCatching { torrentsRoot(ctx).deleteRecursively() }
            }
            saveDir = null
        }
    }
}
