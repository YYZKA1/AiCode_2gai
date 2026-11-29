package com.aicode.feature.agent.domain.provider.workbuddy

import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WorkBuddySessionManagerTest {

    private fun session(
        token: String,
        expiresAt: Long,
        region: WorkBuddyRegion = WorkBuddyRegion.CN
    ) = WorkBuddySession(
        accessToken = token,
        refreshToken = "refresh-$token",
        expiresAt = expiresAt,
        domain = "example.com",
        uid = "uid",
        region = region
    )

    @Test
    fun validSession_concurrentNearExpiry_requestsShareOneRefresh() = runTest {
        val api = mockk<WorkBuddyApi>()
        val store = mockk<WorkBuddyTokenStore>()
        val now = System.currentTimeMillis() / 1000
        val old = session("old", now + 60)
        val refreshed = session("new", now + 3600)
        var saved: WorkBuddySession? = old
        coEvery { store.read(PROVIDER_ID) } answers { saved }
        coEvery { store.write(PROVIDER_ID, any()) } answers {
            saved = secondArg()
            Unit
        }
        coEvery { api.refresh(old, any()) } coAnswers {
            delay(100)
            refreshed
        }
        val manager = WorkBuddySessionManager(api, store)

        val results = List(12) {
            async { manager.validSession(PROVIDER_ID, WorkBuddyRegion.CN.baseUrl) }
        }.awaitAll()

        assertTrue(results.all { it.accessToken == "new" })
        coVerify(exactly = 1) { api.refresh(old, any()) }
    }

    @Test
    fun validSession_transientRefreshFailure_keepsUnexpiredToken() = runTest {
        val api = mockk<WorkBuddyApi>()
        val store = mockk<WorkBuddyTokenStore>()
        val now = System.currentTimeMillis() / 1000
        val current = session("current", now + 60)
        coEvery { store.read(PROVIDER_ID) } returns current
        coEvery { api.refresh(current, any()) } throws IOException("offline")
        val manager = WorkBuddySessionManager(api, store)

        assertEquals(current, manager.validSession(PROVIDER_ID, WorkBuddyRegion.CN.baseUrl))
        coVerify(exactly = 0) { store.clear(any()) }
    }

    @Test
    fun validSession_invalidRefresh_clearsStoredSession() = runTest {
        val api = mockk<WorkBuddyApi>()
        val store = mockk<WorkBuddyTokenStore>()
        val now = System.currentTimeMillis() / 1000
        val current = session("current", now + 60)
        coEvery { store.read(PROVIDER_ID) } returns current
        coEvery { api.refresh(current, any()) } throws WorkBuddyApiException(
            "Offline user session not found",
            sessionInvalid = true
        )
        coEvery { store.clear(PROVIDER_ID) } just Runs
        val manager = WorkBuddySessionManager(api, store)

        try {
            manager.validSession(PROVIDER_ID, WorkBuddyRegion.CN.baseUrl)
            fail("Expected WorkBuddyLoginRequiredException")
        } catch (_: WorkBuddyLoginRequiredException) {
        }
        coVerify(exactly = 1) { store.clear(PROVIDER_ID) }
    }

    @Test
    fun refreshAfterUnauthorized_reusesTokenAlreadyRefreshedByAnotherRequest() = runTest {
        val api = mockk<WorkBuddyApi>()
        val store = mockk<WorkBuddyTokenStore>()
        val refreshed = session("new", System.currentTimeMillis() / 1000 + 3600)
        coEvery { store.read(PROVIDER_ID) } returns refreshed
        val manager = WorkBuddySessionManager(api, store)

        val result = manager.refreshAfterUnauthorized(
            PROVIDER_ID,
            WorkBuddyRegion.CN.baseUrl,
            failedAccessToken = "old"
        )

        assertEquals(refreshed, result)
        coVerify(exactly = 0) { api.refresh(any(), any()) }
    }

    @Test
    fun savedSession_doesNotLeakAcrossRegions() = runTest {
        val api = mockk<WorkBuddyApi>()
        val store = mockk<WorkBuddyTokenStore>()
        val current = session("cn", System.currentTimeMillis() / 1000 + 3600)
        coEvery { store.read(PROVIDER_ID) } returns current
        val manager = WorkBuddySessionManager(api, store)

        assertNull(manager.savedSession(PROVIDER_ID, WorkBuddyRegion.GLOBAL.baseUrl))
    }

    @Test
    fun login_pendingThenSuccess_persistsSessionWithNickname() = runTest {
        val api = mockk<WorkBuddyApi>()
        val store = mockk<WorkBuddyTokenStore>()
        val start = WorkBuddyLoginStart("state", "https://auth.example", WorkBuddyRegion.CN)
        val authenticated = session("token", System.currentTimeMillis() / 1000 + 3600)
        var polls = 0
        var openedUrl = ""
        coEvery { api.startLogin(WorkBuddyRegion.CN) } returns start
        coEvery { api.pollLogin(WorkBuddyRegion.CN, "state") } answers {
            if (polls++ == 0) WorkBuddyLoginPoll.Pending
            else WorkBuddyLoginPoll.Success(authenticated)
        }
        coEvery { api.fetchNickname(WorkBuddyRegion.CN, "state", "token") } returns "Tester"
        coEvery { store.write(PROVIDER_ID, any()) } just Runs
        val manager = WorkBuddySessionManager(api, store)

        val result = manager.login(PROVIDER_ID, WorkBuddyRegion.CN.baseUrl) { openedUrl = it }

        assertEquals("https://auth.example", openedUrl)
        assertEquals("Tester", result.nickname)
        coVerify(exactly = 1) { store.write(PROVIDER_ID, result) }
    }

    @Test
    fun login_cancellation_doesNotPersistSession() = runTest {
        val api = mockk<WorkBuddyApi>()
        val store = mockk<WorkBuddyTokenStore>()
        val start = WorkBuddyLoginStart("state", "https://auth.example", WorkBuddyRegion.CN)
        coEvery { api.startLogin(WorkBuddyRegion.CN) } returns start
        coEvery { api.pollLogin(WorkBuddyRegion.CN, "state") } coAnswers { awaitCancellation() }
        val manager = WorkBuddySessionManager(api, store)

        val job = launch { manager.login(PROVIDER_ID, WorkBuddyRegion.CN.baseUrl) {} }
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        coVerify(exactly = 0) { store.write(any(), any()) }
    }

    private companion object {
        const val PROVIDER_ID = "provider-1"
    }
}
