package com.aicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.agent.domain.permission.PermissionRulesRepository
import com.aicode.feature.agent.domain.privileged.RootShellManager
import com.aicode.feature.agent.domain.privileged.RootState
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.settings.data.repository.ToolSafetySettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 开启高权限执行失败的原因，由 UI 映射成本地化文案。 */
enum class PrivilegedEnableError { NO_SU, DENIED, PENDING }

/** 高权限执行后端的设置页状态与操作入口（Shizuku + root）。 */
@HiltViewModel
class ShizukuViewModel @Inject constructor(
    private val shizukuManager: ShizukuManager,
    private val rootShellManager: RootShellManager,
    private val toolSafetySettings: ToolSafetySettingsRepository,
    private val rulesRepo: PermissionRulesRepository
) : ViewModel() {

    val state: StateFlow<ShizukuState> = shizukuManager.state

    val rootState: StateFlow<RootState> = rootShellManager.state

    /** 高权限执行总开关。 */
    val privilegedEnabled: StateFlow<Boolean> = toolSafetySettings.privilegedExecEnabledFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** 开启失败等一次性提示，消费后置 null。 */
    private val _message = MutableStateFlow<PrivilegedEnableError?>(null)
    val message: StateFlow<PrivilegedEnableError?> = _message

    init {
        viewModelScope.launch { rootShellManager.detect() }
    }

    /** 重新探测状态（如从 Shizuku 应用或 KernelSU 管理器返回后）。 */
    fun refresh() {
        shizukuManager.refreshState()
        viewModelScope.launch { rootShellManager.detect() }
    }

    fun requestPermission() = shizukuManager.requestPermission()

    fun openShizukuApp() = shizukuManager.openShizukuApp()

    /**
     * 切换高权限执行开关。
     *
     * 开启时必须在**前台**完成一次 root 授权测试，KernelSU 的弹窗才会出现；
     * 失败则保持关闭并给出原因，避免工具在后台静默失败。
     */
    fun setPrivilegedEnabled(enabled: Boolean) {
        viewModelScope.launch {
            if (!enabled) {
                toolSafetySettings.setPrivilegedExecEnabled(false)
                rulesRepo.clearRulesForTool("privileged_exec", "Shizuku")
                return@launch
            }
            val shizukuReady = shizukuManager.state.value == ShizukuState.READY
            val root = if (shizukuReady) rootShellManager.state.value else rootShellManager.test()
            if (shizukuReady || root == RootState.AVAILABLE) {
                toolSafetySettings.setPrivilegedExecEnabled(true)
            } else {
                toolSafetySettings.setPrivilegedExecEnabled(false)
                rulesRepo.clearRulesForTool("privileged_exec", "Shizuku")
                _message.value = when (root) {
                    RootState.NOT_AVAILABLE -> PrivilegedEnableError.NO_SU
                    RootState.DENIED -> PrivilegedEnableError.DENIED
                    RootState.UNKNOWN -> PrivilegedEnableError.PENDING
                    RootState.AVAILABLE -> null
                }
            }
        }
    }

    /** 重新执行 root 授权测试（不改变开关）。 */
    fun testRoot() {
        viewModelScope.launch {
            val state = rootShellManager.test()
            if (state != RootState.AVAILABLE) {
                _message.value = when (state) {
                    RootState.NOT_AVAILABLE -> PrivilegedEnableError.NO_SU
                    RootState.DENIED -> PrivilegedEnableError.DENIED
                    else -> PrivilegedEnableError.PENDING
                }
            }
        }
    }

    fun consumeMessage() {
        _message.value = null
    }
}
