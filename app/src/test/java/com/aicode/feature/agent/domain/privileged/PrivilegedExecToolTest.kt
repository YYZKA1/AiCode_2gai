package com.aicode.feature.agent.domain.privileged

import com.aicode.feature.agent.domain.shizuku.ShizukuCommandResult
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.settings.data.repository.ToolSafetySettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** privileged_exec：开关门禁与 Shizuku / root 双通道选择。 */
class PrivilegedExecToolTest {

    private val shizukuManager = mockk<ShizukuManager>()
    private val rootShellManager = mockk<RootShellManager>()
    private val settings = mockk<ToolSafetySettingsRepository>()

    private val shizukuState = MutableStateFlow(ShizukuState.NOT_INSTALLED)
    private val rootState = MutableStateFlow(RootState.NOT_AVAILABLE)

    private fun tool(): PrivilegedExecTool {
        every { shizukuManager.state } returns shizukuState
        every { rootShellManager.state } returns rootState
        return PrivilegedExecTool(shizukuManager, rootShellManager, settings)
    }

    private fun args(command: String, channel: String? = null): Map<String, JsonElement> = buildMap {
        put("command", JsonPrimitive(command))
        channel?.let { put("channel", JsonPrimitive(it)) }
    }

    @Test
    fun disabled_returnsError() = runTest {
        coEvery { settings.isPrivilegedExecEnabled() } returns false
        val result = tool().execute(args("id"))
        assertTrue(result is ToolResult.Error)
        assertEquals("PRIVILEGED_EXEC_DISABLED", (result as ToolResult.Error).code)
    }

    @Test
    fun auto_prefersShizukuWhenReady() = runTest {
        coEvery { settings.isPrivilegedExecEnabled() } returns true
        shizukuState.value = ShizukuState.READY
        coEvery { shizukuManager.runCommand("id", any()) } returns ShizukuCommandResult("uid=2000", 0)

        val result = tool().execute(args("id"))

        assertTrue(result is ToolResult.Success)
        coVerify(exactly = 1) { shizukuManager.runCommand("id", any()) }
        coVerify(exactly = 0) { rootShellManager.run(any(), any()) }
    }

    @Test
    fun auto_fallsBackToRootWhenShizukuUnavailable() = runTest {
        coEvery { settings.isPrivilegedExecEnabled() } returns true
        rootState.value = RootState.AVAILABLE
        coEvery { rootShellManager.run("id -u", any()) } returns RootCommandResult("0\n", 0)

        val result = tool().execute(args("id -u"))

        assertTrue(result is ToolResult.Success)
        coVerify(exactly = 1) { rootShellManager.run("id -u", any()) }
        coVerify(exactly = 0) { shizukuManager.runCommand(any(), any()) }
    }

    @Test
    fun explicitRoot_neverUsesShizuku() = runTest {
        coEvery { settings.isPrivilegedExecEnabled() } returns true
        shizukuState.value = ShizukuState.READY
        coEvery { rootShellManager.run("ls /data", any()) } returns RootCommandResult("ok", 0)

        tool().execute(args("ls /data", channel = "root"))

        coVerify(exactly = 0) { shizukuManager.runCommand(any(), any()) }
        coVerify(exactly = 1) { rootShellManager.run(any(), any()) }
    }

    @Test
    fun noChannel_returnsErrorRatherThanCrash() = runTest {
        coEvery { settings.isPrivilegedExecEnabled() } returns true
        coEvery { rootShellManager.run(any(), any()) } throws IllegalStateException("设备上没有可用的 su")

        val result = tool().execute(args("id"))

        assertTrue(result is ToolResult.Error)
        assertEquals("ROOT_NOT_READY", (result as ToolResult.Error).code)
    }
}
