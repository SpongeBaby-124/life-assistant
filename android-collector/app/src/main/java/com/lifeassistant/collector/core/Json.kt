package com.lifeassistant.collector.core

import kotlinx.serialization.json.Json

/**
 * 全局唯一 JSON 配置：宽松解析、保留默认值。
 */
val AppJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}
