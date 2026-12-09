package com.lifeassistant.collector.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * 统一事件信封。信封内不包含 tenant 字段，租户由服务器根据 device_token 判定。
 */
@Serializable
data class EventEnvelope(
    val event_id: String,
    val schema: Int = 2,
    val device_id: String,
    val ts: String,
    val type: String,
    val payload: JsonElement
)
