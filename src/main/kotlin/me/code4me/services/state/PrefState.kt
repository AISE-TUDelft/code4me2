
package me.code4me.services.state

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.util.xmlb.annotations.MapAnnotation
import com.intellij.util.xmlb.annotations.Tag
import me.code4me.api.generated.model.UpdateUser
import me.code4me.services.app.getAppService
import me.code4me.settings.Code4MeConfigurable
import me.code4me.utils.api.toSerializableMap
import me.code4me.utils.configuration.Preference
import java.beans.PropertyChangeListener
import java.beans.PropertyChangeSupport

/**
 * Constant defining the name of the preference state component.
 * Used for service identification and storage.
 */
const val PREF_STATE_NAME = "me.code4me.state.preferences"

/**
 * Default loopback port for the client-side agent inference relay.
 *
 * Declared here rather than inline in the agent package so the port has exactly one source of
 * truth: everything that needs it (proxy bind address, Goose env bundle, the Codex `acp.json`
 * entry) reads [PrefSettings.localProxyPort] instead of repeating a literal.
 */
const val DEFAULT_LOCAL_PROXY_PORT = 47362

/**
 * Default model name passed to third-party agent runtimes at launch. Overridden server-side per
 * agent profile on each inference call, so it only has to be a name the runtime accepts.
 */
const val DEFAULT_AGENT_LAUNCH_MODEL = "meta-llama/llama-4-scout-17b-16e-instruct"

/**
 * Helper function to access the current preference settings.
 *
 * @return The current [PrefSettings] instance from the service
 */
fun getPrefState(): PrefSettings {
    return service<PrefState>().state
}

/**
 * Service responsible for managing and persisting user preferences and module state.
 *
 * This service provides centralized management for:
 * - Application-wide preferences (completion storage, context storage)
 * - Module enablement tracking
 * - Module-specific preference definitions and values
 * - Preference lifecycle management and validation
 *
 * The service integrates with the IntelliJ Platform's persistence mechanism
 * to ensure preferences survive IDE restarts and are properly synchronized
 * across plugin components.
 *
 * Thread Safety: This service is thread-safe and can be accessed from any thread.
 *
 * @since 1.0.0
 */
@Service
@State(
    name = PREF_STATE_NAME,
    storages = [Storage("code4me-preferences.xml")],
)
class PrefState : SimplePersistentStateComponent<PrefSettings>(PrefSettings()) {
    companion object {
        private val LOG = thisLogger()

        /**
         * Retrieves the set of currently enabled module IDs.
         *
         * @return HashSet of enabled module IDs, never null but may be empty
         */
        fun getEnabledModules(): HashSet<String> {
            return getPrefState().enabledModules
        }

        /**
         * Enables a module by adding its ID to the enabled modules set.
         *
         * This method is idempotent - calling it multiple times with the same
         * module ID has no additional effect.
         *
         * @param moduleId The preference ID of the module to enable
         */
        fun enableModule(moduleId: String) {
            require(moduleId.isNotBlank()) { "Module ID cannot be blank" }

            try {
                val state = getPrefState()
                val oldSet = HashSet(state.enabledModules)
                val changed = state.enabledModules.add(moduleId)
                if (changed) {
                    // Notify listeners and mark settings as dirty so Apply/Dispose will sync
                    state.propertyChangeSupport.firePropertyChange("enabled_modules", oldSet, HashSet(state.enabledModules))
                    Code4MeConfigurable.atomicSettingsChanged.set(true)
                    LOG.debug("Module enabled: $moduleId")
                } else {
                    LOG.debug("Module was already enabled: $moduleId")
                }
            } catch (e: Exception) {
                LOG.error("Failed to enable module: $moduleId", e)
            }
        }

        /**
         * Disables a module by removing its ID from the enabled modules set.
         *
         * This method is idempotent - calling it on an already disabled module
         * has no effect.
         *
         * @param moduleId The preference ID of the module to disable
         */
        fun disableModule(moduleId: String) {
            require(moduleId.isNotBlank()) { "Module ID cannot be blank" }

            try {
                val state = getPrefState()
                val oldSet = HashSet(state.enabledModules)
                val changed = state.enabledModules.remove(moduleId)
                if (changed) {
                    // Notify listeners and mark settings as dirty so Apply/Dispose will sync
                    state.propertyChangeSupport.firePropertyChange("enabled_modules", oldSet, HashSet(state.enabledModules))
                    Code4MeConfigurable.atomicSettingsChanged.set(true)
                    LOG.debug("Module disabled: $moduleId")
                } else {
                    LOG.debug("Module was already disabled: $moduleId")
                }
            } catch (e: Exception) {
                LOG.error("Failed to disable module: $moduleId", e)
            }
        }

        /**
         * Retrieves the current value of a specific module preference.
         *
         * @param moduleId The ID of the module
         * @param key The preference key
         * @return The preference value, or null if not found
         */
        fun getPreferenceValue(
            moduleId: String,
            key: String,
        ): String? {
            require(moduleId.isNotBlank()) { "Module ID cannot be blank" }
            require(key.isNotBlank()) { "Preference key cannot be blank" }

            return try {
                val fullKey = "$moduleId.$key"
                getPrefState().moduleValues[fullKey]
            } catch (e: Exception) {
                LOG.error("Failed to get preference value: $moduleId.$key", e)
                null
            }
        }

        /**
         * Sets the value of a specific module preference.
         *
         * @param moduleId The ID of the module
         * @param key The preference key
         * @param value The value to set
         */
        fun setPreferenceValue(
            moduleId: String,
            key: String,
            value: String,
        ) {
            require(moduleId.isNotBlank()) { "Module ID cannot be blank" }
            require(key.isNotBlank()) { "Preference key cannot be blank" }
            require(value.isNotBlank()) { "Preference value cannot be blank" }

            try {
                val fullKey = "$moduleId.$key"
                val state = getPrefState()
                val oldValue = state.moduleValues[fullKey]

                // Use direct property assignment instead of creating a new map
                state.moduleValues[fullKey] = value

                // Fire property change event
                state.propertyChangeSupport.firePropertyChange(fullKey, oldValue, value)
                Code4MeConfigurable.atomicSettingsChanged.set(true)

                LOG.debug("Set preference: $fullKey = $value")
            } catch (e: Exception) {
                LOG.error("Failed to set preference value: $moduleId.$key", e)
            }
        }

        /**
         * Retrieves all preference definitions for a specific module.
         *
         * @param moduleId The ID of the module
         * @return List of [Preference] definitions for the specified module
         */
        fun getModulePreferences(moduleId: String): List<Preference> {
            require(moduleId.isNotBlank()) { "Module ID cannot be blank" }

            return try {
                val moduleKeyPrefix = "$moduleId."
                getPrefState().modulePreferences
                    .filter { it.key.startsWith(moduleKeyPrefix) }
                    .values.toList()
            } catch (e: Exception) {
                LOG.error("Failed to get module preferences for: $moduleId", e)
                emptyList()
            }
        }
    }
}

