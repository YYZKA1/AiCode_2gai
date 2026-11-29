package com.aicode.feature.agent.domain.privileged

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.BoundedOutput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Root（su）通道状态。 */
enum class RootState {
    /** 未探测到 su，或 su 不可执行。 */
    NOT_AVAILABLE,

    /** 找到 su，但尚未完成授权测试。 */
    UNKNOWN,

    /** 授权被拒（KernelSU / Magisk 未放行本应用）。 */
    DENIED,

    /** 已验证可以拿到 uid 0。 */
    AVAILABLE
}

/** 一次 root 命令结果。[exitCode] 负值表示超时或启动异常。 */
data class RootCommandResult(val output: String, val exitCode: Int)

/**
 * Root 执行后端：通过 `su -c` 以 uid 0 执行命令。
 *
 * KernelSU / Magisk 的授权弹窗是异步的，且后台或锁屏时可能不出现，故：
 * - 探测不到 su 时不主动 fork，避免无意义等待；
 * - [test] 使用独立的 15 秒授权超时，由设置页在前台触发，引导用户完成首次授权；
 * - 探测结果进程内缓存，授权变化后由设置页重新测试刷新。
 */
@Singleton
class RootShellManager @Inject constructor() {

    private companion object {
        const val TAG = "RootShellManager"

        /** 常见 su 位置：KernelSU、Magisk、APatch 与旧式实现。 */
        val SU_CANDIDATES = listOf(
            "/system/bin/su",
            "/debug_ramdisk/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su",
            "/sbin/su"
        )

        /** 首次授权等待上限，不占用命令本身的超时。 */
        const val GRANT_TIMEOUT_MS = 15_000L

        /** PATH 查询上限。 */
        const val LOOKUP_TIMEOUT_MS = 5_000L

        /** 命令超时上限，与 Shizuku / 容器命令对齐。 */
        const val MAX_TIMEOUT_MS = 1_800_000L

        const val READER_JOIN_TIMEOUT_MS = 2_000L
        const val EXIT_TIMEOUT = -1000
        const val EXIT_FAILURE = -1
    }

    private val _state = MutableStateFlow(RootState.UNKNOWN)
    val state: StateFlow<RootState> = _state.asStateFlow()

    private val detectMutex = Mutex()

    @Volatile
    private var suPath: String? = null

    /** 只做低成本探测（不触发授权弹窗），用于设置页初始化。 */
    suspend fun detect(): RootState = withContext(Dispatchers.IO) {
        detectMutex.withLock {
            val path = suPath ?: findSu()?.also { suPath = it }
            if (path == null) {
                _state.value = RootState.NOT_AVAILABLE
            } else if (_state.value == RootState.NOT_AVAILABLE) {
                _state.value = RootState.UNKNOWN
            }
            _state.value
        }
    }

    /**
     * 前台授权测试：执行 `id -u`，成功返回 uid 0 即视为可用。
     * KernelSU 的授权弹窗会在这一步出现。
     */
    suspend fun test(): RootState = withContext(Dispatchers.IO) {
        detectMutex.withLock {
            val path = suPath ?: findSu()?.also { suPath = it }
            if (path == null) {
                _state.value = RootState.NOT_AVAILABLE
                return@withLock RootState.NOT_AVAILABLE
            }
            val result = exec(path, "id -u", GRANT_TIMEOUT_MS)
            val state = when {
                result.output.lineSequence().any { it.trim() == "0" } -> RootState.AVAILABLE
                else -> RootState.DENIED
            }
            _state.value = state
            FileLogger.i(TAG, "root test: $state (exit=${result.exitCode})")
            state
        }
    }

    /** 执行 root 命令。没有可用 su 或授权失败时抛异常，由工具转成错误结果。 */
    suspend fun run(command: String, timeoutMs: Long): RootCommandResult = withContext(Dispatchers.IO) {
        val path = suPath ?: findSu()?.also { suPath = it }
            ?: run {
                _state.value = RootState.NOT_AVAILABLE
                throw IllegalStateException("设备上没有可用的 su")
            }
        val result = exec(path, command, timeoutMs.coerceIn(1_000L, MAX_TIMEOUT_MS))
        when {
            result.exitCode == 0 -> _state.value = RootState.AVAILABLE
            result.output.contains("Permission denied", ignoreCase = true) -> {
                _state.value = RootState.DENIED
                throw IllegalStateException("Root 授权被拒绝，请在 KernelSU / Magisk 中允许本应用")
            }
        }
        result
    }

    /** 依次尝试 PATH 与常见绝对路径，返回第一个可执行的 su。 */
    private fun findSu(): String? {
        val fromPath = lookupPathSu()
        if (fromPath != null) return fromPath
        return SU_CANDIDATES.firstOrNull { path ->
            runCatching { File(path).canExecute() }.getOrDefault(false)
        }
    }

    private fun lookupPathSu(): String? = runCatching {
        val process = ProcessBuilder("sh", "-c", "command -v su")
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        val finished = process.waitFor(LOOKUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!finished) process.destroyForcibly()
        output.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("/") && File(it).canExecute() }
    }.getOrNull()

    /**
     * 启动 su 进程并收集输出。
     *
     * 先起读取线程再 `waitFor`：管道写满会阻塞子进程，反过来会死锁（同 ShizukuShellService）。
     */
    private fun exec(suPath: String, command: String, timeoutMs: Long): RootCommandResult {
        var process: Process? = null
        return try {
            val started = ProcessBuilder(suPath, "-c", command)
                .redirectErrorStream(true)
                .start()
            process = started
            val output = BoundedOutput()
            val reader = Thread {
                runCatching {
                    started.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            output.append(line)
                            output.append("\n")
                        }
                    }
                }
            }
            reader.start()
            val finished = started.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) started.destroyForcibly()
            reader.join(READER_JOIN_TIMEOUT_MS)
            RootCommandResult(
                output = output.build(),
                exitCode = if (finished) started.exitValue() else EXIT_TIMEOUT
            )
        } catch (e: Exception) {
            FileLogger.w(TAG, "root exec 启动失败: ${e.message}")
            RootCommandResult(e.message ?: "执行失败", EXIT_FAILURE)
        } finally {
            process?.destroy()
        }
    }
}
