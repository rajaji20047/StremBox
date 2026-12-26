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
 * Safety invariants:
 * - Never stores TorrentHandle returned from AlertListener (alert.handle() is a borrowed SWIG
 *   pointer into libtorrent's recycled alert queue buffer, which caused SIGSEGV). Only infoHashHex
 *   is stored; handles are looked up via owned sm.find(Sha1Hash.parseHex(hex)).
 * - Copies TorrentInfo metadata into pure Kotlin primitives inside MetadataReceivedAlert so proxy
 *   threads never dereference native TorrentInfo pointers.
 * - Uses per-session ReentrantReadWriteLock; AlertListener uses tryLock() so teardown can never
 *   deadlock alertsLoop while guaranteeing zero native calls race SessionManager.stop().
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

    private class SessionBox(
        val gen: Int,
        val sm: SessionManager,
        val workDir: File,
        val rwLock: ReentrantReadWriteLock = ReentrantReadWriteLock(),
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

        fun findHandleLocked(): TorrentHandle? {
            val hex = infoHashHex
            if (hex.isBlank()) return null
            val h = runCatching { sm.find(Sha1Hash.parseHex(hex)) }.getOrNull() ?: return null
            return if (runCatching { h.isValid }.getOrDefault(false)) h else null
        }
    }

    private val lifecycleLock = Any()
    private val genCounter = AtomicInteger(0)
    private val lastStatusAtMs = AtomicLong(0L)
    private val lastLogAtMs = AtomicLong(0L)

    @Volatile private var activeGen = 0
    @Volatile private var activeBox: SessionBox? = null
    @Volatile private var activeMagnet = ""
    @Volatile private var activeHttpUrl = ""
    private val proxyReady = AtomicBoolean(false)

    private val cleanupExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "torrent-cleanup").apply { isDaemon = true }
    }

    private fun torrentsRoot(ctx: Context): File = File(ctx.cacheDir, "torrents")

    fun isMagnet(url: String?): Boolean =
        url != null && url.trim().startsWith("magnet:", ignoreCase = true)

    fun activeProxyUrlFor(magnet: String): String? =
        if (activeMagnet == magnet && activeHttpUrl.isNotBlank() && proxyReady.get()) activeHttpUrl else null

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
                // Stop any previous session completely before starting a new one.
                stopCurrent(appCtx, onlyIfGen = -1, deleteRoot = true)
                if (gen != activeGen) return@Thread

                val root = torrentsRoot(appCtx).apply { mkdirs() }
                val workDir = File(root, "s$gen").apply { mkdirs() }
                val sm = SessionManager()
                val box = SessionBox(gen = gen, sm = sm, workDir = workDir)

                synchronized(lifecycleLock) {
                    if (gen != activeGen) return@Thread
                    activeBox = box
                    activeMagnet = rawMagnet
                    activeHttpUrl = ""
                    proxyReady.set(false)
                }
                lastStatusAtMs.set(0L)
                lastLogAtMs.set(0L)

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
                    // POSIX disk I/O avoids mmap/FUSE crashes and keeps pieces readable right away.
                    setPosixDiskIO()
                }

                val readyFired = AtomicBoolean(false)
                val failed = AtomicBoolean(false)
                val al = object : AlertListener {
                    override fun types(): IntArray = intArrayOf(
                        AlertType.ADD_TORRENT.swig(),
                        AlertType.METADATA_RECEIVED.swig(),
                        AlertType.TORRENT_ERROR.swig(),
                    )

                    override fun alert(alert: Alert<*>) {
                        if (gen != activeGen || !box.active.get()) return
                        // Non-blocking tryLock so alertsLoop can never deadlock SessionManager.stop().
                        if (!box.rwLock.readLock().tryLock()) return
                        try {
                            if (gen != activeGen || !box.active.get()) return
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
                                    if (hex.isNotBlank()) box.infoHashHex = hex
                                    PlayerLogs.log("TORRENT", "magnet added hash=${hex.take(8)}, waiting metadata")
                                }
                                is MetadataReceivedAlert -> {
                                    if (!readyFired.compareAndSet(false, true)) return
                                    val hex = runCatching { alert.handle().infoHash().toHex() }.getOrNull().orEmpty()
                                    if (hex.isNotBlank()) box.infoHashHex = hex
                                    val ownedHandle = box.findHandleLocked()
                                        ?: error("Torrent handle unavailable")
                                    try {
                                        val info = ownedHandle.torrentFile()
                                            ?: error("Empty torrent metadata")
                                        val localUrl = setupFileAndProxy(box, ownedHandle, info, requestedIdx)
                                        if (gen != activeGen || !box.active.get()) return
                                        activeHttpUrl = localUrl
                                        proxyReady.set(true)
                                        PlayerLogs.log(
                                            "TORRENT",
                                            "ready fileIdx=${box.fileIndex} sizeMb=${box.fileSize / (1024 * 1024)} " +
                                                "pieces=${box.lastPiece - box.firstPiece + 1}",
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
                            box.rwLock.readLock().unlock()
                        }
                    }
                }

                box.rwLock.writeLock().lock()
                try {
                    if (gen != activeGen || !box.active.get()) return@Thread
                    box.listener = al
                    sm.addListener(al)
                    sm.start(params)
                    sm.download(magnet, workDir, TorrentFlags.SEQUENTIAL_DOWNLOAD)
                } finally {
                    box.rwLock.writeLock().unlock()
                }

                // Poll status safely using owned handle lookup under readLock.
                val metaStart = System.currentTimeMillis()
                while (gen == activeGen && box.active.get() && !failed.get()) {
                    var peers = 0
                    var seeds = 0
                    var rateKb = 0
                    var dhtNodes = 0L
                    var stateName = ""
                    var gotStatus = false

                    if (box.rwLock.readLock().tryLock()) {
                        try {
                            if (gen == activeGen && box.active.get()) {
                                dhtNodes = runCatching { sm.dhtNodes() }.getOrDefault(0L)
                                val st = box.findHandleLocked()?.let { h ->
                                    runCatching { h.status() }.getOrNull()
                                }
                                if (st != null) {
                                    peers = st.numPeers()
                                    seeds = st.numSeeds()
                                    rateKb = st.downloadPayloadRate() / 1024
                                    stateName = st.state()?.name.orEmpty()
                                    gotStatus = true
                                }
                            }
                        } finally {
                            box.rwLock.readLock().unlock()
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (gotStatus && now - lastStatusAtMs.get() >= 1500L) {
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
                    if (!readyFired.get() && now - lastLogAtMs.get() >= 5000L) {
                        lastLogAtMs.set(now)
                        PlayerLogs.log(
                            "TORRENT",
                            "waiting meta peers=$peers seeds=$seeds dht=$dhtNodes state=$stateName",
                        )
                    }
                    if (!readyFired.get() && now - metaStart > 75_000L) {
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

    /** Caller holds box.rwLock.readLock(). */
    private fun setupFileAndProxy(
        box: SessionBox,
        h: TorrentHandle,
        info: TorrentInfo,
        requestedIdx: Int?,
    ): String {
        val fs = info.files()
        val count = fs.numFiles()
        require(count > 0) { "Torrent has no files" }

        val picked = pickVideoFileIndex(info, requestedIdx)
        val rawPath = fs.filePath(picked)
        val resolved = File(box.workDir, rawPath)
        val rootCanon = box.workDir.canonicalPath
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
        box.fileIndex = picked
        box.targetFile = resolved
        box.fileOffset = offset
        box.fileSize = size
        box.pieceLength = pLen
        box.numPieces = nPieces
        box.firstPiece = fPiece
        box.lastPiece = lPiece
        box.lastPieceSize = tailPieceSize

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
        box.serverSocket = ss
        box.proxyPool = pool

        Thread({
            while (box.gen == activeGen && box.active.get() && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
                try {
                    pool.execute { handleHttpClient(box, client, token, ext) }
                } catch (_: Throwable) {
                    runCatching { client.close() }
                }
            }
        }, "torrent-accept-${box.gen}").apply {
            isDaemon = true
            start()
        }

        return "http://127.0.0.1:${ss.localPort}/t/$token/video.$ext"
    }

    private fun handleHttpClient(box: SessionBox, socket: Socket, expectedToken: String, ext: String) {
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

                val total = box.fileSize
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

                streamRange(box, s, out, start, len)
            } catch (_: Throwable) {
                // Client disconnected during seek/close.
            }
        }
    }

    private fun streamRange(
        box: SessionBox,
        socket: Socket,
        out: BufferedOutputStream,
        startPos: Long,
        totalBytes: Long,
    ) {
        val file = box.targetFile ?: return
        val pLen = box.pieceLength
        val fOff = box.fileOffset
        val totalSize = box.fileSize
        val lPiece = box.lastPiece

        var pos = startPos
        var remaining = totalBytes
        val buf = ByteArray(64 * 1024)
        var raf: RandomAccessFile? = null
        var lastPrioPiece = -1

        try {
            while (remaining > 0L && box.gen == activeGen && box.active.get() && !socket.isClosed) {
                val absPos = fOff + pos
                val pIdx = (absPos / pLen).toInt()
                if (pIdx != lastPrioPiece) {
                    prioritizeWindow(box, pIdx, lPiece)
                    lastPrioPiece = pIdx
                }

                if (!waitForPiece(box, socket, file, pIdx)) break

                if (raf == null) {
                    raf = RandomAccessFile(file, "r")
                }
                val pieceStartAbs = pIdx.toLong() * pLen
                val pieceEndAbs = min(pieceStartAbs + box.pieceSize(pIdx), fOff + totalSize)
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

    private fun prioritizeWindow(box: SessionBox, curPiece: Int, maxPiece: Int) {
        box.rwLock.readLock().lock()
        try {
            if (box.gen != activeGen || !box.active.get()) return
            val h = box.findHandleLocked() ?: return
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
        } finally {
            box.rwLock.readLock().unlock()
        }
    }

    private fun waitForPiece(box: SessionBox, socket: Socket, file: File, pieceIdx: Int): Boolean {
        var lastBump = 0L
        while (box.gen == activeGen && box.active.get() && !socket.isClosed) {
            var hasPiece = false
            val now = System.currentTimeMillis()
            val shouldBump = now - lastBump >= 2000L
            box.rwLock.readLock().lock()
            try {
                if (box.gen != activeGen || !box.active.get()) return false
                val h = box.findHandleLocked() ?: return false
                hasPiece = runCatching { h.havePiece(pieceIdx) }.getOrDefault(false)
                if (!hasPiece && shouldBump) {
                    lastBump = now
                    runCatching {
                        h.piecePriority(pieceIdx, Priority.TOP_PRIORITY)
                        h.setPieceDeadline(pieceIdx, 0)
                    }
                }
            } finally {
                box.rwLock.readLock().unlock()
            }
            if (hasPiece && file.isFile) return true
            Thread.sleep(120L)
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
            stopCurrent(appCtx, onlyIfGen = stopGen, deleteRoot = true)
        }
    }

    private fun stopCurrent(ctx: Context, onlyIfGen: Int, deleteRoot: Boolean) {
        val box: SessionBox?
        synchronized(lifecycleLock) {
            if (onlyIfGen > 0 && activeGen != onlyIfGen) return
            box = activeBox
            activeBox = null
            proxyReady.set(false)
            activeHttpUrl = ""
            activeMagnet = ""
        }
        if (box != null) {
            box.active.set(false)
            runCatching { box.serverSocket?.close() }
            box.serverSocket = null
            runCatching { box.proxyPool?.shutdownNow() }
            box.proxyPool = null

            // Exclusive lock waits for any short readLock section to exit; AlertListener uses tryLock().
            box.rwLock.writeLock().lock()
            try {
                box.listener?.let { runCatching { box.sm.removeListener(it) } }
                box.listener = null
                box.findHandleLocked()?.let { h ->
                    runCatching { box.sm.remove(h, SessionHandle.DELETE_FILES) }
                }
                runCatching { box.sm.stop() }
            } finally {
                box.rwLock.writeLock().unlock()
            }
        }
        if (deleteRoot) {
            runCatching { torrentsRoot(ctx).deleteRecursively() }
        }
    }
}
