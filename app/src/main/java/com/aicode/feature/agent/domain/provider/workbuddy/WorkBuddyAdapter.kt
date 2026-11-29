package com.aicode.feature.agent.domain.provider.workbuddy

import com.aicode.feature.agent.data.remote.openai.ChatCompletionRequest
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import com.aicode.feature.agent.domain.provider.OpenAIAdapter
import com.aicode.feature.agent.domain.provider.StreamApiException
import com.aicode.feature.agent.domain.provider.joinUrl
import com.aicode.feature.agent.domain.tool.AgentTool
import javax.inject.Inject
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.collect
import okhttp3.ResponseBody
import retrofit2.Call
import retrofit2.HttpException

/** 直接连接 WorkBuddy；非流式接口通过聚合一次内部 SSE 实现。 */
class WorkBuddyAdapter @Inject constructor(
    openAIApi: OpenAIApi,
    private val workBuddyApi: WorkBuddyApi,
    private val sessionManager: WorkBuddySessionManager
) : OpenAIAdapter(openAIApi) {

    override val providerName: String get() = "WorkBuddy"

    init {
        baseUrl = WorkBuddyRegion.CN.baseUrl
        useFullUrl = false
        useResponseApi = false
        chatCacheKeyEnabled = false
    }

    override fun resolveApiUrl(): String =
        joinUrl(WorkBuddyRegion.fromBaseUrl(baseUrl).baseUrl, "v2/chat/completions")

    /** 上游拒绝 developer role。 */
    override fun systemRoleForModel(): String = "system"

    override fun normalizeSystemPrompt(systemPrompt: String): String =
        if (WorkBuddyRegion.fromBaseUrl(baseUrl) == WorkBuddyRegion.GLOBAL && systemPrompt.isBlank()) {
            "You are a helpful assistant."
        } else {
            systemPrompt
        }

    override suspend fun streamChat(url: String, request: ChatCompletionRequest): Call<ResponseBody> {
        val session = sessionManager.validSession(providerId, baseUrl)
        apiKey = session.accessToken
        return workBuddyApi.streamChat(session, request)
    }

    override suspend fun ProducerScope<AIStreamChunk>.recoverStreamRequest(
        error: Throwable,
        canRetry: Boolean,
        triedKeys: MutableSet<String>
    ): Boolean {
        if (!canRetry || !error.isAuthenticationFailure()) return false
        val failedToken = apiKey
        // triedKeys 属于本次流式调用；第二次 401 直接失败，保证最多重放一次。
        if (!triedKeys.add(AUTH_REPLAY_MARKER)) return false
        val refreshed = sessionManager.refreshAfterUnauthorized(providerId, baseUrl, failedToken)
        apiKey = refreshed.accessToken
        return true
    }

    override suspend fun complete(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?
    ): AIResponse {
        var final: AIResponse? = null
        val reasoning = StringBuilder()
        super.completeStream(systemPrompt, messages, tools, reasoningEffort).collect { chunk ->
            when (chunk) {
                is AIStreamChunk.ReasoningDelta -> reasoning.append(chunk.text)
                is AIStreamChunk.Final -> final = chunk.response
                is AIStreamChunk.Retrying -> {
                    // 网络重试会重放本轮，聚合格式不能混入上一次尝试的 thinking。
                    reasoning.setLength(0)
                    final = null
                }
                else -> Unit
            }
        }
        val result = final ?: throw java.io.IOException("WorkBuddy 流式响应缺少最终结果")
        val combinedReasoning = reasoning.toString().ifBlank { result.reasoning.orEmpty() }
        return result.copy(reasoning = combinedReasoning.takeIf { it.isNotEmpty() })
    }

    private fun Throwable.isAuthenticationFailure(): Boolean = when (this) {
        is HttpException -> code() == 401
        is StreamApiException -> code == "12153" || message?.contains("Offline user session not found") == true
        else -> false
    }

    private companion object {
        const val AUTH_REPLAY_MARKER = "__workbuddy_auth_replayed__"
    }
}
