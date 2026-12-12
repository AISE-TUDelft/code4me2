package me.code4me.services.state

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.Application
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.ProjectManager
import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.research.spool.RestorableQuarantines
import me.code4me.services.project.getProjectChatService
import me.code4me.services.project.getProjectMultiFileContextService
import me.code4me.services.state.AuthState.Companion.getAuthToken
import java.beans.PropertyChangeListener
import java.beans.PropertyChangeSupport
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Service identifier for authentication state management.
 */
const val AUTH_STATE_NAME = "me.code4me.state.authentication"

/**
 * Property keys for authentication-related data.
 */
const val TOKEN_PROPERTY = "authToken"
const val USER_NAME_PROPERTY = "userName"
const val USER_EMAIL_PROPERTY = "userEmail"
const val IS_VERIFIED_PROPERTY = "isVerified"

/**
 * Why the stored login token was removed ([AuthSettings.clearUserData]).
 *
 * Only [LOGIN_REFUSED] lets the research telemetry the expired login could not
 * upload be restored after the same participant signs in again; every other
 * removal, and any doubt, is [SIGN_OUT].
 */
enum class TokenRemovalReason {
    /** A deliberate sign-out, a server switch, an account deletion, or any removal not proven to be a refused login. */
    SIGN_OUT,

    /** An automatic removal after the server answered HTTP 401 for the stored login. */
    LOGIN_REFUSED,
}

/**
 * The reason an automatic removal of the stored login after [failure] records:
 * [TokenRemovalReason.LOGIN_REFUSED] only for an HTTP 401 ([ClientException]),
 * which says the server refused the stored login; a network error, a 5xx, a
 * 404 or any other failure is [TokenRemovalReason.SIGN_OUT].
 */
fun tokenRemovalReasonOf(failure: Throwable?): TokenRemovalReason =
    if (failure is ClientException && failure.statusCode == 401) TokenRemovalReason.LOGIN_REFUSED else TokenRemovalReason.SIGN_OUT

/**
 * Helper function to access the current authentication settings.
 *
 * @return The current [AuthSettings] instance from the service
 */
fun getAuthState(): AuthSettings {
    return service<AuthState>().state
}

/**
 * Application service responsible for managing user authentication state and secure credential storage.
 *
 * This service provides:
 * - Secure storage of authentication tokens using IntelliJ Platform's credential store
 * - Management of user profile information (name, email)
 * - Property change notifications for reactive UI updates
 * - Thread-safe access to authentication data
 * - Integration with IntelliJ Platform's security infrastructure
 *
 * All sensitive data (tokens, user information) is stored securely using the platform's
 * [PasswordSafe] service, which integrates with the operating system's credential store.
 *
 * Thread Safety: This service is thread-safe and can be accessed from any thread.
 *
 * @since 1.0.0
 */
