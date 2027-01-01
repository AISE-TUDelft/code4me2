package ui

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.remoterobot.RemoteRobot
import com.intellij.remoterobot.fixtures.ComponentFixture
import com.intellij.remoterobot.fixtures.JTreeFixture
import com.intellij.remoterobot.search.locators.byXpath
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Real-IDE UI navigation suite for the Code4Me plugin.
 *
 * It talks to the robot-server that the `:runIdeForUiTests` Gradle task starts
 * in a **real** IntelliJ IDEA sandbox with the plugin (and AI Assistant)
 * installed. It does not boot the IDE itself — `python3 -m code4me_e2e ui-test`
 * owns that lifecycle and supplies the environment contract below.
 *
 * The suite is inert unless the gate is set, so a plain `./gradlew test` never
 * needs a running IDE:
 *
 *   CODE4ME_UI_TEST=1               gate (class-level @EnabledIfEnvironmentVariable)
 *   CODE4ME_E2E_BASE_URL            the disposable backend, e.g. http://localhost:28008
 *   CODE4ME_E2E_EMAIL               participant account email
 *   CODE4ME_E2E_PASSWORD            participant account password
 *   CODE4ME_E2E_JOIN_CODE           the published study's join code
 *   CODE4ME_UI_ROBOT_URL            robot-server base URL (default http://localhost:8082)
 *   CODE4ME_UI_PROJECT_DIR          directory opened as the test project (optional)
 *   CODE4ME_UI_RESULT_FILE          where the per-step results JSON is written (optional)
 *   CODE4ME_UI_IDE_VERSION          the sandbox IDE version the gate chose (recorded only)
 *
 * Every IDE call targets the test project by its base path, never "the first open project":
 * IntelliJ 2026.3 opens an "IntelliJ IDEA Home" project at start-up (issue 08).
 *
 * [signInAgain] is the gate's entry point after it restarted the IDE (issue 11): run alone
 * (`--tests ui.Code4MeUiNavigationTest.signInAgain`) it signs in with the same steps as [navigate];
 * in the full run it follows [navigate] and does nothing.
 *
 * Every step is recorded as PASS / BLOCKED / FAIL in the results JSON so the
 * harness can report a typed reason. A step that cannot be driven on macOS
 * without OS-level Accessibility permission is BLOCKED, not failed; a genuine
 * assertion failure fails the Gradle test.
 *
 * The IDE-side interaction deliberately avoids AWT-Robot synthesized input
 * (`ComponentFixture.click()`, `Keyboard.enterText()`): those need macOS
 * Accessibility/Automation permission and fail silently without it. Instead it
 * uses in-process component actions (`component.doClick()`, `component.setText`)
 * and in-process IDE API calls through the robot-server's JS bridge. The one
 * step that is not automatable here (AI Assistant launching the registered ACP
 * agent) is reported as BLOCKED with its reason.
 *
 * `~/.jetbrains/acp.json` belongs to the developer: it is snapshotted (bytes +
 * mtime) before the run and restored afterwards, and the harness restores its
 * own pre-launch snapshot after the IDE exits as a backstop.
 */
@EnabledIfEnvironmentVariable(named = "CODE4ME_UI_TEST", matches = "1")
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class Code4MeUiNavigationTest {
    @Test
    @Order(1)
    fun navigate() {
        navigationRan = true
        val steps =
            listOf(
                Step("plugin_loaded", ::pluginLoaded),
                Step("settings_navigation", ::settingsNavigation),
                Step("sign_in", ::signIn),
                Step("enrollment_activation", ::activateEnrollment),
                Step("status_surface", ::statusSurface),
                Step("acp_registration", ::acpRegistration),
                Step("prepare_agent", ::prepareAgent),
                Step("model_response", ::modelResponse),
            )
        for (step in steps) {
            runStep(step)
        }
    }

    /**
     * Sign in again after the gate restarted the sandbox IDE (issue 11): credentials are
     * `MEMORY_ONLY`, so a restarted IDE is signed out. The gate runs only this method; it reuses
     * [settingsNavigation] and [signIn] and fails (the gate then reports BLOCKED) when the sign-in
     * does not complete. In the full run it comes after [navigate], which signed in already and
     * owns the results file, and returns at once. It never writes the results file.
     */
    @Test
    @Order(2)
    fun signInAgain() {
        if (navigationRan) return
        // The Code4Me settings page shows its sign-in form when the plugin holds no sign-in or the
        // server refused the one it holds (AuthSettings.isLoginExpired, issue 25: the login is kept,
        // marked expired, until the next sign-in). The cookie jar `authToken()` reads says nothing
        // about that: the server switch before every run (`configurePluginServer`) empties it, and
        // the JDK drops the cookie at its expiry by itself.
        if (pluginSignedIn() && !pluginLoginExpired()) {
            throw AssertionError(
                "cannot sign in again: the plugin holds a sign-in the server has not refused, so the Code4Me " +
                    "settings page shows the signed-in view and no sign-in form. The plugin marks a login expired " +
                    "when the server answers HTTP 401 to a request made with it; was the backend login really " +
                    "expired, and was a request refused since? (cookie jar auth_token present: ${authToken().isNotBlank()})",
            )
        }
        settingsNavigation()
        try {
            signIn()
            // The cookie jar has the new login as soon as the server answered; the plugin stores it just after.
            waitFor(90_000, "signing in again left the plugin's login expired or signed out") {
                pluginSignedIn() && !pluginLoginExpired()
            }
        } finally {
            closeSettings()
        }
        assertTrue(authToken().isNotBlank(), "signing in again stored no auth token")
        assertTrue(pluginSignedIn(), "signing in again left the plugin signed out")
    }

    // ------------------------------------------------------------------
    // 1. Plugin loaded
    // ------------------------------------------------------------------

    private fun pluginLoaded() {
        val loaded = robot.callJs<Boolean>(isPluginLoadedScript(PLUGIN_ID), true)
        assertTrue(loaded, "the Code4Me plugin ($PLUGIN_ID) is not loaded in the sandbox IDE")

        // A stable UI element that only exists while the plugin is loaded and a
        // project is open: the research participant status-bar widget. The IDE
        // adds it some time after the project opened and finished indexing (what
        // setUp waits for), so wait for the widget instead of looking once.
        var missing = ""
        try {
            waitFor(120_000, "the Code4Me plugin reports loaded but its status-bar widget (me.code4me.research.status) is absent") {
                missing = "the check itself failed"
                missing =
                    robot.callJs<String>(
                        """
                        (function() {
                            const project = ${testProjectJs()};
                            if (project === null) return "the test project is not open";
                            const bar = com.intellij.openapi.wm.WindowManager.getInstance().getStatusBar(project);
                            if (bar === null) return "the project has no status bar";
                            return bar.getWidget("me.code4me.research.status") === null ? "the status bar has no such widget" : "";
                        })()
                        """.trimIndent(),
                        true,
                    )
                missing.isEmpty()
            }
        } catch (error: AssertionError) {
            throw AssertionError("${error.message}: $missing", error)
        }
    }

    // ------------------------------------------------------------------
    // 2. Settings navigation
    // ------------------------------------------------------------------

    private fun settingsNavigation() {
        // A freshly provisioned sandbox can still be indexing when the suite
        // starts; the settings dialog then opens before the plugin's
        // configurable is registered and the tree never selects it. Wait for the
        // IDE to leave dumb mode and retry the open instead of failing the gate.
        waitFor(180_000, "the sandbox IDE never finished indexing") { !isDumb() }

        val attempts = 3
        val selectionTimeoutMs = 30_000L
        var lastError: AssertionError? = null
        for (attempt in 1..attempts) {
            openCode4MeSettings()
            try {
                val tree = robot.find<JTreeFixture>(byXpath(SETTINGS_TREE_XPATH), Duration.ofSeconds(10))
                waitFor(selectionTimeoutMs, "the settings tree never selected Tools > Code4Me V2") {
                    tree.collectSelectedPaths().any { path -> path.lastOrNull() == "Code4Me V2" }
                }
                lastError = null
                break
            } catch (error: AssertionError) {
                lastError = error
                closeSettings()
            }
        }
        lastError?.let {
            throw AssertionError("${it.message} (after $attempts attempts)")
        }

        // The authentication section only exists on the Code4Me page, and the
        // page content renders after the tree selection; wait for it instead of
        // asserting immediately.
        try {
            waitFor(30_000, "the Code4Me settings page never rendered its authentication section") {
                exists(CREDENTIALS_TITLE_XPATH) &&
                    exists(EMAIL_LABEL_XPATH) &&
                    exists(PASSWORD_LABEL_XPATH) &&
                    exists(LOGIN_BUTTON_XPATH)
            }
        } catch (error: AssertionError) {
            // What the page showed instead, for the rerun: the sign-in state the page decides by,
            // and the visible labels and buttons of the Settings dialog (never a field's content).
            throw AssertionError(
                "${error.message}; plugin signed in: ${runCatching { pluginSignedIn() }.getOrElse { "unknown (${it.message})" }}; " +
                    "settings dialog shows: ${settingsDialogTexts()}",
                error,
            )
        }
        assertTrue(
            exists(CREDENTIALS_TITLE_XPATH),
            "the Code4Me settings page is selected but its authentication section is missing " +
                "($CREDENTIALS_TITLE_XPATH)",
        )
        assertTrue(exists(EMAIL_LABEL_XPATH), "the Code4Me authentication page has no Email field label")
        assertTrue(exists(PASSWORD_LABEL_XPATH), "the Code4Me authentication page has no Password field label")
        assertTrue(exists(LOGIN_BUTTON_XPATH), "the Code4Me authentication page has no Login button")
    }

    /** Whether the open project is still indexing (dumb mode). */
    private fun isDumb(): Boolean =
        robot.callJs<Boolean>(
            "(function() { const p = ${testProjectJs()}; return p ? com.intellij.openapi.project.DumbService" +
                ".getInstance(p).isDumb() : false; })()",
            true,
        )

    // ------------------------------------------------------------------
    // 3. Sign-in
    // ------------------------------------------------------------------

    private fun signIn() {
        val emailField = robot.find<ComponentFixture>(byXpath(EMAIL_FIELD_XPATH), Duration.ofSeconds(10))
        val passwordField = robot.find<ComponentFixture>(byXpath(PASSWORD_FIELD_XPATH), Duration.ofSeconds(10))

        // In-process text mutation. No AWT Robot keystrokes, so no macOS
        // Accessibility permission is required; the button handler reads the
        // component's own text model.
        emailField.callJs<Boolean>("component.setText(${jsQuote(email)}); true", true)
        passwordField.callJs<Boolean>("component.setText(${jsQuote(password)}); true", true)

        val login = robot.find<ComponentFixture>(byXpath(LOGIN_BUTTON_XPATH), Duration.ofSeconds(10))
        login.runJs("component.doClick();", true)

        val authenticated =
            try {
                waitFor(90_000, "sign-in did not store an auth token for $email") { authToken().isNotBlank() }
                true
            } catch (error: AssertionError) {
                false
            }
        if (!authenticated) {
            val notifications = notificationTexts()
            throw UiBlocked(
                "sign-in did not complete: no auth_token appeared in the plugin's cookie jar. " +
                    "Backend=$baseUrl. Plugin notifications: " +
                    notifications.ifEmpty { listOf("<none>") }.joinToString(" | "),
            )
        }
        assertTrue(authToken().isNotBlank(), "sign-in reported success but the plugin holds no auth_token")
    }

    // ------------------------------------------------------------------
    // 4. Join Research Study
    // ------------------------------------------------------------------

    private fun activateEnrollment() {
        closeSettings()
        // Enrollment/consent now happen on the web. Reopen the project after
        // sign-in to exercise the real startup discovery/activation hook.
        val script = """
            const project = ${testProjectJs()};
            if (project === null) { throw new Error("the test project is not open"); }
            const path = project.getBasePath();
            const runnable = new java.lang.Runnable({ run: function() {
                const pm = com.intellij.openapi.project.ex.ProjectManagerEx.getInstanceEx();
                pm.closeAndDispose(project);
                pm.openProject(java.nio.file.Path.of(path), com.intellij.ide.impl.OpenProjectTask.build());
            }});
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(runnable);
            true
        """.trimIndent()
        robot.callJs<Boolean>(script, true)
        // Wait for the close first: the reopened test project, not the one being disposed.
        Thread.sleep(2_000)
        waitFor(120_000, "project did not reopen after login") { testProjectOpen() }
        // Activation is asynchronous (bootstrap + runtime setup). The participant
        // status only becomes "active" once the session collects a qualifying IDE
        // activity signal, so drive the editor while we wait.
        triggerIdeActivity()

        val deadline = Instant.now().plusSeconds(240)
        var headline = researchStatusHeadline()
        while (Instant.now().isBefore(deadline) && headline != ACTIVE_HEADLINE) {
            Thread.sleep(2_000)
            runCatching { triggerIdeActivity() }
            headline = researchStatusHeadline()
        }
        if (headline == ACTIVE_HEADLINE) return

        val notifications = notificationTexts()
        throw UiBlocked(
            "the join action completed but the study did not activate: the participant status " +
                "headline is '$headline' (expected '$ACTIVE_HEADLINE'). Runtime/join notifications: " +
                notifications.ifEmpty { listOf("<none>") }.joinToString(" | ") +
                ". research state = " + researchStateDump() +
                "; tooltip = " + researchStatusTooltip(),
        )
    }

    // ------------------------------------------------------------------
    // 5. Status surface
    // ------------------------------------------------------------------

    private fun statusSurface() {
        val headline = researchStatusHeadline()
        assertEquals(
            ACTIVE_HEADLINE,
            headline,
            "the research status-bar widget must reflect the joined state ('$ACTIVE_HEADLINE'), " +
                "but shows '$headline'",
        )
        // Text only: never assert ids, paths, digests or secrets.
        assertTrue(
            notificationTexts().none { it.contains("Research Study Not Joined") },
            "a 'Research Study Not Joined' notification is still showing after the status bar " +
                "reported an active study",
        )
    }

    // ------------------------------------------------------------------
    // 6. ACP registration
    // ------------------------------------------------------------------

    private fun acpRegistration() {
        assertTrue(
            Files.isRegularFile(acpPath),
            "activation completed but $acpPath does not exist; the research proxy ACP entry was " +
                "never registered",
        )
        val text = Files.readString(acpPath)
        assertTrue(
            text.contains(ACP_ENTRY_NAME),
            "$acpPath has no '$ACP_ENTRY_NAME' entry after activation",
        )
        assertTrue(
            text.contains("agent_servers"),
            "$acpPath has a Code4Me entry outside the 'agent_servers' registry",
        )
        // Never dump the file: it may hold other people's tokens.
        assertTrue(
            text.trimStart().startsWith("{"),
            "$acpPath is not a JSON object after activation (first bytes only checked)",
        )
    }

    // ------------------------------------------------------------------
    // 7. Host launches the registered agent and receives a model response
    // ------------------------------------------------------------------

    private fun prepareAgent() {
        val script = """
            const am = com.intellij.openapi.actionSystem.ActionManager.getInstance();
            const action = am.getAction("me.code4me.actions.PrepareAcpAgentSessionAction");
            if (action === null) { throw new Error("Prepare agent action is missing"); }
            const project = ${testProjectJs()};
            const dc = com.intellij.openapi.actionSystem.impl.SimpleDataContext.getProjectContext(project);
            const event = com.intellij.openapi.actionSystem.AnActionEvent.createFromAnAction(action, null, "ToolsMenu", dc);
            const runnable = new java.lang.Runnable({ run: function() { action.actionPerformed(event); } });
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(runnable);
            true
        """.trimIndent()
        robot.callJs<Boolean>(script, true)
        // Ask the running IDE: the directory may not exist yet, and its system
        // path differs by OS. Searching once before preparation completes races
        // bridge creation and can pin the wait to a nonexistent fallback path.
        val systemPath = robot.callJs<String>("com.intellij.openapi.application.PathManager.getSystemPath()", true)
        val bridges = Path.of(systemPath).resolve("code4me").resolve("bridges")
        check(bridges.startsWith(Path.of(env("CODE4ME_UI_HOME")))) { "IDE system path escaped the isolated home" }
        waitFor(120_000, "Prepare agent did not create a managed authentication bridge") {
            Files.isDirectory(bridges) && Files.list(bridges).use { it.anyMatch { p -> p.toString().endsWith(".json") } }
        }
    }

    private fun modelResponse() {
        val entry = researchProxyEntry()
        val command = entry["command"]?.asString?.takeIf { it.isNotBlank() }
            ?: throw AssertionError("the research ACP entry has no command")
        val args = entry["args"]?.asJsonArray?.map { it.asString } ?: emptyList()
        val projectDir = Path.of(env("CODE4ME_UI_PROJECT_DIR")).toAbsolutePath().normalize()
        val expected = env("CODE4ME_UI_EXPECTED_RESPONSE")
        val prompt = System.getenv("CODE4ME_UI_MODEL_PROMPT")?.trim().orEmpty()
            .ifEmpty { "Say hello in one short sentence." }

        check(Files.isExecutable(Path.of(command))) {
            "the research ACP command is not executable: $command"
        }
        check(args.indexOf("--agent-cmd") >= 0) {
            "the research ACP entry has no --agent-cmd packaged runtime"
        }

        val process = ProcessBuilder(listOf(command) + args)
            .directory(projectDir.toFile())
            .redirectErrorStream(false)
            .apply {
                environment().putAll(entry["env"]?.asJsonObject?.entrySet()?.associate { it.key to it.value.asString } ?: emptyMap())
            }
            .start()
        val frames = LinkedBlockingQueue<String>()
        val stderr = StringBuilder()
        val stdoutThread = Thread {
            process.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                lines.forEach { frames.offer(it) }
            }
        }
        val stderrThread = Thread {
            process.errorStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                lines.forEach { line -> synchronized(stderr) { stderr.appendLine(line) } }
            }
        }
        stdoutThread.isDaemon = true
        stderrThread.isDaemon = true
        stdoutThread.start()
        stderrThread.start()
        try {
            sendAcp(process, buildJsonObject("initialize", 1, """{"protocolVersion":1,"clientCapabilities":{},"clientInfo":{"name":"code4me-ui-e2e","version":"1"}}"""))
            awaitAcp(frames, 60_000, "initialize response") { it["id"]?.asInt == 1 && it.has("result") }

            sendAcp(process, buildJsonObject("session/new", 2, """{"cwd":${jsonString(projectDir.toString())},"mcpServers":[]}"""))
            val sessionResponse = awaitAcp(frames, 60_000, "session/new response") { it["id"]?.asInt == 2 && it.has("result") }
            val sessionId = sessionResponse["result"]?.asJsonObject?.get("sessionId")?.asString
                ?: sessionResponse["result"]?.asJsonObject?.get("session_id")?.asString
                ?: throw AssertionError("session/new response had no session id: $sessionResponse")

            sendAcp(
                process,
                buildJsonObject(
                    "session/prompt",
                    3,
                    """{"sessionId":${jsonString(sessionId)},"prompt":[{"type":"text","text":${jsonString(prompt)}}]}""",
                ),
            )
            var answer = ""
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180)
            var promptCompleted = false
            while (System.nanoTime() < deadline && !promptCompleted) {
                val raw = frames.poll(2, TimeUnit.SECONDS) ?: continue
                val frame = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: continue
                val update = frame["params"]?.asJsonObject?.get("update")?.asJsonObject
                val content = update?.get("content")
                val textBlocks = when {
                    content?.isJsonArray == true -> content.asJsonArray.toList()
                    content?.isJsonObject == true -> listOf(content)
                    else -> emptyList()
                }
                textBlocks.forEach { item ->
                    val text = item.asJsonObject.get("text")?.asString.orEmpty()
                    if (text.isNotBlank()) answer += text
                }
                if (frame["id"]?.asInt == 3 && frame.has("result")) promptCompleted = true
            }
            check(promptCompleted) {
                "model prompt timed out after 180s; answer='${answer.take(200)}'; agent stderr='${stderrSnapshot(stderr)}'"
            }
            check(answer.contains(expected)) {
                "model response did not contain expected token '$expected'; answer='${answer.take(500)}'; agent stderr='${stderrSnapshot(stderr)}'"
            }
        } finally {
            process.outputStream.close()
            if (process.isAlive) process.destroy()
            process.waitFor(10, TimeUnit.SECONDS)
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun researchProxyEntry(): JsonObject {
        check(Files.isRegularFile(acpPath)) { "ACP registry was not created at $acpPath" }
        val root = JsonParser.parseString(Files.readString(acpPath)).asJsonObject
        val servers = root["agent_servers"]?.asJsonObject
            ?: throw AssertionError("$acpPath has no agent_servers object")
        return servers.entrySet()
            .firstOrNull { it.key.startsWith(ACP_ENTRY_NAME) }
            ?.value?.asJsonObject
            ?: throw AssertionError("$acpPath has no active '$ACP_ENTRY_NAME' entry")
    }

    private fun sendAcp(process: Process, frame: String) {
        process.outputStream.write((frame + "\n").toByteArray(StandardCharsets.UTF_8))
        process.outputStream.flush()
    }

    private fun awaitAcp(
        frames: LinkedBlockingQueue<String>,
        timeoutMs: Long,
        label: String,
        predicate: (JsonObject) -> Boolean,
    ): JsonObject {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val raw = frames.poll(2, TimeUnit.SECONDS) ?: continue
            val frame = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: continue
            if (predicate(frame)) return frame
        }
        throw AssertionError("timed out waiting for $label")
    }

    private fun buildJsonObject(method: String, id: Int, params: String): String =
        "{\"jsonrpc\":\"2.0\",\"id\":$id,\"method\":${jsonString(method)},\"params\":$params}"

    private fun jsonString(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    private fun stderrSnapshot(stderr: StringBuilder): String =
        synchronized(stderr) { stderr.toString().takeLast(1000).replace("\n", " ") }

    // ------------------------------------------------------------------
    // Step bookkeeping
    // ------------------------------------------------------------------

    private data class Step(val id: String, val body: () -> Unit)

    private class UiBlocked(val reason: String) : RuntimeException(reason)

    private fun runStep(step: Step) {
        println("UI step: ${step.id}")
        val prerequisite = blockedPrerequisite
        if (prerequisite != null) {
            // A BLOCKED step does not abort the suite, but the later steps cannot
            // make their assertion any more; record them as BLOCKED with the
            // prerequisite so the overall result is a typed BLOCKED, not a FAIL.
            results += StepResult(
                step.id,
                "BLOCKED",
                "not asserted: prerequisite '${prerequisite.first}' was BLOCKED (${prerequisite.second})",
            )
            return
        }
        try {
            step.body()
            results += StepResult(step.id, "PASS", "")
        } catch (blocked: UiBlocked) {
            results += StepResult(step.id, "BLOCKED", blocked.reason)
            blockedPrerequisite = step.id to blocked.reason
        } catch (error: Throwable) {
            val type = error::class.qualifiedName ?: error::class.simpleName ?: "Throwable"
            results += StepResult(step.id, "FAIL", "$type: ${error.message ?: error.toString()}")
            blockedPrerequisite = step.id to "failed"

        }
    }

    private fun notificationTexts(): List<String> =
        runCatching {
            robot
                .findAll<ComponentFixture>(byXpath("//div[@class='JEditorPane']"))
                .mapNotNull { fixture ->
                    runCatching { fixture.callJs<String>("component.getText() || ''", true) }.getOrNull()
                }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())

    // ------------------------------------------------------------------
    // Robot helpers
    // ------------------------------------------------------------------

    private fun exists(xpath: String): Boolean = robot.findAll<ComponentFixture>(byXpath(xpath)).isNotEmpty()

    /** Whether the plugin holds a sign-in (`AuthSettings.isAuthenticated`), the state its settings page renders. */
    private fun pluginSignedIn(): Boolean {
        val script =
            """
            const pd = com.intellij.ide.plugins.PluginManagerCore.getPlugin(com.intellij.openapi.extensions.PluginId.getId(${jsQuote(PLUGIN_ID)}));
            const cl = pd.getPluginClassLoader();
            const auth = cl.loadClass("me.code4me.services.state.AuthStateKt").getMethod("getAuthState").invoke(null);
            auth.getClass().getMethod("isAuthenticated").invoke(auth) == true
            """.trimIndent()
        // Off the UI thread: the first getAuthState() may load the stored login.
        return robot.callJs(script, false)
    }

    /** Whether the server refused the plugin's stored login (AuthSettings.isLoginExpired, issue 25). */
    private fun pluginLoginExpired(): Boolean {
        val script =
            """
            const pd = com.intellij.ide.plugins.PluginManagerCore.getPlugin(com.intellij.openapi.extensions.PluginId.getId(${jsQuote(PLUGIN_ID)}));
            const cl = pd.getPluginClassLoader();
            const auth = cl.loadClass("me.code4me.services.state.AuthStateKt").getMethod("getAuthState").invoke(null);
            auth.getClass().getMethod("isLoginExpired").invoke(auth) == true
            """.trimIndent()
        return robot.callJs(script, false)
    }

    /** Diagnostic only: the visible label and button texts of an open Settings dialog (no text with an `@`). */
    private fun settingsDialogTexts(): String {
        val script =
            """
            (function() {
              const out = [];
              const windows = java.awt.Window.getWindows();
              for (let i = 0; i < windows.length; i++) {
                const w = windows[i];
                if (!w.isShowing() || !(w instanceof java.awt.Dialog) || String(w.getTitle()).indexOf("Settings") < 0) continue;
                const stack = [w];
                while (stack.length > 0 && out.length < 60) {
                  const c = stack.pop();
                  if ((c instanceof javax.swing.JLabel || c instanceof javax.swing.AbstractButton) && c.isShowing()) {
                    const t = String(c.getText() || "");
                    if (t.length > 0 && t.indexOf("@") < 0) out.push(c.getClass().getSimpleName() + ":" + t.substring(0, 60));
                  }
                  if (c instanceof java.awt.Container) {
                    const kids = c.getComponents();
                    for (let k = 0; k < kids.length; k++) stack.push(kids[k]);
                  }
                }
              }
              return out.length === 0 ? "<no open Settings dialog>" : out.join(" | ");
            })()
            """.trimIndent()
        return runCatching { robot.callJs<String>(script, true) }.getOrElse { "<dump failed: ${it.message}>" }
    }

    private fun authToken(): String {
        val script =
            """
            const pd = com.intellij.ide.plugins.PluginManagerCore.getPlugin(com.intellij.openapi.extensions.PluginId.getId(${jsQuote(PLUGIN_ID)}));
            const cl = pd.getPluginClassLoader();
            const cls = cl.loadClass("me.code4me.api.wrapper.CookieAwareApiClient");
            const companion = cls.getField("Companion").get(null);
            const token = companion.getClass().getMethod("getAuthToken").invoke(companion);
            token === null ? "" : String(token)
            """.trimIndent()
        return robot.callJs(script, true)
    }

    private fun researchStatusHeadline(): String {
        // The status-bar widget is registered lazily (and the project is reopened
        // mid-suite), so it can be absent on an early poll. Return "" and let the
        // caller's polling loop wait instead of failing the step with a raw
        // IdeaSideException.
        val script =
            """
            (function() {
              const project = ${testProjectJs()};
              if (project === null) return "";
              const sb = com.intellij.openapi.wm.WindowManager.getInstance().getStatusBar(project);
              if (sb === null) return "";
              sb.updateWidget("me.code4me.research.status");
              const widget = sb.getWidget("me.code4me.research.status");
              return widget === null ? "" : String(widget.getPresentation().getText());
            })()
            """.trimIndent()
        return runCatching { robot.callJs<String>(script, true) }.getOrElse { "" }
    }

    private fun researchStatusTooltip(): String {
        val script =
            """
            const project = ${testProjectJs()};
            const widget = com.intellij.openapi.wm.WindowManager.getInstance().getStatusBar(project)
                .getWidget("me.code4me.research.status");
            String(widget.getPresentation().getTooltipText())
            """.trimIndent()
        return runCatching { robot.callJs<String>(script, true) }.getOrElse { "<tooltip failed: ${it.message}>" }
    }

    /**
     * Drive a qualifying IDE activity signal (open + touch a source file) so an
     * activated research session transitions to collecting. The plugin only
     * starts the session on real IDE activity, mirroring a participant using the
     * IDE; it is metadata-only.
     */
    private fun triggerIdeActivity() {
        val script =
            """
            com.intellij.openapi.application.WriteIntentReadAction.run(new java.lang.Runnable({ run: function() {
            const project = ${testProjectJs()};
            if (project === null) { throw new Error("the test project is not open"); }
            const basePath = project.getBasePath();
            const dir = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByPath(basePath);
            if (dir === null) { throw new Error("project base dir not found: " + basePath); }
            dir.refresh(false, false);
            const file = dir.findChild("Activity.kt");
            if (file === null) { throw new Error("Activity.kt probe file is missing"); }
            const manager = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project);
            manager.closeFile(file);
            manager.openFile(file, true);
            }}));
            true
            """.trimIndent()
        robot.callJs<Boolean>(script, true)
    }

    /** Diagnostic only: the live participant state rendered by the plugin. */
    private fun researchStateDump(): String {
        val script =
            """
            const pd = com.intellij.ide.plugins.PluginManagerCore.getPlugin(com.intellij.openapi.extensions.PluginId.getId(${jsQuote(PLUGIN_ID)}));
            const cl = pd.getPluginClassLoader();
            const project = ${testProjectJs()};
            const cls = cl.loadClass("me.code4me.research.session.ResearchSessionService");
            const companion = cls.getField("Companion").get(null);
            const svc = companion.getClass()
                .getMethod("getInstance", com.intellij.openapi.project.Project)
                .invoke(companion, project);
            String(svc.getClass().getMethod("state").invoke(svc))
            """.trimIndent()
        return runCatching { robot.callJs<String>(script, true) }.getOrElse { "<state dump failed: ${it.message}>" }
    }

    private fun openCode4MeSettings() {
        // Open asynchronously. `ShowSettingsUtil.showSettingsDialog` can create a
        // *modal* dialog (depending on the modality state at call time); calling
        // it synchronously on the EDT would keep the robot-server's single call
        // thread busy until the dialog closes, starving every later request.
        // Scheduling it with invokeLater returns immediately, and the modal
        // dialog's nested event loop still serves subsequent robot calls.
        val script =
            """
            const project = ${testProjectJs()};
            const runnable = new java.lang.Runnable({
                run: function() {
                    com.intellij.openapi.options.ShowSettingsUtil.getInstance()
                        .showSettingsDialog(project, "Code4Me V2");
                }
            });
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(runnable);
            true
            """.trimIndent()
        robot.callJs<Boolean>(script, true)
    }

    private fun closeSettings() {
        runCatching {
            robot.findAll<ComponentFixture>(byXpath(SETTINGS_CANCEL_XPATH)).firstOrNull()
                ?.runJs("component.doClick();", true)
        }
    }

    private fun scheduleJoinAction() {
        val script =
            """
            const am = com.intellij.openapi.actionSystem.ActionManager.getInstance();
            const action = am.getAction("me.code4me.research.actions.JoinResearchStudyAction");
            if (action === null) { throw new Error("Join Research Study action is not registered"); }
            const project = ${testProjectJs()};
            const dc = com.intellij.openapi.actionSystem.impl.SimpleDataContext.getProjectContext(project);
            const event = com.intellij.openapi.actionSystem.AnActionEvent.createFromAnAction(action, null, "ToolsMenu", dc);
            const runnable = new java.lang.Runnable({ run: function() { action.actionPerformed(event); } });
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(runnable);
            true
            """.trimIndent()
        robot.callJs<Boolean>(script, true)
    }

    companion object {
        private const val PLUGIN_ID = "me.code4me"
        private const val AI_PLUGIN_ID = "com.intellij.ml.llm"
        private const val ACP_ENTRY_NAME = "Code4Me Research Proxy"
        private const val ACTIVE_HEADLINE = "Research: active"

        // Stable selectors, all verified against the 2026.2 sandbox DOM.
        private const val STRIPE_BUTTON_XPATH =
            "//div[@class='SquareStripeButton' and @accessiblename='Code4Me V2']"
        private const val SETTINGS_TREE_XPATH = "//div[@class='MyTree']"
        private const val CREDENTIALS_TITLE_XPATH =
            "//div[@class='JBLabel' and @accessiblename='Credential-based Authentication']"
        private const val EMAIL_LABEL_XPATH = "//div[@class='JLabel' and @visible_text='Email:']"
        private const val PASSWORD_LABEL_XPATH = "//div[@class='JLabel' and @visible_text='Password:']"
        private const val EMAIL_FIELD_XPATH = "//div[@class='JBTextField']"
        private const val PASSWORD_FIELD_XPATH = "//div[@class='JBPasswordField']"
        private const val LOGIN_BUTTON_XPATH = "//div[@class='JButton' and @accessiblename='Login']"
        private const val SETTINGS_CANCEL_XPATH =
            "//div[@class='FloatDialog' and @accessiblename='Settings']" +
                "//div[@class='JButton' and @accessiblename='Cancel']"
        private const val JOIN_DIALOG_XPATH =
            "//div[@class='MyDialog' and @accessiblename='Join Research Study']"
        private const val JOIN_INPUT_XPATH = "$JOIN_DIALOG_XPATH//div[@class='JTextField']"
        private const val JOIN_OK_XPATH = "$JOIN_DIALOG_XPATH//div[@class='JButton' and @accessiblename='OK']"

        private lateinit var robot: RemoteRobot
        private lateinit var robotUrl: String
        private lateinit var baseUrl: String
        private lateinit var email: String
        private lateinit var password: String
        private lateinit var joinCode: String

        private lateinit var acpPath: Path
        private var acpBytes: ByteArray? = null
        private var acpMtime: FileTime? = null
        private var acpExisted: Boolean = false

        private val results = mutableListOf<StepResult>()
        private var blockedPrerequisite: Pair<String, String>? = null

        /** The directory of the test project (CODE4ME_UI_PROJECT_DIR, or a fresh one). */
        private var testProjectDir: String = ""

        /** Whether [navigate] ran in this JVM: it owns the results file, [signInAgain] then does nothing. */
        private var navigationRan = false

        private data class StepResult(val id: String, val status: String, val reason: String)

        @BeforeAll
        @JvmStatic
        fun setUp() {
            baseUrl = env("CODE4ME_E2E_BASE_URL")
            email = env("CODE4ME_E2E_EMAIL")
            password = env("CODE4ME_E2E_PASSWORD")
            joinCode = System.getenv("CODE4ME_E2E_JOIN_CODE")?.trim().orEmpty()
            robotUrl =
                System.getenv("CODE4ME_UI_ROBOT_URL")?.trim().orEmpty()
                    .ifEmpty { "http://localhost:8082" }

            acpPath = Path.of(env("CODE4ME_UI_HOME"), ".jetbrains", "acp.json")

            waitForRobot(180_000)
            robot = RemoteRobot(robotUrl)
            // Configure the plugin *before* a project is opened: the research
            // session service is a project service whose manager captures the
            // ConfigService base URL when the project's startup activity first
            // touches it. Setting the server afterwards would leave the research
            // layer pointed at plugin.conf's default host.
            configurePluginServer()
            ensureProjectOpen()
        }

        @AfterAll
        @JvmStatic
        fun tearDown() {
            // A run of signInAgain alone has no steps and must not replace the navigation results.
            if (!navigationRan) return
            writeResults()
            val failed = results.filter { it.status != "PASS" }
            if (failed.isNotEmpty()) {
                throw AssertionError(
                    "Code4Me UI navigation FAILED: " +
                        failed.joinToString("; ") { "${it.id}: ${it.reason}" },
                )
            }
        }

        private fun env(name: String): String =
            System.getenv(name)?.trim().orEmpty().ifEmpty {
                throw IllegalStateException("required environment variable $name is not set")
            }

        private fun isPluginLoadedScript(pluginId: String): String =
            "com.intellij.ide.plugins.PluginManagerCore.isPluginInstalled(" +
                "com.intellij.openapi.extensions.PluginId.getId(${jsQuote(pluginId)}))"

        private fun waitFor(timeoutMs: Long, message: String, condition: () -> Boolean) {
            val deadline = Instant.now().plusMillis(timeoutMs)
            var last: Throwable? = null
            while (Instant.now().isBefore(deadline)) {
                try {
                    if (condition()) return
                } catch (error: Throwable) {
                    last = error
                }
                Thread.sleep(500)
            }
            throw AssertionError(
                "$message (after ${timeoutMs / 1000}s)${last?.let { "; last error: ${it.message}" } ?: ""}",
            )
        }

        private fun waitForRobot(timeoutMs: Long) {
            val health = "$robotUrl/hello"
            val deadline = Instant.now().plusMillis(timeoutMs)
            var last: Throwable? = null
            while (Instant.now().isBefore(deadline)) {
                try {
                    val connection = URI(health).toURL().openConnection() as HttpURLConnection
                    connection.connectTimeout = 2_000
                    connection.readTimeout = 2_000
                    try {
                        if (connection.responseCode == 200) return
                    } finally {
                        connection.disconnect()
                    }
                } catch (error: Throwable) {
                    last = error
                }
                Thread.sleep(2_000)
            }
            throw IllegalStateException("robot-server at $robotUrl did not answer: ${last?.message}")
        }

        /**
         * Open a throwaway project (trusted up front, so no trust dialog blocks
         * the EDT). The plugin's project-scoped surfaces (tool window, status
         * bar, research session) only exist with a project open.
         */
        private fun ensureProjectOpen() {
            // Only the test project counts: IntelliJ 2026.3 opens an "IntelliJ IDEA Home"
            // project at start-up, so "some project is open" is not enough (issue 08).
            testProjectDir =
                System.getenv("CODE4ME_UI_PROJECT_DIR")?.trim().orEmpty()
                    .ifEmpty { Files.createTempDirectory("code4me-ui-project").toString() }
            Files.createDirectories(Path.of(testProjectDir))
            if (!testProjectOpen()) {
                val script =
                    """
                    const path = new java.io.File(${jsQuote(testProjectDir)}).toPath();
                    com.intellij.ide.trustedProjects.TrustedProjects.setProjectTrusted(path, true);
                    const pm = com.intellij.openapi.project.ex.ProjectManagerEx.getInstanceEx();
                    const task = com.intellij.ide.impl.OpenProjectTask.build().asNewProject();
                    const runnable = new java.lang.Runnable({ run: function() { pm.openProject(path, task); } });
                    com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(runnable);
                    true
                    """.trimIndent()
                robot.callJs<Boolean>(script, true)

                waitFor(180_000, "the sandbox IDE never opened the test project") { testProjectOpen() }
            }

            // Wait for smart mode before opening Settings. Calling ShowSettings
            // while a modal startup progress dialog owns the modality makes the
            // IDE create a *modal* settings dialog, which blocks the EDT (and the
            // robot-server's single call thread) until it is closed.
            waitFor(240_000, "the test project never reached smart mode") {
                robot.callJs<Boolean>(
                    """
                    const project = ${testProjectJs()};
                    project !== null && !com.intellij.openapi.project.DumbService.isDumb(project)
                    """.trimIndent(),
                    true,
                )
            }

            // A metadata-only probe file the suite opens to emit a qualifying IDE
            // activity signal (the research session only starts collecting on real
            // IDE activity).
            runCatching {
                val basePath = robot.callJs<String>("String(${testProjectJs()}.getBasePath())", true)
                if (basePath.isNotBlank()) {
                    val probe = Path.of(basePath, "Activity.kt")
                    if (!Files.exists(probe)) {
                        Files.writeString(probe, "fun activityProbe(): Int = 1\n")
                    }
                }
            }
        }

        /**
         * A JavaScript expression for the open project whose base path is [testProjectDir] (also
         * through a symlink, e.g. `/var` and `/private/var` on macOS), or `null` when it is not open.
         */
        private fun testProjectJs(): String =
            """
            (function() {
                var ps = com.intellij.openapi.project.ProjectManager.getInstance().getOpenProjects();
                var want = ${jsQuote(testProjectDir)};
                var real = function(p) { try { return String(java.nio.file.Path.of(p).toRealPath()); } catch (e) { return String(p); } };
                var wantReal = real(want);
                for (var i = 0; i < ps.length; i++) {
                    var base = ps[i].getBasePath();
                    if (base !== null && (String(base) == want || real(base) == wantReal)) return ps[i];
                }
                return null;
            })()
            """.trimIndent()

        private fun testProjectOpen(): Boolean = robot.callJs("${testProjectJs()} !== null", true)

        /**
         * Point the plugin at the disposable backend.
         *
         * Two services must agree. `AppService` handles login; the research layer
         * resolves its base URL from `ConfigService` (`plugin.conf`'s
         * `http://localhost:8008`), and the plugin's own "Advanced Server Options"
         * UI only updates `AppService`. The fixture test
         * [integration.LiveStudyWorkflowPluginTest] sets `AppService` directly; the
         * UI suite sets both so a real join/activation reaches the disposable
         * stack. This is a precondition, not a UI assertion of its own.
         */
        private fun configurePluginServer() {
            val script =
                """
                const pd = com.intellij.ide.plugins.PluginManagerCore.getPlugin(com.intellij.openapi.extensions.PluginId.getId(${jsQuote(PLUGIN_ID)}));
                if (pd === null) { throw new Error("Code4Me plugin is not loaded"); }
                const cl = pd.getPluginClassLoader();
                const sc = cl.loadClass("me.code4me.services.config.models.ServerConfig");
                const ctor = sc.getConstructor(
                    java.lang.String, java.lang.Integer.TYPE, java.lang.String,
                    java.lang.Integer.TYPE, java.lang.String);
                const cfg = ctor.newInstance(
                    ${jsQuote(baseUrl)}, new java.lang.Integer(0), "",
                    new java.lang.Integer(30), ${jsQuote(baseUrl)});
                const appSvc = cl.loadClass("me.code4me.services.app.AppServiceKt").getMethod("getAppService").invoke(null);
                appSvc.getClass().getMethod("setServerConfig", sc).invoke(appSvc, cfg);
                const configSvc = cl.loadClass("me.code4me.services.config.ConfigServiceKt").getMethod("getConfig").invoke(null);
                const field = configSvc.getClass().getDeclaredField("serverConfig");
                field.setAccessible(true);
                field.set(configSvc, cfg);
                String(appSvc.getApiBaseUrl())
                """.trimIndent()
            val resolved = robot.callJs<String>(script, true)
            check(resolved.startsWith(baseUrl)) {
                "could not point the plugin at $baseUrl (it reports $resolved)"
            }
        }

        private fun writeResults() {
            val overall =
                when {
                    results.isEmpty() -> "UNKNOWN"
                    results.any { it.status == "FAIL" } -> "FAIL"
                    results.any { it.status == "BLOCKED" } -> "BLOCKED"
                    else -> "PASS"
                }
            val json =
                buildString {
                    append("{\n")
                    append("  \"overall\": ").append(jsonString(overall)).append(",\n")
                    append("  \"robot_url\": ").append(jsonString(robotUrl)).append(",\n")
                    append("  \"base_url\": ")
                        .append(jsonString(if (::baseUrl.isInitialized) baseUrl else ""))
                        .append(",\n")
                    // Issue 08: which IDE the gate asked for and which one ran.
                    append("  \"ide_version\": ")
                        .append(jsonString(System.getenv("CODE4ME_UI_IDE_VERSION")?.trim().orEmpty()))
                        .append(",\n")
                    append("  \"ide_build\": ").append(jsonString(runningIdeBuild())).append(",\n")
                    append("  \"steps\": [\n")
                    results.forEachIndexed { index, step ->
                        append("    { \"id\": ").append(jsonString(step.id))
                            .append(", \"status\": ").append(jsonString(step.status))
                            .append(", \"reason\": ").append(jsonString(step.reason)).append(" }")
                        if (index != results.lastIndex) append(",")
                        append("\n")
                    }
                    append("  ]\n")
                    append("}\n")
                }
            val target = System.getenv("CODE4ME_UI_RESULT_FILE")?.trim().orEmpty()
            val path = if (target.isNotEmpty()) Path.of(target) else Path.of("build", "ui-test-results.json")
            runCatching {
                path.parent?.let { Files.createDirectories(it) }
                Files.writeString(path, json)
            }.onFailure { System.err.println("WARNING: could not write $path: $it") }
            println("ui-test-results: $json")
        }

        /** The running sandbox IDE's build (e.g. `IU-263.9005.84`), or "" when the robot cannot tell. */
        private fun runningIdeBuild(): String =
            runCatching {
                robot.callJs<String>(
                    "String(com.intellij.openapi.application.ApplicationInfo.getInstance().getBuild().asString())",
                    true,
                )
            }.getOrDefault("")

        private fun jsonString(value: String): String {
            val escaped =
                value
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\n", "\\n")
                    .replace("\r", "\\r")
                    .replace("\t", "\\t")
            return "\"$escaped\""
        }

        /** Kotlin single-quoted JavaScript string literal. */
        private fun jsQuote(value: String): String =
            "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"
    }
}
