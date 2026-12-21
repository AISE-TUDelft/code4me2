package me.code4me.services.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import com.intellij.openapi.project.Project
import me.code4me.services.project.ProjectTokenService
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files

class ManagedAuthBridgeTest {
    @Test
    fun `register fails when workspace vanished before registration`() {
        val directory = Files.createTempDirectory("managed-bridge-missing-workspace")
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(directory.resolve("vanished").toString())
        val bridge = ManagedAuthBridge(directory)

        try {
            assertThrows(IllegalStateException::class.java) { bridge.register(project) }
            assertFalse(Files.exists(bridge.discoveryPath))
        } finally {
            bridge.close()
        }
    }

    @Test
    fun `discovery is private and grant endpoint requires capability`() {
        val directory = Files.createTempDirectory("managed-bridge")
        val bridge = ManagedAuthBridge(directory, backendUrlProvider = { "https://example.test" })
        bridge.start()
        try {
            val discovery = Json.parseToJsonElement(Files.readString(bridge.discoveryPath)).jsonObject
            assertEquals("1", discovery.getValue("protocol_version").jsonPrimitive.content)
            assertTrue(discovery.getValue("base_url").jsonPrimitive.content.startsWith("http://127.0.0.1:"))
            val request = HttpRequest.newBuilder(URI("${bridge.baseUrl}/v1/grant"))
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build()
            val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
            assertEquals(401, response.statusCode())

            val capability = discovery.getValue("capability").jsonPrimitive.content
            val statusRequest = HttpRequest.newBuilder(URI("${bridge.baseUrl}/v1/status"))
                .header("Authorization", "Bearer $capability")
                .GET()
                .build()
            val statusResponse = HttpClient.newHttpClient()
                .send(statusRequest, HttpResponse.BodyHandlers.ofString())
            assertEquals(200, statusResponse.statusCode())

            val authenticatedRequest = HttpRequest.newBuilder(URI("${bridge.baseUrl}/v1/grant"))
                .header("Authorization", "Bearer $capability")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build()
            val authenticatedResponse = HttpClient.newHttpClient()
                .send(authenticatedRequest, HttpResponse.BodyHandlers.ofString())
            // Authentication state lookup is deliberately fail-closed outside a real IDE.
            assertEquals(401, authenticatedResponse.statusCode())
        } finally {
            bridge.close()
        }
        assertFalse(Files.exists(bridge.discoveryPath))
    }

    /**
     * Issue 25: with an expired login the bridge says so ({"error":"login_expired"} and the sentence
     * a participant needs) instead of a generic failure, and asks the server nothing more.
     */
    @Test
    fun `an expired login is refused as expired without asking the server`() {
        val directory = Files.createTempDirectory("managed-bridge-expired")
        var issued = 0
        val bridge =
            ManagedAuthBridge(
                directory,
                issuer = { _, _, _, _, _ -> issued++; "{\"grant\":\"g\"}" },
                backendUrlProvider = { "https://example.test" },
                signedInProvider = { true },
                loginExpiredProvider = { true },
            )
        bridge.start()
        try {
            val response = grant(bridge, "{}")

            assertEquals(401, response.statusCode())
            val body = Json.parseToJsonElement(response.body()).jsonObject
            assertEquals("login_expired", body.getValue("error").jsonPrimitive.content)
            assertEquals(
                "Your Code4Me login has expired. Sign in again in Settings > Tools > Code4Me V2, then start a new chat.",
                body.getValue("message").jsonPrimitive.content,
            )
            assertEquals(0, issued)
        } finally {
            bridge.close()
        }
    }

    @Test
    fun `a grant whose request found the login expired is refused as expired, not as unavailable`() {
        val directory = Files.createTempDirectory("managed-bridge-expiring")
        val workspace = Files.createTempDirectory("managed-bridge-workspace").toRealPath()
        var expired = false
        val tokens = ProjectTokenService().apply { setProjectToken("123e4567-e89b-12d3-a456-426614174000") }
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(workspace.toString())
        whenever(project.getService(ProjectTokenService::class.java)).thenReturn(tokens)
        val bridge =
            ManagedAuthBridge(
                directory,
                issuer = { _, _, _, _, _ ->
                    expired = true // the request met the server's 401 for the stored login
                    throw IllegalStateException("grant refused")
                },
                backendUrlProvider = { "https://example.test" },
                signedInProvider = { true },
                loginExpiredProvider = { expired },
            )
        bridge.register(project)
        try {
            val body =
                "{\"managed_protocol_version\":\"1\",\"workspace\":${JsonPrimitive(workspace.toString())}," +
                    "\"path_format\":\"${ManagedAuthBridge.pathFormat()}\",\"launch_id\":\"launch-1\"}"
            val response = grant(bridge, body)

            assertEquals(401, response.statusCode(), response.body())
            assertEquals("login_expired", Json.parseToJsonElement(response.body()).jsonObject.getValue("error").jsonPrimitive.content)
        } finally {
            bridge.close()
        }
    }

    private fun grant(bridge: ManagedAuthBridge, body: String): HttpResponse<String> {
        val discovery = Json.parseToJsonElement(Files.readString(bridge.discoveryPath)).jsonObject
        val capability = discovery.getValue("capability").jsonPrimitive.content
        val request = HttpRequest.newBuilder(URI("${bridge.baseUrl}/v1/grant"))
            .header("Authorization", "Bearer $capability")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
    }
}
