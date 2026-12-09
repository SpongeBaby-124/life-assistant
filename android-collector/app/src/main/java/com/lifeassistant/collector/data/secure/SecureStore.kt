package com.lifeassistant.collector.data.secure

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.lifeassistant.collector.core.AppJson
import com.lifeassistant.collector.data.prefs.collectorSecure
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 服务器凭证（仅存于 Keystore 加密后的 DataStore，UI 回显需脱敏）。
 */
@Serializable
data class Credentials(
    val url: String,
    val device_id: String,
    val token: String
) {
    val baseUrl: String get() = url.trimEnd('/')
}

/**
 * AndroidKeyStore AES-256-GCM 加密存储：Base64(iv + ciphertext) → DataStore(collector_secure)。
 */
class SecureStore(private val context: Context) {

    private val mutex = Mutex()

    @Volatile
    private var loaded: Boolean = false

    private val _credentials = MutableStateFlow<Credentials?>(null)
    val credentials: StateFlow<Credentials?> = _credentials.asStateFlow()

    /** 并发安全的单次加载屏障：保证所有调用方返回时 _credentials 已就绪且绝不与 save/clear 竞态。 */
    suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            loadLocked()
            loaded = true
        }
    }

    private suspend fun loadLocked() {
        val raw = runCatching { context.collectorSecure.data.first()[KEY_CIPHERTEXT] }.getOrNull()
        if (raw == null) {
            _credentials.value = null
            return
        }
        val decoded = runCatching {
            val plain = decrypt(raw)
            AppJson.decodeFromString(Credentials.serializer(), plain)
        }.getOrNull()
        if (decoded == null) {
            // 密文或 KeyStore 密钥损坏时自动清理旧密文与坏密钥，防止后续保存死锁
            runCatching { context.collectorSecure.edit { it.remove(KEY_CIPHERTEXT) } }
            runCatching { deleteKey() }
        }
        _credentials.value = decoded
    }

    suspend fun save(credentials: Credentials) = mutex.withLock {
        val plain = AppJson.encodeToString(Credentials.serializer(), credentials)
        val encrypted = encryptWithRecovery(plain)
        context.collectorSecure.edit { it[KEY_CIPHERTEXT] = encrypted }
        _credentials.value = credentials
        loaded = true
    }

    suspend fun clear() = mutex.withLock {
        context.collectorSecure.edit { it.remove(KEY_CIPHERTEXT) }
        runCatching { deleteKey() }
        _credentials.value = null
        loaded = true
    }

    // ---------- 加密实现 ----------

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = runCatching {
            (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        }.getOrNull()
        if (existing != null) return existing

        runCatching { if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS) }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    /** 加密遇到 KeyStore 密钥失效或异常时自动删键重建并重试一次。 */
    private fun encryptWithRecovery(plain: String): String = try {
        encrypt(plain)
    } catch (e: GeneralSecurityException) {
        runCatching { deleteKey() }
        encrypt(plain)
    } catch (e: ProviderException) {
        runCatching { deleteKey() }
        encrypt(plain)
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        require(raw.size > IV_SIZE) { "密文长度非法" }
        val iv = raw.copyOfRange(0, IV_SIZE)
        val ciphertext = raw.copyOfRange(IV_SIZE, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    private fun deleteKey() {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "life_assistant_cred_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        val KEY_CIPHERTEXT = stringPreferencesKey("credentials_cipher")
    }
}
