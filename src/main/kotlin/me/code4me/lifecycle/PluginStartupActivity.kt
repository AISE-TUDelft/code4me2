package me.code4me.lifecycle

import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.util.messages.MessageBusConnection
import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.services.app.getAppService
import me.code4me.services.state.getAuthState
import me.code4me.services.state.getPrefState
import me.code4me.services.state.tokenRemovalReasonOf
import me.code4me.utils.api.activateOrCreateProject
import me.code4me.utils.api.fromSerializableMap
import me.code4me.utils.notification.showAuthNotification
import me.code4me.utils.notification.showLoginRequiredNotification
import me.code4me.utils.notification.showTokenInvalidationNotification

/**
 * Project startup activity that warms stored credentials, starts ACP login
 * reconciliation, validates the stored auth session, and registers cleanup on close.
 */
class PluginStartupActivity : ProjectActivity {
    private val LOG = thisLogger()

    override suspend fun execute(project: Project) {
        // Warm the credential cache here, on a background thread: the first
        // getAuthState() reads the keychain, which must not happen on the EDT.
        runCatching { getAuthState() }
            .onFailure { thisLogger().warn("Stored credentials could not be read at startup", it) }
        // Register persistent login/session listeners before a stored-token session
        // can be acquired below. start() is idempotent across startup activities,
        // and a construction failure here must never abort the rest of startup.
        runCatching { getAcpLoginReconciliationService(project).start() }
            .onFailure { thisLogger().warn("ACP login reconciliation could not start", it) }
        handleAuthenticationAndSession(project)
    }

    private fun handleAuthenticationAndSession(project: Project) {
        val authState = getAuthState()
        val authToken = authState.getToken()

        if (authToken != null) {
            thisLogger().info("Acquiring session with stored token")
            try {
                val response = getAppService().getCurrentUser()
                if (!response.user.preference.isNullOrEmpty()) {
                    LOG.info("User preferences found, updating preference state")
                    getPrefState().fromSerializableMap(response.user.preference!!)
                }

                // Acquire session using the stored auth token
                getAppService().acquireSessionWithStoredToken()
                thisLogger().info("Session acquired successfully.")
                activateOrCreateProject(project, thisLogger())
            } catch (e: ClientException) {
                if (e.statusCode == 401) {
                    thisLogger().info("Stored token rejected (HTTP 401): signing out")
                    project.showTokenInvalidationNotification()
                    ApplicationManager.getApplication().executeOnPooledThread {
                        try {
                            authState.clearUserData(tokenRemovalReasonOf(e))
                            LOG.info("User data cleared successfully during sign out")
                        } catch (clearError: Exception) {
                            LOG.error("Failed to clear user data during sign out", clearError)
                        }
                    }
                } else {
                    thisLogger().warn(
                        "Could not verify stored session (HTTP ${e.statusCode}) — keeping credentials while agent setup retries",
                        e,
                    )
                    project.showAuthNotification(
                        title = "Code4Me could not reach the server",
                        message = "Your login is kept. Agent setup will retry automatically.",
                        type = NotificationType.WARNING,
                    )
                }
            } catch (e: Exception) {
                thisLogger().warn(
                    "Could not verify stored session (non-client error) — keeping credentials while agent setup retries",
                    e,
                )
                project.showAuthNotification(
                    title = "Code4Me could not reach the server",
                    message = "Your login is kept. Agent setup will retry automatically.",
                    type = NotificationType.WARNING,
                )
            }
        } else {
            thisLogger().warn("No authentication token found. Skipping session acquisition.")
            project.showLoginRequiredNotification()
        }

        val connection: MessageBusConnection = project.messageBus.connect()
        connection.subscribe(ProjectManager.TOPIC, ProjectCloseListener(project))
        thisLogger().info("ProjectCloseListener registered successfully.")
    }
}
