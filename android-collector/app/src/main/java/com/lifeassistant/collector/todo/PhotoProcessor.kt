package com.lifeassistant.collector.todo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.lifeassistant.collector.core.TimeUtils
import com.lifeassistant.collector.data.db.CollectorDatabase
import com.lifeassistant.collector.data.db.PhotoQueueEntity
import com.lifeassistant.collector.work.UploadScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * 照片处理流水线：
 * EXIF 方向校正 → 采样解码防 OOM → 缩放至长边 ≤ 2000 → JPEG 重编码（天然剥离全部 EXIF）→ 入库。
 */
class PhotoProcessor(
    private val context: Context,
    private val db: CollectorDatabase
) {

    /**
     * 处理并入库一张待办照片。
     * @param deleteSourceOnSuccess 处理并入库成功后是否删除 [sourceFile]（默认 true）
     * @param deleteSourceOnFailure 处理失败时是否删除 [sourceFile]（默认 false，保留相机原图供用户点「重试」；分享缓存可传 true）
     */
    suspend fun process(
        sourceUri: Uri?,
        sourceFile: File?,
        note: String,
        deleteSourceOnSuccess: Boolean = true,
        deleteSourceOnFailure: Boolean = false
    ): String? = withContext(Dispatchers.IO) {
        val photoId = UUID.randomUUID().toString()
        var decoded: Bitmap? = null
        var oriented: Bitmap? = null
        var scaled: Bitmap? = null
        var target: File? = null
        var succeeded = false
        try {
            val orientation = readOrientation(sourceUri, sourceFile)
            val takenAt = readTakenAt(sourceUri, sourceFile)

            // 1) 读取原始宽高
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openInput(sourceUri, sourceFile)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) return@withContext null

            // 2) 2 的幂次采样，严格保证解码后长边 <= MAX_DECODE_EDGE，避免 50MP 照片原寸解码 OOM
            var sampleSize = 1
            val longEdge = maxOf(width, height)
            while (longEdge / sampleSize > MAX_DECODE_EDGE) {
                sampleSize *= 2
            }

            val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            decoded = openInput(sourceUri, sourceFile)?.use {
                BitmapFactory.decodeStream(it, null, options)
            } ?: return@withContext null

            // 3) 方向校正 + 缩放（每一步及时回收中间 Bitmap 降低峰值内存）
            oriented = applyOrientation(decoded, orientation)
            if (oriented !== decoded) {
                decoded.recycle()
                decoded = null
            }
            scaled = scaleToMaxEdge(oriented, MAX_EDGE)
            if (scaled !== oriented) {
                oriented.recycle()
                oriented = null
            }

            // 4) 重新压缩写入私有目录（重编码天然剥离 EXIF / GPS），并校验写入成功
            val photosDir = File(context.filesDir, "photos").apply { mkdirs() }
            val outFile = File(photosDir, "$photoId.jpg")
            target = outFile
            if (!compress(scaled, outFile, 80)) {
                throw IllegalStateException("compress_q80_failed")
            }
            if (outFile.length() > MAX_FILE_BYTES) {
                if (!compress(scaled, outFile, 65)) {
                    throw IllegalStateException("compress_q65_failed")
                }
            }
            if (!outFile.exists() || outFile.length() <= 0L) {
                throw IllegalStateException("empty_output_photo")
            }
            scaled.recycle()
            scaled = null

            // 5) 入库并触发紧急上传
            val now = System.currentTimeMillis()
            db.photoQueueDao().insert(
                PhotoQueueEntity(
                    photoId = photoId,
                    filePath = outFile.absolutePath,
                    takenAt = takenAt,
                    localDate = TimeUtils.todayString(),
                    note = note.take(100),
                    status = PhotoQueueEntity.STATUS_PENDING,
                    itemsCount = 0,
                    attempts = 0,
                    createdAt = now,
                    updatedAt = now
                )
            )
            succeeded = true
            // 拍照待办独立通道：立即上传至服务器并即时唤醒 Hermes
            UploadScheduler.schedulePhotosOnlyUrgent(context, delaySeconds = 1)
            photoId
        } catch (e: CancellationException) {
            if (!succeeded) runCatching { target?.delete() }
            throw e
        } catch (_: Throwable) {
            // 兜底捕获 OOM / IOException / 解码异常，清理半成品并返回 null 供 UI 友好重试
            if (!succeeded) runCatching { target?.delete() }
            null
        } finally {
            runCatching { if (scaled?.isRecycled == false) scaled.recycle() }
            runCatching { if (oriented?.isRecycled == false) oriented.recycle() }
            runCatching { if (decoded?.isRecycled == false) decoded.recycle() }
            if ((succeeded && deleteSourceOnSuccess) || (!succeeded && deleteSourceOnFailure)) {
                runCatching { sourceFile?.delete() }
            }
        }
    }

    private fun readOrientation(uri: Uri?, file: File?): Int = runCatching {
        openInput(uri, file)?.use {
            ExifInterface(it).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }
    }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

    private fun readTakenAt(uri: Uri?, file: File?): String {
        val raw = runCatching {
            openInput(uri, file)?.use {
                ExifInterface(it).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            }
        }.getOrNull()
        if (raw.isNullOrBlank()) return TimeUtils.nowIso()
        return runCatching {
            val local = LocalDateTime.parse(raw, EXIF_DATE_FORMAT)
            TimeUtils.iso(local.atZone(ZoneId.systemDefault()).toInstant())
        }.getOrDefault(TimeUtils.nowIso())
    }

    private fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }

            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun scaleToMaxEdge(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longEdge = maxOf(bitmap.width, bitmap.height)
        if (longEdge <= maxEdge) return bitmap
        val ratio = maxEdge.toFloat() / longEdge
        val width = (bitmap.width * ratio).toInt().coerceAtLeast(1)
        val height = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private fun compress(bitmap: Bitmap, target: File, quality: Int): Boolean =
        target.outputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        }

    private fun openInput(uri: Uri?, file: File?): InputStream? = when {
        uri != null -> runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
        file != null -> runCatching { FileInputStream(file) }.getOrNull()
        else -> null
    }

    private companion object {
        const val MAX_DECODE_EDGE = 4000
        const val MAX_EDGE = 2000
        const val MAX_FILE_BYTES = 2L * 1024 * 1024
        val EXIF_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")
    }
}