@Service
@State(
    name = AUTH_STATE_NAME,
    storages = [Storage("code4me-authentication.xml")],
)
class AuthState : SimplePersistentStateComponent<AuthSettings>(AuthSettings()) {
    companion object {
        private val LOG = thisLogger()

        /**
         * Creates credential attributes for secure storage operations.
         *
         * This method generates platform-specific credential attributes that integrate
         * with the operating system's secure storage mechanisms (Keychain on macOS,
         * Credential Manager on Windows, etc.).
         *
         * @param key The unique identifier for the credential
         * @return Configured [CredentialAttributes] for secure storage operations
         */
        internal fun createCredentialAttributes(key: String): CredentialAttributes {
            return CredentialAttributes(
                serviceName = generateServiceName(AUTH_STATE_NAME, key),
                userName = null,
            )
        }

        /**
         * Retrieves an authentication token from secure storage.
         *
         * @param key The unique identifier for the token
         * @return The stored token, or null if not found or inaccessible
         */
        fun getAuthToken(key: String): String? {
            return try {
                PasswordSafe.instance.getPassword(createCredentialAttributes(key))
            } catch (e: Exception) {
                LOG.warn("Failed to retrieve authentication token for key: $key", e)
                null
            }
        }

        /**
         * Stores an authentication token in secure storage.
         *
         * The token is encrypted and stored using the platform's secure credential store,
         * ensuring it persists across IDE sessions while maintaining security.
         *
         * @param key The unique identifier for the token
         * @param token The authentication token to store
         * @throws IllegalArgumentException if the token is empty or blank
         */
        fun setAuthToken(
            key: String,
            token: String,
        ) {
            require(token.isNotBlank()) { "Authentication token cannot be blank" }

            try {
                PasswordSafe.instance.setPassword(createCredentialAttributes(key), token)
                LOG.debug("Authentication token stored successfully for key: $key")
            } catch (e: Exception) {
                LOG.error("Failed to store authentication token for key: $key", e)
                throw e
            }
        }

        /**
         * Retrieves user information from secure storage.
         *
         * @param key The unique identifier for the user information
         * @return The stored information, or null if not found or inaccessible
         */
        fun getUserInfo(key: String): String? {
            return try {
                PasswordSafe.instance.getPassword(createCredentialAttributes(key))
            } catch (e: Exception) {
                LOG.warn("Failed to retrieve user information for key: $key", e)
                null
            }
        }

        /**
         * Stores user information in secure storage.
         *
         * @param key The unique identifier for the information
         * @param value The information to store
         * @throws IllegalArgumentException if the value is empty or blank
         */
        fun setUserInfo(
            key: String,
            value: String,
        ) {
            require(value.isNotBlank()) { "User information value cannot be blank" }

            try {
                PasswordSafe.instance.setPassword(createCredentialAttributes(key), value)
                LOG.debug("User information stored successfully for key: $key")
            } catch (e: Exception) {
                LOG.error("Failed to store user information for key: $key", e)
                throw e
            }
        }

        /**
         * Removes stored data from secure storage.
         *
         * @param key The unique identifier for the data to remove
         */
        fun removeSecureData(key: String) {
            try {
                PasswordSafe.instance.setPassword(createCredentialAttributes(key), null)
                LOG.debug("Secure data removed successfully for key: $key")
            } catch (e: Exception) {
                LOG.warn("Failed to remove secure data for key: $key", e)
            }
        }

        /**
         * Writes the credential store to disk now, on a pooled thread, instead of at the platform's
         * next periodic settings save.
         *
         * On Windows [PasswordSafe] defaults to the KeePass store (`c.kdbx` in the IDE config
         * directory). Storing or removing a value there only changes it in memory and marks the
         * database dirty; the file is written when the application's settings are saved, which
         * was seen to take 28 minutes. An IDE that was killed before that save started the next
         * time with the removed token, or without the new sign-in. The platform has
         * no public API to save the password safe alone, so the application's settings are saved
         * ([Application.saveSettings]): only what changed is written, project settings and open
         * documents are not. Never on the UI thread, where that save runs under a modal progress.
         * Other credential stores (the macOS Keychain, the Linux Secret Service) are written at once
         * and the save only finds nothing to do. While the IDE does not allow saving, nothing is
         * saved now; a failure or a cancellation is logged. The periodic save remains either way.
         *
         * These saves run one at a time. A sign-in stores the token, the name and the email one
         * after the other, and three settings saves begun within 9 ms were seen to collide on
         * Windows: each writes the same options file through a backup copy, and the platform does
         * not keep two saves apart ("Save settings failed", reported against this plugin).
         * Requests made while a save is still waiting, for its pooled thread or for a running
         * save to end, share that save; a request made after a save began gets its own, since
         * that save may already have read the store. A save the platform starts itself at the
         * same moment is outside this lock.
         */
        internal fun saveCredentialStoreSoon(application: Application? = ApplicationManager.getApplication()) {
            val app = application ?: return
            if (credentialSaveQueuedFor.getAndSet(app) === app) return
            try {
                app.executeOnPooledThread(
                    Runnable {
                        credentialSaveLock.withLock {
                            // From here on a new request must queue its own save: this one may
                            // already have read the store. Not earlier, so that requests made
                            // while this one waits for a running save still share it.
                            credentialSaveQueuedFor.compareAndSet(app, null)
                            // saveSettings() does nothing while the IDE does not allow saving; a
                            // later settings save then writes the change.
                            if (!app.isSaveAllowed) {
                                LOG.info("Saving is not allowed now; the changed sign-in data is written at the next settings save")
                                return@Runnable
                            }
                            try {
                                app.saveSettings()
                                LOG.info("Application settings saved after the sign-in data changed")
                            } catch (_: CancellationException) {
                                LOG.info("Saving the changed sign-in data was cancelled; it is written at the next settings save")
                            } catch (e: Exception) {
                                LOG.warn("Could not save the changed sign-in data; it is written at the next settings save", e)
                            }
                        }
                    },
                )
            } catch (e: Exception) {
                credentialSaveQueuedFor.compareAndSet(app, null)
                throw e
            }
        }

        /** The application a [saveCredentialStoreSoon] request is waiting to begin its save for, if any. */
        private val credentialSaveQueuedFor = AtomicReference<Application?>(null)

        /** Held by the one [saveCredentialStoreSoon] save that is running. */
        private val credentialSaveLock = ReentrantLock()

        /**
         * Checks if the user is verified.
         *
         * @return True if the user is verified, false otherwise
         */
        fun isUserVerified(): Boolean {
            return getAuthToken(IS_VERIFIED_PROPERTY)?.toBoolean() ?: false
        }

        /**
         * Sets the verification status of the user.
         *
         * @param isVerified True if the user is verified, false otherwise
         */
        fun setUserVerified(isVerified: Boolean?) {
            try {
                setAuthToken(IS_VERIFIED_PROPERTY, isVerified.toString())
                LOG.debug("User verification status updated successfully: $isVerified")
            } catch (e: Exception) {
                LOG.error("Failed to set user verification status", e)
                throw e
            }
        }
    }
}

