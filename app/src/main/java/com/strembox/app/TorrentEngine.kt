package com.strembox.app

import android.content.Context
import android.net.Uri
import org.libtorrent4j.AlertListener
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.math.max
import kotlin.math.min

/**
 * Self-contained built-in BitTorrent streaming engine (libtorrent4j + loopback HTTP Range proxy).
 *
 * Safety & perf invariants:
 * - Never stores TorrentHandle returned from AlertListener (alert.handle() is a borrowed SWIG
 *   pointer into libtorrent's recycled alert queue buffer). Only infoHashHex is stored; handles
 *   are looked up via owned sm.find(Sha1Hash.parseHex(hex)).
 * - Keeps SessionManager + DHT warm across magnet-to-magnet switches/reconnects; only stops the
 *   session on PlayerActivity.onDestroy() or when switching back to an HTTP stream.
 * - Copies TorrentInfo metadata into pure Kotlin primitives inside MetadataReceivedAlert.
 * - Uses ReentrantReadWriteLock with non-blocking tryLock() inside AlertListener so teardown can
 *   never deadlock alertsLoop.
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
        "http://tracker.opentrackr.org:1337/announce",
        "http://tracker.bt4g.com:2095/announce",
    )

    private class TorrentTask(
        val gen: Int,
        val workDir: File,
        val active: AtomicBoolean = AtomicBoolean(true),
        @Volatile var listener: AlertListener? = null,
        @Volatile var infoHashHex: String = "",
        @Volatile var serverSocket: ServerSocket? = null,
        @Volatile var proxyPool: ExecutorService? = null,
        @Volatile var targetFile: File? = null,
        @Volatile var fileIndex: Int = -1,
        @Volatile var fileOffset: Long = 0L,
        @Volatile var fileSize: Long = 0L,
        @Volatile var pieceLength: Long = 0L,
        @Volatile var numPieces: Int = 0,
        @Volatile var firstPiece: Int = 0,
        @Volatile var lastPiece: Int = 0,
        @Volatile var lastPieceSize: Int = 0,
    ) {
        fun pieceSize(idx: Int): Long =
            if (idx == numPieces - 1 && lastPieceSize > 0) lastPieceSize.toLong() else pieceLength

        fun findHandleLocked(sm: SessionManager): TorrentHandle? {
            val hex = infoHashHex
            if (hex.isBlank()) return null
            val h = runCatching { sm.find(Sha1Hash.parseHex(hex)) }.getOrNull() ?: return null
            return if (runCatching { h.isValid }.getOrDefault(false)) h else null
        }
    }

    private val lifecycleLock = Any()
    private val smLock = ReentrantReadWriteLock()
    private val genCounter = AtomicInteger(0)
    private val lastStatusAtMs = AtomicLong(0L)
    private val lastLogAtMs = AtomicLong(0L)

    @Volatile private var activeGen = 0
    @Volatile private var sharedSm: SessionManager? = null
    @Volatile private var activeTask: TorrentTask? = null
    @Volatile private var activeMagnet = ""
    @Volatile private var activeHttpUrl = ""
    @Volatile private var lastDownloadRateBps = 0L
    private val proxyReady = AtomicBoolean(false)

    private val cleanupExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "torrent-cleanup").apply { isDaemon = true }
    }

    private fun torrentsRoot(ctx: Context): File = File(ctx.cacheDir, "torrents")

    fun isMagnet(url: String?): Boolean =
        url != null && url.trim().startsWith("magnet:", ignoreCase = true)

    fun activeProxyUrlFor(magnet: String): String? =
        if (activeMagnet == magnet && activeHttpUrl.isNotBlank() && proxyReady.get()) activeHttpUrl else null

    fun activeDownloadRateBps(): Long =
        if (activeTask?.active?.get() == true) lastDownloadRateBps else 0L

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
                val root = torrentsRoot(appCtx).apply { mkdirs() }
                val workDir = File(root, "s$gen").apply { mkdirs() }
                val task = TorrentTask(gen = gen, workDir = workDir)

                val prevTask: TorrentTask?
                synchronized(lifecycleLock) {
                    if (gen != activeGen) return@Thread
                    prevTask = activeTask
                    activeTask = task
                    activeMagnet = rawMagnet
                    activeHttpUrl = ""
                    proxyReady.set(false)
                }
                lastStatusAtMs.set(0L)
                lastLogAtMs.set(0L)

                // Shut down previous proxy and remove old torrent, keeping SessionManager + DHT warm.
                prevTask?.let { detachTask(it, keepSession = true) }
                if (gen != activeGen) return@Thread

                onStatus("Connecting to P2P swarm…")

                val readyFired = AtomicBoolean(false)
                val failed = AtomicBoolean(false)
                val zeroPeerWarned = AtomicBoolean(false)
                val al = object : AlertListener {
                    override fun types(): IntArray = intArrayOf(
                        AlertType.ADD_TORRENT.swig(),
                        AlertType.METADATA_RECEIVED.swig(),
                        AlertType.TORRENT_ERROR.swig(),
                    )

                    override fun alert(alert: Alert<*>) {
                        if (gen != activeGen || !task.active.get()) return
                        // Non-blocking tryLock so alertsLoop can never deadlock SessionManager.stop().
                        if (!smLock.readLock().tryLock()) return
                        try {
                            val sm = sharedSm ?: return
                            if (gen != activeGen || !task.active.get()) return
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
                                    val hex = runCatching { alert.handle().infoHash().toHex() }.getOrNull().orEmpty()
                                    if (hex.isNotBlank()) task.infoHashHex = hex
                                    PlayerLogs.log("TORRENT", "magnet added hash=${hex.take(8)}, waiting metadata")
                                }
                                is MetadataReceivedAlert -> {
                                    if (!readyFired.compareAndSet(false, true)) return
                                    try {
                                        val hex = runCatching { alert.handle().infoHash().toHex() }.getOrNull().orEmpty()
                                        if (hex.isNotBlank()) task.infoHashHex = hex
                                        val ownedHandle = task.findHandleLocked(sm)
                                            ?: error("Torrent handle unavailable")
                                        val info = ownedHandle.torrentFile()
                                            ?: error("Empty torrent metadata")
                                        val localUrl = setupFileAndProxy(task, ownedHandle, info, requestedIdx)
                                        if (gen != activeGen || !task.active.get()) return
                                        activeHttpUrl = localUrl
                                        proxyReady.set(true)
                                        PlayerLogs.log(
                                            "TORRENT",
                                            "ready fileIdx=${task.fileIndex} sizeMb=${task.fileSize / (1024 * 1024)} " +
                                                "pieces=${task.lastPiece - task.firstPiece + 1}",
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
                        } catch (t: Throwable) {
                            PlayerLogs.log("TORRENT", "alert err: ${t.javaClass.simpleName}: ${t.message}")
                        } finally {
                            smLock.readLock().unlock()
                        }
                    }
                }

                val sm: SessionManager
                smLock.writeLock().lock()
                try {
                    if (gen != activeGen || !task.active.get()) return@Thread
                    var existing = sharedSm
                    if (existing == null || !runCatching { existing.isRunning }.getOrDefault(false)) {
                        val settings = SettingsPack.defaultSettings().apply {
                            setEnableDht(true)
                            setEnableLsd(true)
                            connectionsLimit(120)
                            activeDhtLimit(120)
                            activeTrackerLimit(20)
                            activeDownloads(2)
                            activeLimit(4)
                            uploadRateLimit(256 * 1024)
                            alertQueueSize(500)
                        }
                        val params = SessionParams(settings).apply {
                            // POSIX disk I/O avoids mmap/FUSE crashes and keeps pieces readable right away.
                            setPosixDiskIO()
                        }
                        existing = SessionManager()
                        existing.start(params)
                        sharedSm = existing
                        PlayerLogs.log("TORRENT", "session started (warm DHT)")
                    }
                    sm = existing
                    task.listener = al
                    sm.addListener(al)
                    sm.download(magnet, workDir, TorrentFlags.SEQUENTIAL_DOWNLOAD)
                } finally {
                    smLock.writeLock().unlock()
                }

                // Poll status safely using owned handle lookup under readLock.
                val metaStart = System.currentTimeMillis()
                while (gen == activeGen && task.active.get() && !failed.get()) {
                    var peers = 0
                    var seeds = 0
                    var rateKb = 0
                    var dhtNodes = 0L
                    var stateName = ""
                    var hasHash = false
                    var gotStatus = false

                    if (smLock.readLock().tryLock()) {
                        try {
                            if (gen == activeGen && task.active.get()) {
                                hasHash = task.infoHashHex.isNotBlank()
                                dhtNodes = runCatching { sm.dhtNodes() }.getOrDefault(0L)
                                val st = task.findHandleLocked(sm)?.let { h ->
                                    runCatching { h.status() }.getOrNull()
                                }
                                if (st != null) {
                                    peers = st.numPeers()
                                    seeds = st.numSeeds()
                                    val rateBps = st.downloadPayloadRate().toLong().coerceAtLeast(0L)
                                    lastDownloadRateBps = rateBps
                                    rateKb = (rateBps / 1024L).toInt()
                                    stateName = st.state()?.name.orEmpty()
                                    gotStatus = true
                                }
                            }
                        } finally {
                            smLock.readLock().unlock()
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (gotStatus && now - lastStatusAtMs.get() >= 1800L) {
                        lastStatusAtMs.set(now)
                        val speed = if (rateKb >= 1024) {
                            String.format(Locale.US, "%.1f MB/s", rateKb / 1024.0)
                        } else {
                            "$rateKb KB/s"
                        }
                        val msg = if (!readyFired.get()) {
                            "Fetching metadata · $peers peers · DHT $dhtNodes"
                        } else {
                            "P2P · $speed · $peers peers ($seeds seeds)"
                        }
                        onStatus(msg)
                    }
                    if (hasHash && !readyFired.get() && now - lastLogAtMs.get() >= 5000L) {
                        lastLogAtMs.set(now)
                        PlayerLogs.log(
                            "TORRENT",
                            "waiting meta peers=$peers seeds=$seeds dht=$dhtNodes state=$stateName",
                        )
                    }
                    val elapsed = now - metaStart
                    if (!readyFired.get() && elapsed > 35_000L && dhtNodes >= 50L && peers == 0 &&
                        zeroPeerWarned.compareAndSet(false, true)
                    ) {
                        onStatus("0 peers found — try another source")
                    }
                    if (!readyFired.get() && elapsed > 60_000L) {
                        if (failed.compareAndSet(false, true)) {
                            PlayerLogs.log("TORRENT", "metadata timeout peers=$peers dht=$dhtNodes")
                            onError("Torrent metadata timed out — try another source")
                        }
                        break
                    }
                    Thread.sleep(500L)
                }
            } catch (_: InterruptedException) {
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

    /** Caller holds smLock.readLock(). */
    private fun setupFileAndProxy(
        task: TorrentTask,
        h: TorrentHandle,
        info: TorrentInfo,
        requestedIdx: Int?,
    ): String {
        val fs = info.files()
        val count = fs.numFiles()
        require(count > 0) { "Torrent has no files" }

        val picked = pickVideoFileIndex(info, requestedIdx)
        val rawPath = fs.filePath(picked)
        val resolved = File(task.workDir, rawPath)
        val rootCanon = task.workDir.canonicalPath
        val fileCanon = resolved.canonicalPath
        require(fileCanon == rootCanon || fileCanon.startsWith(rootCanon + File.separator)) {
            "Invalid file path in torrent"
        }

        val size = fs.fileSize(picked)
        require(size > 0L) { "Selected torrent file is empty" }
        val offset = fs.fileOffset(picked)
        val pLen = info.pieceLength().toLong()
        val nPieces = info.numPieces()
        require(pLen > 0L && nPieces > 0) { "Invalid piece metadata" }

        val fPiece = (offset / pLen).toInt()
        val lPiece = ((offset + size - 1L) / pLen).toInt()
        val tailPieceSize = info.pieceSize(nPieces - 1)

        // Store pure Kotlin primitives only (never keep TorrentInfo native pointer across threads).
        task.fileIndex = picked
        task.targetFile = resolved
        task.fileOffset = offset
        task.fileSize = size
        task.pieceLength = pLen
        task.numPieces = nPieces
        task.firstPiece = fPiece
        task.lastPiece = lPiece
        task.lastPieceSize = tailPieceSize

        // Download only the selected video file.
        val prios = Array(count) { i -> if (i == picked) Priority.DEFAULT else Priority.IGNORE }
        h.prioritizeFiles(prios)
        h.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
        runCatching { h.resume() }

        // Warm head (headers/first frames) + tail (MKV cues / MP4 moov atom) pieces immediately.
        for (p in fPiece..min(fPiece + 7, lPiece)) {
            runCatching {
                h.piecePriority(p, Priority.TOP_PRIORITY)
                h.setPieceDeadline(p, (p - fPiece) * 100)
            }
        }
        for (p in max(fPiece, lPiece - 1)..lPiece) {
            runCatching {
                h.piecePriority(p, Priority.TOP_PRIORITY)
                h.setPieceDeadline(p, 250)
            }
        }

        // Start loopback HTTP Range proxy.
        val token = UUID.randomUUID().toString().replace("-", "")
        val ext = resolved.extension.lowercase(Locale.ROOT).takeIf { it in VIDEO_EXTS } ?: "mkv"
        val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newFixedThreadPool(6) { r ->
            Thread(r, "torrent-http").apply { isDaemon = true }
        }
        task.serverSocket = ss
        task.proxyPool = pool

        Thread({
            while (task.gen == activeGen && task.active.get() && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
                try {
                    pool.execute { handleHttpClient(task, client, token, ext) }
                } catch (_: Throwable) {
                    runCatching { client.close() }
                }
            }
        }, "torrent-accept-${task.gen}").apply {
            isDaemon = true
            start()
        }

        return "http://127.0.0.1:${ss.localPort}/t/$token/video.$ext"
    }

    private fun handleHttpClient(task: TorrentTask, socket: Socket, expectedToken: String, ext: String) {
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
                    s.getOutputStream().write(
                        "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(),
                    )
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

                val total = task.fileSize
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

                streamRange(task, s, out, start, len)
            } catch (_: Throwable) {
                // Client disconnected during seek/close.
            }
        }
    }

    private fun streamRange(
        task: TorrentTask,
        socket: Socket,
        out: BufferedOutputStream,
        startPos: Long,
        totalBytes: Long,
    ) {
        val file = task.targetFile ?: return
        val pLen = task.pieceLength
        val fOff = task.fileOffset
        val totalSize = task.fileSize
        val lPiece = task.lastPiece

        var pos = startPos
        var remaining = totalBytes
        val buf = ByteArray(128 * 1024)
        var raf: RandomAccessFile? = null
        var lastPrioPiece = -1

        try {
            while (remaining > 0L && task.gen == activeGen && task.active.get() && !socket.isClosed) {
                val absPos = fOff + pos
                val pIdx = (absPos / pLen).toInt()
                if (pIdx != lastPrioPiece) {
                    prioritizeWindow(task, pIdx, lPiece)
                    lastPrioPiece = pIdx
                }

                if (!waitForPiece(task, socket, file, pIdx)) break

                if (raf == null) {
                    raf = RandomAccessFile(file, "r")
                }
                val pieceStartAbs = pIdx.toLong() * pLen
                val pieceEndAbs = min(pieceStartAbs + task.pieceSize(pIdx), fOff + totalSize)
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

    private fun prioritizeWindow(task: TorrentTask, curPiece: Int, maxPiece: Int) {
        smLock.readLock().lock()
        try {
            val sm = sharedSm ?: return
            if (task.gen != activeGen || !task.active.get()) return
            val h = task.findHandleLocked(sm) ?: return
            val topEnd = min(curPiece + 5, maxPiece)
            for (p in curPiece..topEnd) {
                if (!runCatching { h.havePiece(p) }.getOrDefault(true)) {
                    runCatching {
                        h.piecePriority(p, Priority.TOP_PRIORITY)
                        h.setPieceDeadline(p, (p - curPiece) * 180)
                    }
                }
            }
            val warmEnd = min(curPiece + 20, maxPiece)
            for (p in (topEnd + 1)..warmEnd) {
                if (!runCatching { h.havePiece(p) }.getOrDefault(true)) {
                    runCatching { h.piecePriority(p, Priority.SIX) }
                }
            }
        } finally {
            smLock.readLock().unlock()
        }
    }

    private fun isClientGone(socket: Socket): Boolean {
        if (socket.isClosed || socket.isInputShutdown || socket.isOutputShutdown) return true
        return try {
            val prev = socket.soTimeout
            socket.soTimeout = 1
            try {
                socket.getInputStream().read() == -1
            } finally {
                runCatching { socket.soTimeout = prev }
            }
        } catch (_: java.net.SocketTimeoutException) {
            false
        } catch (_: java.io.IOException) {
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun waitForPiece(task: TorrentTask, socket: Socket, file: File, pieceIdx: Int): Boolean {
        var lastBump = 0L
        var lastConnCheck = 0L
        while (task.gen == activeGen && task.active.get() && !socket.isClosed) {
            var hasPiece = false
            val now = System.currentTimeMillis()
            val shouldBump = now - lastBump >= 2000L
            smLock.readLock().lock()
            try {
                val sm = sharedSm ?: return false
                if (task.gen != activeGen || !task.active.get()) return false
                val h = task.findHandleLocked(sm) ?: return false
                hasPiece = runCatching { h.havePiece(pieceIdx) }.getOrDefault(false)
                if (!hasPiece && shouldBump) {
                    lastBump = now
                    runCatching {
                        h.piecePriority(pieceIdx, Priority.TOP_PRIORITY)
                        h.setPieceDeadline(pieceIdx, 0)
                    }
                }
            } finally {
                smLock.readLock().unlock()
            }
            if (hasPiece && file.isFile) return true
            if (now - lastConnCheck >= 500L) {
                lastConnCheck = now
                if (isClientGone(socket)) return false
            }
            Thread.sleep(60L)
        }
        return false
    }

    private fun pickVideoFileIndex(info: TorrentInfo, requestedIdx: Int?): Int {
        val fs = info.files()
        val count = fs.numFiles()
        if (requestedIdx != null && requestedIdx in 0 until count) {
            val ext = fs.fileName(requestedIdx).lowercase(Locale.ROOT).substringAfterLast('.', "")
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
        if (trCount >= 6) return magnet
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

    private fun detachTask(task: TorrentTask, keepSession: Boolean) {
        task.active.set(false)
        lastDownloadRateBps = 0L
        runCatching { task.serverSocket?.close() }
        task.serverSocket = null
        runCatching { task.proxyPool?.shutdownNow() }
        task.proxyPool = null

        smLock.writeLock().lock()
        try {
            val sm = sharedSm
            if (sm != null) {
                task.listener?.let { runCatching { sm.removeListener(it) } }
                task.listener = null
                task.findHandleLocked(sm)?.let { h ->
                    runCatching { sm.remove(h, SessionHandle.DELETE_FILES) }
                }
                if (!keepSession) {
                    runCatching { sm.stop() }
                    sharedSm = null
                }
            }
        } finally {
            smLock.writeLock().unlock()
        }
        runCatching { task.workDir.deleteRecursively() }
    }

    /** Non-blocking cleanup for onDestroy() / switching to HTTP streams. */
    fun stopAsync(ctx: Context) {
        val appCtx = ctx.applicationContext
        val stopGen = genCounter.incrementAndGet()
        activeGen = stopGen
        proxyReady.set(false)
        activeMagnet = ""
        activeHttpUrl = ""
        lastDownloadRateBps = 0L
        cleanupExec.execute {
            val task: TorrentTask?
            synchronized(lifecycleLock) {
                if (activeGen != stopGen) return@execute
                task = activeTask
                activeTask = null
            }
            if (task != null) {
                detachTask(task, keepSession = false)
            } else {
                smLock.writeLock().lock()
                try {
                    if (activeGen != stopGen) return@execute
                    sharedSm?.let { runCatching { it.stop() } }
                    sharedSm = null
                } finally {
                    smLock.writeLock().unlock()
                }
            }
            if (activeGen == stopGen) {
                runCatching { torrentsRoot(appCtx).deleteRecursively() }
            }
        }
    }
}
