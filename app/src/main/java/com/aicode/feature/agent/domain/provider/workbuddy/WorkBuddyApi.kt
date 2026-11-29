package com.aicode.feature.agent.domain.provider.workbuddy

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.remote.openai.ChatCompletionRequest
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.domain.provider.joinUrl
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import retrofit2.Call

/** WorkBuddy 私有客户端协议。只实现登录、刷新、目录和聊天，不包含本地转发服务。 */
@Singleton
class WorkBuddyApi @Inject constructor(
    client: OkHttpClient,
    private val openAIApi: OpenAIApi
) {
    private val jsonClient = client.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun startLogin(region: WorkBuddyRegion): WorkBuddyLoginStart = withContext(Dispatchers.IO) {
        val request = requestBuilder(region, joinUrl(region.baseUrl, "v2/plugin/auth/state?platform=CLI"))
            .post("{}".toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val root = executeJson(request)
        val data = root.objectMember("data") ?: throw WorkBuddyApiException("登录接口缺少 data")
        val state = data.stringMember("state").orEmpty()
        val authUrl = data.stringMember("authUrl").orEmpty()
        if (state.isBlank() || authUrl.isBlank()) throw WorkBuddyApiException("登录接口缺少 state/authUrl")
        WorkBuddyLoginStart(state, authUrl, region)
    }

    suspend fun pollLogin(region: WorkBuddyRegion, state: String): WorkBuddyLoginPoll = withContext(Dispatchers.IO) {
        val url = HttpUrlParts.appendQuery(joinUrl(region.baseUrl, "v2/plugin/auth/token"), "state", state)
        val root = executeJson(requestBuilder(region, url).get().build())
        val code = root.intMember("code") ?: -1
        if (code == LOGIN_PENDING_CODE) return@withContext WorkBuddyLoginPoll.Pending
        if (code != 0) return@withContext WorkBuddyLoginPoll.Failure(root.errorMessage("登录失败（code=$code）"))
        val data = root.objectMember("data") ?: return@withContext WorkBuddyLoginPoll.Pending
        val accessToken = data.stringMember("accessToken").orEmpty()
        if (accessToken.isBlank()) return@withContext WorkBuddyLoginPoll.Pending
        val domain = data.stringMember("domain").orEmpty().ifBlank {
            if (region == WorkBuddyRegion.GLOBAL) "www.workbuddy.ai" else region.baseUrl
        }
        WorkBuddyLoginPoll.Success(
            WorkBuddySession(
                accessToken = accessToken,
                refreshToken = data.stringMember("refreshToken").orEmpty(),
                expiresAt = normalizeAbsoluteExpiry(data.longMember("expiresAt") ?: 0L)
                    .takeIf { it > 0L } ?: expiryFromJwt(accessToken),
                domain = domain,
                uid = uidFromJwt(accessToken),
                region = region
            )
        )
    }

    /** 昵称只用于设置页展示，失败由调用方忽略，不阻塞已成功的登录。 */
    suspend fun fetchNickname(region: WorkBuddyRegion, state: String, accessToken: String): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = HttpUrlParts.appendQuery(joinUrl(region.baseUrl, "v2/plugin/login/account"), "state", state)
                val request = requestBuilder(region, url)
                    .header("Authorization", "Bearer $accessToken")
                    .get().build()
                executeJson(request).objectMember("data")?.stringMember("nickname")?.takeIf { it.isNotBlank() }
            }.getOrNull()
        }

    suspend fun refresh(session: WorkBuddySession, nowEpochSeconds: Long): WorkBuddySession =
        withContext(Dispatchers.IO) {
            if (session.refreshToken.isBlank()) throw WorkBuddyApiException("缺少刷新令牌，请重新登录", sessionInvalid = true)
            val region = session.region
            val request = requestBuilder(region, joinUrl(region.baseUrl, "v2/plugin/auth/token/refresh"))
                .header("X-Refresh-Token", session.refreshToken)
                .header("X-Auth-Refresh-Source", "workbuddy")
                .apply {
                    session.enterpriseId?.takeIf { it.isNotBlank() }?.let { header("X-Enterprise-Id", it) }
                }
                .post("".toRequestBody(null))
                .build()
            val root = executeJson(request)
            requireSuccess(root, "刷新登录失败")
            val data = root.objectMember("data") ?: throw WorkBuddyApiException("刷新响应缺少 data")
            val accessToken = data.stringMember("accessToken").orEmpty()
            if (accessToken.isBlank()) throw WorkBuddyApiException("刷新响应缺少 accessToken")
            val expiresIn = data.longMember("expiresIn") ?: 0L
            session.copy(
                accessToken = accessToken,
                refreshToken = data.stringMember("refreshToken")?.takeIf { it.isNotBlank() } ?: session.refreshToken,
                expiresAt = if (expiresIn > 0) nowEpochSeconds + expiresIn else session.expiresAt,
                domain = data.stringMember("domain")?.takeIf { it.isNotBlank() } ?: session.domain,
                uid = uidFromJwt(accessToken).ifBlank { session.uid }
            )
        }

    suspend fun fetchModels(session: WorkBuddySession): List<WorkBuddyModelInfo> = withContext(Dispatchers.IO) {
        val region = session.region
        val builder = requestBuilder(region, joinUrl(region.baseUrl, "v3/config"))
            .header("Authorization", "Bearer ${session.accessToken}")
            .header("Accept", "application/json")
        if (region == WorkBuddyRegion.GLOBAL) {
            builder.header("User-Agent", region.loginUserAgent)
                .header("X-Product", "SaaS")
        } else {
            builder.header("User-Agent", CLIENT_USER_AGENT)
        }
        val root = executeJson(builder.get().build())
        requireSuccess(root, "拉取模型失败")
        parseModelCatalog(root)
    }

    // ==================================================================
    // 余额 + 成长任务（签到）正式 API —— 从清水 APP 反编译路径验证
    // CN 和 Global 两个域名都能用（测试通过）
    // ==================================================================

    /** 积分余额。路径：`billing/meter/get-user-resource`，POST `{}` */
    suspend fun fetchCredits(session: WorkBuddySession): WorkBuddyCredits = withContext(Dispatchers.IO) {
        val request = requestBuilderWithAuth(session, "billing/meter/get-user-resource")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        val root = executeJson(request)
        requireSuccess(root, "查询积分余额失败")
        parseCredits(root)
    }

    /** 从 billing/meter/get-user-resource 响应中解析出聚合余额。 */
    internal fun parseCredits(root: JsonObject): WorkBuddyCredits {
        val accounts = when {
            root.getAsJsonObject("data")
                ?.getAsJsonObject("Response")
                ?.getAsJsonObject("Data")
                ?.getAsJsonArray("Accounts") != null ->
                root.getAsJsonObject("data")
                    .getAsJsonObject("Response")
                    .getAsJsonObject("Data")
                    .getAsJsonArray("Accounts")
            root.getAsJsonObject("data")?.getAsJsonArray("Accounts") != null ->
                root.getAsJsonObject("data").getAsJsonArray("Accounts")
            else -> return WorkBuddyCredits(0.0, 0.0, 0.0, 0, 0, emptyList())
        }
        return buildCredits(accounts)
    }

    private fun JsonObject.str(key: String): String? =
        runCatching { get(key).takeIf { !it.isJsonNull }?.asString }.getOrNull()
    private fun JsonObject.int(key: String): Int? =
        runCatching { get(key).takeIf { !it.isJsonNull }?.asInt }.getOrNull()
    private fun JsonObject.dbl(key: String): Double? =
        runCatching { get(key).takeIf { !it.isJsonNull }?.asDouble }.getOrNull()
    private fun JsonObject.obj(key: String): JsonObject? =
        runCatching { getAsJsonObject(key) }.getOrNull()
    private fun JsonObject.arr(key: String): JsonArray? =
        runCatching { getAsJsonArray(key) }.getOrNull()

    private fun buildCredits(accounts: JsonArray): WorkBuddyCredits {
        val packages = accounts.mapNotNull { el ->
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val attrs = obj.arr("AccountAttributes")?.mapNotNull { a ->
                val o = a.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                o.str("Key") to o.str("Value")
            }?.toMap().orEmpty()

            CreditsPackage(
                packageName = obj.str("PackageName") ?: "",
                packageType = obj.int("PackageType") ?: 0,
                capacityRemain = obj.dbl("CapacityRemainPrecise")
                    ?: obj.int("CapacityRemain")?.toDouble() ?: 0.0,
                capacityUsed = obj.dbl("CapacityUsedPrecise")
                    ?: obj.int("CapacityUsed")?.toDouble() ?: 0.0,
                capacitySize = obj.dbl("CapacitySizePrecise")
                    ?: obj.int("CapacitySize")?.toDouble() ?: 0.0,
                cycleRemain = obj.dbl("CycleCapacityRemainPrecise")
                    ?: obj.int("CycleCapacityRemain")?.toDouble() ?: 0.0,
                cycleSize = obj.dbl("CycleCapacitySizePrecise")
                    ?: obj.int("CycleCapacitySize")?.toDouble() ?: 0.0,
                cycleUsed = obj.dbl("CycleCapacityUsedPrecise")
                    ?: obj.int("CycleCapacityUsed")?.toDouble() ?: 0.0,
                expiredTime = obj.str("ExpiredTime") ?: "",
                grantSource = attrs["grantSource"].orEmpty(),
                grantReason = attrs["grantReason"].orEmpty(),
                status = obj.int("Status") ?: obj.str("Status")?.toIntOrNull() ?: 0
            )
        }
        // 桌面端余额显示逻辑：排除体验版/免费包（grantSource 为空的），只算充值/签到/兑换的积分
        val spendable = packages.filter {
            (it.capacityRemain > 0.0 || it.cycleRemain > 0.0) && it.grantSource.isNotBlank()
        }
        val expired = packages.size - spendable.size
        val totalRemain = spendable.sumOf { maxOf(it.capacityRemain, it.cycleRemain) }
        val totalUsed = packages.sumOf { it.capacityUsed }
        val totalCapacity = packages.sumOf { it.capacitySize }
        return WorkBuddyCredits(totalRemain, totalUsed, totalCapacity, spendable.size, expired, packages)
    }

    /** 成长任务列表（含签到状态）。路径：`activity/growth/tasks/` */
    suspend fun fetchGrowthTasks(session: WorkBuddySession): JsonObject = withContext(Dispatchers.IO) {
        val request = requestBuilderWithAuth(session, "activity/growth/tasks/")
            .get()
            .build()
        val root = executeJson(request)
        requireSuccess(root, "查询成长任务失败")
        root
    }

    /**
     * 每日签到（国内版）。路径 `/v2/billing/meter/daily-checkin`，body `{}`。
     * 国际版上游无签到入口，直接返回 not-supported。
     * 来源：清水 RikkaHub 反编译验证（CLI Bearer token 可直接调用）。
     */
    suspend fun checkIn(session: WorkBuddySession): WorkBuddyCheckInResult = withContext(Dispatchers.IO) {
        if (session.region == WorkBuddyRegion.GLOBAL) {
            return@withContext WorkBuddyCheckInResult(
                ok = false, already = false, supported = false,
                message = "国际版暂无签到入口"
            )
        }
        val request = requestBuilderWithAuth(session, "v2/billing/meter/daily-checkin")
            .post("{}".toRequestBody("application/json".toMediaType()))
            // 签到需要 Origin/Referer 指向成长中心页面（清水源码验证）
            .header("Origin", session.region.origin)
            .header("Referer", "${session.region.origin}/activity/growth/tasks/")
            .build()
        runCatching {
            val root = executeJson(request)
            val code = root.intMember("code") ?: -1
            val message = root.stringMember("msg")
                ?: root.stringMember("message")
                ?: root.stringMember("displayMsg")?.let {
                    runCatching { JsonParser.parseString(it).asJsonObject.stringMember("zh") }.getOrNull()
                }
                ?: ""
            val already = message.contains("已签到") || message.contains("already", ignoreCase = true)
            val ok = code == 0 || already
            WorkBuddyCheckInResult(
                ok = ok,
                already = already,
                supported = true,
                message = when {
                    ok && already -> "今日已签到"
                    ok -> "签到成功"
                    message.isNotBlank() -> message
                    else -> "签到失败（code=$code）"
                }
            )
        }.getOrElse { e ->
            WorkBuddyCheckInResult(
                ok = false, already = false, supported = true,
                message = "签到请求失败：${e.message}"
            )
        }
    }

    /** 带完整 Auth Header 的通用 Request Builder（probe 验证过的那套头） */
    private fun requestBuilderWithAuth(session: WorkBuddySession, path: String): Request.Builder {
        val url = joinUrl(session.region.baseUrl, path)
        return Request.Builder().url(url)
            .header("Accept", "application/json, text/plain, */*")
            .header("X-Requested-With", "XMLHttpRequest")
            .header("User-Agent", CLIENT_USER_AGENT)
            .header("Origin", session.region.origin)
            .header("Referer", "${session.region.origin}/")
            .header("Authorization", "Bearer ${session.accessToken}")
            .header(if (session.uid.isBlank()) "X-No-User-Id" else "X-User-Id", if (session.uid.isBlank()) "1" else session.uid)
            .header(
                if (session.enterpriseId.isNullOrBlank()) "X-No-Enterprise-Id" else "X-Enterprise-Id",
                if (session.enterpriseId.isNullOrBlank()) "1" else session.enterpriseId
            )
            .header(if (session.domain.isBlank()) "X-No-Department-Info" else "X-Domain", if (session.domain.isBlank()) "1" else session.domain)
            .header("X-IDE-Type", "WorkBuddy")
            .header("X-IDE-Name", "WorkBuddy")
            .header("X-IDE-Version", CLIENT_VERSION)
            .header("X-Product", "SaaS")
    }

    /** 使用项目现有 Retrofit/OkHttp SSE 链，只替换端点和 WorkBuddy 协议头。 */
    fun streamChat(session: WorkBuddySession, request: ChatCompletionRequest): Call<ResponseBody> {
        val region = session.region
        val headers = chatHeaders(region, session, request)
        return openAIApi.streamChatCompletion(
            url = joinUrl(region.baseUrl, "v2/chat/completions"),
            authorization = "Bearer ${session.accessToken}",
            extraHeaders = headers,
            request = request.copy(stream = true)
        )
    }

    private fun requestBuilder(region: WorkBuddyRegion, url: String): Request.Builder =
        Request.Builder().url(url)
            .header("Accept", "application/json, text/plain, */*")
            .header("X-Requested-With", "XMLHttpRequest")
            .header("User-Agent", region.loginUserAgent)
            .header("Origin", region.origin)
            .header("Referer", "${region.origin}/")

    private fun executeJson(request: Request): JsonObject {
        jsonClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw WorkBuddyApiException(
                    "HTTP ${response.code}: ${safeError(body)}",
                    statusCode = response.code,
                    sessionInvalid = response.code == 401 || isSessionDead(body)
                )
            }
            val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                ?: throw WorkBuddyApiException("服务返回了无法解析的响应")
            return root
        }
    }

    private fun requireSuccess(root: JsonObject, fallback: String) {
        val code = root.intMember("code") ?: 0
        if (code != 0) {
            val message = root.errorMessage("$fallback（code=$code）")
            throw WorkBuddyApiException(message, sessionInvalid = isSessionDead(message))
        }
    }

    private fun chatHeaders(
        region: WorkBuddyRegion,
        session: WorkBuddySession,
        request: ChatCompletionRequest
    ): Map<String, String> = buildMap {
        put("Accept", "application/json, text/plain, */*")
        put("X-Requested-With", "XMLHttpRequest")
        put("Origin", region.origin)
        put("Referer", "${region.origin}/")
        put("User-Agent", CLIENT_USER_AGENT)
        put("Content-Type", "application/json")
        if (session.uid.isBlank()) put("X-No-User-Id", "1") else put("X-User-Id", session.uid)
        if (session.enterpriseId.isNullOrBlank()) put("X-No-Enterprise-Id", "1")
        else put("X-Enterprise-Id", session.enterpriseId)
        if (session.domain.isBlank()) put("X-No-Department-Info", "1") else put("X-Domain", session.domain)
        put("X-IDE-Type", "WorkBuddy")
        put("X-IDE-Name", "WorkBuddy")
        put("X-IDE-Version", CLIENT_VERSION)
        put("X-Product", "SaaS")
        put("X-Conversation-ID", conversationIdFor(request))
        put("X-Conversation-Request-ID", UUID.randomUUID().toString())
        val messageId = UUID.randomUUID().toString()
        put("X-Conversation-Message-ID", messageId)
        put("X-Request-ID", messageId)
    }

    private fun conversationIdFor(request: ChatCompletionRequest): String {
        val seed = request.messages.firstOrNull { it.role == "user" }?.content?.let(::flattenContent).orEmpty()
        return if (seed.isBlank()) UUID.randomUUID().toString()
        else UUID.nameUUIDFromBytes(seed.toByteArray(StandardCharsets.UTF_8)).toString()
    }

    private fun flattenContent(content: Any?): String = when (content) {
        is String -> content
        is List<*> -> content.joinToString("") { part ->
            when (part) {
                is Map<*, *> -> (part["text"] ?: part["content"])?.toString().orEmpty()
                else -> ""
            }
        }
        else -> ""
    }

    private fun parseModelCatalog(root: JsonObject): List<WorkBuddyModelInfo> {
        val data = root.objectMember("data") ?: JsonObject()
        val allowedIds = cliModelIds(data)
        val rows = modelRows(data)
        val infos = rows.mapNotNull { row ->
            if (row.isJsonPrimitive) return@mapNotNull null
            val obj = row.asJsonObject
            if (!isServable(obj)) return@mapNotNull null
            val id = obj.stringMember("id") ?: return@mapNotNull null
            val displayName = obj.stringMember("name") ?: id
            val credits = parseCredits(obj.stringMember("credits"))
            val reasoning = obj.objectMember("reasoning")
            WorkBuddyModelInfo(
                id = id,
                displayName = displayName,
                creditsMultiplier = credits,
                maxInputTokens = obj.intMember("maxInputTokens"),
                maxOutputTokens = obj.intMember("maxOutputTokens"),
                supportsImages = obj.boolMember("supportsImages") ?: false,
                supportsReasoning = obj.boolMember("supportsReasoning") ?: false,
                supportsToolCall = obj.boolMember("supportsToolCall") ?: false,
                supportsCustomTemperature = obj.has("temperature"),
                reasoningEfforts = reasoning?.arrayStringMember("supportedEfforts").orEmpty(),
                reasoningCanDisable = reasoning?.boolMember("canDisableThinking") ?: obj.boolMember("canDisableThinking") ?: false,
                reasoningDefaultEffort = reasoning?.stringMember("defaultEffort") ?: reasoning?.stringMember("effort")
            )
        }
            .filter { allowedIds.isEmpty() || it.id in allowedIds }
            .distinctBy { it.id }
            .sortedBy { it.id }
        if (infos.isEmpty() && allowedIds.isNotEmpty()) {
            return allowedIds.sorted().map { id ->
                WorkBuddyModelInfo(
                    id = id,
                    displayName = id,
                    creditsMultiplier = null,
                    maxInputTokens = null, maxOutputTokens = null,
                    supportsImages = false, supportsReasoning = false, supportsToolCall = false,
                    supportsCustomTemperature = false,
                    reasoningEfforts = emptyList(),
                    reasoningCanDisable = false,
                    reasoningDefaultEffort = null
                )
            }
        }
        return infos
    }

    /** credits 格式: "x0.03 credits" / "x2.00 credits" / "x0.00 credits"; null 表示没有这个字段。 */
    private fun parseCredits(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val match = Regex("""x([\d.]+)\s*credits""", RegexOption.IGNORE_CASE).find(raw)
        return match?.groupValues?.getOrNull(1)?.toDoubleOrNull()
    }

    /** 从 config 的 cli agent 提取允许列表；结构变化时由模型行兜底。 */
    private fun cliModelIds(data: JsonObject): Set<String> {
        val arrays = data.entrySet().mapNotNull { (_, value) -> value as? JsonArray }
        for (array in arrays) {
            for (element in array) {
                val obj = element as? JsonObject ?: continue
                val identity = listOf("id", "name", "key", "code").firstNotNullOfOrNull { obj.stringMember(it) }
                if (!identity.equals("cli", ignoreCase = true)) continue
                val models = listOf("models", "modelList", "modelIds").firstNotNullOfOrNull { obj[it] as? JsonArray }
                    ?: continue
                return models.mapNotNull(::modelId).toSet()
            }
        }
        return emptySet()
    }

    private fun modelRows(data: JsonObject): List<JsonElement> {
        listOf("models", "modelList", "modelInfos").forEach { key ->
            val array = data[key] as? JsonArray
            if (array != null && array.any { modelId(it) != null }) return array.toList()
        }
        return data.entrySet().mapNotNull { (_, value) -> value as? JsonArray }
            .firstOrNull { array -> array.any { it is JsonObject && modelId(it) != null } }
            ?.toList().orEmpty()
    }

    private fun modelId(element: JsonElement): String? {
        if (element.isJsonPrimitive) return runCatching { element.asString }.getOrNull()
        val obj = element as? JsonObject ?: return null
        return listOf("id", "model", "modelId", "name").firstNotNullOfOrNull { obj.stringMember(it) }
    }

    private fun isServable(obj: JsonObject): Boolean {
        listOf("enabled", "enable", "available", "online", "servable").forEach { key ->
            obj[key]?.takeIf { it.isJsonPrimitive }?.let {
                runCatching { if (!it.asBoolean) return false }
            }
        }
        val status = obj.stringMember("status")?.lowercase()
        return status == null || status !in setOf("disabled", "offline", "unavailable", "inactive")
    }

    private fun uidFromJwt(token: String): String = jwtPayload(token)?.stringMember("sub").orEmpty()

    private fun expiryFromJwt(token: String): Long = jwtPayload(token)?.longMember("exp") ?: 0L

    private fun jwtPayload(token: String): JsonObject? = runCatching {
        val part = token.split('.').getOrNull(1) ?: return null
        val padded = part + "=".repeat((4 - part.length % 4) % 4)
        val bytes = Base64.getUrlDecoder().decode(padded)
        JsonParser.parseString(String(bytes, StandardCharsets.UTF_8)).asJsonObject
    }.getOrNull()

    private fun normalizeAbsoluteExpiry(value: Long): Long = if (value > 10_000_000_000L) value / 1000 else value

    private fun safeError(body: String): String {
        val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
        return root?.errorMessage("")?.takeIf { it.isNotBlank() } ?: "服务返回错误"
    }

    private fun isSessionDead(body: String): Boolean =
        body.contains("Offline user session not found") || body.contains("12153")

    private fun JsonObject.errorMessage(fallback: String): String =
        objectMember("displayMsg")?.stringMember("zh")
            ?: objectMember("displayMsg")?.stringMember("en")
            ?: stringMember("msg")
            ?: stringMember("message")
            ?: fallback

    private fun JsonObject.objectMember(name: String): JsonObject? = get(name) as? JsonObject
    private fun JsonObject.stringMember(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asString }.getOrNull() }
    private fun JsonObject.longMember(name: String): Long? =
        get(name)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrNull() }
    private fun JsonObject.intMember(name: String): Int? =
        get(name)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asInt }.getOrNull() }
    private fun JsonObject.boolMember(name: String): Boolean? =
        get(name)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asBoolean }.getOrNull() }
    private fun JsonObject.arrayStringMember(name: String): List<String> =
        (get(name) as? JsonArray)?.mapNotNull { runCatching { it.asString }.getOrNull() }.orEmpty()

    private object HttpUrlParts {
        fun appendQuery(url: String, name: String, value: String): String =
            url.toHttpUrl().newBuilder().addQueryParameter(name, value).build().toString()
    }

    private companion object {
        const val TAG = "WorkBuddyApi"
        const val LOGIN_PENDING_CODE = 11217
        const val CLIENT_USER_AGENT = "CLI/2.63.2 CodeBuddy/2.63.2"
        const val CLIENT_VERSION = "2.63.2"
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }

    private fun joinUrl(base: String, path: String): String {
        val b = base.trimEnd('/')
        val p = if (path.startsWith('/')) path else "/$path"
        return "$b$p"
    }
}