/**
 * Data class representing user authentication settings and state management.
 *
 * This class provides a high-level interface for managing authentication data:
 * - Authentication token management with automatic encryption
 * - User profile information storage and retrieval
 * - Property change event notifications for UI reactivity
 * - Secure data cleanup during logout operations
 *
 * The class extends [BaseState] to integrate with the IntelliJ Platform's persistence
 * mechanism while using secure storage for sensitive data.
 *
 * @since 1.0.0
 */

class AuthSettings internal constructor(
    initialUserName: String?,
    initialUserEmail: String?,
    initialToken: String?,
    /** Stores the name or the email under its key. */
    private val userInfoWriter: (String, String) -> Unit = { key, value -> AuthState.setUserInfo(key, value) },
    private val secureDataRemover: (String) -> Unit = { AuthState.removeSecureData(it) },
    /** Asks for the credential store to be written to disk; runs after a removal and after a store. */
    private val persistRemoval: () -> Unit = { AuthState.saveCredentialStoreSoon() },
    /**
     * Runs when a deliberate sign-out begins ([beginSignOut]) with the token generation then:
     * nothing a refused login left may be restored any more ([RestorableQuarantines.endAll]).
     */
    private val onSignOutBegun: (Long) -> Unit = { generation -> RestorableQuarantines.endAll(generation) },
    private val tokenWriter: (String) -> Unit,
) : BaseState() {
    constructor() : this(
        AuthState.getUserInfo(USER_NAME_PROPERTY),
        AuthState.getUserInfo(USER_EMAIL_PROPERTY),
        AuthState.getAuthToken(TOKEN_PROPERTY),
        tokenWriter = { token -> AuthState.setAuthToken(TOKEN_PROPERTY, token) },
    )

    companion object {
        private val LOG = thisLogger()
    }

    /**
     * Property change support for notifying UI components of authentication state changes.
     */
    private val propertyChangeSupport = PropertyChangeSupport(this)

    // Cache for user information to avoid repeated secure storage access
    @Volatile
    private var cachedUserName: String? = initialUserName

    @Volatile
    private var cachedUserEmail: String? = initialUserEmail

    @Volatile
    private var cachedToken: String? = initialToken

    @Volatile
    private var tokenGeneration: Long = 0

    fun tokenGeneration(): Long = tokenGeneration

    /** Why the token was last removed; recorded before the token event fires ([clearUserData]). */
    @Volatile
    private var lastTokenRemovalReason: TokenRemovalReason = TokenRemovalReason.SIGN_OUT

    fun lastTokenRemovalReason(): TokenRemovalReason = lastTokenRemovalReason

    /** Set by [beginSignOut] until the next [setToken]: every removal meanwhile is a sign-out. */
    @Volatile
    private var signOutBegun = false

    /**
     * A deliberate sign-out, an account deletion or a server switch begins. Call it before
     * anything that can end the login on the server. Until the next [setToken] every removal
     * of the token is recorded as [TokenRemovalReason.SIGN_OUT], whatever reason the caller
     * passes: a background call that got an HTTP 401 because this sign-out already ended the
     * login is not a refused login. Every restore a refused login left is ended at once, also
     * when the token is already gone ([onSignOutBegun]). Waits for a token change in progress
     * and, briefly, for a restore append in progress (the registry lock; accepted on the UI
     * thread); never makes a network call.
     *
     * Not fixable here: a sign-out in one JetBrains IDE ends the login on the server, and a
     * second IDE product sharing the stored token then gets an HTTP 401, records
     * [TokenRemovalReason.LOGIN_REFUSED] and may restore its own blocked window at its next
     * sign-in to the same account.
     */
    @Synchronized
    fun beginSignOut() {
        signOutBegun = true
        runCatching { onSignOutBegun(tokenGeneration) }.onFailure { LOG.warn("Could not end the research restores on sign-out", it) }
    }

    /** Keeps request interceptors on the same token while account deletion is in flight. */
    @Synchronized
    internal fun <T> withTokenLock(action: () -> T): T = action()

    /** Skips deferred logout UI work once a newer authentication generation exists. */
    @Synchronized
    internal fun runIfSignedOut(expectedGeneration: Long, action: () -> Unit): Boolean {
        if (tokenGeneration != expectedGeneration || isAuthenticated()) return false
        action()
        return true
    }

    /** Skips deferred signed-in UI work once the user signed out or a newer authentication exists. */
    @Synchronized
    internal fun runIfSignedIn(
        expectedGeneration: Long,
        action: () -> Unit,
    ): Boolean {
        if (tokenGeneration != expectedGeneration || !isAuthenticated()) return false
        action()
        return true
    }

    @Volatile
    private var isVerified: Boolean? = false

    /**
     * Retrieves the user's authentication token.
     *
     * @return The current authentication token, or null if not authenticated
     */
    fun getToken(): String? {
        return cachedToken
    }

    /**
     * Sets the user's authentication token and notifies listeners.
     *
     * This method stores the token securely and fires a property change event
     * to notify UI components of the authentication state change.
     *
     * @param token The authentication token to store
     * @throws IllegalArgumentException if the token is blank
     */
    @Synchronized
    fun setToken(token: String) {
        require(token.isNotBlank()) { "Authentication token cannot be blank" }

        val oldToken = getToken()
        try {
            tokenWriter(token)
            cachedToken = token
            signOutBegun = false
            tokenGeneration++
            // Listeners may immediately ask for the current auth state. Publish the
            // cache before the synchronous PropertyChangeSupport callback runs.
            propertyChangeSupport.firePropertyChange(TOKEN_PROPERTY, oldToken, token)
            LOG.debug("Authentication token updated successfully")
            persistStoredSignIn()
        } catch (e: Exception) {
            LOG.error("Failed to set authentication token", e)
            throw e
        }
    }

    /**
     * Retrieves the user's display name from cache.
     *
     * @return The user's name, or null if not set
     */
    fun getUserName(): String? {
        return cachedUserName
    }

    /**
     * Sets the user's display name and updates cache.
     *
     * @param name The user's display name
     * @throws IllegalArgumentException if the name is blank
     */
    fun setUserName(name: String) {
        require(name.isNotBlank()) { "User name cannot be blank" }

        val oldName = cachedUserName
        try {
            userInfoWriter(USER_NAME_PROPERTY, name)
            cachedUserName = name
            propertyChangeSupport.firePropertyChange(USER_NAME_PROPERTY, oldName, name)
            LOG.debug("User name updated successfully")
            if (oldName != name) persistStoredSignIn()
        } catch (e: Exception) {
            LOG.error("Failed to set user name", e)
            throw e
        }
    }

    /**
     * Retrieves the user's email address from cache.
     *
     * @return The user's email, or null if not set
     */
    fun getUserEmail(): String? {
        return cachedUserEmail
    }

    /**
     * Sets the user's email address and updates cache.
     *
     * @param email The user's email address
     * @throws IllegalArgumentException if the email is blank
     */
    fun setUserEmail(email: String) {
        require(email.isNotBlank()) { "User email cannot be blank" }

        val oldEmail = cachedUserEmail
        try {
            userInfoWriter(USER_EMAIL_PROPERTY, email)
            cachedUserEmail = email
            propertyChangeSupport.firePropertyChange(USER_EMAIL_PROPERTY, oldEmail, email)
            LOG.debug("User email updated successfully")
            if (oldEmail != email) persistStoredSignIn()
        } catch (e: Exception) {
            LOG.error("Failed to set user email", e)
            throw e
        }
    }

    /**
     * Asks for a stored token, name or email to be written to disk at once
     * ([AuthState.saveCredentialStoreSoon]): on Windows a sign-in otherwise stays in memory until
     * the next settings save, and an IDE killed before it starts signed out. Never throws.
     * A name or email equal to the one already held asks for nothing: the settings pages store
     * the fetched profile each time they open, which was two settings saves per opening.
     */
    private fun persistStoredSignIn() {
        runCatching(persistRemoval).onFailure { LOG.warn("Could not request a save of the stored sign-in data", it) }
    }

    /**
     * Determines if the user is currently authenticated.
     *
     * @return True if a valid authentication token exists, false otherwise
     */
    fun isAuthenticated(): Boolean {
        return !getToken().isNullOrBlank()
    }

    /**
     * Checks if the user is verified.
     *
     * @return True if the user is verified, false otherwise
     */
    fun isVerified(): Boolean? {
        return isVerified
    }

    fun setVerified(verified: Boolean?) {
        val oldVerified = isVerified
        isVerified = verified
        AuthState.setUserVerified(verified)
        propertyChangeSupport.firePropertyChange(IS_VERIFIED_PROPERTY, oldVerified, verified)
        LOG.debug("User verification status updated: $verified")
    }

    /**
     * Clears all user authentication data, cache, and notifies listeners.
     *
     * When a token, name or email was removed, the credential store is then written to disk
     * at once ([AuthState.saveCredentialStoreSoon]), so a crash or a forced kill right after a
     * sign-out (or an account deletion) cannot bring the old sign-in back.
     *
     * @param reason recorded as [lastTokenRemovalReason] before the token event fires, so its
     * listeners read it; [TokenRemovalReason.LOGIN_REFUSED] only for an automatic removal after
     * the server answered HTTP 401 for the stored login ([tokenRemovalReasonOf]); after
     * [beginSignOut] and until the next [setToken] it is always [TokenRemovalReason.SIGN_OUT].
     * The no-argument JVM signature is kept ([JvmOverloads]) for callers that look it up.
     */
    @Synchronized
    @JvmOverloads
    fun clearUserData(reason: TokenRemovalReason = TokenRemovalReason.SIGN_OUT) {
        val oldToken = cachedToken
        val oldName = cachedUserName
        val oldEmail = cachedUserEmail
        val oldVerified = isVerified

        try {
            // Clear all secure data
            if (oldToken != null) {
                secureDataRemover(TOKEN_PROPERTY)
                cachedToken = null
                lastTokenRemovalReason = if (signOutBegun) TokenRemovalReason.SIGN_OUT else reason
                tokenGeneration++
                propertyChangeSupport.firePropertyChange(TOKEN_PROPERTY, oldToken, null)
            }

            if (oldName != null) {
                secureDataRemover(USER_NAME_PROPERTY)
                cachedUserName = null
                propertyChangeSupport.firePropertyChange(USER_NAME_PROPERTY, oldName, null)
            }

            if (oldEmail != null) {
                secureDataRemover(USER_EMAIL_PROPERTY)
                cachedUserEmail = null
                propertyChangeSupport.firePropertyChange(USER_EMAIL_PROPERTY, oldEmail, null)
            }

            if (oldVerified != null) {
                secureDataRemover(IS_VERIFIED_PROPERTY)
                isVerified = false
                propertyChangeSupport.firePropertyChange(IS_VERIFIED_PROPERTY, oldVerified, false)
            }
            if (oldToken != null || oldName != null || oldEmail != null) {
                runCatching(persistRemoval).onFailure { LOG.warn("Could not request a save of the removed sign-in data", it) }
            }
            ProjectManager.getInstance().openProjects.forEach { project ->
                try {
                    getProjectMultiFileContextService(project).clearCache()
                    LOG.info("Cleared context cache for project: ${project.name}")

                    val chatService = getProjectChatService(project)
                    chatService.clearAllChatsAndMemory()
                    LOG.info("Cleared all chat sessions (memory + disk) for project: ${project.name}")
                } catch (e: Exception) {
                    LOG.warn("Failed to fully clear chat data for project: ${project.name}", e)
                }
            }
            val logoutGeneration = tokenGeneration
            ApplicationManager.getApplication().invokeLater {
                ProjectManager.getInstance().openProjects.forEach { project ->
                    val toolWindow =
                        com.intellij.openapi.wm.ToolWindowManager.getInstance(project)
                            .getToolWindow("Code4Me")

                    toolWindow?.contentManager?.contents?.forEach { content ->
                        val component = content.component
                        if (component is me.code4me.chatWindow.components.ChatPanel) {
                            component.resetAllChatsAfterLogout(logoutGeneration)
                        }
                    }
                }
            }

            LOG.info("User authentication data cleared successfully")
        } catch (e: Exception) {
            LOG.error("Failed to clear user data completely", e)
        }
        // Clear multi-file context cache for all open projects upon user logout
        ProjectManager.getInstance().openProjects.forEach { project ->
            try {
                getProjectMultiFileContextService(project).clearCache()
                LOG.info("Cleared context cache for project: ${project.name}")
            } catch (e: Exception) {
                LOG.warn("Failed to clear context cache for project: ${project.name}", e)
            }
        }
    }

    /**
     * Registers a property change listener for authentication state changes.
     *
     * Listeners will be notified when:
     * - Authentication token changes (login/logout)
     * - User name is updated
     * - User email is updated
     *
     * @param listener The listener to register
     */
    fun addPropertyChangeListener(listener: PropertyChangeListener) {
        propertyChangeSupport.addPropertyChangeListener(listener)
        LOG.debug("Property change listener registered")
    }

    /**
     * Unregisters a property change listener.
     *
     * @param listener The listener to remove
     */
    fun removePropertyChangeListener(listener: PropertyChangeListener) {
        propertyChangeSupport.removePropertyChangeListener(listener)
        LOG.debug("Property change listener removed")
    }

    /**
     * Registers a property change listener for a specific property.
     *
     * @param propertyName The name of the property to listen for
     * @param listener The listener to register
     */
    fun addPropertyChangeListener(
        propertyName: String,
        listener: PropertyChangeListener,
    ) {
        propertyChangeSupport.addPropertyChangeListener(propertyName, listener)
        LOG.debug("Property change listener registered for property: $propertyName")
    }

    /**
     * Unregisters a property change listener for a specific property.
     *
     * @param propertyName The name of the property
     * @param listener The listener to remove
     */
    fun removePropertyChangeListener(
        propertyName: String,
        listener: PropertyChangeListener,
    ) {
        propertyChangeSupport.removePropertyChangeListener(propertyName, listener)
        LOG.debug("Property change listener removed for property: $propertyName")
    }
}
