package me.code4me.services.app

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vfs.LocalFileSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.code4me.api.generated.api.AcpApi
import me.code4me.api.generated.api.AuthenticationApi
import me.code4me.api.generated.api.ChatApi
import me.code4me.api.generated.api.CompletionApi
import me.code4me.api.generated.api.DeactivateSessionApi
import me.code4me.api.generated.api.MultiFileContextApi
import me.code4me.api.generated.api.ProjectApi
import me.code4me.api.generated.api.SessionApi
import me.code4me.api.generated.api.UserApi
import me.code4me.api.generated.api.UserVerificationApi
import me.code4me.api.generated.infrastructure.ClientError
import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.api.generated.infrastructure.ServerException
import me.code4me.api.generated.model.AcquireSessionGetResponse
import me.code4me.api.generated.model.ActivateProject
import me.code4me.api.generated.model.ActivateProjectPostResponse
import me.code4me.api.generated.model.AuthenticateUserPostResponse
import me.code4me.api.generated.model.BehavioralTelemetryData
import me.code4me.api.generated.model.ChatHistoryResponse
import me.code4me.api.generated.model.ChatHistoryResponsePage
import me.code4me.api.generated.model.ContextChangeType
import me.code4me.api.generated.model.ContextData
import me.code4me.api.generated.model.ContextualTelemetryData
import me.code4me.api.generated.model.CreateProject
import me.code4me.api.generated.model.CreateProjectPostResponse
import me.code4me.api.generated.model.CreateUserPostResponse
import me.code4me.api.generated.model.DeleteChatSuccessResponse
import me.code4me.api.generated.model.FeedbackCompletion
import me.code4me.api.generated.model.FileContextChangeData
import me.code4me.api.generated.model.GetUserGetResponse
import me.code4me.api.generated.model.PrepareAcpGrant
import me.code4me.api.generated.model.PrepareAcpGrantPostResponse
import me.code4me.api.generated.model.Provider
import me.code4me.api.generated.model.RequestChatCompletion
import me.code4me.api.generated.model.RequestCompletion
import me.code4me.api.generated.model.ResponseCompletionResponseData
import me.code4me.api.generated.model.UpdateMultiFileContext
import me.code4me.api.generated.model.UpdateUser
import me.code4me.api.generated.model.UpdateUserPutResponse
import me.code4me.api.generated.model.UserToAuthenticate
import me.code4me.api.generated.model.UserToCreate
import me.code4me.api.wrapper.CookieAwareApiClient
import me.code4me.research.lifecycle.ResearchLogoutHook
import me.code4me.services.config.ConfigService
import me.code4me.services.config.getConfig
import me.code4me.services.config.models.ServerConfig
import me.code4me.services.modules.manager.getModuleManager
import me.code4me.services.project.getProjectChatService
import me.code4me.services.project.getProjectMultiFileContextService
import me.code4me.services.project.getProjectTokenService
import me.code4me.services.state.AuthSettings
import me.code4me.services.state.getAuthState
import me.code4me.services.state.getPrefState
import me.code4me.utils.api.fromSerializableMap
import me.code4me.utils.api.mapsTo
import me.code4me.utils.api.toSerializableMap
import me.code4me.utils.record.Record
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import toApiModel
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

fun getAppService(): AppService {
    return service<AppService>()
}

internal fun publishSessionReady(
    publish: Boolean,
    listeners: Iterable<() -> Unit>,
    onFailure: (Throwable) -> Unit = {},
) {
    if (!publish) return
    listeners.forEach { listener -> runCatching(listener).onFailure(onFailure) }
}

/**
 * A switch to another server signs out, also when nobody is signed in (no token, so no token
 * event): the sign-out begins first, so nothing a refused login on the old server left can be
 * restored after switching back ([AuthSettings.beginSignOut]), then the stored login goes.
 */
internal fun signOutForServerChange(authState: AuthSettings) {
    authState.beginSignOut()
    authState.clearUserData()
}

internal fun deleteAccountAndClearLocalSession(
    authState: AuthSettings,
    expectedGeneration: Long,
    deleteAccount: () -> Unit,
    clearCookies: () -> Unit,
    clearAuth: () -> Unit = authState::clearUserData,
): Boolean = authState.withTokenLock {
    if (authState.tokenGeneration() != expectedGeneration) {
        throw IllegalStateException("Authentication changed before account deletion; try again")
    }
    // Before the request: a deletion the server completes while this call fails (a timeout,
    // a lost response) still began a sign-out. A refused deletion leaves it begun until the
    // next sign-in, which only makes a later refused login count as a sign-out (fail closed).
    authState.beginSignOut()
    // The HTTP interceptor reads AuthSettings.getToken() when it sends DELETE.
    // Hold the token lock through the response so another login cannot redirect
    // this irreversible request to a different account.
    deleteAccount()
    if (authState.tokenGeneration() != expectedGeneration) return@withTokenLock false
    clearCookies()
    clearAuth()
    true
}

/**
 * The server's reason for refusing an account deletion: the `message` of an HTTP 409 (the account
 * owns research studies or agent profiles), or `null` for any other failure.
 */
internal fun accountDeletionRefusal(error: ClientException): String? {
    if (error.statusCode != 409) return null
    val body = (error.response as? ClientError<*>)?.body as? String ?: return null
    return runCatching { Json.parseToJsonElement(body).jsonObject["message"]?.jsonPrimitive?.contentOrNull }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
}

/** Rows a privacy erase removed on the server, keyed like `stored_data` in the privacy API. */
data class ErasedDataCounts(
    val queries: Long,
    val chats: Long,
    val agentRuns: Long,
    val studyEnrollments: Long,
    val studyEvents: Long,
)

/**
 * The server answered a privacy erase with a non-2xx status, so nothing was cleared locally.
 * A [statusCode] of 401 means the account is no longer signed in on the server.
 */
class DataErasureException(
    val statusCode: Int,
    val serverMessage: String?,
) : RuntimeException("Data erase failed: HTTP $statusCode" + (serverMessage?.let { " ($it)" } ?: ""))

/** The user signed out or in again after confirming a privacy erase, so nothing was sent. */
class AuthenticationChangedException(message: String) : IllegalStateException(message)

/** Status code and body of a raw HTTP response. */
internal data class RawHttpResponse(val code: Int, val body: String)

// Erasing a large account can take the server longer than OkHttp's default 10 s read timeout
private const val DATA_ERASE_READ_TIMEOUT_SECONDS = 60L

/**
 * Plain client for the privacy erase, created once. It has no [CookieAwareApiClient]
 * interceptor, which would add a second Cookie header carrying the live token.
 */
internal val dataEraseHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .readTimeout(DATA_ERASE_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()
}

/**
 * `POST {baseUrl}/api/user/privacy/erase` authenticated only by [authToken], the token captured
 * when the erase was confirmed; the endpoint needs no other cookie.
 */
internal fun sendDataErase(
    baseUrl: String,
    authToken: String,
    client: OkHttpClient = dataEraseHttpClient,
): RawHttpResponse {
    val request =
        Request.Builder()
            .url("$baseUrl/api/user/privacy/erase")
            .header("Cookie", "auth_token=$authToken")
            .post("".toRequestBody("application/json".toMediaType()))
            .build()

    client.newCall(request).execute().use { response ->
        return RawHttpResponse(response.code, response.body?.string().orEmpty())
    }
}

/**
 * Sends a privacy erase for the signed-in account, then runs the local [cleanupSteps] in order.
 *
 * The token lock is held only to check [expectedGeneration] and capture that authentication's
 * token, never during the request. [eraseData] must send the captured token itself rather than
 * through the cookie interceptor, which reads the live token: a sign-in that lands while the
 * request is in flight then cannot redirect this irreversible request to a different account,
 * and EDT code that takes the lock (sign-out, the chat panel's overlay) never waits for it.
 * Each cleanup step runs only while [expectedGeneration] is still current: the local copies
 * belong to the erased account, and once it signed out no later step runs, so none can reach a
 * newer sign-in. A failing step goes to [onCleanupFailure] and the remaining steps still run,
 * because the server has already erased the data.
 *
 * @return The erased counts, or `null` when the response did not report them
 * @throws AuthenticationChangedException If authentication changed after the erase was confirmed
 * @throws DataErasureException If nobody is signed in (401, and nothing is sent) or the server
 *   answered with a non-2xx status; nothing is cleaned up
 */
