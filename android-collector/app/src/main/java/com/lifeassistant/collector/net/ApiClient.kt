package com.lifeassistant.collector.net

import com.lifeassistant.collector.BuildConfig
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.data.secure.Credentials
import com.lifeassistant.collector.data.secure.SecureStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.GZIPOutputStream
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/**
 * 极简网络客户端：仅使用原生 HttpURLConnection / HttpsURLConnection，零第三方库。
 *
 * 安全与网络边界：
 * - 默认强制 https；仅当用户显式启用受控 HTTP / IP 直连开关后才允许 http://；
 * - 先判断状态码与 Content-Type，绝不盲目把 HTML 错误页当 JSON 解析；
 * - 5xx / 52x / 超时 / IOException 一律视为可重试，并细化排障提示。
 */
class ApiClient(
    private val secureStore: SecureStore,
    private val allowHttpProvider: suspend () -> Boolean = { false }
) {

    data class ConfigWithEtag(
        val config: ConfigResponse,
        val etag: String?
    )

    // ---------- 1) 连通性测试 ----------

    suspend fun ping(): ApiResult<PingResponse> = withContext(Dispatchers.IO) {
        val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
        var conn: HttpURLConnection? = null
        try {
            conn = open(creds, "${creds.baseUrl}/v1/ping", CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)
            conn.requestMethod = "GET"
            when (val code = conn.responseCode) {
                200 -> parse(conn, PingResponse.serializer())
                401, 403 -> ApiResult.AuthInvalid("Token 无效或已吊销")
                else -> mapCommonError(code, conn)
            }
        } catch (e: SocketTimeoutException) {
            ApiResult.Retryable("连接超时，请检查服务器地址、端口防火墙或网络", e)
        } catch (e: IOException) {
            ApiResult.Retryable(describeNetworkError(e), e)
        } catch (e: IllegalArgumentException) {
            ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
        } finally {
            conn?.disconnect()
        }
    }

    // ---------- 2) 批量事件上传 ----------

    suspend fun uploadEvents(request: EventsRequest): ApiResult<EventsResponse> =
        withContext(Dispatchers.IO) {
            val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
            var conn: HttpURLConnection? = null
            try {
                val raw = AppJson.encodeToString(EventsRequest.serializer(), request)
                    .toByteArray(Charsets.UTF_8)
                val useGzip = raw.size > GZIP_THRESHOLD_BYTES
                val body = if (useGzip) gzip(raw) else raw

                conn = open(creds, "${creds.baseUrl}/v1/events", CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (useGzip) conn.setRequestProperty("Content-Encoding", "gzip")
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }

                when (val code = conn.responseCode) {
                    200 -> parse(conn, EventsResponse.serializer())
                    401, 403 -> ApiResult.AuthInvalid("鉴权失败")
                    413 -> ApiResult.TooLarge("请求体过大")
                    400, 422 -> ApiResult.BadRequest("请求格式错误")
                    404, 405 -> ApiResult.Fatal("接口路径错误（$code）")
                    else -> mapCommonError(code, conn)
                }
            } catch (e: SocketTimeoutException) {
                ApiResult.Retryable("上传超时", e)
            } catch (e: IOException) {
                ApiResult.Retryable("网络错误", e)
            } catch (e: IllegalArgumentException) {
                ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
            } finally {
                conn?.disconnect()
            }
        }

    // ---------- 3) 上传手写待办照片（流式写入，杜绝整图内存拼包 OOM） ----------

    suspend fun uploadPhoto(
        photoId: String,
        takenAt: String,
        note: String,
        file: File
    ): ApiResult<PhotoUploadResponse> = withContext(Dispatchers.IO) {
        val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
        var conn: HttpURLConnection? = null
        try {
            val boundary = "----LifeAssistant${UUID.randomUUID().toString().replace("-", "")}"
            val headBytes = buildMultipartHead(boundary, photoId, takenAt, note)
            val tailBytes = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
            val fileLength = file.length()
            val totalLength = headBytes.size.toLong() + fileLength + tailBytes.size.toLong()

            conn = open(
                creds, "${creds.baseUrl}/v1/todo/photos",
                CONNECT_TIMEOUT_MS, PHOTO_READ_TIMEOUT_MS
            )
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.setFixedLengthStreamingMode(totalLength)
            conn.outputStream.use { out ->
                out.write(headBytes)
                file.inputStream().use { input -> input.copyTo(out, bufferSize = 8192) }
                out.write(tailBytes)
            }

            when (val code = conn.responseCode) {
                200 -> parse(conn, PhotoUploadResponse.serializer())
                401, 403 -> ApiResult.AuthInvalid("鉴权失败")
                413 -> ApiResult.TooLarge("照片过大")
                400, 422 -> ApiResult.BadRequest("照片参数错误")
                404, 405 -> ApiResult.Fatal("接口路径错误（$code）")
                else -> mapCommonError(code, conn)
            }
        } catch (e: SocketTimeoutException) {
            ApiResult.Retryable("照片上传超时", e)
        } catch (e: IOException) {
            ApiResult.Retryable("网络错误", e)
        } catch (e: IllegalArgumentException) {
            ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
        } finally {
            conn?.disconnect()
        }
    }

    // ---------- 4) 查询照片处理状态 ----------

    suspend fun fetchPhotoStatuses(limit: Int = 10): ApiResult<PhotoStatusResponse> =
        withContext(Dispatchers.IO) {
            val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
            var conn: HttpURLConnection? = null
            try {
                conn = open(
                    creds, "${creds.baseUrl}/v1/todo/photos?limit=$limit",
                    CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS
                )
                conn.requestMethod = "GET"
                when (val code = conn.responseCode) {
                    200 -> parse(conn, PhotoStatusResponse.serializer())
                    401, 403 -> ApiResult.AuthInvalid("鉴权失败")
                    else -> mapCommonError(code, conn)
                }
            } catch (e: SocketTimeoutException) {
                ApiResult.Retryable("查询超时", e)
            } catch (e: IOException) {
                ApiResult.Retryable("网络错误", e)
            } catch (e: IllegalArgumentException) {
                ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
            } finally {
                conn?.disconnect()
            }
        }

    // ---------- 5) 拉取远程配置 ----------

    suspend fun fetchConfig(knownEtag: String = ""): ApiResult<ConfigWithEtag> =
        withContext(Dispatchers.IO) {
            val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
            var conn: HttpURLConnection? = null
            try {
                conn = open(creds, "${creds.baseUrl}/v1/config", CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)
                conn.requestMethod = "GET"
                if (knownEtag.isNotBlank()) conn.setRequestProperty("If-None-Match", knownEtag)
                when (val code = conn.responseCode) {
                    304 -> ApiResult.NotModified
                    200 -> when (val parsed = parse(conn, ConfigResponse.serializer())) {
                        is ApiResult.Success -> ApiResult.Success(
                            ConfigWithEtag(
                                config = parsed.value,
                                etag = conn.getHeaderField("ETag")?.trim()?.ifBlank { null }
                            )
                        )
                        is ApiResult.Retryable -> parsed
                        is ApiResult.BadRequest -> parsed
                        is ApiResult.AuthInvalid -> parsed
                        is ApiResult.TooLarge -> parsed
                        is ApiResult.Fatal -> parsed
                        ApiResult.NotConfigured -> ApiResult.NotConfigured
                        ApiResult.NotModified -> ApiResult.NotModified
                    }
                    401, 403 -> ApiResult.AuthInvalid("鉴权失败")
                    else -> mapCommonError(code, conn)
                }
            } catch (e: SocketTimeoutException) {
                ApiResult.Retryable("配置拉取超时", e)
            } catch (e: IOException) {
                ApiResult.Retryable("网络错误", e)
            } catch (e: IllegalArgumentException) {
                ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
            } finally {
                conn?.disconnect()
            }
        }

    // ---------- 6) 删除指定日期数据 ----------

    suspend fun deleteData(date: String): ApiResult<DeleteResponse> = withContext(Dispatchers.IO) {
        val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
        var conn: HttpURLConnection? = null
        try {
            val encoded = URLEncoder.encode(date, "UTF-8")
            conn = open(
                creds, "${creds.baseUrl}/v1/data?date=$encoded",
                CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS
            )
            conn.requestMethod = "DELETE"
            when (val code = conn.responseCode) {
                200 -> parse(conn, DeleteResponse.serializer())
                401, 403 -> ApiResult.AuthInvalid("鉴权失败")
                else -> mapCommonError(code, conn)
            }
        } catch (e: SocketTimeoutException) {
            ApiResult.Retryable("删除超时", e)
        } catch (e: IOException) {
            ApiResult.Retryable("网络错误", e)
        } catch (e: IllegalArgumentException) {
            ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
        } finally {
            conn?.disconnect()
        }
    }

    // ---------- 7) 小米运动健康（手环云端同步与扫码登录）----------

    suspend fun fetchMiHealthStatus(): ApiResult<MiHealthStatusResponse> =
        withContext(Dispatchers.IO) {
            val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
            var conn: HttpURLConnection? = null
            try {
                conn = open(
                    creds, "${creds.baseUrl}/v1/mi-health/status",
                    CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS
                )
                conn.requestMethod = "GET"
                when (val code = conn.responseCode) {
                    200 -> parse(conn, MiHealthStatusResponse.serializer())
                    401, 403 -> ApiResult.AuthInvalid("设备鉴权失败")
                    else -> mapCommonError(code, conn)
                }
            } catch (e: SocketTimeoutException) {
                ApiResult.Retryable("查询超时", e)
            } catch (e: IOException) {
                ApiResult.Retryable("网络错误", e)
            } catch (e: IllegalArgumentException) {
                ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
            } finally {
                conn?.disconnect()
            }
        }

    suspend fun startMiHealthQr(): ApiResult<MiHealthQrStartResponse> =
        withContext(Dispatchers.IO) {
            val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
            var conn: HttpURLConnection? = null
            try {
                conn = open(
                    creds, "${creds.baseUrl}/v1/mi-health/qr/start",
                    CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS
                )
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(0)
                conn.outputStream.use {}
                when (val code = conn.responseCode) {
                    200 -> parse(conn, MiHealthQrStartResponse.serializer())
                    401, 403 -> ApiResult.AuthInvalid("设备鉴权失败")
                    else -> mapCommonError(code, conn)
                }
            } catch (e: SocketTimeoutException) {
                ApiResult.Retryable("获取二维码超时", e)
            } catch (e: IOException) {
                ApiResult.Retryable("网络错误", e)
            } catch (e: IllegalArgumentException) {
                ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
            } finally {
                conn?.disconnect()
            }
        }

    suspend fun pollMiHealthQr(sessionId: String): ApiResult<MiHealthQrPollResponse> =
        withContext(Dispatchers.IO) {
            val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
            var conn: HttpURLConnection? = null
            try {
                val encoded = URLEncoder.encode(sessionId, "UTF-8")
                conn = open(
                    creds, "${creds.baseUrl}/v1/mi-health/qr/poll?session_id=$encoded",
                    CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS
                )
                conn.requestMethod = "GET"
                when (val code = conn.responseCode) {
                    200 -> parse(conn, MiHealthQrPollResponse.serializer())
                    401, 403 -> ApiResult.AuthInvalid("设备鉴权失败")
                    else -> mapCommonError(code, conn)
                }
            } catch (e: SocketTimeoutException) {
                ApiResult.Retryable("轮询超时", e)
            } catch (e: IOException) {
                ApiResult.Retryable("网络错误", e)
            } catch (e: IllegalArgumentException) {
                ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
            } finally {
                conn?.disconnect()
            }
        }

    suspend fun submitMiHealthCredentials(
        userId: String,
        passToken: String,
        region: String = "cn"
    ): ApiResult<MiHealthCredentialsResponse> = withContext(Dispatchers.IO) {
        val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
        var conn: HttpURLConnection? = null
        try {
            val body = AppJson.encodeToString(
                MiHealthCredentialsRequest.serializer(),
                MiHealthCredentialsRequest(user_id = userId, pass_token = passToken, region = region)
            ).toByteArray(Charsets.UTF_8)
            // 服务端串行换票并首次同步近 3 天数据，使用 60 秒长读超时避免误报超时
            conn = open(
                creds, "${creds.baseUrl}/v1/mi-health/credentials",
                CONNECT_TIMEOUT_MS, PHOTO_READ_TIMEOUT_MS
            )
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            when (val code = conn.responseCode) {
                200 -> parse(conn, MiHealthCredentialsResponse.serializer())
                422 -> {
                    val serverMsg = extractServerError(conn)
                    ApiResult.BadRequest(serverMsg.ifBlank { "小米登录凭据已失效或验证失败，请重试" })
                }
                401, 403 -> ApiResult.AuthInvalid("设备鉴权失败")
                else -> mapCommonError(code, conn)
            }
        } catch (e: SocketTimeoutException) {
            ApiResult.Retryable("提交授权超时", e)
        } catch (e: IOException) {
            ApiResult.Retryable("网络错误", e)
        } catch (e: IllegalArgumentException) {
            ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun syncMiHealthNow(days: Int = 3): ApiResult<MiHealthSyncResponse> =
        withContext(Dispatchers.IO) {
            val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
            var conn: HttpURLConnection? = null
            try {
                conn = open(
                    creds, "${creds.baseUrl}/v1/mi-health/sync?days=$days",
                    CONNECT_TIMEOUT_MS, PHOTO_READ_TIMEOUT_MS
                )
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(0)
                conn.outputStream.use {}
                when (val code = conn.responseCode) {
                    200 -> parse(conn, MiHealthSyncResponse.serializer())
                    401, 403 -> ApiResult.AuthInvalid("设备鉴权失败")
                    else -> mapCommonError(code, conn)
                }
            } catch (e: SocketTimeoutException) {
                ApiResult.Retryable("同步超时", e)
            } catch (e: IOException) {
                ApiResult.Retryable("网络错误", e)
            } catch (e: IllegalArgumentException) {
                ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
            } finally {
                conn?.disconnect()
            }
        }

    suspend fun unbindMiHealth(): ApiResult<MiHealthUnbindResponse> =
        withContext(Dispatchers.IO) {
            val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
            var conn: HttpURLConnection? = null
            try {
                conn = open(
                    creds, "${creds.baseUrl}/v1/mi-health",
                    CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS
                )
                conn.requestMethod = "DELETE"
                when (val code = conn.responseCode) {
                    200 -> parse(conn, MiHealthUnbindResponse.serializer())
                    401, 403 -> ApiResult.AuthInvalid("设备鉴权失败")
                    else -> mapCommonError(code, conn)
                }
            } catch (e: SocketTimeoutException) {
                ApiResult.Retryable("解绑超时", e)
            } catch (e: IOException) {
                ApiResult.Retryable("网络错误", e)
            } catch (e: IllegalArgumentException) {
                ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
            } finally {
                conn?.disconnect()
            }
        }

    // ---------- 8) 客户端远程一键更新（鉴权查询与流式校验下载）----------

    suspend fun fetchLatestRelease(): ApiResult<AppReleaseResponse> = withContext(Dispatchers.IO) {
        val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
        var conn: HttpURLConnection? = null
        try {
            conn = open(creds, "${creds.baseUrl}/v1/app/latest", CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)
            conn.requestMethod = "GET"
            when (val code = conn.responseCode) {
                200 -> parse(conn, AppReleaseResponse.serializer())
                401, 403 -> ApiResult.AuthInvalid("设备鉴权失败")
                else -> mapCommonError(code, conn)
            }
        } catch (e: SocketTimeoutException) {
            ApiResult.Retryable("检查更新超时", e)
        } catch (e: IOException) {
            ApiResult.Retryable("网络错误", e)
        } catch (e: IllegalArgumentException) {
            ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 流式下载最新 APK 并做 SHA-256 强制校验：
     * - 使用当前设备 Bearer Token + X-Device-Id 鉴权，严防未授权访问；
     * - 先写入 `.part` 临时文件，支持协程随时取消，校验通过后原子重命名为目标文件。
     */
    suspend fun downloadReleaseApk(
        versionCode: Int,
        downloadPath: String,
        targetFile: File,
        expectedSha256: String,
        expectedSizeBytes: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): ApiResult<File> = withContext(Dispatchers.IO) {
        val creds = credentialsOrNull() ?: return@withContext ApiResult.NotConfigured
        val cleanPath = downloadPath.trim().takeIf { it.startsWith("/") && !it.contains("..") }
            ?: "/v1/app/download"
        val sep = if (cleanPath.contains("?")) "&" else "?"
        val url = "${creds.baseUrl}$cleanPath${sep}version_code=$versionCode"

        targetFile.parentFile?.mkdirs()
        val partFile = File(targetFile.parentFile, "${targetFile.name}.part")
        var conn: HttpURLConnection? = null
        try {
            conn = open(creds, url, CONNECT_TIMEOUT_MS, APK_DOWNLOAD_READ_TIMEOUT_MS)
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept", "application/vnd.android.package-archive, application/octet-stream")

            when (val code = conn.responseCode) {
                200 -> {
                    val contentLength = conn.contentLengthLong.takeIf { it > 0L } ?: expectedSizeBytes
                    if (contentLength > MAX_APK_DOWNLOAD_BYTES) {
                        return@withContext ApiResult.TooLarge("安装包体积超出安全上限")
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var downloaded = 0L
                    var lastNotifyMs = 0L
                    conn.inputStream.use { input ->
                        partFile.outputStream().use { out ->
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (read == 0) continue
                                downloaded += read
                                if (downloaded > MAX_APK_DOWNLOAD_BYTES) {
                                    partFile.delete()
                                    return@withContext ApiResult.TooLarge("安装包体积超出安全上限")
                                }
                                out.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                val now = System.currentTimeMillis()
                                if (now - lastNotifyMs >= 120L || (contentLength > 0L && downloaded >= contentLength)) {
                                    lastNotifyMs = now
                                    onProgress(downloaded, contentLength)
                                }
                            }
                            out.flush()
                        }
                    }
                    onProgress(downloaded, if (contentLength > 0L) contentLength else downloaded)

                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    val expectedClean = expectedSha256.trim().lowercase()
                    if (expectedClean.isNotEmpty() && actualSha != expectedClean) {
                        partFile.delete()
                        return@withContext ApiResult.Retryable("安装包完整性校验失败（SHA-256 不匹配），请重试")
                    }
                    if (targetFile.exists()) targetFile.delete()
                    if (!partFile.renameTo(targetFile)) {
                        partFile.copyTo(targetFile, overwrite = true)
                        partFile.delete()
                    }
                    ApiResult.Success(targetFile)
                }

                401, 403 -> ApiResult.AuthInvalid("设备鉴权失败")
                409 -> ApiResult.Retryable("云端版本刚更新，请重新检查更新")
                else -> mapCommonError(code, conn)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            partFile.delete()
            throw e
        } catch (e: SocketTimeoutException) {
            partFile.delete()
            ApiResult.Retryable("下载超时，请重试", e)
        } catch (e: IOException) {
            partFile.delete()
            ApiResult.Retryable("网络中断，请重试", e)
        } catch (e: IllegalArgumentException) {
            partFile.delete()
            ApiResult.BadRequest("服务器配置格式非法：${e.message.orEmpty()}")
        } finally {
            conn?.disconnect()
        }
    }

    // ---------- 9) 消费服务端一次性阅后即焚配对链接（GET /v1/pair/{code}）----------

    suspend fun fetchPairConfig(
        pairUrl: String,
        allowInsecureHttp: Boolean
    ): ApiResult<Credentials> = withContext(Dispatchers.IO) {
        val trimmed = pairUrl.trim()
        val parsed = runCatching { java.net.URI(trimmed) }.getOrNull()
        val scheme = parsed?.scheme?.lowercase().orEmpty()
        if (parsed == null || parsed.host.isNullOrBlank()) {
            return@withContext ApiResult.BadRequest("配对链接格式无效")
        }
        if (scheme != "https" && !(allowInsecureHttp && scheme == "http")) {
            return@withContext ApiResult.BadRequest("配对链接需要 HTTPS（如需 HTTP/IP 直连请先开启下方直连开关）")
        }
        var conn: HttpURLConnection? = null
        try {
            val rawConn = URL(trimmed).openConnection()
            conn = (rawConn as? HttpURLConnection)
                ?: return@withContext ApiResult.BadRequest("不支持的连接协议")
            if (scheme == "https" && conn !is HttpsURLConnection) {
                return@withContext ApiResult.BadRequest("无效的 HTTPS 连接")
            }
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "LifeAssistant-Android/${BuildConfig.VERSION_NAME}")
            when (val code = conn.responseCode) {
                200 -> parse(conn, Credentials.serializer())
                404 -> ApiResult.BadRequest("配对链接已失效或已被使用，请在服务端重新生成")
                else -> mapCommonError(code, conn)
            }
        } catch (e: SocketTimeoutException) {
            ApiResult.Retryable("拉取配对配置超时", e)
        } catch (e: IOException) {
            ApiResult.Retryable(describeNetworkError(e), e)
        } finally {
            conn?.disconnect()
        }
    }

    // ---------- 内部工具 ----------

    private suspend fun credentialsOrNull(): Credentials? {
        secureStore.ensureLoaded()
        val creds = secureStore.credentials.value ?: return null
        val allowHttp = allowHttpProvider()
        val validScheme = creds.baseUrl.startsWith("https://", ignoreCase = true) ||
            (allowHttp && creds.baseUrl.startsWith("http://", ignoreCase = true))
        if (!validScheme) return null
        if (creds.token.isBlank() || creds.device_id.isBlank()) return null
        if (!isSafeHeaderValue(creds.token) || !isSafeHeaderValue(creds.device_id)) return null
        return creds
    }

    private suspend fun open(
        creds: Credentials,
        url: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): HttpURLConnection {
        val allowHttp = allowHttpProvider()
        val parsed = runCatching { java.net.URI(url) }.getOrNull()
        val scheme = parsed?.scheme?.lowercase().orEmpty()
        require(
            parsed != null &&
                !parsed.host.isNullOrBlank() &&
                (scheme == "https" || (allowHttp && scheme == "http"))
        ) {
            if (scheme == "http") "未开启非 HTTPS 直连开关，仅允许 HTTPS 地址" else "无效的服务器地址"
        }
        val rawConn = URL(url).openConnection()
        val conn = rawConn as? HttpURLConnection
            ?: throw IllegalArgumentException("不支持的网络协议")
        if (scheme == "https" && conn !is HttpsURLConnection) {
            throw IllegalArgumentException("仅支持有效 HTTPS 连接")
        }
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        // 禁止自动跟随重定向，防止异常 301/302 把 Authorization Token 透传给第三方域名
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "LifeAssistant-Android/${BuildConfig.VERSION_NAME}")
        conn.setRequestProperty("Authorization", "Bearer ${creds.token}")
        conn.setRequestProperty("X-Device-Id", creds.device_id)
        conn.setRequestProperty("X-App-Version", BuildConfig.VERSION_NAME)
        return conn
    }

    /**
     * 先校验 Content-Type 再解析；Cloudflare 的 HTML 错误页绝不当作 JSON。
     */
    private fun <T> parse(conn: HttpURLConnection, deserializer: DeserializationStrategy<T>): ApiResult<T> {
        val contentType = conn.contentType.orEmpty()
        if (!contentType.contains("json", ignoreCase = true)) {
            runCatching { conn.inputStream?.close() }
            return ApiResult.Retryable("非 JSON 响应（$contentType）")
        }
        val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        return runCatching {
            ApiResult.Success(AppJson.decodeFromString(deserializer, body))
        }.getOrElse { e ->
            ApiResult.Retryable("JSON 解析失败", e)
        }
    }

    private fun mapCommonError(code: Int, conn: HttpURLConnection? = null): ApiResult<Nothing> {
        val serverMsg = conn?.let { extractServerError(it) }.orEmpty()
        val suffix = if (serverMsg.isNotBlank()) "：$serverMsg" else ""
        return when {
            code in 300..399 -> ApiResult.BadRequest("服务器返回重定向（$code），请检查 HTTPS 地址")
            code == 404 -> ApiResult.BadRequest("接口不存在（404），请先更新云端服务")
            code == 408 -> ApiResult.Retryable("请求超时")
            code == 429 -> ApiResult.Retryable("请求过于频繁，请稍后再试")
            code in 500..599 -> ApiResult.Retryable("服务器错误（$code）$suffix")
            code in 400..499 -> ApiResult.BadRequest("请求失败（$code）$suffix")
            else -> ApiResult.Retryable("未知响应（$code）$suffix")
        }
    }

    /** 限长读取（最多 64KB）并解析错误响应 JSON 中的 detail.error / detail / error 字段。 */
    private fun extractServerError(conn: HttpURLConnection): String = runCatching {
        val stream = conn.errorStream ?: return ""
        val buf = ByteArray(MAX_ERROR_BODY_BYTES)
        var total = 0
        stream.use { input ->
            while (total < buf.size) {
                val read = input.read(buf, total, buf.size - total)
                if (read <= 0) break
                total += read
            }
        }
        val raw = String(buf, 0, total, Charsets.UTF_8).trim()
        if (!raw.startsWith("{")) return ""
        val obj = AppJson.parseToJsonElement(raw) as? kotlinx.serialization.json.JsonObject ?: return ""
        val detail = obj["detail"]
        when (detail) {
            is kotlinx.serialization.json.JsonObject ->
                detail["error"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }.orEmpty()
            is kotlinx.serialization.json.JsonPrimitive -> detail.content
            else -> obj["error"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }.orEmpty()
        }.take(120)
    }.getOrDefault("")

    private fun gzip(data: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    private fun buildMultipartHead(
        boundary: String,
        photoId: String,
        takenAt: String,
        note: String
    ): ByteArray {
        val sb = StringBuilder(512)
        val lineEnd = "\r\n"
        sb.append("--").append(boundary).append(lineEnd)
        sb.append("Content-Disposition: form-data; name=\"photo_id\"").append(lineEnd).append(lineEnd)
        sb.append(photoId).append(lineEnd)

        sb.append("--").append(boundary).append(lineEnd)
        sb.append("Content-Disposition: form-data; name=\"taken_at\"").append(lineEnd).append(lineEnd)
        sb.append(takenAt).append(lineEnd)

        sb.append("--").append(boundary).append(lineEnd)
        sb.append("Content-Disposition: form-data; name=\"note\"").append(lineEnd).append(lineEnd)
        sb.append(note).append(lineEnd)

        sb.append("--").append(boundary).append(lineEnd)
        sb.append("Content-Disposition: form-data; name=\"file\"; filename=\"").append(photoId).append(".jpg\"").append(lineEnd)
        sb.append("Content-Type: image/jpeg").append(lineEnd).append(lineEnd)
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val PHOTO_READ_TIMEOUT_MS = 60_000
        private const val APK_DOWNLOAD_READ_TIMEOUT_MS = 120_000
        private const val MAX_APK_DOWNLOAD_BYTES = 120L * 1024L * 1024L
        private const val GZIP_THRESHOLD_BYTES = 1024
        private const val MAX_ERROR_BODY_BYTES = 64 * 1024

        /** 校验 HTTP Header 值仅含可见 ASCII 字符（拒绝换行符/空白/控制字符/非 ASCII，防抛 IllegalArgumentException）。 */
        fun isSafeHeaderValue(value: String): Boolean =
            value.isNotEmpty() && value.all { ch -> ch.code in 0x21..0x7E }

        /** 针对自托管部署常见网络错误返回明确排障提示。 */
        fun describeNetworkError(e: IOException): String = when (e) {
            is UnknownHostException -> "域名无法解析，请检查拼写或 DNS"
            is SSLException -> "HTTPS 证书验证失败（不支持未受信任自签证书，请使用正式证书或 sslip.io/Tailscale）"
            is ConnectException -> "无法连接到服务器端口，请检查服务是否启动及防火墙放行"
            is SocketTimeoutException -> "连接超时，请检查网络与服务器端口"
            else -> "网络错误（${e.javaClass.simpleName}）"
        }

        /** 判断主机名是否属于局域网、本机回环或 Tailscale/CGNAT 私网网段（100.64.0.0/10）。 */
        fun isPrivateOrLocalHost(host: String): Boolean {
            val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
            if (h.isEmpty()) return false
            if (h == "localhost" || h.endsWith(".local") || h.endsWith(".internal") || h.endsWith(".ts.net")) {
                return true
            }
            if (h == "::1" || h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80:")) {
                return true
            }
            val parts = h.split('.')
            if (parts.size != 4) return false
            val octets = parts.map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            val a = octets[0]
            val b = octets[1]
            return a == 10 ||
                a == 127 ||
                (a == 192 && b == 168) ||
                (a == 172 && b in 16..31) ||
                (a == 100 && b in 64..127)
        }

        /** 判断 URL 是否属于公网明文 HTTP 连接（需要向用户明确警示安全风险）。 */
        fun isPublicCleartextUrl(rawUrl: String): Boolean {
            val uri = runCatching { java.net.URI(rawUrl.trim()) }.getOrNull() ?: return false
            if (!uri.scheme.equals("http", ignoreCase = true)) return false
            val host = uri.host ?: return false
            return !isPrivateOrLocalHost(host)
        }

        /** 校验服务器 URL（默认强制 https://；仅当 allowInsecureHttp=true 时放行 http://）。 */
        fun validateServerUrl(rawUrl: String, allowInsecureHttp: Boolean = false): String? {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return "服务器地址不能为空"
            if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code > 0x7E }) {
                return "服务器地址包含非法空白或非 ASCII 字符"
            }
            val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
                ?: return "服务器地址格式无效"
            val scheme = uri.scheme?.lowercase().orEmpty()
            if (scheme == "http") {
                if (!allowInsecureHttp) {
                    return "默认要求 https://；如需 IP 或局域网直连，请先开启下方「允许非 HTTPS 直连」开关"
                }
            } else if (scheme != "https") {
                return "服务器地址必须以 https:// 开头"
            }
            if (uri.host.isNullOrBlank()) {
                return "服务器地址缺少有效域名或 IP"
            }
            if (uri.port != -1 && uri.port !in 1..65535) {
                return "服务器端口号非法"
            }
            if (!uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) {
                return "服务器地址不需要包含查询参数或锚点"
            }
            return null
        }
    }
}
