package com.aicode.feature.agent.domain.provider.workbuddy

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/** 登录轮询、按 Provider 单飞刷新，以及 401 后仅重放一次所需的凭据协调。 */
@Singleton
class WorkBuddySessionManager @Inject constructor(
    private val api: WorkBuddyApi,
    private val store: WorkBuddyTokenStore
) {
    private val locks = ConcurrentHashMap<String, Mutex>()
    private var nowEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000 }

    suspend fun savedSession(providerId: String, baseUrl: String): WorkBuddySession? {
        val region = WorkBuddyRegion.fromBaseUrl(baseUrl)
        return store.read(providerId)?.takeIf { it.region == region && it.accessToken.isNotBlank() }
    }

    suspend fun login(
        providerId: String,
        baseUrl: String,
        onAuthorizationUrl: suspend (String) -> Unit
    ): WorkBuddySession {
        val region = WorkBuddyRegion.fromBaseUrl(baseUrl)
        val started = api.startLogin(region)
        onAuthorizationUrl(started.authUrl)
        try {
            return withTimeout(LOGIN_TIMEOUT_MS) {
                while (true) {
                    when (val result = pollIgnoringTransientFailure(region, started.state)) {
                        WorkBuddyLoginPoll.Pending -> delay(POLL_INTERVAL_MS)
                        is WorkBuddyLoginPoll.Failure -> throw WorkBuddyLoginException(result.message)
                        is WorkBuddyLoginPoll.Success -> {
                            val nickname = api.fetchNickname(region, started.state, result.session.accessToken)
                            val session = result.session.copy(nickname = nickname.orEmpty())
                            store.write(providerId, session)
                            return@withTimeout session
                        }
                    }
                }
                throw WorkBuddyLoginException("登录流程异常结束")
            }
        } catch (e: TimeoutCancellationException) {
            throw WorkBuddyLoginException("登录等待超时，请重新发起登录")
        }
    }

    private suspend fun pollIgnoringTransientFailure(
        region: WorkBuddyRegion,
        state: String
    ): WorkBuddyLoginPoll = try {
        api.pollLogin(region, state)
    } catch (e: CancellationException) {
        throw e
    } catch (e: WorkBuddyApiException) {
        throw e
    } catch (e: IOException) {
        WorkBuddyLoginPoll.Pending
    }

    suspend fun validSession(providerId: String, baseUrl: String): WorkBuddySession {
        val region = WorkBuddyRegion.fromBaseUrl(baseUrl)
        return lockFor(providerId).withLock {
            val current = store.read(providerId)?.takeIf { it.region == region && it.accessToken.isNotBlank() }
                ?: throw WorkBuddyLoginRequiredException()
            val now = nowEpochSeconds()
            if (!needsRefresh(current, now)) return@withLock current
            try {
                refreshLocked(providerId, current)
            } catch (e: CancellationException) {
                throw e
            } catch (e: WorkBuddyApiException) {
                if (e.sessionInvalid) {
                    store.clear(providerId)
                    throw WorkBuddyLoginRequiredException()
                }
                // 仅临期刷新遇到网络故障时，仍可使用尚未过期的现有令牌。
                if (current.expiresAt > now) current else throw e
            } catch (e: IOException) {
                if (current.expiresAt > now) current else throw e
            }
        }
    }

    /** 若另一请求已刷新，直接复用新令牌；否则当前 Provider 在锁内只刷新一次。 */
    suspend fun refreshAfterUnauthorized(
        providerId: String,
        baseUrl: String,
        failedAccessToken: String
    ): WorkBuddySession {
        val region = WorkBuddyRegion.fromBaseUrl(baseUrl)
        return lockFor(providerId).withLock {
            val current = store.read(providerId)?.takeIf { it.region == region }
                ?: throw WorkBuddyLoginRequiredException()
            if (current.accessToken != failedAccessToken && current.accessToken.isNotBlank()) {
                return@withLock current
            }
            try {
                refreshLocked(providerId, current)
            } catch (e: WorkBuddyApiException) {
                if (e.sessionInvalid || e.statusCode == 401) {
                    store.clear(providerId)
                    throw WorkBuddyLoginRequiredException()
                }
                throw e
            }
        }
    }

    private suspend fun refreshLocked(providerId: String, current: WorkBuddySession): WorkBuddySession {
        val refreshed = api.refresh(current, nowEpochSeconds())
        store.write(providerId, refreshed)
        return refreshed
    }

    suspend fun fetchModels(providerId: String, baseUrl: String): List<WorkBuddyModelInfo> {
        val region = WorkBuddyRegion.fromBaseUrl(baseUrl)
        val session = validSession(providerId, baseUrl)
        return try {
            api.fetchModels(session)
        } catch (e: WorkBuddyApiException) {
            if (e.statusCode != 401 && !e.sessionInvalid) throw e
            val refreshed = refreshAfterUnauthorized(providerId, baseUrl, session.accessToken)
            api.fetchModels(refreshed).also {
                if (region != refreshed.region) throw WorkBuddyLoginRequiredException()
            }
        }
    }

    suspend fun logout(providerId: String) {
        lockFor(providerId).withLock { store.clear(providerId) }
        locks.remove(providerId)
    }

    private fun needsRefresh(session: WorkBuddySession, now: Long): Boolean =
        session.expiresAt <= 0L || now + REFRESH_MARGIN_SECONDS >= session.expiresAt

    private fun lockFor(providerId: String): Mutex = locks.computeIfAbsent(providerId) { Mutex() }

    private companion object {
        const val REFRESH_MARGIN_SECONDS = 5 * 60L
        const val POLL_INTERVAL_MS = 2_000L
        const val LOGIN_TIMEOUT_MS = 5 * 60_000L
    }
}
