package com.aicode.feature.agent.domain.provider.workbuddy

import android.content.Context
import com.aicode.core.security.KeystoreCipher
import com.aicode.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** 每个 Provider 一份 AES-GCM 密文；令牌不进入 Provider.apiKey、备份或多 Key 轮换。 */
@Singleton
class WorkBuddyTokenStore @Inject constructor(
    @ApplicationContext context: Context
) {
    private val directory = File(context.filesDir, "workbuddy_sessions")
    private val mutex = Mutex()
    private val cache = mutableMapOf<String, WorkBuddySession?>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun read(providerId: String): WorkBuddySession? = mutex.withLock {
        if (cache.containsKey(providerId)) return@withLock cache[providerId]
        readDisk(providerId).also { cache[providerId] = it }
    }

    suspend fun write(providerId: String, session: WorkBuddySession) = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                directory.mkdirs()
                val file = fileFor(providerId)
                val encrypted = KeystoreCipher.encryptString(json.encodeToString(WorkBuddySession.serializer(), session))
                val tmp = File(directory, "${file.name}.tmp")
                tmp.writeText(encrypted)
                if (file.exists() && !file.delete()) throw java.io.IOException("无法替换旧会话文件")
                if (!tmp.renameTo(file)) {
                    file.writeText(encrypted)
                    tmp.delete()
                }
            }.onFailure {
                FileLogger.w("WorkBuddyTokenStore", "保存加密会话失败：${it.message}")
                throw it
            }
        }
        cache[providerId] = session
    }

    suspend fun clear(providerId: String) = mutex.withLock {
        cache.remove(providerId)
        withContext(Dispatchers.IO) {
            fileFor(providerId).delete()
            File(directory, "${fileFor(providerId).name}.tmp").delete()
        }
        Unit
    }

    private suspend fun readDisk(providerId: String): WorkBuddySession? = withContext(Dispatchers.IO) {
        val file = fileFor(providerId)
        if (!file.isFile) return@withContext null
        runCatching {
            val raw = file.readText()
            require(KeystoreCipher.isEncryptedString(raw)) { "会话文件不是密文" }
            json.decodeFromString(WorkBuddySession.serializer(), KeystoreCipher.decryptString(raw))
                .takeIf { it.accessToken.isNotBlank() }
        }.getOrElse {
            FileLogger.w("WorkBuddyTokenStore", "读取加密会话失败，按未登录处理：${it.message}")
            null
        }
    }

    private fun fileFor(providerId: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(providerId.toByteArray(Charsets.UTF_8))
        val name = digest.joinToString("") { "%02x".format(it) }
        return File(directory, "$name.json")
    }
}
