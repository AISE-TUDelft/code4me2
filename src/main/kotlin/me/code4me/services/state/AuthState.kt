package me.code4me.services.state

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.Application
import com.intellij.openapi.application.ApplicationInfo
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
import com.intellij.util.concurrency.AppExecutorUtil
import me.code4me.services.state.AuthState.Companion.getAuthToken
import java.beans.PropertyChangeListener
import java.beans.PropertyChangeSupport
import com.intellij.ide.AppLifecycleListener
import com.intellij.openapi.Disposable
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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

/** Fired (`false` to `true`) when the server refused the stored login ([AuthSettings.isLoginExpired]). */
const val LOGIN_EXPIRED_PROPERTY = "loginExpired"

/** What the participant reads once the server refused the stored login ([AuthSettings.isLoginExpired], issue 25). */
object LoginExpiredTexts {
    /** Above the sign-in form in Settings > Tools > Code4Me V2. */
    const val SETTINGS_NOTICE =
        "Your Code4Me login has expired. Sign in again to continue; what was recorded on this computer is kept."

    /** The status bar's action (tooltip, editor banner) and the start-up notification. */
    const val STATUS_HINT =
        "Your Code4Me login has expired. Sign in again in Settings > Tools > Code4Me V2; " +
            "what was recorded on this computer is kept."

    /** The IDE bridge's answer to an agent's grant request (`{"error":"login_expired"}`). */
    const val AGENT_MESSAGE =
        "Your Code4Me login has expired. Sign in again in Settings > Tools > Code4Me V2, then start a new chat."

    const val NOTIFICATION_TITLE = "Code4Me login expired"
}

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
 * A credential store call on the UI thread that could not be put in order within
 * [CredentialStoreQueue.UI_WAIT_NANOS]: nothing was read or written. A read reports this, never
 * "no login stored" (issue 23).
 */
internal class CredentialStoreBusyException(
    message: String,
) : IllegalStateException(message)

/**
 * Logs a failed credential-store call: a busy store ([CredentialStoreBusyException], the UI thread's
 * bound) is a warning, never an IDE error (issue 24); anything else stays an error.
 */
internal fun logStoreFailure(
    log: com.intellij.openapi.diagnostic.Logger,
    message: String,
    failure: Exception,
) {
    if (failure is CredentialStoreBusyException) log.warn("$message: the credential store is busy; nothing was stored") else log.error(message, failure)
}

/**
 * The order of every credential store read and write of the plugin (R2, issues 22 and 23).
 *
 * A removal requested on the UI thread ([AuthSettings.clearUserData] there, e.g. a server switch)
 * is never run there: a keychain or KeePass call can block, or prompt. It is queued ([later]) and
 * runs on one pooled thread, in order. Every other read and write runs through [inOrder]: after
 * everything queued before it, and never at the same time as a queued task (one lock is held by
 * each of them while it runs), so a removal can never delete a sign-in stored after it, a write
 * that began before a removal was queued lands before that removal, and a load never reads a login
 * already removed.
 *
 * Off the UI thread [inOrder] waits as long as that takes. On the UI thread it waits at most
 * [uiWaitNanos] and then throws [CredentialStoreBusyException] without reading or writing: a
 * queued call may itself need the UI thread (a KeePass master-password dialog), and the UI must
 * not freeze. [drain] flushes the queue at application shutdown.
 */
