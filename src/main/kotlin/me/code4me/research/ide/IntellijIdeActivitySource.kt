package me.code4me.research.ide

import com.intellij.execution.ExecutionListener
import com.intellij.execution.ExecutionManager
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnActionResult
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.actionSystem.EditorAction
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Project-scoped IDE activity source built exclusively on public IntelliJ
 * Platform APIs (Issue 10).
 *
 * It observes file open/close, document change, file save, and run/debug
 * execution start/finish and translates each into a metadata-only
 * [IdeActivitySignal]. Editor text, paths, prompts, diffs, and command output
 * are never read: only file extension, file-type name, the executor id, a
 * bounded changed-length count, the run phase, and the bounded exit status
 * cross the boundary. The collector remains responsible for the metadata
 * allowlist and for dropping signals before an active session exists.
 *
 * The source is deliberately tolerant: a subscriber (research) failure is
 * caught and logged, never propagated into IDE event dispatch, so ordinary
 * Code4Me behaviour cannot be broken by research collection.
 *
 * Every signal carries an actor mark (decision 09, [IdeActor]), computed here in the
 * listener before the collector builds the event:
 * - participant evidence comes from [AnActionListener] windows on the EDT: typing
 *   (`beforeEditorTyping`..`afterEditorTyping`) or an [EditorAction] /
 *   `$Undo $Redo $Paste $Cut $Delete` performed with a real key or mouse event whose
 *   editor document is the changed one, opened less than [INPUT_WINDOW_MS] ago; file
 *   events take any such user action, run events the action that scheduled the run.
 *   Actions of AI Assistant itself ([AI_ASSISTANT_PACKAGE_PREFIX]) are never participant
 *   evidence;
 * - a study agent's write comes from [writeIntents], fed by the proxy over the session's
 *   IPC endpoint;
 * - a change while the document reloads from disk is never the participant's;
 * - the AI Assistant stack heuristic (`other_agent`) is off unless
 *   [OTHER_AGENT_HEURISTIC_PROPERTY] is set;
 * - anything else is `unknown`. Computing a mark never throws: a failure is `unknown`.
 */
class IntellijIdeActivitySource(private val project: Project) : IdeActivitySource, Disposable {
    private val log = thisLogger()
    private val subscribers = CopyOnWriteArrayList<(IdeActivitySignal) -> Unit>()

    /**
     * The study agents' write intents of this window (decision 09). The session's IPC
     * endpoint records the proxy's notices here; paths stay in memory, never logged.
     */
    val writeIntents: AgentWriteIntents = AgentWriteIntents()