internal fun eraseCollectedDataAndClearLocalData(
    authState: AuthSettings,
    expectedGeneration: Long,
    eraseData: (authToken: String) -> RawHttpResponse,
    cleanupSteps: List<() -> Unit>,
    onCleanupFailure: (Throwable) -> Unit = {},
): ErasedDataCounts? {
    val authToken =
        authState.withTokenLock {
            if (authState.tokenGeneration() != expectedGeneration) {
                throw AuthenticationChangedException("Authentication changed before the data erase; try again")
            }
            authState.getToken()
        }
    if (authToken.isNullOrBlank()) throw DataErasureException(401, "Not signed in; nothing was sent")
    val response = eraseData(authToken)
    if (response.code !in 200..299) throw DataErasureException(response.code, errorDetail(response.body))
    for (step in cleanupSteps) {
        if (authState.tokenGeneration() != expectedGeneration) break
        runCatching(step).onFailure(onCleanupFailure)
    }
    return parseErasedCounts(response.body)
}

/** The `erased` counts of a 2xx erase response, or `null` when the body does not carry them. */
private fun parseErasedCounts(body: String): ErasedDataCounts? {
    val erased = runCatching { Json.parseToJsonElement(body).jsonObject["erased"]?.jsonObject }.getOrNull() ?: return null

    fun count(key: String): Long = (erased[key] as? JsonPrimitive)?.longOrNull ?: 0L

    return ErasedDataCounts(
        queries = count("queries"),
        chats = count("chats"),
        agentRuns = count("agent_runs"),
        studyEnrollments = count("study_enrollments"),
        studyEvents = count("study_events"),
    )
}

/** The human-readable `detail` of an error response: a plain string or `detail.message`. */
private fun errorDetail(body: String): String? =
    runCatching {
        when (val detail = Json.parseToJsonElement(body).jsonObject["detail"]) {
            is JsonPrimitive -> detail.contentOrNull
            is JsonObject -> detail["message"]?.jsonPrimitive?.contentOrNull
            else -> null
        }
    }.getOrNull()

/**
 * Main application service for the Code4Me plugin.
 *
 * This service acts as the central orchestrator for all API operations including user authentication,
 * account management, and code completion requests. It manages cookie-based session authentication
 * and provides a unified interface for interacting with the Code4Me backend services.
 *
 * The service is automatically initialized when the plugin starts and remains available throughout
 * the plugin's lifecycle. All API clients are configured to use cookie-based authentication for
 * seamless session management.
 *
 * @since 1.0.0
 * @see com.intellij.openapi.components.Service
 */
@Service
class AppService {
    companion object {
        private val LOG = thisLogger()

        /** Default model ID used for completion requests */
        private const val DEFAULT_MODEL_ID = 1

        // Chat-specific timeout configurations
        private const val CHAT_CONNECT_TIMEOUT_SECONDS = 30L
        private const val CHAT_READ_TIMEOUT_SECONDS = 300L // 5 minutes for chat completions
        private const val CHAT_WRITE_TIMEOUT_SECONDS = 60L
    }

    private val configService = getConfig()
    private var serverConfig = configService.getServerConfig()
    private var sessionToken: String? = null
    private val sessionReadyListeners = CopyOnWriteArraySet<() -> Unit>()

    private fun buildApiBaseUrl(
        host: String?,
        port: Int?,
        contextPath: String?,
    ): String {
        if (host.isNullOrBlank()) return ""
        var normalizedHost = host.trim()
        // Ensure scheme present; default to https
        if (!normalizedHost.startsWith("http://") && !normalizedHost.startsWith("https://")) {
            normalizedHost = "https://" + normalizedHost
        }
        val portSegment = if (port != null && port > 0) ":$port" else ""
        val path = (contextPath ?: "").trim()
        val normalizedPath =
            when {
                path.isBlank() -> ""
                path.startsWith("/") -> path
                else -> "/$path"
            }
        return "$normalizedHost$portSegment$normalizedPath"
    }

    private var apiBaseUrl = buildApiBaseUrl(serverConfig?.host, serverConfig?.port, serverConfig?.contextPath)

