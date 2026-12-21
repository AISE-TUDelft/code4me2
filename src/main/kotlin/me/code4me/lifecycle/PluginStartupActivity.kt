package me.code4me.lifecycle

import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.util.messages.MessageBusConnection
import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.services.app.getAppService
import me.code4me.services.state.getAuthState
import me.code4me.services.state.getPrefState
import me.code4me.services.state.AuthSettings
import me.code4me.services.state.LoginExpiredTexts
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

        if (checksStoredLoginAtStartup(authState)) {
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
                if (startupLoginExpired(e, authState)) {
                    // Issue 25: the request marked the stored login expired; it is kept (no sign-out),
                    // Settings offers the sign-in form with the e-mail, and the next sign-in restores.
                    thisLogger().info("Stored login refused (HTTP 401): asking the participant to sign in again")
                    project.showTokenInvalidationNotification(
                        title = LoginExpiredTexts.NOTIFICATION_TITLE,
                        message = LoginExpiredTexts.STATUS_HINT,
                    )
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
        } else if (authState.isLoginExpired()) {
            // Issue 26: the refused login is not sent again; this window says what to do.
            thisLogger().info("The stored login has expired: nothing is asked until a new sign-in")
            project.showTokenInvalidationNotification(
                title = LoginExpiredTexts.NOTIFICATION_TITLE,
                message = LoginExpiredTexts.STATUS_HINT,
            )
        } else {
            thisLogger().warn("No authentication token found. Skipping session acquisition.")
            project.showLoginRequiredNotification()
        }

        val connection: MessageBusConnection = project.messageBus.connect()
        connection.subscribe(ProjectManager.TOPIC, ProjectCloseListener(project))
        thisLogger().info("ProjectCloseListener registered successfully.")
    }
}

/**
 * Whether the start-up chain's [failure] is the server refusing the stored login: an HTTP 401 that
 * marked it expired ([AuthSettings.isLoginExpired]; only the login checks mark). A 401 of the
 * project creation or activation in the same chain is not, and gets the generic notice (issue 26).
 */
internal fun startupLoginExpired(
    failure: ClientException,
    authState: AuthSettings,
): Boolean = failure.statusCode == 401 && authState.isLoginExpired()

/**
 * Whether opening a project checks the stored login with the server: only a login that is held and
 * not marked expired. A login the server refused is not sent again until a new sign-in (issue 26);
 * the status bar and Settings already say to sign in again.
 */
internal fun checksStoredLoginAtStartup(authState: AuthSettings): Boolean = authState.getToken() != null && !authState.isLoginExpired()
