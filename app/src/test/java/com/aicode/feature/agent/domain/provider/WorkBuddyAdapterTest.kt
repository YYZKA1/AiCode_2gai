package com.aicode.feature.agent.domain.provider.workbuddy

import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response

class WorkBuddyAdapterTest {

    @Test
    fun complete_aggregatesTextAndReasoningAndUsesSystemRole() = runTest {
        val fixture = fixture()
        val request = slot<com.aicode.feature.agent.data.remote.openai.ChatCompletionRequest>()
        coEvery { fixture.sessions.validSession(PROVIDER_ID, any()) } returns fixture.session
        every { fixture.workBuddyApi.streamChat(fixture.session, capture(request)) } returns sseCall(
            "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"思\"},\"finish_reason\":null}]}",
            "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"考\",\"content\":\"你\"},\"finish_reason\":null}]}",
            "data: {\"choices\":[{\"delta\":{\"content\":\"好\"},\"finish_reason\":\"stop\"}]}",
            "data: [DONE]"
        )
        fixture.adapter.model = "gpt-5.2"

        val result = fixture.adapter.complete(
            "系统提示",
            listOf(AgentMessage.UserMessage(content = "你好"))
        )

        assertEquals("你好", result.content)
        assertEquals("思考", result.reasoning)
        assertEquals("stop", result.stopReason)
        assertEquals("system", request.captured.messages[0].role)
        assertEquals("系统提示", request.captured.messages[0].content)
        assertTrue(request.captured.stream)
    }

    @Test
    fun complete_globalBlankSystem_addsDefaultAndAssemblesToolCall() = runTest {
        val fixture = fixture(WorkBuddyRegion.GLOBAL)
        val request = slot<com.aicode.feature.agent.data.remote.openai.ChatCompletionRequest>()
        coEvery { fixture.sessions.validSession(PROVIDER_ID, any()) } returns fixture.session
        every { fixture.workBuddyApi.streamChat(fixture.session, capture(request)) } returns sseCall(
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"function\":{\"name\":\"readFile\",\"arguments\":\"{\\\"pat\"}}]},\"finish_reason\":null}]}",
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"h\\\":\\\"/a\\\"}\"}}]},\"finish_reason\":null}]}",
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}",
            "data: [DONE]"
        )

        val result = fixture.adapter.complete("", emptyList())

        assertEquals("You are a helpful assistant.", request.captured.messages.single().content)
        assertEquals("system", request.captured.messages.single().role)
        assertEquals("call_1", result.toolCalls.single().id)
        assertEquals("readFile", result.toolCalls.single().name)
        assertEquals(JsonPrimitive("/a"), result.toolCalls.single().arguments["path"])
        assertEquals("tool_calls", result.stopReason)
    }

    @Test
    fun stream_first401_refreshesAndReplaysEvenWithNetworkRetriesDisabled() = runTest {
        val fixture = fixture()
        val refreshed = fixture.session.copy(accessToken = "new")
        coEvery { fixture.sessions.validSession(PROVIDER_ID, any()) } returnsMany listOf(
            fixture.session,
            refreshed
        )
        coEvery {
            fixture.sessions.refreshAfterUnauthorized(PROVIDER_ID, any(), "token")
        } returns refreshed
        every { fixture.workBuddyApi.streamChat(fixture.session, any()) } returns unauthorizedCall()
        every { fixture.workBuddyApi.streamChat(refreshed, any()) } returns sseCall(
            "data: {\"choices\":[{\"delta\":{\"content\":\"成功\"},\"finish_reason\":\"stop\"}]}",
            "data: [DONE]"
        )

        val chunks = fixture.adapter.completeStream("", emptyList()).toList()

        assertEquals("成功", chunks.filterIsInstance<AIStreamChunk.Final>().single().response.content)
        coVerify(exactly = 1) {
            fixture.sessions.refreshAfterUnauthorized(PROVIDER_ID, any(), "token")
        }
        verify(exactly = 1) { fixture.workBuddyApi.streamChat(fixture.session, any()) }
        verify(exactly = 1) { fixture.workBuddyApi.streamChat(refreshed, any()) }
    }

    @Test
    fun stream_second401_failsWithoutAnotherReplay() = runTest {
        val fixture = fixture()
        val refreshed = fixture.session.copy(accessToken = "new")
        coEvery { fixture.sessions.validSession(PROVIDER_ID, any()) } returnsMany listOf(
            fixture.session,
            refreshed
        )
        coEvery {
            fixture.sessions.refreshAfterUnauthorized(PROVIDER_ID, any(), "token")
        } returns refreshed
        every { fixture.workBuddyApi.streamChat(fixture.session, any()) } returns unauthorizedCall()
        every { fixture.workBuddyApi.streamChat(refreshed, any()) } returns unauthorizedCall()

        try {
            fixture.adapter.completeStream("", emptyList()).toList()
            fail("Expected the second 401 to fail")
        } catch (_: Exception) {
        }

        coVerify(exactly = 1) {
            fixture.sessions.refreshAfterUnauthorized(PROVIDER_ID, any(), "token")
        }
        coVerify(exactly = 2) { fixture.sessions.validSession(PROVIDER_ID, any()) }
        verify(exactly = 1) { fixture.workBuddyApi.streamChat(refreshed, any()) }
    }

    private fun fixture(region: WorkBuddyRegion = WorkBuddyRegion.CN): Fixture {
        val session = WorkBuddySession(
            accessToken = "token",
            refreshToken = "refresh",
            expiresAt = System.currentTimeMillis() / 1000 + 3600,
            domain = "example.com",
            uid = "uid",
            region = region
        )
        val workBuddyApi = mockk<WorkBuddyApi>()
        val sessions = mockk<WorkBuddySessionManager>()
        val adapter = WorkBuddyAdapter(mockk<OpenAIApi>(), workBuddyApi, sessions).apply {
            providerId = PROVIDER_ID
            baseUrl = region.baseUrl
            model = "model-a"
            maxNetworkRetries = 0
        }
        return Fixture(session, workBuddyApi, sessions, adapter)
    }

    private data class Fixture(
        val session: WorkBuddySession,
        val workBuddyApi: WorkBuddyApi,
        val sessions: WorkBuddySessionManager,
        val adapter: WorkBuddyAdapter
    )

    private fun sseCall(vararg lines: String): Call<ResponseBody> {
        val body = (lines.joinToString("\n") + "\n").toResponseBody(null)
        val call = mockk<Call<ResponseBody>>()
        var canceled = false
        every { call.enqueue(any()) } answers {
            firstArg<Callback<ResponseBody>>().onResponse(call, Response.success(body))
        }
        every { call.cancel() } answers { canceled = true }
        every { call.isCanceled } answers { canceled }
        return call
    }

    private fun unauthorizedCall(): Call<ResponseBody> {
        val call = mockk<Call<ResponseBody>>()
        var canceled = false
        every { call.enqueue(any()) } answers {
            firstArg<Callback<ResponseBody>>().onResponse(
                call,
                Response.error(401, "unauthorized".toResponseBody("text/plain".toMediaType()))
            )
        }
        every { call.cancel() } answers { canceled = true }
        every { call.isCanceled } answers { canceled }
        return call
    }

    private companion object {
        const val PROVIDER_ID = "provider-1"
    }
}