    // Create a custom OkHttpClient for chat operations with extended timeouts
    private var chatHttpClient =
        CookieAwareApiClient.createClientWithCookieHandler()
            .newBuilder()
            .connectTimeout(CHAT_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(CHAT_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(CHAT_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true) // Enable automatic retry on connection failure
            .build()

    // Standard API clients with default timeouts
    private var authApi = AuthenticationApi(apiBaseUrl, CookieAwareApiClient.createClientWithCookieHandler())
    private var acpApi = AcpApi(apiBaseUrl, CookieAwareApiClient.createClientWithCookieHandler())
    private var userApi = UserApi(apiBaseUrl, CookieAwareApiClient.createClientWithCookieHandler())
    private var completionApi = CompletionApi(apiBaseUrl, CookieAwareApiClient.createClientWithCookieHandler())
    private var sessionApi = SessionApi(apiBaseUrl, CookieAwareApiClient.createClientWithCookieHandler())
    private var projectApi = ProjectApi(apiBaseUrl, CookieAwareApiClient.createClientWithCookieHandler())
    private var userVerificationApi = UserVerificationApi(apiBaseUrl, CookieAwareApiClient.createClientWithCookieHandler())
    private var deactivateSessionApi =
        DeactivateSessionApi(apiBaseUrl, CookieAwareApiClient.createClientWithCookieHandler())
    private var multiFileContextApi =
        MultiFileContextApi(apiBaseUrl, CookieAwareApiClient.createClientWithCookieHandler())
    private val fileSnapshotCache = mutableMapOf<String, String>()
    val fileHashes = mutableMapOf<String, Int>()

    // Chat API with extended timeout configuration
    private var chatApi = ChatApi(apiBaseUrl, chatHttpClient)

    val currentGenerationProject = AtomicReference<Project?>(null)

    init {
        try {
            val prefs = getPrefState()
            val host = prefs.lastServerHost
            val port = prefs.lastServerPort
            val contextPath = prefs.lastServerContextPath
            if (!host.isNullOrBlank()) {
                val timeout = serverConfig?.timeout ?: 30
                // Do not carry a localhost/container acpRuntimeBaseUrl override
                // into a restored server selection; the runtime URL defaults to
                // the selected host unless explicitly reconfigured.
                setServerConfig(
                    ServerConfig(
                        host = host,
                        port = port,
                        contextPath = contextPath ?: "",
                        timeout = timeout,
                        acpRuntimeBaseUrl = null,
                    ),
                    restoringSavedSelection = true,
                )
            }
        } catch (e: Exception) {
            LOG.warn("Failed to apply last server selection on startup", e)
        }
        LOG.info("AppService initialized with API base URL: $apiBaseUrl")
    }

    /**
     * Point the plugin at [newServer]. A different server signs the user out, as the
     * stored login belongs to the old one; [restoringSavedSelection] is the startup
     * restore of the server picked earlier, whose login is the stored one. The
     * one-argument JVM overload stays for reflective callers (the UI tests).
     */
    @Synchronized
    @JvmOverloads
    fun setServerConfig(
        newServer: ServerConfig,
        restoringSavedSelection: Boolean = false,
    ) {
        val previousBaseUrl = apiBaseUrl
        // Runtime overrides are environment-specific. A server selected in the UI must not
        // inherit a localhost/container override from plugin.conf or a previous server.
        val effectiveServer = newServer
        val displayPort = if (effectiveServer.port > 0) ":${effectiveServer.port}" else ""
        LOG.info("Switching server to ${effectiveServer.host}$displayPort${effectiveServer.contextPath}")
        // Clear cookies to avoid leaking sessions across environments
        try {
            CookieAwareApiClient.clearCookies()
        } catch (e: Exception) {
            LOG.warn("Failed to clear cookies when switching server", e)
        }
        serverConfig = effectiveServer
        apiBaseUrl = buildApiBaseUrl(effectiveServer.host, effectiveServer.port, effectiveServer.contextPath)
        if (previousBaseUrl != apiBaseUrl && !restoringSavedSelection) {
            signOutForServerChange(getAuthState())
            ProjectManager.getInstance().openProjects.forEach { project ->
                getProjectTokenService(project).clearProjectToken()
                getProjectTokenService(project).setActivated(false)
            }
            runCatching {
                me.code4me.services.agent.getParticipantAgentSetupService().onServerChanged()
            }.onFailure { LOG.warn("Failed to reset participant setup on server change", it) }
        }

        // Recreate clients with the new base URL
        val defaultClient = CookieAwareApiClient.createClientWithCookieHandler()
        authApi = AuthenticationApi(apiBaseUrl, defaultClient)
        acpApi = AcpApi(apiBaseUrl, defaultClient)
        userApi = UserApi(apiBaseUrl, defaultClient)
        completionApi = CompletionApi(apiBaseUrl, defaultClient)
        sessionApi = SessionApi(apiBaseUrl, defaultClient)
        projectApi = ProjectApi(apiBaseUrl, defaultClient)
        userVerificationApi = UserVerificationApi(apiBaseUrl, defaultClient)
        deactivateSessionApi = DeactivateSessionApi(apiBaseUrl, defaultClient)
        multiFileContextApi = MultiFileContextApi(apiBaseUrl, defaultClient)

        // Rebuild chat client with extended timeouts
        chatHttpClient =
            CookieAwareApiClient.createClientWithCookieHandler()
                .newBuilder()
                .connectTimeout(CHAT_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(CHAT_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(CHAT_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        chatApi = ChatApi(apiBaseUrl, chatHttpClient)
    }

    /**
     * Returns the resolved base URL used by the OpenAPI-generated clients, so raw-HTTP callers
     * such as [me.code4me.services.agent.LocalProxyServer] can target the same host.
     */
    fun getApiBaseUrl(): String = apiBaseUrl

    /**
     * Base URL that a locally-running ACP agent runtime should call. Falls back to the plugin's
     * own base URL when no runtime-specific override is configured.
     */
    fun getAcpRuntimeBaseUrl(): String = serverConfig?.acpRuntimeBaseUrl?.trim()?.takeIf { it.isNotBlank() } ?: apiBaseUrl

    /** Requests a one-time ACP launch grant for the given project/workspace pair. */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun prepareAcpGrant(request: PrepareAcpGrant): PrepareAcpGrantPostResponse {
        return acpApi.prepareAcpGrantApiAcpGrantPost(request)
    }

    /** Requests a protocol-v1 launch grant without persisting the short-lived credential. */
    fun prepareManagedAcpGrant(
        project: Project,
        projectId: UUID,
        workspace: String,
        pathFormat: String,
        launchId: String,
    ): String {
        val payload = buildJsonObject {
            put("project_id", projectId.toString())
            put("workspace", workspace)
            put("path_format", pathFormat)
            put("managed_protocol_version", "1")
            put("launch_id", launchId)
        }.toString()
        val request = Request.Builder()
            .url("$apiBaseUrl/api/acp/grant")
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()
        currentGenerationProject.set(project)
        try {
            CookieAwareApiClient.sharedOkHttpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw IOException("ACP grant request failed: HTTP ${response.code}")
                if (body.isBlank()) throw IOException("ACP grant request returned an empty response")
                return body
            }
        } finally {
            currentGenerationProject.compareAndSet(project, null)
        }
    }

    /** Checks the hosted backend for managed-protocol v1 readiness. */
    fun checkManagedCapabilities(): Result<Unit> = runCatching {
        val request = Request.Builder()
            .url("$apiBaseUrl/api/acp/capabilities")
            .get()
            .build()
        CookieAwareApiClient.sharedOkHttpClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (response.code == 503) {
                throw IOException(
                    "Study server is not ready (HTTP 503). Update the server before study work: $body",
                )
            }
            if (!response.isSuccessful) {
                throw IOException("Study server is unavailable at $apiBaseUrl (HTTP ${response.code}). Check network and server selection.")
            }
            val root = Json.parseToJsonElement(body).jsonObject
            val versions = root["managed_protocol_versions"]?.jsonArray
                ?.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }
                .orEmpty()
            if ("1" !in versions) {
                throw IOException("Study server does not support managed protocol v1. Contact the study coordinator.")
            }
            val ready = root["schema_ready"]?.toString() == "true"
            if (!ready) {
                throw IOException("Study server schema is not ready. Contact the study coordinator.")
            }
        }
        val readinessRequest = Request.Builder()
            .url("$apiBaseUrl/api/acp/readiness")
            .get()
            .build()
        CookieAwareApiClient.sharedOkHttpClient.newCall(readinessRequest).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val detail = runCatching {
                    Json.parseToJsonElement(body).jsonObject["detail"]?.jsonPrimitive?.content
                }.getOrNull()
                throw IOException(
                    detail ?: "Your study agent assignment is not ready (HTTP ${response.code}). Contact the study coordinator.",
                )
            }
            val root = Json.parseToJsonElement(body).jsonObject
            if (root["ready"]?.toString() != "true" || root["runtime"]?.jsonPrimitive?.content != "code4me2-agent") {
                throw IOException("Your assigned agent runtime is not supported by this participant release.")
            }
        }
    }

    // ========= Authentication Methods =========

    /**
     * Stores the authentication response data in the application's auth state.
     *
     * This method extracts the session token from cookies and user information from the response,
     * then persists them to the auth state for use throughout the application session.
     *
     * @param response The authentication response containing user data and session information
     */
    private fun storeAuthenticationResponse(response: AuthenticateUserPostResponse) {
        val authSettings = getAuthState()

        // The auth token lives in response.user.authToken. response.message is only a human
        // readable status string ("User authenticated successfully") and must never be stored
        // as a token. The cookie store is a fallback: it can be empty or stale for a different
        // URI, so it is consulted second rather than first.
        val authToken =
            response.user.authToken?.toString()
                ?: CookieAwareApiClient.getAuthToken()
        if (!authToken.isNullOrBlank()) {
            authSettings.setToken(authToken)
        } else {
            LOG.warn("Authentication response contained no auth token — session will not be persisted")
        }

        // Store user profile information
        authSettings.setUserName(response.user.name)
        authSettings.setUserEmail(response.user.email)

        LOG.info("Authentication data stored successfully for user: ${response.user.email}")
    }

