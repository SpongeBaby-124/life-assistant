package com.lifeassistant.collector.core

/**
 * 发件箱切批纯逻辑：每批 ≤ 100 条且 ≤ 256 KB。
 * 单条超过 256 KB 的「毒丸」会被单独成批，交由上层隔离丢弃。
 */
object OutboxBatcher {

    const val MAX_EVENTS = 100
    const val MAX_BYTES = 256 * 1024

    data class Item(val eventId: String, val byteSize: Int)

    fun batch(items: List<Item>): List<List<Item>> {
        val batches = mutableListOf<List<Item>>()
        var current = mutableListOf<Item>()
        var currentBytes = 0

        fun flush() {
            if (current.isNotEmpty()) {
                batches.add(current)
                current = mutableListOf()
                currentBytes = 0
            }
        }

        for (item in items) {
            if (item.byteSize > MAX_BYTES) {
                // 毒丸事件：单独成批，便于上层直接隔离
                flush()
                batches.add(listOf(item))
                continue
            }
            if (current.size >= MAX_EVENTS || currentBytes + item.byteSize > MAX_BYTES) {
                flush()
            }
            current.add(item)
            currentBytes += item.byteSize
        }
        flush()
        return batches
    }
}
