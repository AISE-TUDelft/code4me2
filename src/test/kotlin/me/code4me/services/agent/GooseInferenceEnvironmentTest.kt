package me.code4me.services.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class GooseInferenceEnvironmentTest {
    @Test
    fun `developer goose entry uses the local relay and a placeholder credential`() {
        val env = GooseRuntime.buildEnvBundle("http://127.0.0.1:8765", "study-model")

        assertEquals("openai", env["GOOSE_PROVIDER"])
        assertEquals("study-model", env["GOOSE_MODEL"])
        assertEquals("http://127.0.0.1:8765/v1", env["OPENAI_BASE_URL"])
        assertEquals(GooseRuntime.PROXY_API_KEY_PLACEHOLDER, env["OPENAI_API_KEY"])
    }

    /** Issue 06: a plugin-launched Goose must never touch the OS keyring (macOS password prompts). */
    @Test
    fun `a plugin-launched goose never uses the OS keyring and gets every provider setting from its environment`() {
        val env = GooseRuntime.buildEnvBundle("http://127.0.0.1:8765/", "study-model")

        assertEquals("1", env["GOOSE_DISABLE_KEYRING"])
        assertEquals("GOOSE_DISABLE_KEYRING", GooseRuntime.KEYRING_OPT_OUT_ENV)
        // Provider, model, host and key all come from the environment the plugin controls, so
        // Goose has no secret to look up in a store.
        assertEquals("openai", env["GOOSE_PROVIDER"])
        assertEquals("http://127.0.0.1:8765", env["OPENAI_HOST"])
        assertEquals(GooseRuntime.PROXY_API_KEY_PLACEHOLDER, env["GOOSE_PROVIDER__API_KEY"])
        // Nothing but the placeholder is a key: no real credential enters the persistent ACP entry.
        val keyLike = env.filterKeys { it.endsWith("_KEY") || it.contains("TOKEN") || it.contains("SECRET") }
        assertEquals(setOf(GooseRuntime.PROXY_API_KEY_PLACEHOLDER), keyLike.values.toSet())
    }
}