    /**
     * Authenticates a user using email and password credentials.
     *
     * This method performs traditional username/password authentication against the Code4Me backend.
     * Upon successful authentication, the user's session information is automatically stored
     * and cookies are managed for subsequent API requests.
     *
     * @param email The user's email address (must be a valid email format)
     * @param password The user's password
     * @return [AuthenticateUserPostResponse] containing user information and session details
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If authentication fails due to invalid credentials (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     * @throws IllegalArgumentException If email or password parameters are invalid
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun authenticateUser(
        email: String,
        password: String,
    ): AuthenticateUserPostResponse {
        require(email.isNotBlank()) { "Email cannot be blank" }
        require(password.isNotBlank()) { "Password cannot be blank" }

        val userToAuthenticate =
            UserToAuthenticate(
                email = email,
                password = password,
                provider = Provider.no_provider,
                token = "",
            )

        return try {
            val response = authApi.authenticateUserApiUserAuthenticatePost(userToAuthenticate)

            if (!response.user.preference.isNullOrEmpty()) {
                LOG.info("User preferences found, updating preference state")
                getPrefState().fromSerializableMap(response.user.preference!!)
            } else {
                LOG.info("No user preferences found, using default preference state")
            }

            val configService = ConfigService.fromConfigString(response.config)
            val instantiatedModules = configService.instantiateModules()
            LOG.info("Modules instantiated successfully: ${instantiatedModules.size} modules")

            // Get the ModuleManager for this project
            val moduleManager = getModuleManager()
            // Store the instantiated modules in the ModuleManager
            moduleManager.storeModules(instantiatedModules)

            // Initialize all enabled modules
            moduleManager.initializeModules()
            thisLogger().info("Modules initialized successfully.")

            if (!response.user.preference.isNullOrEmpty()) {
                LOG.info("User preferences found, updating preference state")
                getPrefState().fromSerializableMap(response.user.preference!!)
            } else {
                LOG.info("No user preferences found, using default preference state")
            }

            // Execute module initialization on a background thread to avoid blocking the UI
            ApplicationManager.getApplication().executeOnPooledThread {
                try {
                    // after that make sure that the current state of the preferences is updated
                    updateUser(
                        UpdateUser(
                            preference = getPrefState().toSerializableMap(),
                        ),
                    )
                } catch (e: Exception) {
                    thisLogger().error("Failed to initialize modules", e)
                }
            }

            // for all of the open projects, we need to set their project token service activated to false
            ProjectManager.getInstance().openProjects.forEach { project ->
                // get the project token service for the project
                val projectTokenService = getProjectTokenService(project)
                // set the activated state to false
                projectTokenService.setActivated(false)
            }

            // the reason this is moved so far down is because there is a change listener
            // on the auth state values (so the token, user name, and email)
            // that will update the UI components when the values change
            // and we want to make sure that the modules are initialized before we store the auth state
            storeAuthenticationResponse(response)
            LOG.info("User authenticated successfully: $email")

            response
        } catch (e: Exception) {
            LOG.warn("Authentication failed for user: $email", e)
            throw e
        }
    }

    // ============ Session Methods ============

    /**
     * Stores the session response data in the application's auth state.
     *
     * This method extracts the session token from the response and stores it in the auth state
     * for use throughout the application session. It also handles cookie-based session management.
     *
     * @param response The session response containing session token and message
     */
    private fun storeSessionResponse(
        response: AcquireSessionGetResponse,
        publishReady: Boolean,
    ) {
        sessionToken = CookieAwareApiClient.getSessionToken()
        if (sessionToken.isNullOrBlank()) {
            LOG.warn("Session token is null or blank, using response message instead")
            sessionToken = response.sessionToken
        }
        LOG.info("Session data stored successfully: ${response.message}")
        publishSessionReady(publishReady, sessionReadyListeners) { LOG.warn("Session-ready listener failed", it) }
    }

    /** Adds a listener that runs after a server session has been acquired and stored. */
    fun addSessionReadyListener(listener: () -> Unit) {
        sessionReadyListeners += listener
    }

    /** Removes a listener previously registered by [addSessionReadyListener]. */
    fun removeSessionReadyListener(listener: () -> Unit) {
        sessionReadyListeners -= listener
    }

    /**
     * Acquires or creates a session token using the provided auth token.
     *
     * This method requests a session from the Code4Me backend using an authentication token.
     * If no session is currently associated with the auth token, a new session will be created
     * and stored in the backend. The session token is automatically stored locally for
     * subsequent API requests.
     *
     * @param authToken The authentication token used to acquire the session (optional, defaults to "auth_token")
     * @return [AcquireSessionGetResponse] containing the session token and success message
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If the auth token is invalid or expired (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     * @throws IllegalArgumentException If the auth token is blank when provided
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun acquireSession(authToken: String? = "auth_token"): AcquireSessionGetResponse {
        return acquireSession(authToken, publishReady = true)
    }

    /**
     * @param unauthorizedIsExpected true only for the reconciliation re-acquire with
     * the stored token: a 401 there means the server does not accept the stored
     * login, an expected state, so it is logged as one line without a stack trace.
     * Every other failure, and every failure of the interactive path, keeps the
     * full warning.
     */
    private fun acquireSession(
        authToken: String?,
        publishReady: Boolean,
        unauthorizedIsExpected: Boolean = false,
    ): AcquireSessionGetResponse {
        authToken?.let { token ->
            require(token.isNotBlank()) { "Auth token cannot be blank" }
        }

        return try {
            val response = sessionApi.acquireSessionApiSessionAcquireGet(authToken)
            storeSessionResponse(response, publishReady)
            LOG.info("Session acquired successfully with auth token")
            response
        } catch (e: Exception) {
            if (unauthorizedIsExpected && e is ClientException && e.statusCode == 401) {
                LOG.info("Session acquisition with the stored auth token was refused (HTTP 401): the stored login is not valid on the server")
            } else {
                LOG.warn("Failed to acquire session with auth token", e)
            }
            throw e
        }
    }

    /**
     * Acquires a session using the currently stored authentication token.
     *
     * This is a convenience method that uses the authentication token stored in the local
     * auth state to acquire a session. If no auth token is stored locally, it will fall back
     * to using the default auth token.
     *
     * @return [AcquireSessionGetResponse] containing the session token and success message
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If the stored auth token is invalid or expired (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun acquireSessionWithStoredToken(): AcquireSessionGetResponse {
        return acquireSessionWithStoredToken(publishReady = true)
    }

    /** Reconciliation acquisition does not broadcast readiness back into every project loop. */
    internal fun acquireSessionForReconciliation(): AcquireSessionGetResponse {
        return acquireSessionWithStoredToken(publishReady = false)
    }

    private fun acquireSessionWithStoredToken(publishReady: Boolean): AcquireSessionGetResponse {
        val authSettings = getAuthState()
        val storedToken = authSettings.getToken()

        return if (storedToken?.isNotBlank() ?: false) {
            // Only the reconciliation re-acquire (no readiness broadcast) treats a
            // refused stored login as expected; the interactive path logs as before.
            acquireSession(storedToken, publishReady, unauthorizedIsExpected = !publishReady)
        } else {
            LOG.info("No stored auth token found, using default token for session acquisition")
            acquireSession("auth_token", publishReady)
        }
    }

    /**
     * Refreshes the current session by acquiring a new session token.
     *
     * This method is useful when the current session may have expired or when you want to
     * ensure you have a fresh session token. It uses the currently stored authentication
     * token to acquire a new session.
     *
     * @return [AcquireSessionGetResponse] containing the new session token and success message
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If the stored auth token is invalid or expired (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun refreshSession(): AcquireSessionGetResponse {
        LOG.info("Refreshing session token")
        return acquireSessionWithStoredToken()
    }

    /**
     * Checks if a valid session is currently available.
     *
     * This method verifies if there's a session token stored in the auth state,
     * indicating that a session has been established.
     *
     * @return true if a session token is available, false otherwise
     */
    fun hasValidSession(): Boolean {
        val authSettings = getAuthState()
        val hasSession = authSettings.getToken()?.isNotBlank()
        LOG.debug("Session validity check: $hasSession")
        return hasSession == true
    }

    /**
     * Deactivates the current user session.
     *
     * This method sends a request to the Code4Me backend to deactivate the current session.
     * It uses the stored authentication token to validate the request. Upon successful deactivation,
     * the local session state is cleared.
     *
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If the session token is invalid or deactivation fails (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun deactivateSession() {
        try {
            val response = deactivateSessionApi.deactivateSessionApiSessionDeactivatePut()
            LOG.info("Session deactivated successfully: ${response.message}")
        } catch (e: Exception) {
            LOG.warn("Failed to deactivate session", e)
            throw e
        }
    }

    // ============ Project Management Methods ============

    /**
     * Stores the project creation response data locally.
     *
     * This method extracts the project token from the response and stores it locally
     * for use in subsequent project-related operations.
     *
     * @param response The project creation response containing project token and details
     */
    private fun storeProjectResponse(
        project: Project,
        response: CreateProjectPostResponse,
    ) {
        getProjectTokenService(project).setProjectToken(response.projectToken)
        LOG.info("Project data stored successfully: ${response.message}")
    }

