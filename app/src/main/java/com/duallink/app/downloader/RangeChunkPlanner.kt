package com.duallink.app.downloader

import com.duallink.app.core.NetworkKind

enum class DownloadStatus {
    QUEUED,
    RUNNING,
    PAUSED,
    COMPLETED,
    FAILED
}

data class DownloadChunk(
    val index: Int,
    val startByte: Long,
    val endByte: Long,
    val downloadedBytes: Long = 0L,
    val assignedNetwork: NetworkKind? = null,
    val done: Boolean = false
) {
    val totalBytes: Long get() = (endByte - startByte + 1L).coerceAtLeast(0L)
    val nextOffset: Long get() = startByte + downloadedBytes
}

data class DownloadTask(
    val id: String,
    val url: String,
    val fileName: String,
    val totalBytes: Long = -1L,
    val downloadedBytes: Long = 0L,
    val rangeSupported: Boolean = false,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val speedBytesPerSec: Long = 0L,
    val sha256: String? = null,
    val error: String? = null,
    val chunks: List<DownloadChunk> = emptyList()
)

/**
 * Pure Kotlin chunk planner for dynamic HTTP Range splitting across networks.
 */
object RangeChunkPlanner {

    const val MIN_CHUNK_BYTES = 256L * 1024L       // 256 KB
    const val DEFAULT_CHUNK_BYTES = 1024L * 1024L  // 1 MB
    const val MAX_CHUNK_BYTES = 8L * 1024L * 1024L // 8 MB

    /**
     * Dynamically picks a chunk size based on measured throughput (~2 seconds of transfer).
     */
    fun computeDynamicChunkSize(speedBytesPerSec: Long): Long {
        if (speedBytesPerSec <= 0L) return DEFAULT_CHUNK_BYTES
        val target = speedBytesPerSec * 2L
        return target.coerceIn(MIN_CHUNK_BYTES, MAX_CHUNK_BYTES)
    }

    /**
     * Splits [totalBytes] into contiguous inclusive byte ranges [start, end].
     * Returns an empty list if totalBytes <= 0 or range requests are unsupported.
     */
    fun planChunks(
        totalBytes: Long,
        rangeSupported: Boolean,
        chunkSizeBytes: Long = DEFAULT_CHUNK_BYTES
    ): List<DownloadChunk> {
        if (totalBytes <= 0L) return emptyList()
        if (!rangeSupported) {
            return listOf(DownloadChunk(index = 0, startByte = 0L, endByte = totalBytes - 1L))
        }
        val safeChunk = chunkSizeBytes.coerceIn(MIN_CHUNK_BYTES, MAX_CHUNK_BYTES)
        val chunks = mutableListOf<DownloadChunk>()
        var offset = 0L
        var idx = 0
        while (offset < totalBytes) {
            val end = (offset + safeChunk - 1L).coerceAtMost(totalBytes - 1L)
            chunks.add(DownloadChunk(index = idx, startByte = offset, endByte = end))
            offset = end + 1L
            idx++
        }
        return chunks
    }
}
