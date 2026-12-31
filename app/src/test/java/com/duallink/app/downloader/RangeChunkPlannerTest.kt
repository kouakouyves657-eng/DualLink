package com.duallink.app.downloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeChunkPlannerTest {

    @Test
    fun fallsBackToSingleChunkWhenRangeUnsupported() {
        val chunks = RangeChunkPlanner.planChunks(
            totalBytes = 5_000_000L,
            rangeSupported = false,
            chunkSizeBytes = 1_000_000L
        )
        assertEquals(1, chunks.size)
        assertEquals(0L, chunks[0].startByte)
        assertEquals(4_999_999L, chunks[0].endByte)
    }

    @Test
    fun splitsFileIntoContiguousRangesCoveringEveryByte() {
        val total = 3_500_000L
        val chunks = RangeChunkPlanner.planChunks(
            totalBytes = total,
            rangeSupported = true,
            chunkSizeBytes = 1_024_000L
        )
        assertTrue(chunks.size >= 3)
        assertEquals(0L, chunks.first().startByte)
        assertEquals(total - 1L, chunks.last().endByte)
        for (i in 1 until chunks.size) {
            assertEquals(chunks[i - 1].endByte + 1L, chunks[i].startByte)
        }
        assertEquals(total, chunks.sumOf { it.totalBytes })
    }

    @Test
    fun dynamicChunkSizeClampsToBounds() {
        assertEquals(
            RangeChunkPlanner.MIN_CHUNK_BYTES,
            RangeChunkPlanner.computeDynamicChunkSize(10_000L)
        )
        assertEquals(
            RangeChunkPlanner.MAX_CHUNK_BYTES,
            RangeChunkPlanner.computeDynamicChunkSize(50_000_000L)
        )
        assertEquals(
            RangeChunkPlanner.DEFAULT_CHUNK_BYTES,
            RangeChunkPlanner.computeDynamicChunkSize(0L)
        )
    }
}