    /**
     * Creates a new project using the provided project details.
     *
     * This method creates a new project in the Code4Me backend using the current session token.
     * The session token is validated before creating the project. Upon successful creation,
     * the project token is automatically stored locally for subsequent operations.
     *
     * @param createProject The project creation details including name, description, and configuration
     * @param authToken The authentication token (optional, defaults to "auth_token")
     * @return [CreateProjectPostResponse] containing the project token and creation details
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If the session token is invalid or project creation fails (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     * @throws IllegalArgumentException If the createProject parameter is invalid
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun createProject(
        createProject: CreateProject,
        project: Project,
    ): CreateProjectPostResponse {
        return try {
            val response = projectApi.createProjectApiProjectCreatePost(createProject)
            storeProjectResponse(project, response)
            LOG.info("Project created successfully: $createProject")
            response
        } catch (e: Exception) {
            LOG.warn("Failed to create project: $createProject", e)
            throw e
        }
    }

    /**
     * Creates a new project using the currently stored authentication token.
     *
     * This is a convenience method that uses the authentication token stored in the local
     * auth state to create a project. If no auth token is stored locally, it will fall back
     * to using the default auth token.
     *
     * @param createProject The project creation details including name, description, and configuration
     * @return [CreateProjectPostResponse] containing the project token and creation details
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If the stored auth token is invalid or project creation fails (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     * @throws IllegalArgumentException If the createProject parameter is invalid
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun createProjectWithStoredToken(
        createProject: CreateProject,
        project: Project,
    ): CreateProjectPostResponse? {
        return createProject(createProject, project)
    }

    /**
     * Activates an existing project using the provided project details.
     *
     * This method activates a project by validating the provided auth token and either
     * fetching the project from the database to Redis or updating its expiration time if
     * it already exists in Redis. Upon successful activation, any updated project information
     * is stored locally.
     *
     * @param activateProject The project activation details including project identifier
     * @param authToken The authentication token (optional, defaults to "auth_token")
     * @return [ActivateProjectPostResponse] containing activation confirmation and project details
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If the auth token is invalid or project activation fails (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     * @throws IllegalArgumentException If the activateProject parameter is invalid
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun activateProject(activateProject: ActivateProject): ActivateProjectPostResponse {
        return try {
            val response = projectApi.activateProjectApiProjectActivatePut(activateProject)
            LOG.info("Project activated successfully: $activateProject")
            response
        } catch (e: Exception) {
            LOG.warn("Failed to activate project: $activateProject", e)
            throw e
        }
    }

    // ============ User Management Methods ============

    /**
     * Creates a new user account in the Code4Me system.
     *
     * This method registers a new user with email and password.
     * After successful creation, the user will need to authenticate separately to establish a session.
     *
     * @param email The user's email address (must be unique in the system)
     * @param name The user's full display name
     * @param password The user's password
     * @return [CreateUserPostResponse] containing the registration result and any relevant messages
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If user already exists or validation fails (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     * @throws IllegalArgumentException If required parameters are invalid
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun createUser(
        email: String,
        name: String,
        password: String,
    ): CreateUserPostResponse {
        require(email.isNotBlank()) { "Email cannot be blank" }
        require(name.isNotBlank()) { "Name cannot be blank" }

        val userToCreate =
            UserToCreate(
                email = email,
                name = name,
                password = password,
                token = "",
                // Assuming configId is always 1 - this means the default configuration
                configId = 1,
                provider = Provider.no_provider,
            )

        return try {
            val response = userApi.createUserApiUserCreatePost(userToCreate)
            LOG.info("User created successfully: $email")
            response
        } catch (e: Exception) {
            LOG.warn("Failed to create user: $email", e)
            throw e
        }
    }

    /**
     * Deletes the currently authenticated user's account.
     *
     * This operation permanently removes the user's account from the system. If [deleteUserData]
     * is true, all associated user data will also be permanently deleted. After successful deletion,
     * the local session is automatically cleared.
     *
     * **Warning**: This operation is irreversible. All user data will be permanently lost if
     * [deleteUserData] is set to true. Current servers ignore the flag and always delete the data.
     *
     * @param deleteUserData Whether to permanently delete all user data (defaults to false)
     * @param expectedAuthGeneration Authentication state captured when deletion was confirmed
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If the user is not authenticated or deletion fails (4xx errors); an
     *   HTTP 409 carries the server's reason for refusing, see [accountDeletionRefusal]
     * @throws ServerException If the server encounters an internal error (5xx errors)
     * @throws IllegalStateException If authentication changed before the request was sent
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun deleteUser(
        deleteUserData: Boolean = false,
        expectedAuthGeneration: Long = getAuthState().tokenGeneration(),
    ) {
        try {
            val cleared = deleteAccountAndClearLocalSession(
                getAuthState(),
                expectedAuthGeneration,
                { userApi.deleteUserApiUserDeleteDelete(deleteUserData) },
                { CookieAwareApiClient.clearCookies() },
            )
            if (!cleared) {
                LOG.info("Skipped deleted account cleanup because authentication changed")
            }
            LOG.info("User account deleted successfully")
        } catch (e: Exception) {
            LOG.warn("Failed to delete user account", e)
            throw e
        }
    }

    /**
     * Opts the signed-in account out of data collection and permanently erases the data Code4Me
     * has collected about it. The account and its sign-in keep working.
     *
     * Only after the server confirms the erase are the local copies cleared, each step only while
     * the erased account is still signed in: the storage preferences (turned off and synced), every
     * research context with its pending spool, and the chat history of open projects. On any
     * failure nothing changes locally.
     *
     * The request carries the auth token captured as it starts, so a sign-in that lands while it
     * is in flight cannot redirect it, and no authentication lock is held while it runs. It is a
     * blocking network call (read timeout 60 s); keep it off the EDT.
     *
     * @param expectedAuthGeneration Authentication state captured when the erase was confirmed
     * @return The erased row counts, or `null` when the server's response did not report them
     * @throws IOException If there's a network connectivity issue
     * @throws DataErasureException If nobody is signed in or the server answered with a non-2xx
     *   status (401: not signed in)
     * @throws AuthenticationChangedException If authentication changed after the erase was confirmed
     */
    @Throws(IOException::class, DataErasureException::class, AuthenticationChangedException::class)
    fun eraseCollectedData(expectedAuthGeneration: Long = getAuthState().tokenGeneration()): ErasedDataCounts? {
        try {
            // A sign-out while the erase runs then quarantines without uploading first.
            val erased =
                ResearchLogoutHook.whileErasing {
                    eraseCollectedDataAndClearLocalData(
                        getAuthState(),
                        expectedAuthGeneration,
                        { authToken -> sendDataErase(apiBaseUrl, authToken) },
                        localCleanupAfterErase(expectedAuthGeneration),
                    ) { LOG.warn("Local cleanup after the data erase failed", it) }
                }
            if (getAuthState().tokenGeneration() != expectedAuthGeneration) {
                LOG.info("Authentication changed during the data erase; local cleanup may be incomplete")
            }
            LOG.info("Collected data erased")
            return erased
        } catch (e: Exception) {
            LOG.warn("Failed to erase collected data", e)
            throw e
        }
    }

    /**
     * Local cleanup steps after a confirmed erase, in order. [eraseCollectedDataAndClearLocalData]
     * runs each one only while the erased account is still signed in. The user stays signed in.
     */
    private fun localCleanupAfterErase(expectedAuthGeneration: Long): List<() -> Unit> {
        val stillCurrent = { getAuthState().tokenGeneration() == expectedAuthGeneration }
        return listOf(
            {
                // Mirror the server-side opt-out in the settings UI; the server enforces it regardless.
                getPrefState().apply {
                    storeContext = false
                    storeContextualTelemetry = false
                    storeBehavioralTelemetry = false
                    storeAgentContent = false
                }
            },
            // Delete (not quarantine) pending research records so none collected before the erase uploads.
            { ResearchLogoutHook.eraseAllContexts(stillCurrent) },
            { clearLocalChatsAfterErase(expectedAuthGeneration) },
            // Checked right before this step, so the sync goes to the erased account only.
            { updateUser(UpdateUser(preference = getPrefState().toSerializableMap())) },
        )
    }

