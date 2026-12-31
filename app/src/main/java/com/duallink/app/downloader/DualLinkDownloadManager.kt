package com.duallink.app.downloader

import android.content.Context
import android.net.Uri
import com.duallink.app.core.AppLogger
import com.duallink.app.core.NetworkKind
import com.duallink.app.network.NetworkController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Multi-network Download Manager:
 * - Probes server for HTTP Range support (Accept-Ranges: bytes).
 * - Splits into dynamic chunks across Wi-Fi and mobile data when both are available.
 * - Falls back to a single connection if Range is unsupported.
 * - Supports pause/resume and computes SHA-256 integrity hash on completion.
 */
class DualLinkDownloadManager(
    private val context: Context,
    private val networkController: NetworkController
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val fileLocks = ConcurrentHashMap<String, Mutex>()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    fun enqueue(urlString: String): DownloadTask {
        val cleanUrl = urlString.trim()
        val fileName = deriveFileName(cleanUrl)
        val task = DownloadTask(
            id = UUID.randomUUID().toString(),
            url = cleanUrl,
            fileName = fileName,
            status = DownloadStatus.QUEUED
        )
        _tasks.value = listOf(task) + _tasks.value
        start(task.id)
        return task
    }

    fun start(taskId: String) {
        val existing = _tasks.value.find { it.id == taskId } ?: return
        if (existing.status == DownloadStatus.RUNNING || existing.status == DownloadStatus.COMPLETED) return
        jobs[taskId]?.cancel()
        jobs[taskId] = scope.launch { runDownload(taskId) }
    }

    fun pause(taskId: String) {
        jobs.remove(taskId)?.cancel()
        updateTask(taskId) { it.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L) }
    }

    private suspend fun runDownload(taskId: String) {
        val current = _tasks.value.find { it.id == taskId } ?: return
        updateTask(taskId) { it.copy(status = DownloadStatus.RUNNING, error = null) }

        try {
            val outDir = File(context.getExternalFilesDir(null), "downloads").apply { mkdirs() }
            val outFile = File(outDir, current.fileName)

            val (totalBytes, rangeSupported) = if (current.totalBytes > 0L) {
                current.totalBytes to current.rangeSupported
            } else {
                probeUrl(current.url)
            }

            val chunkSize = RangeChunkPlanner.computeDynamicChunkSize(
                (networkController.stats.value[NetworkKind.WIFI]?.speedBytesPerSec ?: 0L) +
                    (networkController.stats.value[NetworkKind.CELLULAR]?.speedBytesPerSec ?: 0L)
            )
            val chunks = if (current.chunks.isNotEmpty()) {
                current.chunks
            } else {
                RangeChunkPlanner.planChunks(totalBytes, rangeSupported, chunkSize)
            }

            updateTask(taskId) {
                it.copy(
                    totalBytes = totalBytes,
                    rangeSupported = rangeSupported,
                    chunks = chunks,
                    status = DownloadStatus.RUNNING
                )
            }

            if (totalBytes <= 0L || !rangeSupported) {
                // Single-connection fallback
                downloadSingleConnection(taskId, current.url, outFile)
            } else {
                // Pre-allocate file and download chunks across available networks
                RandomAccessFile(outFile, "rw").use { raf -> raf.setLength(totalBytes) }
                val lock = fileLocks.getOrPut(taskId) { Mutex() }
                val activeKinds = NetworkKind.entries.filter { networkController.getNetwork(it) != null }
                val kindsToUse = activeKinds.ifEmpty { listOf(NetworkKind.WIFI) }

                val workers = kindsToUse.mapIndexed { workerIdx, kind ->
                    scope.launch {
                        val myChunks = chunks.filterIndexed { idx, _ -> idx % kindsToUse.size == workerIdx }
                        for (chunk in myChunks) {
                            if (chunk.done) continue
                            downloadChunk(taskId, current.url, outFile, chunk, kind, lock)
                        }
                    }
                }
                workers.forEach { it.join() }
            }

            val sha256 = computeSha256(outFile)
            updateTask(taskId) {
                it.copy(
                    status = DownloadStatus.COMPLETED,
                    downloadedBytes = outFile.length(),
                    speedBytesPerSec = 0L,
                    sha256 = sha256
                )
            }
            AppLogger.log("Download", "Completed ${current.fileName} (SHA-256 ready)")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            updateTask(taskId) {
                it.copy(
                    status = DownloadStatus.FAILED,
                    speedBytesPerSec = 0L,
                    error = e.message ?: e.javaClass.simpleName
                )
            }
            AppLogger.log("Download", "Failed: ${e.javaClass.simpleName}", isError = true)
        } finally {
            jobs.remove(taskId)
        }
    }

    private fun probeUrl(urlString: String): Pair<Long, Boolean> {
        val conn = openConnection(urlString, kind = null)
        conn.requestMethod = "HEAD"
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        return try {
            conn.connect()
            val len = conn.contentLengthLong
            val acceptRanges = conn.getHeaderField("Accept-Ranges") ?: ""
            val supportsRange = acceptRanges.contains("bytes", ignoreCase = true) && len > 0L
            len to supportsRange
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadSingleConnection(taskId: String, urlString: String, outFile: File) {
        val conn = openConnection(urlString, kind = null)
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        try {
            conn.inputStream.use { input ->
                outFile.outputStream().use { output ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        total += read
                        updateTask(taskId) { it.copy(downloadedBytes = total) }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun downloadChunk(
        taskId: String,
        urlString: String,
        outFile: File,
        chunk: DownloadChunk,
        kind: NetworkKind,
        fileLock: Mutex
    ) {
        val start = chunk.nextOffset
        if (start > chunk.endByte) return

        val conn = openConnection(urlString, kind)
        conn.setRequestProperty("Range", "bytes=$start-${chunk.endByte}")
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        try {
            var pos = start
            var added = 0L
            conn.inputStream.use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    fileLock.withLock {
                        RandomAccessFile(outFile, "rw").use { raf ->
                            raf.seek(pos)
                            raf.write(buf, 0, read)
                        }
                    }
                    pos += read
                    added += read
                    networkController.recordBytes(kind, read.toLong())
                    updateTask(taskId) { task ->
                        val updatedChunks = task.chunks.map { c ->
                            if (c.index == chunk.index) c.copy(downloadedBytes = c.downloadedBytes + read, assignedNetwork = kind)
                            else c
                        }
                        task.copy(
                            downloadedBytes = updatedChunks.sumOf { it.downloadedBytes },
                            chunks = updatedChunks
                        )
                    }
                }
            }
            updateTask(taskId) { task ->
                val updatedChunks = task.chunks.map { c ->
                    if (c.index == chunk.index) c.copy(done = true, assignedNetwork = kind) else c
                }
                task.copy(chunks = updatedChunks)
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(urlString: String, kind: NetworkKind?): HttpURLConnection {
        val url = URL(urlString)
        val network = kind?.let { networkController.getNetwork(it) }
        return if (network != null) {
            network.openConnection(url) as HttpURLConnection
        } else {
            url.openConnection() as HttpURLConnection
        }
    }

    private fun deriveFileName(urlString: String): String {
        val lastSegment = runCatching { Uri.parse(urlString).lastPathSegment }.getOrNull()
        return if (!lastSegment.isNullOrBlank()) lastSegment
        else "download_${System.currentTimeMillis()}"
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun updateTask(taskId: String, transform: (DownloadTask) -> DownloadTask) {
        _tasks.value = _tasks.value.map { if (it.id == taskId) transform(it) else it }
    }
}
