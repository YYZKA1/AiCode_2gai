package com.aicode.feature.agent.domain.provider.workbuddy

import com.aicode.feature.agent.data.remote.openai.ChatCompletionRequest
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.data.remote.openai.OpenAIChatMessage
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Call

class WorkBuddyApiTest {

    @Test
    fun region_fromBaseUrl_separatesGlobalAndCn() {
        assertEquals(WorkBuddyRegion.GLOBAL, WorkBuddyRegion.fromBaseUrl("https://www.workbuddy.ai"))
        assertEquals(WorkBuddyRegion.GLOBAL, WorkBuddyRegion.fromBaseUrl("https://api.workbuddy.ai/"))
        assertEquals(WorkBuddyRegion.CN, WorkBuddyRegion.fromBaseUrl("https://copilot.tencent.com"))
        assertEquals(WorkBuddyRegion.CN, WorkBuddyRegion.fromBaseUrl("not-a-url"))
    }

    @Test
    fun streamChat_usesFixedV2EndpointForcesStreamAndAddsProtocolHeaders() {
        val openAIApi = mockk<OpenAIApi>()
        val call = mockk<Call<ResponseBody>>()
        val url = slot<String>()
        val authorization = slot<String>()
        val headers = slot<Map<String, String>>()
        val body = slot<ChatCompletionRequest>()
        every {
            openAIApi.streamChatCompletion(
                capture(url),
                capture(authorization),
                capture(headers),
                capture(body)
            )
        } returns call
        val api = WorkBuddyApi(OkHttpClient(), openAIApi)
        val session = session(region = WorkBuddyRegion.GLOBAL).copy(uid = "", enterpriseId = null)
        val request = ChatCompletionRequest(
            model = "model-a",
            messages = listOf(OpenAIChatMessage(role = "user", content = "hello")),
            stream = false
        )

        assertEquals(call, api.streamChat(session, request))

        assertEquals("https://www.workbuddy.ai/v2/chat/completions", url.captured)
        assertEquals("Bearer token", authorization.captured)
        assertTrue(body.captured.stream)
        assertEquals("1", headers.captured["X-No-User-Id"])
        assertEquals("1", headers.captured["X-No-Enterprise-Id"])
        assertEquals("example.com", headers.captured["X-Domain"])
        assertEquals("WorkBuddy", headers.captured["X-IDE-Type"])
        assertEquals("2.63.2", headers.captured["X-IDE-Version"])
        assertEquals("SaaS", headers.captured["X-Product"])
        assertEquals(
            UUID.nameUUIDFromBytes("hello".toByteArray(StandardCharsets.UTF_8)).toString(),
            headers.captured["X-Conversation-ID"]
        )
        assertNotNull(headers.captured["X-Conversation-Request-ID"])
        assertEquals(headers.captured["X-Conversation-Message-ID"], headers.captured["X-Request-ID"])
    }

    @Test
    fun refresh_usesDedicatedHeadersAndConvertsRelativeExpiry() = runTest {
        var seenRequest: Request? = null
        val client = clientReturning("""{"code":0,"data":{"accessToken":"new","expiresIn":120}}""") {
            seenRequest = it
        }
        val api = WorkBuddyApi(client, mockk())
        val current = session().copy(refreshToken = "refresh-old", enterpriseId = "enterprise")

        val refreshed = api.refresh(current, nowEpochSeconds = 1000)

        assertEquals("new", refreshed.accessToken)
        assertEquals("refresh-old", refreshed.refreshToken)
        assertEquals(1120, refreshed.expiresAt)
        assertEquals("refresh-old", seenRequest?.header("X-Refresh-Token"))
        assertEquals("workbuddy", seenRequest?.header("X-Auth-Refresh-Source"))
        assertEquals("enterprise", seenRequest?.header("X-Enterprise-Id"))
    }

    @Test
    fun fetchModels_filtersCliAllowListAndDisabledRows() = runTest {
        val payload = """
            {
              "code": 0,
              "data": {
                "agents": [
                  {"id": "cli", "models": ["model-b", "model-a", "disabled"]}
                ],
                "models": [
                  {"modelId": "model-b", "enabled": true},
                  {"modelId": "model-a", "enabled": true},
                  {"modelId": "disabled", "enabled": false},
                  {"modelId": "not-allowed", "enabled": true}
                ]
              }
            }
        """.trimIndent()
        val api = WorkBuddyApi(clientReturning(payload), mockk())

        assertEquals(listOf("model-a", "model-b"), api.fetchModels(session()))
    }

    @Test
    fun httpError_doesNotEchoSensitiveResponseBody() = runTest {
        val api = WorkBuddyApi(
            clientReturning("accessToken=super-secret", status = 401),
            mockk()
        )

        val error = try {
            api.fetchModels(session())
            throw AssertionError("Expected WorkBuddyApiException")
        } catch (e: WorkBuddyApiException) {
            e
        }

        assertEquals(401, error.statusCode)
        assertTrue(error.sessionInvalid)
        assertFalse(error.message.orEmpty().contains("super-secret"))
    }

    private fun session(region: WorkBuddyRegion = WorkBuddyRegion.CN) = WorkBuddySession(
        accessToken = "token",
        refreshToken = "refresh",
        expiresAt = 500,
        domain = "example.com",
        uid = "uid",
        region = region
    )

    private fun clientReturning(
        body: String,
        status: Int = 200,
        onRequest: (Request) -> Unit = {}
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            onRequest(chain.request())
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message(if (status == 200) "OK" else "Error")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        })
        .build()
}
