package com.aicode.feature.agent.domain.privileged

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.BoundedOutput
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.settings.data.repository.ToolSafetySettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import javax.inject.Inject

/**
 * 高权限命令工具：优先走 Shizuku（adb shell 身份），没有则回落 root 的 `su`。
 *
 * 与容器内的 `Bash` 不同，本工具直接作用于宿主 Android 系统：
 * 可读取 `/data`、执行 `pm` / `settings` / `dumpsys`、访问其他应用目录。
 * 需在「设置 → 软件权限」开启「启用高权限执行」，且默认每次调用都要用户确认。
 */
class PrivilegedExecTool @Inject constructor(
    private val shizukuManager: ShizukuManager,
    private val rootShellManager: RootShellManager,
    private val toolSafetySettings: ToolSafetySettingsRepository
) : AgentTool() {

    private companion object {
        const val TAG = "PrivilegedExecTool"

        const val CHANNEL_AUTO = "auto"
        const val CHANNEL_SHIZUKU = "shizuku"
        const val CHANNEL_ROOT = "root"

        const val DEFAULT_TIMEOUT_SECONDS = 120L
        const val MAX_TIMEOUT_SECONDS = 1_800L
    }

    private enum class Channel { SHIZUKU, ROOT }

    override val name = "privileged_exec"

    override val description =
        "以高权限在宿主 Android 系统执行命令：优先 Shizuku（shell 身份），没有则回落 root 的 su。" +
            "可读取 /data、执行 pm/settings/dumpsys 等系统命令。需在设置中开启「启用高权限执行」，" +
            "默认每次调用需用户确认。"

    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)

    override val parameters: Map<String, ToolParameter> = mapOf(
        "command" to ToolParameter(
            name = "command",
            type = ParameterType.STRING,
            description = "要执行的 Shell 命令（在宿主 Android 系统上以高权限运行）",
            required = true
        ),
        "channel" to ToolParameter(
            name = "channel",
            type = ParameterType.STRING,
            description = "执行通道：auto（默认，优先 Shizuku，无则 root）、shizuku、root",
            required = false
        ),
        "timeout" to ToolParameter(
            name = "timeout",
            type = ParameterType.INTEGER,
            description = "命令最长执行时间（秒），超时将被强制终止。默认 $DEFAULT_TIMEOUT_SECONDS 秒，上限 $MAX_TIMEOUT_SECONDS 秒。",
            required = false
        )
    )

    private fun resolveTimeoutMs(args: Map<String, JsonElement>): Long {
        val seconds = args["timeout"]?.jsonPrimitive?.longOrNull ?: DEFAULT_TIMEOUT_SECONDS
        return seconds.coerceIn(1L, MAX_TIMEOUT_SECONDS) * 1000L
    }

    private fun requestedChannel(args: Map<String, JsonElement>): String =
        args["channel"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase() ?: CHANNEL_AUTO

    /** 当前缓存状态下会选择的通道；无法判定时返回 null。 */
    private fun describeChannel(): String {
        val shizukuReady = shizukuManager.state.value == ShizukuState.READY
        val root = rootShellManager.state.value
        return when {
            shizukuReady && root == RootState.AVAILABLE -> "Shizuku 已就绪；root 亦可用"
            shizukuReady -> "Shizuku 已就绪"
            root == RootState.AVAILABLE -> "Root 已授权"
            root == RootState.DENIED -> "Root 未授权"
            root == RootState.UNKNOWN -> "Root 待授权"
            else -> "无可用通道"
        }
    }

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val command = args["command"]?.jsonPrimitive?.contentOrNull ?: "未知命令"
        val timeoutSeconds = resolveTimeoutMs(args) / 1000L
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = "确认执行高权限命令",
            summary = command,
            details = "将在宿主 Android 系统上执行。\n通道：${describeChannel()}\n超时：${timeoutSeconds} 秒",
            argsPreview = argsPreview
        )
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        if (!toolSafetySettings.isPrivilegedExecEnabled()) {
            return ToolResult.Error(
                "高权限执行未启用：请在 设置 → 软件权限 中开启「启用高权限执行」后重试",
                code = "PRIVILEGED_EXEC_DISABLED"
            )
        }

        val command = args["command"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数：command")

        val channel = when (requestedChannel(args)) {
            CHANNEL_SHIZUKU -> Channel.SHIZUKU
            CHANNEL_ROOT -> Channel.ROOT
            else -> if (shizukuManager.state.value == ShizukuState.READY) Channel.SHIZUKU else Channel.ROOT
        }

        return when (channel) {
            Channel.SHIZUKU -> runShizuku(command, resolveTimeoutMs(args))
            Channel.ROOT -> runRoot(command, resolveTimeoutMs(args))
        }
    }

    private suspend fun runShizuku(command: String, timeoutMs: Long): ToolResult {
        val state = shizukuManager.state.value
        if (state != ShizukuState.READY) {
            return ToolResult.Error(
                "Shizuku 未就绪：${shizukuHint(state)}；如未安装 Shizuku，可直接使用 root 通道",
                code = "SHIZUKU_NOT_READY"
            )
        }
        return try {
            FileLogger.d(TAG, "Shizuku exec (timeout=${timeoutMs}ms): $command")
            val result = shizukuManager.runCommand(command, timeoutMs)
            val output = BoundedOutput().apply { append(result.output) }.build()
            ToolResult.Success(JsonPrimitive(withExitCode(output, result.exitCode)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "Shizuku exec 失败: $command", e)
            ToolResult.Error("执行 Shizuku 命令失败：${e.message}")
        }
    }

    private suspend fun runRoot(command: String, timeoutMs: Long): ToolResult {
        return try {
            FileLogger.d(TAG, "root exec (timeout=${timeoutMs}ms): $command")
            val result = rootShellManager.run(command, timeoutMs)
            val output = BoundedOutput().apply { append(result.output) }.build()
            ToolResult.Success(JsonPrimitive(withExitCode(output, result.exitCode)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "root exec 失败: $command", e)
            ToolResult.Error(rootErrorHint(e), code = "ROOT_NOT_READY")
        }
    }

    private fun withExitCode(output: String, exitCode: Int): String =
        if (exitCode == 0) output else "$output\n(exit code: $exitCode)"

    private fun shizukuHint(state: ShizukuState): String = when (state) {
        ShizukuState.NOT_INSTALLED -> "未安装 Shizuku"
        ShizukuState.NOT_RUNNING -> "Shizuku 服务未运行"
        ShizukuState.PERMISSION_DENIED -> "本应用尚未获得 Shizuku 授权"
        ShizukuState.READY -> ""
    }

    private fun rootErrorHint(e: Exception): String {
        val state = rootShellManager.state.value
        return when (state) {
            RootState.NOT_AVAILABLE -> "Root 不可用：未检测到 su。请确认 KernelSU / Magisk 已正常工作"
            RootState.DENIED -> "Root 未授权：请在 KernelSU / Magisk 管理器中允许本应用，然后回到设置页重新测试"
            RootState.UNKNOWN -> "Root 尚未授权：请在设置 → 软件权限 中点击「启用高权限执行」完成一次授权"
            RootState.AVAILABLE -> "执行命令失败：${e.message}"
        }
    }
}