/**
 * Data class representing the complete preference state for the application.
 *
 * This class stores all persistent preference data including:
 * - Application-wide settings
 * - Module enablement state
 * - Module preference definitions and current values
 *
 * The class extends [BaseState] to integrate with IntelliJ Platform's
 * persistence mechanism, ensuring all changes are automatically saved.
 *
 * Note: Module availability information is now retrieved dynamically
 * from the ModuleManager instead of being stored in persistent state
 * to avoid serialization issues with complex module objects.
 *
 * @since 1.0.0
 */
class PrefSettings : BaseState() {
    // ================= APPLICATION-WIDE SETTINGS =================
    var lastUpdatedTimeStamp by property(0L)

    var isBeingUpdated by property(false)

    // ================= APPLICATION SETTINGS =================

    var storeContext by property(false)

    var storeBehavioralTelemetry by property(false)

    var storeContextualTelemetry by property(false)

    // ================= AGENT SETTINGS =================

    var storeAgentTelemetry by property(true)

    /**
     * Whether agent *content* (prompts, responses, tool arguments, editor selections) may be
     * stored alongside the structural telemetry. Defaults to on, matching the server-side
     * `store_agent_content` default: the backend is the enforcement point and nulls content
     * columns when consent is absent, so this flag is the user's *expression* of preference,
     * not the gate itself. The client honours it too, so opting out means the content is never
     * even transmitted.
     */
    var storeAgentContent by property(true)

    /** Name of the server-side agent profile to request when minting a new `AgentTask`. */
    var selectedAgentProfile by string("default")

    /** Cached absolute path of the detected third-party agent binary (Goose). */
    var agentPath by string("")

    /** Cached `<agent> --version` output, used to tag telemetry with `framework_version`. */
    var agentVersion by string("")

    /** Task id of the currently open agent session, or blank when none is provisioned. */
    var pendingTaskId by string("")

    /** Loopback port [me.code4me.services.agent.LocalProxyServer] binds for third-party agents. */
    var localProxyPort by property(DEFAULT_LOCAL_PROXY_PORT)

    /**
     * Model identifier handed to third-party agent runtimes at launch. The backend overrides the
     * model per assigned agent profile on every `/api/agent/inference` call, so this only needs
     * to be a name the runtime accepts without erroring at startup.
     */
    var agentLaunchModel by string(DEFAULT_AGENT_LAUNCH_MODEL)

    // ================= SERVER SELECTION PERSISTENCE =================
    /**
     * Last used server selection. If host is blank or port <= 0, no override will be applied.
     */
    var lastServerHost by string("")
    var lastServerPort by property(0)
    var lastServerContextPath by string("")

    // ================= MODULE MANAGEMENT =================

    /**
     * Set of module IDs that are currently enabled.
     *
     * Only modules with IDs in this set will be active and participate in
     * code completion and other plugin functionality.
     */
    @Tag("enabledModules")
    var enabledModules: HashSet<String> = hashSetOf()

    // ================= PREFERENCE STORAGE =================

    /**
     * Map containing all module preference definitions.
     *
     * Keys: "moduleId.preferenceKey" format
     * Values: [Preference] objects containing metadata (type, default value, description, etc.)
     *
     * This map defines the structure and validation rules for all preferences.
     */
    @Tag("modulePreferences")
    @MapAnnotation(surroundWithTag = true, surroundKeyWithTag = true, surroundValueWithTag = true)
    var modulePreferences: MutableMap<String, Preference> = mutableMapOf()

    /**
     * Map containing the current values of all module preferences.
     *
     * Keys: "moduleId.preferenceKey" format
     * Values: String representations of the current preference values
     *
     * All preference values are stored as strings and converted to appropriate
     * types when retrieved by modules.
     */
    @Tag("moduleValues")
    @MapAnnotation(surroundWithTag = true, surroundKeyWithTag = true, surroundValueWithTag = true)
    var moduleValues: MutableMap<String, String> = mutableMapOf()

    // ================= PROPERTY CHANGE SUPPORT =================
    val propertyChangeSupport = PropertyChangeSupport(this)

    // Add methods to register/unregister listeners
    fun addPropertyChangeListener(listener: PropertyChangeListener) {
        propertyChangeSupport.addPropertyChangeListener(listener)
    }

    fun removePropertyChangeListener(listener: PropertyChangeListener) {
        propertyChangeSupport.removePropertyChangeListener(listener)
    }
}