internal class CredentialStoreQueue(
    executorFactory: () -> Executor = { AppExecutorUtil.createBoundedApplicationPoolExecutor("Code4Me credential store", 1) },
    private val onUiThread: () -> Boolean = { ApplicationManager.getApplication()?.isDispatchThread == true },
    private val uiWaitNanos: Long = UI_WAIT_NANOS,
) {
    private val executor: Executor by lazy(executorFactory)
    private val pending = AtomicInteger()
    private val onQueue = ThreadLocal.withInitial { false }

    /** Held by every store operation while it runs, queued or not. */
    private val storeLock = ReentrantLock()

    /**
     * Guards only the "queue empty" signal. Waiting for the queue never holds [storeLock] (issue 24):
     * a queued task holds that lock while it runs, and a wait that had to take it back before
     * returning could not keep the UI thread's bound.
     */
    private val drainLock = ReentrantLock()

    /** Signalled (under [drainLock]) whenever the queue becomes empty. */
    private val drained = drainLock.newCondition()

    /** Runs [task] on the queue, after every task queued before it. */
    fun later(task: Runnable) {
        pending.incrementAndGet()
        try {
            executor.execute {
                storeLock.lock()
                onQueue.set(true)
                try {
                    task.run()
                } finally {
                    onQueue.set(false)
                    pending.decrementAndGet()
                    storeLock.unlock()
                    signalDrained()
                }
            }
        } catch (e: Exception) {
            pending.decrementAndGet()
            signalDrained()
            throw e
        }
    }

    /** Runs [operation] on the caller's thread once nothing is queued; see the class comment for the UI thread. */
    fun <T> inOrder(operation: () -> T): T {
        if (onQueue.get()) return operation()
        val bounded = runCatching(onUiThread).getOrDefault(false)
        val deadline = System.nanoTime() + uiWaitNanos
        try {
            while (true) {
                if (!awaitDrained(if (bounded) deadline else null)) throw busy()
                if (bounded) {
                    if (!storeLock.tryLock((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)) throw busy()
                } else {
                    storeLock.lockInterruptibly()
                }
                try {
                    // Checked under the store lock: a task queued from now on runs after this operation.
                    if (pending.get() == 0) return operation()
                } finally {
                    storeLock.unlock()
                }
                // Work was queued between the wait and the lock: wait for it too.
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CredentialStoreBusyException("interrupted while waiting for the credential store")
        }
    }

    /** Waits up to [timeoutNanos] for everything queued; false when work is still queued then. */
    fun drain(timeoutNanos: Long): Boolean =
        try {
            awaitDrained(System.nanoTime() + timeoutNanos)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            pending.get() == 0
        }

    /** Waits until nothing is queued or running; with a [deadline], false once it passed first. */
    private fun awaitDrained(deadline: Long?): Boolean {
        drainLock.lockInterruptibly()
        try {
            while (pending.get() > 0) {
                if (deadline == null) {
                    drained.await()
                } else {
                    val left = deadline - System.nanoTime()
                    if (left <= 0) return false
                    drained.awaitNanos(left)
                }
            }
            return true
        } finally {
            drainLock.unlock()
        }
    }

    private fun signalDrained() {
        drainLock.lock()
        try {
            drained.signalAll()
        } finally {
            drainLock.unlock()
        }
    }

    private fun busy() = CredentialStoreBusyException("the credential store is busy; nothing was read or written")

    companion object {
        /** The longest the UI thread waits for queued credential work. */
        val UI_WAIT_NANOS: Long = TimeUnit.SECONDS.toNanos(2)

        /** How long application shutdown waits for queued removals. */
        val SHUTDOWN_WAIT_NANOS: Long = TimeUnit.SECONDS.toNanos(5)
    }
}

/** The plugin's credential store order ([CredentialStoreQueue]); tests replace it. */
@Volatile
internal var credentialStoreQueue: CredentialStoreQueue = CredentialStoreQueue()

/**
 * Flushes the credential queue when the application closes (issue 23): a removal queued by a
 * server switch on the UI thread is written before the IDE exits normally (a hard kill in the
 * milliseconds before it ran still loses it). A light service, created with the first queued
 * removal ([ensureRegistered]); its listener goes with it when the plugin unloads.
 */
@Service
internal class CredentialStoreShutdownFlush : Disposable {
    init {
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            AppLifecycleListener.TOPIC,
            object : AppLifecycleListener {
                override fun appWillBeClosed(isRestart: Boolean) {
                    if (!credentialStoreQueue.drain(CredentialStoreQueue.SHUTDOWN_WAIT_NANOS)) {
                        thisLogger().warn("Queued credential store work did not finish before the IDE closed")
                    }
                }
            },
        )
    }

    override fun dispose() = Unit

    companion object {
        /** Makes sure the flush is registered (no application, as in unit tests: nothing to do). */
        fun ensureRegistered() {
            runCatching { ApplicationManager.getApplication()?.service<CredentialStoreShutdownFlush>() }
        }
    }
}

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
         * The item name is unique per IDE product, with a separate name for a sandbox IDE
         * ([credentialServiceName]). A macOS Keychain item trusts only the application that
         * created it, so an item shared by every JetBrains IDE (the name before this change)
         * made the next IDE that read it ask for the login password at start-up. The shared,
         * legacy item is never read (also not to migrate it): reading it is what prompts. A
         * participant signs in once per IDE product instead.
         *
         * @param key The unique identifier for the credential
         * @return Configured [CredentialAttributes] for secure storage operations
         */
        internal fun createCredentialAttributes(key: String): CredentialAttributes {
            return CredentialAttributes(
                serviceName = credentialServiceName(key, credentialScope),
                userName = null,
            )
        }

        /** This IDE's credential scope ([credentialScopeOf]); read once, from the running IDE. */
        private val credentialScope: String by lazy {
            credentialScopeOf(
                productCode = runCatching { ApplicationInfo.getInstance().build.productCode }.getOrNull(),
                sandbox = isSandboxIde(),
            )
        }

        /**
         * The credential store item name of [key] in [scope] ([credentialScopeOf]):
         * `IntelliJ Platform me.code4me.credentials.<scope> — <key>`. Never the legacy name
         * every IDE shared (`IntelliJ Platform me.code4me.state.authentication — <key>`).
         */
        internal fun credentialServiceName(
            key: String,
            scope: String,
        ): String = generateServiceName("$CREDENTIAL_SUBSYSTEM.$scope", key)

        /**
         * The credential scope of an IDE: its product code (`IU`, `PY`, `WS`, …), plus
         * `-sandbox` for an IDE started by the Gradle plugin (`runIde`, UI tests), whose
         * unsigned JetBrains Runtime must never share Keychain items with an installed IDE.
         * Only letters and digits of the product code are kept; without one the scope is
         * `unknown`.
         */
        internal fun credentialScopeOf(
            productCode: String?,
            sandbox: Boolean,
        ): String {
            val product = productCode.orEmpty().filter { it.isLetterOrDigit() }.ifEmpty { "unknown" }
            return if (sandbox) "$product-sandbox" else product
        }

        /**
         * Whether this IDE was started by the IntelliJ Platform Gradle plugin (`runIde`,
         * `runIdeForUiTests`, tests): it always passes `idea.required.plugins.id`, an installed
         * IDE never does.
         */
        internal fun isSandboxIde(property: (String) -> String? = System::getProperty): Boolean =
            !property(SANDBOX_IDE_PROPERTY).isNullOrBlank()

        /** The credential subsystem; deliberately not [AUTH_STATE_NAME], the legacy shared item name. */
        private const val CREDENTIAL_SUBSYSTEM = "me.code4me.credentials"

        private const val SANDBOX_IDE_PROPERTY = "idea.required.plugins.id"

        /**
         * Retrieves an authentication token from secure storage.
         *
         * @param key The unique identifier for the token
         * @return The stored token, or null if not found or inaccessible
         */
        fun getAuthToken(key: String): String? {
            return try {
                credentialStoreQueue.inOrder { PasswordSafe.instance.getPassword(createCredentialAttributes(key)) }
            } catch (e: CredentialStoreBusyException) {
                // Never "no login stored" for a store that could not be read (issue 23).
                throw e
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
                credentialStoreQueue.inOrder { PasswordSafe.instance.setPassword(createCredentialAttributes(key), token) }
                LOG.debug("Authentication token stored successfully for key: $key")
            } catch (e: Exception) {
                logStoreFailure(LOG, "Failed to store authentication token for key: $key", e)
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
                credentialStoreQueue.inOrder { PasswordSafe.instance.getPassword(createCredentialAttributes(key)) }
            } catch (e: CredentialStoreBusyException) {
                throw e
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
                credentialStoreQueue.inOrder { PasswordSafe.instance.setPassword(createCredentialAttributes(key), value) }
                LOG.debug("User information stored successfully for key: $key")
            } catch (e: Exception) {
                logStoreFailure(LOG, "Failed to store user information for key: $key", e)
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
                credentialStoreQueue.inOrder { PasswordSafe.instance.setPassword(createCredentialAttributes(key), null) }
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
         * and the save only finds nothing to do. While the IDE does not allow saving, the
         * platform's [Application.saveSettings] saves nothing now (it checks that itself; the
         * internal `isSaveAllowed` is not called); a failure or a cancellation is logged. The
         * periodic save remains either way.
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
                            // saveSettings() itself does nothing while the IDE does not allow
                            // saving (ApplicationImpl checks its save-allowed flag, 2026.2 and
                            // 2026.3); a later settings save then writes the change. The flag's
                            // getter is internal API, so it is not asked here.
                            try {
                                app.saveSettings()
                                LOG.info("Requested an application settings save after the sign-in data changed (the platform skips it while saving is not allowed)")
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
                logStoreFailure(LOG, "Failed to set user verification status", e)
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
    /** Whether the caller is on the UI thread, where the credential store is never touched ([clearUserData]). */
    private val onUiThread: () -> Boolean = { ApplicationManager.getApplication()?.isDispatchThread == true },
    /** Runs the credential store removals asked for on the UI thread, in order ([CredentialStoreQueue]). */
    private val deferStoreWrite: (Runnable) -> Unit = { task -> credentialStoreQueue.later(task) },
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
     * True only while a sign-out [beginSignOut] started is actually in flight: until its token
     * removal, a new login, or [endSignOutAttempt] (a deletion that failed and left the login in
     * place). A refusal meanwhile is the sign-out's own doing, no expired login (issue 27); unlike
     * [signOutBegun] it never outlives the attempt.
     */
    @Volatile
    private var signOutInFlight = false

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
     * Not fixable here: when a sign-out in one JetBrains IDE ends a login on the server that
     * another IDE product also uses (each product keeps its own stored sign-in, see
     * [AuthState.createCredentialAttributes]), that IDE then gets an HTTP 401, records
     * [TokenRemovalReason.LOGIN_REFUSED] and may restore its own blocked window at its next
     * sign-in to the same account.
     */
    @Synchronized
    fun beginSignOut() {
        synchronized(expiryLock) {
            signOutBegun = true
            signOutInFlight = true
        }
        runCatching { onSignOutBegun(tokenGeneration) }.onFailure { LOG.warn("Could not end the research restores on sign-out", it) }
    }

    /**
     * The sign-out [beginSignOut] started ended without removing the login (an account deletion
     * that failed or was refused): expiry detection works again ([withStoredLogin]). Every later
     * removal stays a sign-out until the next sign-in, as [beginSignOut] says (fail closed).
     */
    fun endSignOutAttempt() {
        synchronized(expiryLock) { signOutInFlight = false }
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
     * Storing the token that is already stored is no new sign-in (issue 26): nothing is written,
     * the [tokenGeneration] stays (a restore grant bound to it stays claimable), and no token event
     * fires; it only ends an expiry ([isLoginExpired]), with its [LOGIN_EXPIRED_PROPERTY] event.
     *
     * @param token The authentication token to store
     * @throws IllegalArgumentException if the token is blank
     */
    @Synchronized
    fun setToken(token: String) {
        require(token.isNotBlank()) { "Authentication token cannot be blank" }

        val oldToken = getToken()
        if (oldToken == token) {
            confirmStoredLogin()
            return
        }
        try {
            tokenWriter(token)
            cachedToken = token
            synchronized(expiryLock) {
                signOutBegun = false
                signOutInFlight = false
                loginEpoch++
            }
            tokenGeneration++
            // Listeners may immediately ask for the current auth state. Publish the
            // cache before the synchronous PropertyChangeSupport callback runs.
            propertyChangeSupport.firePropertyChange(TOKEN_PROPERTY, oldToken, token)
            LOG.debug("Authentication token updated successfully")
            persistStoredSignIn()
        } catch (e: Exception) {
            logStoreFailure(LOG, "Failed to set authentication token", e)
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
    @Synchronized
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
            logStoreFailure(LOG, "Failed to set user name", e)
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
    @Synchronized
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
            logStoreFailure(LOG, "Failed to set user email", e)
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
     * Guards the expiry state below, and [signOutInFlight]; never held during a
     * credential-store call or a listener, so a refusal answered on any thread never waits for one.
     */
    private val expiryLock = Any()

    /**
     * Moves on every stored login, also one with the token already stored, and on every removal:
     * a refusal of a request sent before it never marks the login now held ([withStoredLogin]).
     */
    @Volatile
    private var loginEpoch = 0L

    /** The [loginEpoch] whose login the server refused; only ever moves forward. -1 for none. */
    @Volatile
    private var expiredEpoch = -1L

    /**
     * True while the stored login is one the server refused ([withStoredLogin]): an expired
     * login (issue 25). It is kept, with the name and the e-mail: no token event fires and nothing
     * is removed, so research keeps collecting into its spool and no enrollment, consent or spool
     * is touched. Settings offers the sign-in form and the status bar asks to sign in again. The
     * next stored login ([setToken], also with the same token) or removal ([clearUserData]) ends it.
     */
    fun isLoginExpired(): Boolean = expiredEpoch == loginEpoch && !cachedToken.isNullOrBlank()

    /**
     * Runs [request] with the stored login. When the server refuses that login (an HTTP 401
     * [ClientException] while one was stored) it is marked expired ([isLoginExpired]) for the
     * login read before the request, so a refusal of a login stored again or replaced meanwhile
     * never expires the one held now. Only the requests that check the login itself go through
     * here (`GET /api/session/acquire` and `GET /api/user/get`); a 401 from any other endpoint is
     * not a refused login. A network error, a timeout, a 5xx and every other 4xx never count, and
     * neither does a refusal while a deliberate sign-out runs ([beginSignOut]). The failure is
     * rethrown. Never touches the credential store, so any thread may call it.
     */
    internal fun <T> withStoredLogin(request: (storedToken: String?) -> T): T {
        // The epoch before the token: a login stored between the two reads is never marked.
        val epoch = loginEpoch
        val stored = cachedToken
        try {
            return request(stored)
        } catch (failure: ClientException) {
            if (failure.statusCode == 401 && !stored.isNullOrBlank()) markLoginRefused(epoch)
            throw failure
        }
    }

    /**
     * Mark the login of [epoch] expired: only while it is still the stored login, no sign-out is in
     * flight ([signOutInFlight]), and no later mark exists (marks only move forward); announced
     * once. The check and the mark are one step under [expiryLock], which [setToken],
     * [clearUserData], [beginSignOut] and [endSignOutAttempt] also take for their own change, so no
     * refusal can mark a login that was replaced, stored again or is being signed out. The event
     * fires after the lock, so it may arrive late: its listeners read the live state, never the
     * event's value (issue 27).
     */
    private fun markLoginRefused(epoch: Long) {
        val marked =
            synchronized(expiryLock) {
                if (epoch != loginEpoch || cachedToken.isNullOrBlank() || signOutInFlight || expiredEpoch >= epoch) {
                    false
                } else {
                    expiredEpoch = epoch
                    true
                }
            }
        if (!marked) return
        LOG.info("The server refused the stored login (HTTP 401): it is kept and the participant is asked to sign in again")
        propertyChangeSupport.firePropertyChange(LOGIN_EXPIRED_PROPERTY, false, true)
    }

    /**
     * The token being stored is the one already stored ([setToken]): a sign-in that confirmed the
     * held login. It starts a new [loginEpoch] (a refusal sent before it no longer counts) and ends
     * an expiry with its event; the generation, the store and the token listeners are untouched.
     */
    private fun confirmStoredLogin() {
        val ended =
            synchronized(expiryLock) {
                signOutBegun = false
                signOutInFlight = false
                val wasExpired = expiredEpoch == loginEpoch
                loginEpoch++
                wasExpired
            }
        if (ended) propertyChangeSupport.firePropertyChange(LOGIN_EXPIRED_PROPERTY, true, false)
    }

    /**
     * Checks if the user is verified.
     *
     * @return True if the user is verified, false otherwise
     */
    fun isVerified(): Boolean? {
        return isVerified
    }

    @Synchronized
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
     *
     * On the UI thread (a server switch in Settings) the credential store is never touched (R2):
     * the removals (then the save) are queued on the credential queue ([CredentialStoreQueue]) first,
     * so a store call a listener makes runs after them (issue 23); then the sign-in leaves memory
     * and its events fire.
     */
    @Synchronized
    @JvmOverloads
    fun clearUserData(reason: TokenRemovalReason = TokenRemovalReason.SIGN_OUT) {
        val oldToken = cachedToken
        val oldName = cachedUserName
        val oldEmail = cachedUserEmail
        val oldVerified = isVerified
        val deferred = runCatching(onUiThread).getOrDefault(false)
        if (deferred) {
            val removals = ArrayList<String>(4)
            if (oldToken != null) removals += TOKEN_PROPERTY
            if (oldName != null) removals += USER_NAME_PROPERTY
            if (oldEmail != null) removals += USER_EMAIL_PROPERTY
            if (oldVerified != null) removals += IS_VERIFIED_PROPERTY
            if (removals.isNotEmpty()) deferRemovals(removals, save = oldToken != null || oldName != null || oldEmail != null)
        }
        val remove: (String) -> Unit = { key -> if (!deferred) secureDataRemover(key) }

        try {
            // Clear all secure data
            if (oldToken != null) {
                remove(TOKEN_PROPERTY)
                cachedToken = null
                lastTokenRemovalReason = if (signOutBegun) TokenRemovalReason.SIGN_OUT else reason
                synchronized(expiryLock) {
                    loginEpoch++
                    signOutInFlight = false
                }
                tokenGeneration++
                propertyChangeSupport.firePropertyChange(TOKEN_PROPERTY, oldToken, null)
            }

            if (oldName != null) {
                remove(USER_NAME_PROPERTY)
                cachedUserName = null
                propertyChangeSupport.firePropertyChange(USER_NAME_PROPERTY, oldName, null)
            }

            if (oldEmail != null) {
                remove(USER_EMAIL_PROPERTY)
                cachedUserEmail = null
                propertyChangeSupport.firePropertyChange(USER_EMAIL_PROPERTY, oldEmail, null)
            }

            if (oldVerified != null) {
                remove(IS_VERIFIED_PROPERTY)
                isVerified = false
                propertyChangeSupport.firePropertyChange(IS_VERIFIED_PROPERTY, oldVerified, false)
            }
            if (!deferred && (oldToken != null || oldName != null || oldEmail != null)) {
                runCatching(persistRemoval).onFailure { LOG.warn("Could not request a save of the removed sign-in data", it) }
            }

            LOG.info("User authentication data cleared successfully")
        } catch (e: Exception) {
            LOG.error("Failed to clear user data completely", e)
        }
    }

    /** Queues [keys]' removals (and then the save) off the UI thread; run here only if nothing can be queued. */
    private fun deferRemovals(
        keys: List<String>,
        save: Boolean,
    ) {
        val task =
            Runnable {
                keys.forEach { key -> runCatching { secureDataRemover(key) }.onFailure { LOG.warn("Could not remove $key from the credential store", it) } }
                if (save) runCatching(persistRemoval).onFailure { LOG.warn("Could not request a save of the removed sign-in data", it) }
            }
        CredentialStoreShutdownFlush.ensureRegistered()
        runCatching { deferStoreWrite(task) }.onFailure {
            LOG.warn("Could not queue the credential store removals; running them now", it)
            task.run()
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
