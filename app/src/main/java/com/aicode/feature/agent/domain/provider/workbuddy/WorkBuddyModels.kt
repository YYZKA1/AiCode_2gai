package com.aicode.feature.agent.domain.provider.workbuddy

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl

/** 两套账号体系；区域只由 Provider 的 baseUrl 决定，不新增数据库列。 */
@Serializable
enum class WorkBuddyRegion(val baseUrl: String, val origin: String, val loginUserAgent: String) {
    CN("https://copilot.tencent.com", "https://www.codebuddy.cn", "WorkBuddy/5.5.6"),
    GLOBAL("https://www.workbuddy.ai", "https://www.workbuddy.ai", "WorkBuddy/5.5.2");

    companion object {
        fun fromBaseUrl(baseUrl: String): WorkBuddyRegion {
            val host = runCatching { baseUrl.toHttpUrl().host.lowercase() }.getOrNull()
            return if (host == "workbuddy.ai" || host?.endsWith(".workbuddy.ai") == true) GLOBAL else CN
        }
    }
}

@Serializable
data class WorkBuddySession(
    val accessToken: String,
    val refreshToken: String,
    /** 统一为 epoch seconds。 */
    val expiresAt: Long,
    val domain: String,
    val uid: String = "",
    val nickname: String = "",
    val enterpriseId: String? = null,
    val region: WorkBuddyRegion = WorkBuddyRegion.CN
)

data class WorkBuddyLoginStart(val state: String, val authUrl: String, val region: WorkBuddyRegion)

sealed interface WorkBuddyLoginPoll {
    data object Pending : WorkBuddyLoginPoll
    data class Success(val session: WorkBuddySession) : WorkBuddyLoginPoll
    data class Failure(val message: String) : WorkBuddyLoginPoll
}

class WorkBuddyApiException(
    message: String,
    val statusCode: Int? = null,
    val sessionInvalid: Boolean = false
) : java.io.IOException(message)

class WorkBuddyLoginRequiredException(message: String = "WorkBuddy 尚未登录或登录已失效，请重新登录") :
    IllegalStateException(message)

class WorkBuddyLoginException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** 设置页登录状态；LoggedIn.modelsAfterLogin 用于首次登录后直接落入模型列表。 */
sealed interface WorkBuddyLoginUiState {
    data object LoggedOut : WorkBuddyLoginUiState
    data class AwaitingBrowser(val authUrl: String = "") : WorkBuddyLoginUiState
    data object Polling : WorkBuddyLoginUiState
    data class LoggedIn(val session: WorkBuddySession, val modelsAfterLogin: List<String> = emptyList()) : WorkBuddyLoginUiState
    data class Refreshing(val session: WorkBuddySession) : WorkBuddyLoginUiState
    data class Error(val message: String) : WorkBuddyLoginUiState
}

/**
 * WorkBuddy /v3/config 返回的完整模型行（我们之前只取了 id，现在把消耗倍率 + 能力字段都解析出来）。
 * 用于注入 CustomModelMetadataStore，让 AiCode 模型列表能显示消耗速度、能力标签等。
 */
data class WorkBuddyModelInfo(
    val id: String,
    val displayName: String,
    /** 消耗倍率，如 0.03、1.62；null 表示该模型不参与聊天（视频/图片生成等）。 */
    val creditsMultiplier: Double?,
    val maxInputTokens: Int?,
    val maxOutputTokens: Int?,
    val supportsImages: Boolean,
    val supportsReasoning: Boolean,
    val supportsToolCall: Boolean,
    val supportsCustomTemperature: Boolean,
    val reasoningEfforts: List<String>,
    val reasoningCanDisable: Boolean,
    val reasoningDefaultEffort: String?
)

/** 积分余额 —— 从 `billing/meter/get-user-resource` 解析。 */
data class WorkBuddyCredits(
    val totalRemain: Double,       // 所有活跃包剩余积分合计
    val totalUsed: Double,         // 所有活跃包已用
    val totalCapacity: Double,     // 总容量
    val activePackages: Int,       // 剩余 > 0 的包数量
    val expiredPackages: Int,      // 已过期包数量
    val packages: List<CreditsPackage>  // 所有包（含过期）
) {
    val isEmpty: Boolean get() = totalRemain <= 0.0
}

data class CreditsPackage(
    val packageName: String,
    val packageType: Int,          // 1=赠送包(签到), 2=付费包
    val capacityRemain: Double,
    val capacityUsed: Double,
    val capacitySize: Double,
    val cycleRemain: Double,
    val cycleSize: Double,
    val cycleUsed: Double,
    val expiredTime: String,
    val grantSource: String,       // daily_checkin / purchase / ...
    val grantReason: String,       // "Buddy 加油站签到" / ...
    val status: Int                // 3=已用完/过期, 1=活跃
)

/** 签到 API 返回。 */
data class WorkBuddyCheckInResult(
    val ok: Boolean,
    val already: Boolean,          // 今日已签到
    val supported: Boolean,        // 该 region 是否支持签到
    val message: String
)