    /**
     * Clears the chat history of open projects on the EDT the way account deletion does: the
     * stored history, then a full reset of every open chat panel (sessions, history and session
     * manager). The user stays signed in, so the panels show no sign-in overlay. Nothing is
     * cleared once the erased account signed out; the sign-out already cleared the chats.
     */
    private fun clearLocalChatsAfterErase(expectedAuthGeneration: Long) {
        val authState = getAuthState()
        ApplicationManager.getApplication().invokeLater {
            ProjectManager.getInstance().openProjects.forEach { project ->
                try {
                    authState.runIfSignedIn(expectedAuthGeneration) {
                        getProjectChatService(project).clearAllChatsAndMemory()
                    }
                    com.intellij.openapi.wm.ToolWindowManager.getInstance(project)
                        .getToolWindow("Code4Me")
                        ?.contentManager
                        ?.contents
                        ?.forEach { content ->
                            (content.component as? me.code4me.chatWindow.components.ChatPanel)
                                ?.resetAllChatsAfterErase(expectedAuthGeneration)
                        }
                } catch (e: Exception) {
                    LOG.warn("Failed to clear chat data after the data erase for project: ${project.name}", e)
                }
            }
        }
    }

    // Add this new method to replace the existing updateUserName method

    /**
     * Updates the current user's information.
     *
     * This method updates the user's information in the Code4Me system based on the provided UpdateUser object.
     * It can handle updates to name, email, password, and other user properties. Upon successful update,
     * the local user information is also updated to reflect the changes.
     *
     * @param updateUser The UpdateUser object containing the fields to be updated
     * @return [UpdateUserPutResponse] containing the update result and any relevant messages
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If the update fails due to client-side issues (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     * @throws IllegalArgumentException If all fields in updateUser are null or empty
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun updateUser(updateUser: UpdateUser): UpdateUserPutResponse {
        // Validate that at least one field is provided for update
        val hasValidField =
            listOf(
                updateUser.name,
                updateUser.email,
                updateUser.password,
                updateUser.previousPassword,
                updateUser.preference,
                updateUser.configId,
                updateUser.verified,
            ).any { it != null && (it !is String || it.isNotBlank()) }

        require(hasValidField) { "At least one field must be provided for update" }

        return try {
            val response = userApi.updateUserApiUserUpdatePut(updateUser)

            // Update local user information if name or email was changed
            updateUser.name?.takeIf { it.isNotBlank() }?.let { newName ->
                getAuthState().setUserName(newName)
            }
            updateUser.email?.takeIf { it.isNotBlank() }?.let { newEmail ->
                getAuthState().setUserEmail(newEmail)
            }
            LOG.info("User information updated successfully")
            response
        } catch (e: Exception) {
            LOG.warn("Failed to update user information", e)
            throw e
        }
    }

    /**
     * Retrieves the currently authenticated user using the stored auth token.
     *
     * @return GetUserGetResponse containing the current user's information
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If the request fails due to client-side issues (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun getCurrentUser(): GetUserGetResponse {
        try {
            val response = userApi.getUserFromAuthTokenApiUserGetGet()
            LOG.info("Current user retrieved successfully: ${response.user.email}")
            return response
        } catch (e: Exception) {
            if (e is ClientException && e.statusCode == 401) {
                // An expected state (the login expired): one line, no stack trace.
                LOG.info("Current user request was refused (HTTP 401): the stored login is not valid on the server")
            } else {
                LOG.warn("Failed to retrieve current user", e)
            }
            throw e
        }
    }

    /**
     * request a reset of the user's password.
     * This method sends a password reset request to the Code4Me backend.
     *
     * @return true if the request was successful, false otherwise
     */
    fun requestPasswordReset(email: String): Boolean {
        require(email.isNotBlank()) { "Email cannot be blank" }

        try {
            val response = userApi.requestPasswordResetApiUserResetPasswordRequestPost(email)
            LOG.info("Password reset requested successfully for user: $email")
            return true
        } catch (e: Exception) {
            LOG.warn("Failed to request password reset for user: $email", e)
            return false
        }
    }

    // ============ User Verification Methods ============

    fun isUserVerified(): Boolean {
        // check if the user is verified by querying the user verification API
        try {
            val response = userVerificationApi.checkVerificationApiUserVerifyCheckGet()
            LOG.info("User verification status retrieved successfully: $response")
            return response.userIsVerified
        } catch (e: Exception) {
            LOG.warn("Failed to check user verification status", e)
            return false
        }
    }

    fun resendVerificationEmail(): Boolean {
        // resend the verification email by calling the user verification API
        try {
            val response = userVerificationApi.resendVerificationEmailApiUserVerifyResendPost()
            LOG.info("Verification email resent successfully")
            response.toString().contains("true", ignoreCase = true).also { isSuccess ->
                if (isSuccess) {
                    LOG.info("Verification email sent successfully")
                } else {
                    LOG.warn("Failed to send verification email")
                }
            }
            return true
        } catch (e: Exception) {
            LOG.warn("Failed to resend verification email", e)
            return false
        }
    }

    // ============ Chat Methods ============

    /**
     * Requests a chat completion based on provided messages.
     *
     * This method sends a chat completion request to the Code4Me backend using the current
     * session and project tokens. The request contains all the history of the chat to ensure
     * completions are based on the latest state, even if the user has modified previous messages.
     * It also processes multi-file context changes similar to inline completions.
     *
     * @param requestChatCompletion The chat completion request containing messages and configuration
     * @param project The current project context
     * @return [ChatHistoryResponse] containing the chat completion and updated history
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If the tokens are invalid or request fails (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     * @throws IllegalArgumentException If the requestChatCompletion parameter is invalid
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    suspend fun requestChatCompletion(
        requestChatCompletion: RequestChatCompletion,
        project: Project,
    ): ChatHistoryResponse =
        withContext(Dispatchers.IO) {
            require(requestChatCompletion.messages.isNotEmpty()) { "Messages cannot be empty" }

            currentGenerationProject.set(project)

            try {
                val multiFileDiffs: MutableMap<String, List<FileContextChangeData>> = mutableMapOf()
                val relativePaths = requestChatCompletion.context.contextFiles ?: emptyList()

                val basePath = project.basePath
                if (basePath != null && relativePaths.isNotEmpty()) {
                    val contextService = getProjectMultiFileContextService(project)

                    withContext(Dispatchers.Default) {
                        for (relPath in relativePaths) {
                            try {
                                val fullPath = "$basePath${File.separator}$relPath".replace("/", File.separator)
                                val virtualFile = LocalFileSystem.getInstance().findFileByPath(fullPath)

                                if (virtualFile?.isValid != true) continue

                                val newText =
                                    ApplicationManager.getApplication().runReadAction<String?> {
                                        FileDocumentManager.getInstance().getDocument(virtualFile)?.text
                                    } ?: continue

                                val hasSnapshot = contextService.hasSnapshot(relPath)

                                if (!hasSnapshot) {
                                    contextService.saveInitialSnapshotIfMissing(relPath, newText)
                                    if (newText.isNotEmpty()) {
                                        val lines = newText.replace("\r\n", "\n").split("\n")
                                        multiFileDiffs[relPath] =
                                            listOf(
                                                FileContextChangeData(
                                                    changeType = ContextChangeType.insert,
                                                    startLine = 0,
                                                    endLine = maxOf(0, lines.size - 1),
                                                    newLines = lines,
                                                ),
                                            )
                                    }
                                } else {
                                    val changes = contextService.updateFileContentAndCache(relPath, newText)
                                    if (changes.isNotEmpty()) {
                                        multiFileDiffs[relPath] =
                                            changes.map {
                                                try {
                                                    it.toApiModel()
                                                } catch (_: Exception) {
                                                    FileContextChangeData(
                                                        changeType = ContextChangeType.update,
                                                        startLine = it.startLine,
                                                        endLine = it.endLine,
                                                        newLines = it.newLines,
                                                    )
                                                }
                                            }
                                    }
                                }
                            } catch (_: Exception) {
                                continue
                            }
                        }
                    }

                    if (multiFileDiffs.isNotEmpty()) {
                        val sent = sendMultiFileContextUpdate(UpdateMultiFileContext(contextUpdates = multiFileDiffs))
                        if (!sent) {
                            multiFileDiffs.keys.forEach {
                                try {
                                    contextService.rollbackLastUpdate(it)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                }

                chatApi.requestChatCompletionApiChatRequestPost(requestChatCompletion)
            } catch (e: Exception) {
                throw e
            } finally {
                currentGenerationProject.set(null)
            }
        }

    /**
     * Retrieves chat history for a specific page.
     *
     * This method fetches the chat history from the Code4Me backend using pagination.
     * It validates user access through session and project tokens before returning the history.
     *
     * @param pageNumber The page number to retrieve (0-based)
     * @param sessionToken The session token (optional, uses stored token if not provided)
     * @param projectToken The project token (optional, uses stored token if not provided)
     * @return [ChatHistoryResponsePage] containing the chat history for the requested page
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If the tokens are invalid or request fails (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     * @throws IllegalArgumentException If the pageNumber is invalid
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun getChatHistory(
        pageNumber: Int,
        project: Project,
    ): ChatHistoryResponsePage {
        require(pageNumber >= 0) { "Page number must be non-negative" }

        currentGenerationProject.set(project)

        return try {
            val response =
                chatApi.getChatHistoryApiChatGetPageNumberGet(
                    pageNumber = pageNumber,
                )
            LOG.info("Chat history retrieved successfully for page: $pageNumber")
            response
        } catch (e: Exception) {
            LOG.warn("Failed to retrieve chat history for page: $pageNumber", e)
            throw e
        } finally {
            currentGenerationProject.set(null)
        }
    }

    /**
     * Deletes a specific chat by its ID.
     *
     * This method deletes a chat conversation from the Code4Me backend. It validates that the user
     * has access to the chat through their session and project tokens before performing the deletion.
     *
     * @param chatId The unique identifier of the chat to delete
     * @param sessionToken The session token (optional, uses stored token if not provided)
     * @param projectToken The project token (optional, uses stored token if not provided)
     * @return [DeleteChatSuccessResponse] containing confirmation of the deletion
     * @throws IOException If there's a network connectivity issue
     * @throws ClientException If the tokens are invalid or chat access is denied (4xx errors)
     * @throws ServerException If the server encounters an internal error (5xx errors)
     * @throws IllegalArgumentException If the chatId is invalid
     */
    @Throws(IOException::class, ClientException::class, ServerException::class)
    fun deleteChat(
        chatId: java.util.UUID,
        project: Project,
    ): DeleteChatSuccessResponse {
        require(chatId.toString().isNotBlank()) { "Chat ID cannot be blank" }

        currentGenerationProject.set(project)

        return try {
            val response =
                chatApi.deleteChatApiChatDeleteChatIdDelete(
                    chatId = chatId,
                )
            LOG.info("Chat deleted successfully: $chatId")
            response
        } catch (e: Exception) {
            LOG.warn("Failed to delete chat: $chatId", e)
            throw e
        } finally {
            currentGenerationProject.set(null)
        }
    }

