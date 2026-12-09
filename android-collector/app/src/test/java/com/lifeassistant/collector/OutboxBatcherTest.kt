package com.lifeassistant.collector

import com.lifeassistant.collector.core.OutboxBatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboxBatcherTest {

    @Test
    fun `每批最多 100 条`() {
        val items = (1..250).map { OutboxBatcher.Item("e$it", 10) }
        val batches = OutboxBatcher.batch(items)
        assertEquals(3, batches.size)
        assertTrue(batches.all { it.size <= OutboxBatcher.MAX_EVENTS })
        assertEquals(250, batches.sumOf { it.size })
    }

    @Test
    fun `每批不超过 256KB`() {
        val items = (1..10).map { OutboxBatcher.Item("e$it", 100 * 1024) }
        val batches = OutboxBatcher.batch(items)
        assertTrue(batches.all { batch -> batch.sumOf { it.byteSize } <= OutboxBatcher.MAX_BYTES })
        assertEquals(10, batches.sumOf { it.size })
    }

    @Test
    fun `单条超限毒丸被单独隔离`() {
        val items = listOf(
            OutboxBatcher.Item("a", 100),
            OutboxBatcher.Item("poison", 300 * 1024),
            OutboxBatcher.Item("b", 100)
        )
        val batches = OutboxBatcher.batch(items)
        assertEquals(3, batches.size)
        assertEquals(listOf("poison"), batches[1].map { it.eventId })
    }

    @Test
    fun `空列表返回空批次`() {
        assertTrue(OutboxBatcher.batch(emptyList()).isEmpty())
    }
}
