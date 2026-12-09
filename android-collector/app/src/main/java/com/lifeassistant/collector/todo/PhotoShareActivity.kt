package com.lifeassistant.collector.todo

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.lifeassistant.collector.App
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * 系统相册「分享」入口：接收单张或多张图片，加入上传队列。
 * 兼容 EXTRA_STREAM 与 clipData，并在 Activity 存活期内将 content:// 单次流式拷入缓存后
 * 移交应用级作用域异步压缩入库，避免返回/旋转丢图或多次重开外部 URI 流失败。
 */
class PhotoShareActivity : ComponentActivity() {

    private var dispatched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null || dispatched) {
            finish()
            return
        }
        val uris = extractUris(intent)
        if (uris.isEmpty()) {
            finish()
            return
        }
        dispatched = true

        val app = application as App
        val appContext = applicationContext
        val container = app.container

        lifecycleScope.launch {
            // 在 Activity 存活期内将每个外部 URI 单次流式拷入 cacheDir 临时文件（保留临时读权限）
            val stagedFiles = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri -> copyUriToCache(uri) }
            }
            if (stagedFiles.isEmpty()) {
                Toast.makeText(appContext, "无法读取分享的图片，请重试", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }

            // 移交 appScope 串行压缩入库，避免按返回键或切换应用中断处理
            container.appScope.launch {
                container.awaitInitialized()
                var success = 0
                for (tmpFile in stagedFiles) {
                    val photoId = container.photoProcessor.process(
                        sourceUri = null,
                        sourceFile = tmpFile,
                        note = "",
                        deleteSourceOnSuccess = true,
                        deleteSourceOnFailure = true
                    )
                    if (photoId != null) success++
                }
                withContext(Dispatchers.Main) {
                    val msg = when {
                        success <= 0 -> "照片处理失败，未能加入上传队列"
                        success < uris.size -> "已加入上传队列（成功 $success/${uris.size} 张），识别结果将发至 QQ"
                        else -> "已加入上传队列（$success 张），识别结果将发至 QQ"
                    }
                    Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
                }
            }
            finish()
        }
    }

    private fun extractUris(shareIntent: Intent?): List<Uri> {
        if (shareIntent == null) return emptyList()
        val result = LinkedHashSet<Uri>()
        when (shareIntent.action) {
            Intent.ACTION_SEND -> {
                IntentCompat.getParcelableExtra(shareIntent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.let { result.add(it) }
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                IntentCompat.getParcelableArrayListExtra(shareIntent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.forEach { result.add(it) }
            }
        }
        val clip = shareIntent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { result.add(it) }
            }
        }
        return result.toList()
    }

    private fun copyUriToCache(uri: Uri): File? {
        val tmp = File(cacheDir, "share_${UUID.randomUUID()}.tmp")
        val ok = runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                }
                true
            } ?: false
        }.getOrDefault(false)
        if (!ok || !tmp.exists() || tmp.length() <= 0L) {
            runCatching { tmp.delete() }
            return null
        }
        return tmp
    }
}
