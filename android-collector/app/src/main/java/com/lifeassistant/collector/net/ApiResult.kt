package com.lifeassistant.collector.net

/**
 * 网络调用结果：与第 5.2 节的客户端处理状态机一一对应。
 */
sealed class ApiResult<out T> {

    data class Success<T>(val value: T) : ApiResult<T>()

    /** 304：配置未变化。 */
    data object NotModified : ApiResult<Nothing>()

    /** 尚未配置服务器凭证。 */
    data object NotConfigured : ApiResult<Nothing>()

    /** 401 / 403：鉴权失败，停止重试。 */
    data class AuthInvalid(val message: String) : ApiResult<Nothing>()

    /** 413：请求体过大。 */
    data class TooLarge(val message: String) : ApiResult<Nothing>()

    /** 400 / 422：请求格式错误。 */
    data class BadRequest(val message: String) : ApiResult<Nothing>()

    /** 429 / 5xx / 52x / 超时 / IO 异常：可重试。 */
    data class Retryable(val message: String, val cause: Throwable? = null) : ApiResult<Nothing>()

    /** 不可恢复错误（如 404 路径错误）。 */
    data class Fatal(val message: String) : ApiResult<Nothing>()
}