    // ============ Completion Methods ============

    /**
     * Requests inline code completions based on the provided context and telemetry data.
     *
     * This method sends context information and telemetry data to the Code4Me backend to generate
     * intelligent code completions. The aggregated data should contain both contextual information
     * about the current code being edited and telemetry data about the user's coding patterns.
     *
     * @param aggregatedCollectedData A map containing context and telemetry data organized by record type.
     *        Expected to contain entries for [Record.Type.CONTEXT], [Record.Type.BEHAVIORAL_TELEMETRY] and [Record.Type.CONTEXTUAL_TELEMETRY]
     * @return [CompletionResponseData] containing the generated completions, or null if the request fails
     * @throws IllegalArgumentException If the aggregated data is malformed
     *
     * @see Record.Type.CONTEXT
     * @see Record.Type.BEHAVIORAL_TELEMETRY
     * @see Record.type.CONTEXTUAL_TELEMETRY
     */
    suspend fun getInlineCompletion(
        aggregatedCollectedData: Map<Record.Type, Map<String, Any>>,
        project: Project,
        stopSequences: List<String>? = null,
    ): ResponseCompletionResponseData? =
        withContext(Dispatchers.IO) {
            require(aggregatedCollectedData.isNotEmpty()) { "Aggregated data cannot be empty" }

            currentGenerationProject.set(project)

            val modelsConfiguration = getConfig().getModelsConfiguration()
            // getModelIdByName("default") returns the first default model of *either* kind, which
            // can be a chat model. Fall back to the default completion model so the completion
            // path never requests a chat-only model id.
            val modelId =
                modelsConfiguration
                    ?.getModelIdByName(
                        aggregatedCollectedData[Record.Type.MODEL]?.get("preferredCompletionModel")?.toString() ?: "default",
                    )
                    ?: modelsConfiguration?.getDefaultCompletionModelId()

            val rawContext = aggregatedCollectedData[Record.Type.CONTEXT]?.toMutableMap() ?: error("Missing CONTEXT")
            val relativePaths =
                (rawContext["multi_file_context.paths"] as? List<*>)
                    ?.mapNotNull { it?.toString() }
                    ?.distinct()
                    ?: emptyList()

            // Get current file name to exclude it from multi-file updates
            val currentFileName = rawContext["file_name"]?.toString() ?: ""

            if (relativePaths.isEmpty()) {
                rawContext["context_files"] = emptyList<String>()
            } else {
                val basePath = project.basePath ?: return@withContext null
                val contextService = getProjectMultiFileContextService(project)
                val multiFileDiffs: MutableMap<String, List<FileContextChangeData>> = mutableMapOf()

                val filesToProcess =
                    relativePaths.filter { relPath ->
                        relPath != currentFileName &&
                            !relPath.endsWith("/$currentFileName") &&
                            !relPath.endsWith("\\$currentFileName")
                    }

                withContext(Dispatchers.Default) {
                    for (relPath in filesToProcess) {
                        try {
                            val fullPath = "$basePath${File.separator}$relPath".replace("/", File.separator)
                            val virtualFile = LocalFileSystem.getInstance().findFileByPath(fullPath)

                            if (virtualFile?.isValid != true) {
                                continue
                            }

                            val newText =
                                ApplicationManager.getApplication().runReadAction<String?> {
                                    try {
                                        FileDocumentManager.getInstance().getDocument(virtualFile)?.text
                                    } catch (e: Exception) {
                                        LOG.warn("Failed to read document for file: $fullPath", e)
                                        null
                                    }
                                }

                            if (newText == null) {
                                LOG.warn("Failed to read text content for file: $fullPath")
                                continue
                            }

                            val hasSnapshot = contextService.hasSnapshot(relPath)
                            LOG.debug("Context file $relPath - hasSnapshot=$hasSnapshot, contentLength=${newText.length}")

                            if (!hasSnapshot) {
                                contextService.saveInitialSnapshotIfMissing(relPath, newText)
                                if (newText.isNotEmpty()) {
                                    val lines = newText.replace("\r\n", "\n").split("\n")
                                    val fullFileChange =
                                        FileContextChangeData(
                                            changeType = ContextChangeType.insert,
                                            startLine = 0,
                                            endLine = maxOf(0, lines.size - 1),
                                            newLines = lines,
                                        )
                                    multiFileDiffs[relPath] = listOf(fullFileChange)
                                    LOG.debug("First-time context file $relPath: sending INSERT 0-${lines.size - 1} (${lines.size} lines)")
                                }
                            } else {
                                val changes = contextService.updateFileContentAndCache(relPath, newText)
                                if (changes.isNotEmpty()) {
                                    val apiChanges =
                                        changes.map { change ->
                                            try {
                                                change.toApiModel()
                                            } catch (e: Exception) {
                                                LOG.warn("Failed to convert change to API model for $relPath: $change", e)
                                                FileContextChangeData(
                                                    changeType = ContextChangeType.update,
                                                    startLine = change.startLine,
                                                    endLine = change.endLine,
                                                    newLines = change.newLines,
                                                )
                                            }
                                        }
                                    multiFileDiffs[relPath] = apiChanges
                                    LOG.debug("Changes for context file $relPath:")
                                    changes.forEach { change ->
                                        LOG.debug(
                                            "   ${change.changeType} ${change.startLine}-${change.endLine} (${change.newLines.size} lines)",
                                        )
                                    }
                                } else {
                                    LOG.debug("No changes detected for context file: $relPath")
                                }
                            }
                        } catch (e: Exception) {
                            LOG.error("Error processing context file $relPath", e)
                            continue
                        }
                    }
                }

                if (multiFileDiffs.isNotEmpty()) {
                    LOG.debug("Sending multi-file context updates for ${multiFileDiffs.size} context files")
                    multiFileDiffs.forEach { (path, changes) ->
                        LOG.debug("Context file $path: ${changes.size} changes")
                        changes.forEach { change ->
                            LOG.debug("   ${change.changeType}: ${change.startLine}-${change.endLine} (${change.newLines.size} lines)")
                        }
                    }

                    val update = UpdateMultiFileContext(contextUpdates = multiFileDiffs)
                    val sent = sendMultiFileContextUpdate(update)
                    if (sent) {
                        LOG.debug("Successfully sent context updates for ${multiFileDiffs.size} files")
                    } else {
                        LOG.warn("Failed to send multi-file context updates")
                        multiFileDiffs.keys.forEach { relPath ->
                            try {
                                contextService.rollbackLastUpdate(relPath)
                                LOG.debug("Rolled back cache for context file: $relPath")
                            } catch (e: Exception) {
                                LOG.warn("Failed to rollback cache for $relPath", e)
                            }
                        }
                    }
                } else {
                    LOG.debug("No context file changes to send")
                }

                // Include ALL original paths in context_files (both current and context files)
                rawContext["context_files"] = relativePaths
            }

            val requestCompletion =
                RequestCompletion(
                    modelIds = listOfNotNull(modelId),
                    context = rawContext.mapsTo(ContextData::class.java),
                    behavioralTelemetry =
                        (
                            aggregatedCollectedData[Record.Type.BEHAVIORAL_TELEMETRY]
                                ?: emptyMap()
                        ).mapsTo<BehavioralTelemetryData>(BehavioralTelemetryData::class.java),
                    contextualTelemetry =
                        (aggregatedCollectedData[Record.Type.CONTEXTUAL_TELEMETRY] ?: emptyMap())
                            .mapsTo<ContextualTelemetryData>(
                                ContextualTelemetryData::class.java,
                            ),
                    storeContext = getPrefState().storeContext,
                    storeContextualTelemetry = getPrefState().storeContextualTelemetry,
                    storeBehavioralTelemetry = getPrefState().storeBehavioralTelemetry,
                    stopSequences = stopSequences,
                )

            try {
                val response = completionApi.requestCompletionApiCompletionRequestPost(requestCompletion)
                LOG.debug("Inline completion request successful")
                response.data
            } catch (e: Exception) {
                LOG.warn("Failed to get inline completion", e)
                null
            } finally {
                currentGenerationProject.set(null)
                LOG.debug("Inline completion request finished")
            }
        }

