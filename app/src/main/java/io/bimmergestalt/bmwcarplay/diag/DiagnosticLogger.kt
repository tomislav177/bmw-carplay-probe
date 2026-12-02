package io.bimmergestalt.bmwcarplay.diag

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Always-on session diagnostic logger engineered for multi-hour road trips.
 *
 * - Offloads all disk writes & flushes onto a dedicated single-thread background writer so audio,
 *   video, and Main threads NEVER stall on flash I/O.
 * - Caps individual session files at 10 MB (auto-rotating if needed) while keeping the 10 most
 *   recent session files under `filesDir/logs/session_YYYYMMDD_HHMMSS.log`.
 * - Loads startup log preview asynchronously from the last 256 KB without blocking app launch.
 * - Provides clipboard-safe tail reads (`250 KB` cap) to avoid `TransactionTooLargeException`,
 *   while `Podijeli log` always shares the full persisted file via `FileProvider`.
 */
class DiagnosticLogger(
    context: Context,
) {
    companion object {
        private const val TAG = "BmwCarPlayProbe"
        private const val LOG_DIR_NAME = "logs"
        private const val MAX_SESSION_FILES = 10
        private const val MAX_IN_MEMORY_LINES = 2_500
        private const val MAX_SESSION_FILE_BYTES = 10L * 1024L * 1024L // 10 MB per file cap
        private const val STARTUP_PREVIEW_MAX_BYTES = 256 * 1024
        private const val MAX_CLIPBOARD_CHARS = 250_000
        private const val MAX_DISK_QUEUE_ITEMS = 4_096
        private const val UI_SNAPSHOT_MIN_INTERVAL_MS = 180L
    }

    private sealed class DiskOp {
        data class StartSession(val targetFile: File) : DiskOp()
        data class WriteLine(val line: String) : DiskOp()
        data class Flush(val latch: CountDownLatch) : DiskOp()
    }

    private val logsDir: File = File(context.filesDir, LOG_DIR_NAME).apply { mkdirs() }
    private val fileLock = Any()
    private val uiLinesLock = Any()

    private val lineTimeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val fileTimeFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    @Volatile
    private var currentSessionFile: File? = null
    private var writer: BufferedWriter? = null
    private var currentFileBytes: Long = 0L

    private val ringBuffer = ArrayDeque<String>(MAX_IN_MEMORY_LINES)
    private val _logLines = MutableStateFlow<List<String>>(emptyList())
    val logLines: StateFlow<List<String>> = _logLines.asStateFlow()
    private val lastUiPublishMs = AtomicLong(0L)
    private val uiPublishDirty = AtomicBoolean(false)

    private val diskQueue = LinkedBlockingQueue<DiskOp>(MAX_DISK_QUEUE_ITEMS)
    private val droppedDiskLines = AtomicLong(0L)

    @Volatile
    var fullHexEnabled: Boolean = true

    init {
        Thread(::diskWriterLoop, "bmw-diag-writer").apply {
            isDaemon = true
            start()
        }
        Thread(::restoreLastNonEmptySessionPreview, "bmw-diag-preview").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Rotates to a fresh session log file on disk and prunes files beyond the last 10 sessions.
     */
    fun startNewSession(banner: String): File {
        val file = allocateNewSessionFile()
        currentSessionFile = file
        enqueueDiskOp(DiskOp.StartSession(file))
        synchronized(uiLinesLock) {
            ringBuffer.clear()
            uiPublishDirty.set(false)
            lastUiPublishMs.set(0L)
            _logLines.value = emptyList()
        }
        log("SESIJA", "=== $banner ===")
        log("SESIJA", "Datoteka loga: ${file.name}")
        return file
    }

    /**
     * Appends a structured diagnostic line: HH:mm:ss.SSS [CATEGORY] message.
     * Never blocks the caller on disk I/O.
     */
    fun log(category: String, message: String) {
        val timestamp = synchronized(lineTimeFormat) { lineTimeFormat.format(Date()) }
        val cleanMessage = HexDump.sanitizeLogText(message)
        val formatted = "$timestamp [$category] $cleanMessage"
        Log.d(TAG, formatted)

        enqueueDiskOp(DiskOp.WriteLine(formatted))

        val nowMs = SystemClock.uptimeMillis()
        synchronized(uiLinesLock) {
            if (ringBuffer.size >= MAX_IN_MEMORY_LINES) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(formatted)
            if (nowMs - lastUiPublishMs.get() >= UI_SNAPSHOT_MIN_INTERVAL_MS || ringBuffer.size <= 20) {
                lastUiPublishMs.set(nowMs)
                uiPublishDirty.set(false)
                _logLines.value = ringBuffer.toList()
            } else {
                uiPublishDirty.set(true)
            }
        }
    }

    /**
     * Appends a packet summary and, when fullHexEnabled is true, a multi-line HEX/ASCII dump.
     */
    fun logPacket(category: String, summary: String, bytes: ByteArray) {
        if (fullHexEnabled) {
            val hex = if (bytes.size <= 32) {
                "HEX (${bytes.size} B): ${HexDump.toCompactHex(bytes)}"
            } else {
                "HEX (${bytes.size} B):\n${HexDump.toMultilineHex(bytes)}"
            }
            log(category, "$summary\n$hex")
        } else {
            log(category, "$summary (${bytes.size} B)")
        }
    }

    /**
     * Clears only the on-screen log viewer; the persisted disk file remains intact.
     */
    fun clearScreenLog() {
        synchronized(uiLinesLock) {
            ringBuffer.clear()
            uiPublishDirty.set(false)
            _logLines.value = emptyList()
        }
    }

    /** Non-blocking instant lookup safe to call from the Main Thread. */
    fun getCurrentSessionFile(): File? = currentSessionFile

    /** Flushes pending async disk writes before returning the current session file (call on IO thread). */
    fun getCurrentSessionFileFlushed(): File? {
        flushPendingAsyncWrites(timeoutMs = 300L)
        return currentSessionFile
    }

    /**
     * Returns full persisted content of the current session log file (or live buffer fallback).
     */
    fun readCurrentSessionText(): String {
        flushPendingAsyncWrites(timeoutMs = 500L)
        val file = currentSessionFile
        if (file != null && file.exists()) {
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
            if (text != null) return text
        }
        return synchronized(uiLinesLock) { ringBuffer.joinToString("\n") }
    }

    /**
     * Returns a clipboard-safe tail of the current session log (max [maxChars] chars) so long
     * road-trip logs never crash Android Binder with `TransactionTooLargeException`.
     */
    fun readCurrentSessionTailForClipboard(maxChars: Int = MAX_CLIPBOARD_CHARS): String {
        flushPendingAsyncWrites(timeoutMs = 500L)
        val file = currentSessionFile
        if (file != null && file.exists()) {
            return readSessionFileTail(file, maxChars)
        }
        val bufText = synchronized(uiLinesLock) { ringBuffer.joinToString("\n") }
        return trimTailForClipboard(bufText, maxChars)
    }

    /**
     * Lists saved session log files sorted newest-first (up to 10 files).
     */
    fun listSessionFiles(): List<File> =
        logsDir.listFiles { f -> f.isFile && f.name.startsWith("session_") && f.name.endsWith(".log") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()

    fun readSessionFile(file: File): String {
        if (file.absolutePath == currentSessionFile?.absolutePath) {
            flushPendingAsyncWrites(timeoutMs = 500L)
        }
        return runCatching { file.readText(Charsets.UTF_8) }
            .getOrElse { "Greška pri čitanju datoteke: ${it.message}" }
    }

    fun readSessionFileTail(file: File, maxChars: Int = MAX_CLIPBOARD_CHARS): String {
        if (file.absolutePath == currentSessionFile?.absolutePath) {
            flushPendingAsyncWrites(timeoutMs = 500L)
        }
        val rawTail = readFileTailUtf8(file, maxBytes = maxChars.coerceAtLeast(4096) * 2)
        return trimTailForClipboard(rawTail, maxChars)
    }

    private fun trimTailForClipboard(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val prefix = "… (kopirano zadnjih $maxChars znakova; za cijeli log koristi Podijeli log)\n\n"
        return prefix + text.takeLast((maxChars - prefix.length).coerceAtLeast(1024))
    }

    private fun readFileTailUtf8(file: File, maxBytes: Int): String = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val toRead = minOf(len, maxBytes.toLong()).toInt()
            if (toRead <= 0) return@use ""
            val startPos = len - toRead
            raf.seek(startPos)
            val bytes = ByteArray(toRead)
            raf.readFully(bytes)
            val text = String(bytes, Charsets.UTF_8)
            if (startPos > 0L) {
                val nl = text.indexOf('\n')
                if (nl in 0 until text.length - 1) text.substring(nl + 1) else text
            } else {
                text
            }
        }
    }.getOrElse { "Greška pri čitanju datoteke: ${it.message}" }

    private fun enqueueDiskOp(op: DiskOp) {
        if (!diskQueue.offer(op)) {
            if (op is DiskOp.WriteLine) {
                droppedDiskLines.incrementAndGet()
            } else {
                diskQueue.poll()
                diskQueue.offer(op)
            }
        }
    }

    private fun flushPendingAsyncWrites(timeoutMs: Long) {
        val latch = CountDownLatch(1)
        if (diskQueue.offer(DiskOp.Flush(latch))) {
            runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        }
    }

    private fun diskWriterLoop() {
        var writesSinceFlush = 0
        while (true) {
            try {
                val op = diskQueue.poll(UI_SNAPSHOT_MIN_INTERVAL_MS, TimeUnit.MILLISECONDS)
                if (op == null) {
                    if (writesSinceFlush > 0) {
                        synchronized(fileLock) { runCatching { writer?.flush() } }
                        writesSinceFlush = 0
                    }
                    flushDirtyUiSnapshotIfNeeded()
                    continue
                }
                when (op) {
                    is DiskOp.StartSession -> {
                        synchronized(fileLock) {
                            closeWriterLocked()
                            openWriterForFileLocked(op.targetFile)
                            pruneOldSessionsLocked()
                        }
                        writesSinceFlush = 0
                    }

                    is DiskOp.WriteLine -> {
                        synchronized(fileLock) {
                            try {
                                ensureWriterLocked()
                                val dropped = droppedDiskLines.getAndSet(0L)
                                if (dropped > 0L) {
                                    writeRawLineLocked("[LOGGER] … izostavljeno $dropped linija zbog opterećenja diska")
                                }
                                writeRawLineLocked(op.line)
                                writesSinceFlush++
                                if (writesSinceFlush >= 16 || diskQueue.isEmpty()) {
                                    writer?.flush()
                                    writesSinceFlush = 0
                                }
                                if (currentFileBytes >= MAX_SESSION_FILE_BYTES) {
                                    rotateForSizeCapLocked()
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "Greška pri zapisu log datoteke: ${e.message}")
                            }
                            Unit
                        }
                        flushDirtyUiSnapshotIfNeeded()
                    }

                    is DiskOp.Flush -> {
                        synchronized(fileLock) {
                            runCatching { writer?.flush() }
                        }
                        writesSinceFlush = 0
                        flushDirtyUiSnapshotIfNeeded()
                        op.latch.countDown()
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                Log.w(TAG, "Greška u pozadinskom zapisivaču loga: ${e.message}")
            }
        }
    }

    private fun flushDirtyUiSnapshotIfNeeded() {
        if (!uiPublishDirty.get()) return
        val nowMs = SystemClock.uptimeMillis()
        if (nowMs - lastUiPublishMs.get() < UI_SNAPSHOT_MIN_INTERVAL_MS) return
        synchronized(uiLinesLock) {
            if (uiPublishDirty.compareAndSet(true, false)) {
                lastUiPublishMs.set(nowMs)
                _logLines.value = ringBuffer.toList()
            }
        }
    }

    private fun restoreLastNonEmptySessionPreview() {
        val latest = listSessionFiles().firstOrNull { it.length() > 200L } ?: listSessionFiles().firstOrNull()
        if (latest == null) return
        // Do not overwrite if a live session already started while preview thread spun up
        if (currentSessionFile != null) return
        currentSessionFile = latest
        runCatching {
            val tailText = readFileTailUtf8(latest, STARTUP_PREVIEW_MAX_BYTES)
            if (tailText.isEmpty()) return@runCatching
            val lines = tailText.lines()
            val tail = if (lines.size > MAX_IN_MEMORY_LINES) lines.takeLast(MAX_IN_MEMORY_LINES) else lines
            synchronized(uiLinesLock) {
                if (ringBuffer.isEmpty()) {
                    ringBuffer.addAll(tail)
                    _logLines.value = ringBuffer.toList()
                }
            }
        }
    }

    private fun allocateNewSessionFile(): File {
        synchronized(fileTimeFormat) {
            val stamp = fileTimeFormat.format(Date())
            var candidate = File(logsDir, "session_$stamp.log")
            var suffix = 1
            while (candidate.exists()) {
                candidate = File(logsDir, "session_${stamp}_$suffix.log")
                suffix++
            }
            return candidate
        }
    }

    private fun openWriterForFileLocked(file: File) {
        currentSessionFile = file
        currentFileBytes = if (file.exists()) file.length() else 0L
        writer = BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8))
    }

    private fun writeRawLineLocked(line: String) {
        writer?.apply {
            write(line)
            newLine()
        }
        currentFileBytes += line.length.toLong() + 1L
    }

    private fun rotateForSizeCapLocked() {
        val prevName = currentSessionFile?.name ?: "?"
        writeRawLineLocked("[SESIJA] === Dosegnuto ograničenje datoteke (10 MB) — nastavljam u novoj log datoteci ===")
        closeWriterLocked()
        val nextFile = allocateNewSessionFile()
        openWriterForFileLocked(nextFile)
        pruneOldSessionsLocked()
        writeRawLineLocked("[SESIJA] === Nastavak sesije iz $prevName → ${nextFile.name} ===")
        runCatching { writer?.flush() }
    }

    private fun ensureWriterLocked() {
        if (writer != null) return
        val file = allocateNewSessionFile()
        openWriterForFileLocked(file)
        pruneOldSessionsLocked()
    }

    private fun pruneOldSessionsLocked() {
        val files = listSessionFiles()
        if (files.size > MAX_SESSION_FILES) {
            files.drop(MAX_SESSION_FILES).forEach { oldFile ->
                if (oldFile.absolutePath != currentSessionFile?.absolutePath) {
                    runCatching { oldFile.delete() }
                }
            }
        }
    }

    private fun closeWriterLocked() {
        runCatching { writer?.flush() }
        runCatching { writer?.close() }
        writer = null
        currentFileBytes = 0L
    }
}
