package me.code4me.services.agent

import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.code4me.services.app.getAppService
import me.code4me.services.project.getProjectTokenService
import me.code4me.utils.api.activateOrCreateProject
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal fun interface ManagedGrantIssuer {
    fun issue(project: Project, projectId: UUID, workspace: String, pathFormat: String, launchId: String): String
}

/** Loopback-only bridge that turns an authenticated IDE session into one short-lived ACP grant. */
internal class ManagedAuthBridge(
    private val discoveryDirectory: Path,
    private val issuer: ManagedGrantIssuer = ManagedGrantIssuer { project, projectId, workspace, pathFormat, launchId ->
        getAppService().prepareManagedAcpGrant(project, projectId, workspace, pathFormat, launchId)
    },
    private val backendUrlProvider: () -> String = { getAppService().getAcpRuntimeBaseUrl() },
    private val signedInProvider: () -> Boolean = { me.code4me.services.state.getAuthState().isAuthenticated() },
    /** The server refused the stored login (issue 25): every grant is refused as `login_expired` until the next sign-in. */
    private val loginExpiredProvider: () -> Boolean = { me.code4me.services.state.getAuthState().isLoginExpired() },
    private val serverFactory: () -> HttpServer = { HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0) },
) : AutoCloseable {
    private val log = thisLogger()
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val capability = randomCapability()
    private val ideInstance = UUID.randomUUID().toString()
    private class WorkspaceReactivationState {
        @Volatile var completedGeneration: Long = 0L
    }

    private val projects = ConcurrentHashMap<String, Project>()
    private val lifecycleLock = Any()
    private val workspaceReactivations = ConcurrentHashMap<String, WorkspaceReactivationState>()
    @Volatile private var server: HttpServer? = null
    @Volatile private var executor: ExecutorService? = null
    @Volatile private var closed = false

    val discoveryPath: Path get() = discoveryDirectory.resolve("$ideInstance.json")
    val baseUrl: String get() = server?.address?.port?.let { "http://127.0.0.1:$it" }.orEmpty()

    fun start() {
        synchronized(lifecycleLock) {
            if (server != null) return
            closed = false
            val created = serverFactory()
            created.createContext("/v1/grant", ::handleGrant)
            created.createContext("/v1/status", ::handleStatus)
            val createdExecutor = Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "code4me-auth-bridge").apply { isDaemon = true }
            }
            created.executor = createdExecutor
            try {
                created.start()
                server = created
                executor = createdExecutor
                writeDiscoveryLocked()
            } catch (e: Exception) {
                created.stop(0)
                createdExecutor.shutdownNow()
                server = null
                executor = null
                throw e
            }
        }
    }

    fun register(project: Project) {
        val workspace = canonicalWorkspace(project)
            ?: throw IllegalStateException("the project workspace is unavailable for auth bridge registration")
        projects[workspace] = project
        if (server == null) start() else writeDiscovery()
    }

    fun unregister(project: Project) {
        projects.entries.removeIf { it.value === project }
        if (server != null) writeDiscovery()
    }

    private fun handleGrant(exchange: HttpExchange) {
        try {
            if (exchange.requestMethod != "POST") return respond(exchange, 405, "{\"error\":\"method_not_allowed\"}")
            if (!hasCapability(exchange)) {
                return respond(exchange, 401, "{\"error\":\"invalid_capability\"}")
            }
            if (closed || !runCatching(signedInProvider).getOrDefault(false)) {
                return respond(exchange, 401, "{\"error\":\"signed_out\"}")
            }
            if (loginExpired()) return respondLoginExpired(exchange)
            val rawBody = exchange.requestBody.readNBytes(MAX_REQUEST_BYTES + 1)
            if (rawBody.size > MAX_REQUEST_BYTES) {
                return respond(exchange, 413, "{\"error\":\"request_too_large\"}")
            }
            val body = json.parseToJsonElement(rawBody.toString(StandardCharsets.UTF_8)).jsonObject
            if (body["managed_protocol_version"]?.jsonPrimitive?.content != "1") {
                return respond(exchange, 400, "{\"error\":\"unsupported_protocol\"}")
            }
            val requestedWorkspace = normalizeRequestedWorkspace(body["workspace"]?.jsonPrimitive?.content.orEmpty())
                ?: return respond(exchange, 400, "{\"error\":\"invalid_workspace\"}")
            val project = projects[requestedWorkspace]
                ?: return respond(exchange, 403, "{\"error\":\"workspace_not_open\"}")
            val projectId = getProjectTokenService(project).getProjectToken()?.let {
                runCatching { UUID.fromString(it) }.getOrNull()
            } ?: return respond(exchange, 409, "{\"error\":\"project_not_active\"}")
            val pathFormat = body["path_format"]?.jsonPrimitive?.content.orEmpty()
            if (pathFormat != pathFormat()) return respond(exchange, 400, "{\"error\":\"path_format_mismatch\"}")
            val launchId = body["launch_id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: return respond(exchange, 400, "{\"error\":\"launch_id_required\"}")
            // Issue remote grants outside lifecycleLock so concurrent chats,
            // window registration, and IDE shutdown never stall behind HTTP I/O.
            val backendResponse =
                try {
                    issuer.issue(project, projectId, requestedWorkspace, pathFormat, launchId)
                } catch (error: java.io.IOException) {
                    // A 401 after a sign-out/sign-in means the project is not
                    // activated in the new server session; serialize reactivation
                    // per workspace so concurrent 401s never create duplicate projects.
                    if (error.message?.contains("HTTP 401") != true) throw error
                    val reactivationState =
                        workspaceReactivations.computeIfAbsent(requestedWorkspace) { WorkspaceReactivationState() }
                    val generationBefore = reactivationState.completedGeneration
                    val activatedProjectId =
                        synchronized(reactivationState) {
                            if (closed || projects[requestedWorkspace] !== project) throw error
                            if (reactivationState.completedGeneration == generationBefore) {
                                log.info("ACP grant refused (401); re-activating the project and retrying once")
                                activateOrCreateProject(project, log)
                                reactivationState.completedGeneration++
                            }
                            // Activation may replace a rejected project token or keep the same UUID.
                            getProjectTokenService(project).getProjectToken()?.let {
                                runCatching { UUID.fromString(it) }.getOrNull()
                            } ?: throw error
                        }
                    if (closed || projects[requestedWorkspace] !== project || !runCatching(signedInProvider).getOrDefault(false)) {
                        return respond(exchange, 401, "{\"error\":\"signed_out\"}")
                    }
                    issuer.issue(project, activatedProjectId, requestedWorkspace, pathFormat, launchId)
                }
            if (closed || projects[requestedWorkspace] !== project || !runCatching(signedInProvider).getOrDefault(false)) {
                return respond(exchange, 401, "{\"error\":\"signed_out\"}")
            }
            val result = json.parseToJsonElement(backendResponse).jsonObject.toMutableMap().also {
                it["backend_url"] = JsonPrimitive(backendUrlProvider())
            }
            respond(exchange, 200, JsonObject(result).toString())
        } catch (e: Exception) {
            if (loginExpired()) {
                // The grant met the server's refusal of the stored login: an expected state, one line.
                log.info("Managed grant refused: the stored login has expired")
                return respondLoginExpired(exchange)
            }
            log.warn("Managed grant bridge request failed", e)
            respond(exchange, 502, "{\"error\":\"grant_unavailable\"}")
        }
    }

    private fun loginExpired(): Boolean = runCatching(loginExpiredProvider).getOrDefault(false)

    /**
     * `401 {"error":"login_expired","message":...}`: the agent runtime reads both (its bridge
     * refusal reason); the sentence is what a participant must do.
     */
    private fun respondLoginExpired(exchange: HttpExchange) =
        respond(
            exchange,
            401,
            buildJsonObject {
                put("error", "login_expired")
                put("message", me.code4me.services.state.LoginExpiredTexts.AGENT_MESSAGE)
            }.toString(),
        )

    private fun handleStatus(exchange: HttpExchange) {
        if (exchange.requestMethod != "GET") return respond(exchange, 405, "{\"error\":\"method_not_allowed\"}")
        if (!hasCapability(exchange)) return respond(exchange, 401, "{\"error\":\"invalid_capability\"}")
        respond(exchange, 200, "{\"status\":\"ok\",\"protocol_version\":\"1\"}")
    }

    private fun hasCapability(exchange: HttpExchange): Boolean {
        val authorization = exchange.requestHeaders.getFirst("Authorization")
        val supplied = authorization?.takeIf { it.startsWith("Bearer ") }?.substring(7)
            ?: exchange.requestHeaders.getFirst("X-Code4Me-Capability")
        return capabilitiesEqual(supplied, capability)
    }

    private fun writeDiscovery() {
        synchronized(lifecycleLock) {
            if (closed || server == null) return
            writeDiscoveryLocked()
        }
    }

    private fun writeDiscoveryLocked() {
        Files.createDirectories(discoveryDirectory)
        restrictOwnerOnly(discoveryDirectory, directory = true)
        val workspaces = projects.keys.sorted().map { workspace ->
            JsonObject(mapOf("workspace" to JsonPrimitive(workspace), "path_format" to JsonPrimitive(pathFormat())))
        }
        val payload = buildJsonObject {
            put("protocol_version", "1")
            put("ide_instance", ideInstance)
            put("base_url", baseUrl)
            put("capability", capability)
            put("workspaces", JsonArray(workspaces))
        }.toString()
        val temp = Files.createTempFile(discoveryDirectory, ".bridge-", ".tmp")
        try {
            Files.writeString(temp, payload, StandardCharsets.UTF_8)
            restrictOwnerOnly(temp)
            // The agent reads this file; Windows refuses the replace while it is open.
            LockedFileRetry.run {
                try { Files.move(temp, discoveryPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
                catch (_: Exception) { Files.move(temp, discoveryPath, StandardCopyOption.REPLACE_EXISTING) }
            }
            restrictOwnerOnly(discoveryPath)
        } finally { Files.deleteIfExists(temp) }
    }

    override fun close() {
        synchronized(lifecycleLock) {
            closed = true
            server?.stop(0)
            server = null
            executor?.shutdownNow()
            executor = null
            Files.deleteIfExists(discoveryPath)
            projects.clear()
            workspaceReactivations.clear()
        }
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun normalizeRequestedWorkspace(value: String): String? = try {
        Path.of(value).toRealPath().toString().replace('\\', '/')
    } catch (_: Exception) { null }

    private fun canonicalWorkspace(project: Project): String? = project.basePath?.let(::normalizeRequestedWorkspace)

    private fun restrictOwnerOnly(path: Path, directory: Boolean = false) {
        val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
        if (aclView != null) {
            val owner = Files.getOwner(path)
            val ownerEntry = AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(AclEntryPermission.entries.toSet())
                .build()
            aclView.acl = listOf(ownerEntry)
            return
        }
        try {
            val permissions = mutableSetOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
            )
            if (directory) permissions += PosixFilePermission.OWNER_EXECUTE
            Files.setPosixFilePermissions(path, permissions)
        } catch (_: UnsupportedOperationException) {
            val file = path.toFile()
            check(file.setReadable(false, false) && file.setWritable(false, false)) {
                "Could not remove shared permissions from $path"
            }
            check(file.setReadable(true, true) && file.setWritable(true, true)) {
                "Could not grant owner permissions to $path"
            }
            if (directory) {
                check(file.setExecutable(true, true)) { "Could not grant owner directory access to $path" }
            }
        }
    }

    companion object {
        private const val MAX_REQUEST_BYTES = 64 * 1024

        fun pathFormat(): String = if (System.getProperty("os.name").startsWith("Windows", true)) "windows" else "posix"
        private fun capabilitiesEqual(supplied: String?, expected: String): Boolean {
            if (supplied == null) return false
            return MessageDigest.isEqual(
                supplied.toByteArray(StandardCharsets.UTF_8),
                expected.toByteArray(StandardCharsets.UTF_8),
            )
        }

        private fun randomCapability(): String {
            val bytes = ByteArray(32); SecureRandom().nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}