    /**
     * Sends multi-file context updates to the server for AI context management.
     *
     * Transmits file change information to the Code4Me backend to maintain
     * synchronized context across multiple files for improved completion accuracy.
     *
     * @param update The multi-file context update containing file changes
     * @return True if the update was sent successfully, false otherwise
     */
    fun sendMultiFileContextUpdate(update: UpdateMultiFileContext): Boolean {
        return try {
            multiFileContextApi.updateMultiFileContextApiCompletionMultiFileContextUpdatePost(update)
            LOG.debug("Multi-file context update sent successfully.")
            true
        } catch (e: Exception) {
            LOG.warn("Failed to send multi-file context update", e)
            false
        }
    }

    /**
     * Submits feedback for a completion, including ground truth data.
     *
     * This method sends feedback about a completion to the Code4Me backend, including
     * whether the completion was accepted and the ground truth data (the actual code
     * that was inserted or modified).
     *
     * @param metaQueryId The unique identifier of the completion query
     * @param modelId The ID of the model that generated the completion
     * @param wasAccepted Whether the completion was accepted by the user
     * @param groundTruth The ground truth data (the actual code that was inserted or modified)
     * @param project The project context
     * @return [CompletionFeedbackPostResponse] containing the server's response, or null if the request fails
     */
    fun submitCompletionFeedback(
        metaQueryId: java.util.UUID,
        modelId: Int,
        wasAccepted: Boolean,
        groundTruth: String?,
        project: Project,
    ): me.code4me.api.generated.model.CompletionFeedbackPostResponse? {
        // set the current project for generation
        currentGenerationProject.set(project)

        val feedbackCompletion =
            FeedbackCompletion(
                metaQueryId = metaQueryId,
                modelId = modelId,
                wasAccepted = wasAccepted,
                groundTruth = groundTruth,
            )

        return try {
            val response = completionApi.submitCompletionFeedbackApiCompletionFeedbackPost(feedbackCompletion)
            LOG.debug("Completion feedback submitted successfully")
            response
        } catch (e: Exception) {
            LOG.warn("Failed to submit completion feedback", e)
            null
        } finally {
            currentGenerationProject.set(null)
        }
    }

    // ========= Agent Methods =========
    //
    // These use raw OkHttp rather than a generated client because the agent endpoints exchange
    // opaque, provider-shaped payloads (Chat Completions / Responses API bodies) that are
    // deliberately not modelled in the OpenAPI schema.

    /**
     * Pre-mints an AgentTask on the server before an agent runtime issues its first LLM call.
     *
     * The server is idempotent on a caller-supplied task_id (201 fresh, 200 existing), so retries
     * are safe. Session ownership is enforced server-side via the session_token cookie — no other
     * auth header is required.
     */
    suspend fun createAgentTask(
        taskId: UUID,
        profile: String = "default",
        description: String? = null,
    ): me.code4me.services.agent.AgentTaskInfo =
        withContext(Dispatchers.IO) {
            val bodyJson =
                buildJsonObject {
                    put("task_id", taskId.toString())
                    put("profile", profile)
                    if (description != null) put("task_description", description)
                }.toString()

            val request =
                Request.Builder()
                    .url("$apiBaseUrl/api/agent/task")
                    .post(bodyJson.toRequestBody("application/json".toMediaType()))
                    .build()

            CookieAwareApiClient.sharedOkHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("createAgentTask failed: HTTP ${response.code}")
                }
                val responseBody =
                    response.body?.string()
                        ?: throw IOException("createAgentTask: empty response body")
                val payload = Json.parseToJsonElement(responseBody).jsonObject
                val returnedId =
                    payload["task_id"]?.jsonPrimitive?.content
                        ?: throw IOException("createAgentTask: no task_id in response")
                me.code4me.services.agent.AgentTaskInfo(
                    taskId = UUID.fromString(returnedId),
                    frameworkVersion = payload["framework_version"]?.jsonPrimitive?.content,
                    model = payload["model"]?.jsonPrimitive?.content,
                    launch = null,
                )
            }
        }

    /**
     * Marks an agent task done so the server aggregates its accrued inference events.
     *
     * A 404 is treated as success: it means there is no such task to close, which is the desired
     * end state anyway.
     */
    suspend fun closeAgentTask(taskId: UUID): Unit =
        withContext(Dispatchers.IO) {
            val request =
                Request.Builder()
                    .url("$apiBaseUrl/api/agent/task/$taskId/close")
                    .post("".toRequestBody("application/json".toMediaType()))
                    .build()

            CookieAwareApiClient.sharedOkHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful && response.code != 404) {
                    throw IOException("closeAgentTask failed: HTTP ${response.code}")
                }
            }
        }

    /**
     * Uploads normalized agent telemetry for a task to `POST /api/agent/task/{task_id}/telemetry`.
     *
     * Used by the self-reporting path (the `code4me2-agent` runtime we control). Third-party
     * agents are instead observed transparently by
     * [me.code4me.services.agent.LocalProxyServer], which needs no cooperation from the runtime.
     */
    suspend fun uploadTrajectory(
        taskId: UUID,
        trajectoryJson: String,
    ) = withContext(Dispatchers.IO) {
        val request =
            Request.Builder()
                .url("$apiBaseUrl/api/agent/task/$taskId/telemetry")
                .post(trajectoryJson.toRequestBody("application/json".toMediaType()))
                .build()

        CookieAwareApiClient.sharedOkHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("uploadTrajectory failed: HTTP ${response.code}")
            }
        }
    }
}