    /** Monotonic milliseconds for the participant windows; tests replace it. */
    internal var monotonicMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLI }

    /** Class-name prefixes the flag-guarded other-agent heuristic looks for on the stack; tests replace it. */
    internal var aiAssistantFramePrefixes: List<String> = listOf(AI_ASSISTANT_PACKAGE_PREFIX)

    /** One participant input window: a typed character or a performed action. */
    private class InputWindow(
        val event: AnActionEvent?,
        val documents: List<Document>,
        val editorAction: Boolean,
        val openedAtMs: Long,
        /** An action of another project window: evidence for its documents and against a study agent only. */
        val foreign: Boolean = false,
    ) {
        fun isFresh(now: Long): Boolean = now - openedAtMs < INPUT_WINDOW_MS

        fun covers(document: Document): Boolean = documents.any { it === document }
    }

    // EDT-confined: written by the action listener and read by the document and file
    // listeners on the EDT only. A change on another thread has no participant evidence.
    private var typingWindow: InputWindow? = null
    private val actionWindows = ArrayDeque<InputWindow>()

    /**
     * Documents between `beforeFileContentReload` and `fileContentReloaded`, with the time
     * the reload began; an entry a failed reload left behind stops counting after
     * [RELOAD_WINDOW_MS].
     */
    private val reloadingDocuments: MutableMap<Document, Long> =
        Collections.synchronizedMap(IdentityHashMap<Document, Long>())

    /** Runs scheduled inside a participant's action (`processStartScheduled`); weak, never a leak. */
    private val userScheduledRuns: MutableMap<ExecutionEnvironment, Boolean> =
        Collections.synchronizedMap(WeakHashMap<ExecutionEnvironment, Boolean>())

    /** Opaque project key: a platform-provided hash, never a raw path handed to telemetry. */
    private val projectKey: String = project.locationHash.ifBlank { project.name }

    private val connection = project.messageBus.connect(this)

    // Documents may be re-bound to several editors; register each identity once.
    private val registeredDocuments: MutableSet<Document> =
        Collections.newSetFromMap(IdentityHashMap<Document, Boolean>())

    private val documentListener: DocumentListener =
        object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                publishDocumentChange(event)
            }
        }

    /**
     * Run/debug start and finish. Internal so a test can drive it with stand-in
     * environments without broadcasting them to every other run listener.
     */
    internal val executionListener: ExecutionListener =
        object : ExecutionListener {
            // Decision 09: a run is the participant's when a user action scheduled it.
            override fun processStartScheduled(
                executorId: String,
                env: ExecutionEnvironment,
            ) {
                runCatching { if (userActionEvidence() != null) userScheduledRuns[env] = true }
            }

            override fun processNotStarted(
                executorId: String,
                env: ExecutionEnvironment,
            ) {
                userScheduledRuns.remove(env)
            }

            override fun processStarted(
                executorId: String,
                env: ExecutionEnvironment,
                handler: ProcessHandler,
            ) {
                publish(IntellijIdeActivityMapper.runSignal(projectKey, executorId, IdeRunPhase.STARTED, actor = runActor(env)))
            }

            override fun processTerminated(
                executorId: String,
                env: ExecutionEnvironment,
                handler: ProcessHandler,
                exitCode: Int,
            ) {
                val actor = runActor(env)
                userScheduledRuns.remove(env)
                publish(IntellijIdeActivityMapper.runSignal(projectKey, executorId, IdeRunPhase.FINISHED, exitCode, actor))
            }
        }

    /**
     * Participant input windows (decision 09), subscribed application-wide. Internal so a test can
     * drive it with an action of another project without broadcasting it to the platform's own
     * action listeners.
     */
    internal val actionListener: AnActionListener =
        object : AnActionListener {
            override fun beforeEditorTyping(
                c: Char,
                dataContext: DataContext,
            ) {
                runCatching { openTypingWindow(dataContext) }
            }

            override fun afterEditorTyping(
                c: Char,
                dataContext: DataContext,
            ) {
                if (isEdt()) typingWindow = null
            }

            override fun beforeActionPerformed(
                action: AnAction,
                event: AnActionEvent,
            ) {
                runCatching { openActionWindow(action, event) }
            }

            override fun afterActionPerformed(
                action: AnAction,
                event: AnActionEvent,
                result: AnActionResult,
            ) {
                runCatching { closeActionWindow(event) }
            }
        }

    init {
        connection.subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun fileOpened(
                    source: FileEditorManager,
                    file: VirtualFile,
                ) {
                    publishFileSignal(IdeActivityKind.OPENED.wire, file)
                }

                override fun fileClosed(
                    source: FileEditorManager,
                    file: VirtualFile,
                ) {
                    publishFileSignal(IdeActivityKind.CLOSED.wire, file)
                }
            },
        )

        connection.subscribe(
            FileDocumentManagerListener.TOPIC,
            object : FileDocumentManagerListener {
                override fun beforeDocumentSaving(document: Document) {
                    // Every save of the IDE: no lookup while nobody listens (issue 23).
                    if (subscribers.isEmpty()) return
                    val file = FileDocumentManager.getInstance().getFile(document) ?: return
                    // The topic is application-wide: a save in another open
                    // project must not be recorded as this project's activity.
                    if (!belongsToProject(file)) return
                    publishFileSignal(IdeActivityKind.SAVED.wire, file)
                }

                // Decision 09: a change while the document reloads from disk is never
                // the participant's (VCS, an external tool, a local agent write).
                override fun beforeFileContentReload(
                    file: VirtualFile,
                    document: Document,
                ) {
                    reloadingDocuments[document] = monotonicMs()
                }

                override fun fileContentReloaded(
                    file: VirtualFile,
                    document: Document,
                ) {
                    reloadingDocuments.remove(document)
                }
            },
        )

        connection.subscribe(ExecutionManager.EXECUTION_TOPIC, executionListener)

        // Participant evidence (decision 09). The topic is application-wide: an action of another
        // project window is ignored, and windows are matched to a change by document identity. A
        // listener failure never reaches the IDE.
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(AnActionListener.TOPIC, actionListener)

        EditorFactory.getInstance().addEditorFactoryListener(
            object : EditorFactoryListener {
                override fun editorCreated(event: EditorFactoryEvent) {
                    // Editors of every open project are announced here; only
                    // this project's documents are this project's activity.
                    if (event.editor.project !== project) return
                    registerDocument(event.editor.document)
                }
            },
            this,
        )
    }

    /** Whether [file] is this project's content (a ReadAction on the EDT); tests count its calls. */
    internal var projectContentCheck: (VirtualFile) -> Boolean = ::belongsToProjectContent

    private fun belongsToProject(file: VirtualFile): Boolean = projectContentCheck(file)

    private fun belongsToProjectContent(file: VirtualFile): Boolean =
        runCatching {
            com.intellij.openapi.application.ReadAction.compute<Boolean, RuntimeException> {
                com.intellij.openapi.roots.ProjectFileIndex.getInstance(project).isInContent(file)
            }
        }.getOrDefault(true)

    /** Subscribe [callback]; it receives every subsequent raw signal. */
    override fun onActivity(callback: (IdeActivitySignal) -> Unit) {
        val firstSubscriber = subscribers.isEmpty()
        subscribers.add(callback)
        // The project is open for as long as the source is attached. The collector
        // drops this until a manifest-scoped session is active, so an unscoped
        // lifecycle signal is never buffered.
        if (firstSubscriber) publish(IntellijIdeActivityMapper.lifecycleSignal(PROJECT_OPENED, projectKey))
    }

    override fun dispose() {
        publish(IntellijIdeActivityMapper.lifecycleSignal(PROJECT_CLOSED, projectKey))
        subscribers.clear()
        registeredDocuments.clear()
        writeIntents.clear()
        reloadingDocuments.clear()
        userScheduledRuns.clear()
    }

    private fun registerDocument(document: Document) {
        if (!registeredDocuments.add(document)) return
        runCatching { document.addDocumentListener(documentListener, this) }
            .onFailure { log.debug("IDE research document listener was not attached", it) }
    }

    private fun publishDocumentChange(event: DocumentEvent) {
        // Per keystroke on the EDT: nothing to do while nobody listens (review 1.1).
        if (subscribers.isEmpty()) return
        val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
        if (file.isDirectory) return
        // Editors outside the project reach this listener too, among them the AI
        // chat's prompt input: typing a prompt is not editing the project's code.
        if (!belongsToProject(file)) return
        // Only the bounded new length is read; the changed fragment is never touched.
        publish(
            IntellijIdeActivityMapper.documentSignal(
                projectKey = projectKey,
                extension = file.extension,
                language = file.fileType.name,
                changedCharacters = event.newLength,
                actor = documentChangeActor(event.document, file),
            ),
        )
    }

    private fun publishFileSignal(
        kind: String,
        file: VirtualFile,
    ) {
        if (subscribers.isEmpty() || file.isDirectory) return
        publish(
            IntellijIdeActivityMapper.fileSignal(
                kind = kind,
                projectKey = projectKey,
                extension = file.extension,
                language = file.fileType.name,
                actor = fileEventActor(file),
            ),
        )
    }

    /** Decision 09 for `ide.document.changed`; any failure is `unknown`. */
    private fun documentChangeActor(
        document: Document,
        file: VirtualFile,
    ): IdeActor =
        runCatching {
            val reloadBegan = reloadingDocuments[document]
            val reload = reloadBegan != null && monotonicMs() - reloadBegan < RELOAD_WINDOW_MS
            val participant = if (reload) null else editEvidence(document)
            val intents = writeIntents.matching(file.path)
            // A participant action in progress that is not an editor action on this document
            // (Reformat, Rename, a quick fix) keeps a study agent from the credit (issue 22).
            val anyUserAction = intents.isNotEmpty() && participant == null && anyActionInProgress()
            val aiAssistant =
                participant == null &&
                    intents.isEmpty() &&
                    otherAgentHeuristicEnabled() &&
                    !writeIntents.anyLive() &&
                    aiAssistantFrameOnStack()
            IdeActorRules.decide(participant, intents, aiAssistantFrame = aiAssistant, diskReload = reload, anyUserAction = anyUserAction)
        }.getOrDefault(IdeActor.UNKNOWN)

    /** Decision 09 for `ide.file.opened|closed|saved`; any failure is `unknown`. */
    private fun fileEventActor(file: VirtualFile): IdeActor =
        runCatching {
            val intents = writeIntents.matching(file.path)
            IdeActorRules.decide(userActionEvidence(), intents, anyUserAction = intents.isNotEmpty() && anyActionInProgress())
        }.getOrDefault(IdeActor.UNKNOWN)

    /** Decision 09 for `ide.run.executed`: the participant's when a user action scheduled it. */
    private fun runActor(env: ExecutionEnvironment): IdeActor =
        runCatching {
            val scheduledByUser = userScheduledRuns[env] == true
            IdeActorRules.decide(if (scheduledByUser) ParticipantEvidence.USER_ACTION else null, emptyList())
        }.getOrDefault(IdeActor.UNKNOWN)

    /** Typing or an editor action of the participant on [document], on the EDT only. */
    private fun editEvidence(document: Document): ParticipantEvidence? {
        if (!isEdt()) return null
        val now = monotonicMs()
        typingWindow?.let { window ->
            if (window.isFresh(now) && window.covers(document)) return ParticipantEvidence.TYPING
        }
        for (window in actionWindows.asReversed()) {
            if (window.editorAction && window.isFresh(now) && window.covers(document)) return ParticipantEvidence.EDITOR_ACTION
        }
        return null
    }

    /** Any participant action in progress (a real key or mouse event), on the EDT only. */
    private fun userActionEvidence(): ParticipantEvidence? {
        if (!isEdt()) return null
        val now = monotonicMs()
        return if (actionWindows.any { it.isFresh(now) && !it.foreign }) ParticipantEvidence.USER_ACTION else null
    }

    /**
     * Any participant action in progress, in this window or another (issue 24): never evidence for
     * the participant, only against crediting a study agent with a change made meanwhile.
     */
    private fun anyActionInProgress(): Boolean {
        if (!isEdt()) return false
        val now = monotonicMs()
        return actionWindows.any { it.isFresh(now) }
    }

    private fun openTypingWindow(dataContext: DataContext) {
        if (subscribers.isEmpty() || !isEdt()) return
        val documents = documentsOf(CommonDataKeys.EDITOR.getData(dataContext), CommonDataKeys.HOST_EDITOR.getData(dataContext))
        typingWindow = InputWindow(event = null, documents = documents, editorAction = true, openedAtMs = monotonicMs())
    }

    private fun openActionWindow(
        action: AnAction,
        event: AnActionEvent,
    ) {
        if (subscribers.isEmpty() || !isEdt()) return
        val input = event.inputEvent
        // Only a real key or mouse event is the participant's: an action another component
        // performs programmatically carries none.
        if (input !is KeyEvent && input !is MouseEvent) return
        // AI Assistant's own actions (an Accept or Apply button, a chat shortcut) apply an
        // agent's work: never participant evidence.
        if (action.javaClass.name.startsWith(AI_ASSISTANT_PACKAGE_PREFIX)) return
        val editorAction =
            action is EditorAction || ActionManager.getInstance().getId(action) in PARTICIPANT_EDIT_ACTION_IDS
        // The topic is application-wide: another project window's action is never this window's
        // user action (issue 22, review 3.2). It is kept, marked foreign: an editor action counts for
        // its own documents (matched by identity; a document can be open in both windows, issue 23),
        // and any foreign action keeps a study agent from the credit for a change made meanwhile
        // (issue 24). An action with no project counts as this window's.
        val eventProject = event.project
        val foreign = eventProject != null && eventProject !== project
        val documents =
            if (editorAction) {
                documentsOf(event.getData(CommonDataKeys.EDITOR), event.getData(CommonDataKeys.HOST_EDITOR))
            } else {
                emptyList()
            }
        val now = monotonicMs()
        actionWindows.removeAll { !it.isFresh(now) }
        while (actionWindows.size >= MAX_ACTION_WINDOWS) actionWindows.removeFirst()
        actionWindows.addLast(InputWindow(event, documents, editorAction, now, foreign))
    }

    private fun closeActionWindow(event: AnActionEvent) {
        if (!isEdt()) return
        val index = actionWindows.indexOfLast { it.event === event }
        if (index >= 0) actionWindows.removeAt(index)
    }

    private fun documentsOf(vararg editors: Editor?): List<Document> {
        val documents = ArrayList<Document>(editors.size)
        for (editor in editors) {
            val document = editor?.document ?: continue
            if (documents.none { it === document }) documents.add(document)
        }
        return documents
    }

    private fun aiAssistantFrameOnStack(): Boolean {
        val prefixes = aiAssistantFramePrefixes
        return StackWalker.getInstance().walk { frames ->
            frames.anyMatch { frame -> prefixes.any { prefix -> frame.className.startsWith(prefix) } }
        }
    }

    private fun isEdt(): Boolean = ApplicationManager.getApplication()?.isDispatchThread == true

    private fun publish(signal: IdeActivitySignal) {
        if (subscribers.isEmpty()) return
        for (subscriber in subscribers) {
            // A research failure must never escape into the IDE event dispatch.
            runCatching { subscriber(signal) }
                .onFailure { log.debug("IDE research signal was dropped", it) }
        }
    }

    companion object {
        const val PROJECT_OPENED = "project.opened"
        const val PROJECT_CLOSED = "project.closed"

        /**
         * Feature flag of the `other_agent` heuristic (decision 09), a JVM system property,
         * OFF by default. When `true`, a document change with no participant evidence, no
         * matching study-agent write and no study-agent write in flight at all, made with an
         * AI Assistant frame ([AI_ASSISTANT_PACKAGE_PREFIX]) on the stack, is marked
         * `other_agent/ai_assistant`; otherwise such a change is `unknown`, which already keeps
         * R3. Turn it on only after a sandbox run with a real AI Assistant chat confirmed the
         * frames: `-Dcode4me.research.otherAgentStackHeuristic=true` (Help > Edit Custom VM
         * Options). Read on every change, so it needs no restart in tests.
         */
        const val OTHER_AGENT_HEURISTIC_PROPERTY: String = "code4me.research.otherAgentStackHeuristic"

        /** The JetBrains AI Assistant plugin's package (`com.intellij.ml.llm`). */
        const val AI_ASSISTANT_PACKAGE_PREFIX: String = "com.intellij.ml.llm."

        /** How long a participant input window counts after it opened. */
        const val INPUT_WINDOW_MS: Long = 2_000L

        /** How long a reload bracket counts if its end never arrives (a failed reload). */
        const val RELOAD_WINDOW_MS: Long = 30_000L

        /** Actions that edit the editor's document without being an [EditorAction]. */
        val PARTICIPANT_EDIT_ACTION_IDS: Set<String> = setOf("\$Undo", "\$Redo", "\$Paste", "\$Cut", "\$Delete")

        private const val MAX_ACTION_WINDOWS = 16
        private const val NANOS_PER_MILLI = 1_000_000L

        fun otherAgentHeuristicEnabled(): Boolean = java.lang.Boolean.getBoolean(OTHER_AGENT_HEURISTIC_PROPERTY)

        fun getInstance(project: Project): IntellijIdeActivitySource = project.service()
    }
}
