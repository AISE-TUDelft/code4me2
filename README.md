# Code4Me V2 - IntelliJ Plugin

[![Plugin Version](https://img.shields.io/badge/version-0.0.1-blue.svg)](https://github.com/AISE-TUDelft/code4me2)
[![IntelliJ Platform](https://img.shields.io/badge/IntelliJ-2024.2+-orange.svg)](https://plugins.jetbrains.com/docs/intellij/build-number-ranges.html)
[![Kotlin](https://img.shields.io/badge/Kotlin-JVM-purple.svg)](https://kotlinlang.org/)
<!-- Plugin description -->
An intelligent code completion and chat assistant plugin for IntelliJ-based IDEs, powered by capable AI models. Code4Me V2 enhances your development workflow with context-aware completions and conversational programming assistance through a sophisticated modular architecture.
<!-- Plugin description end -->
## 🎯 Project Overview

Code4Me V2 is an AI-powered code completion platform developed for the **AISE laboratory at TU Delft**. The IntelliJ plugin serves as the primary interface for researchers and developers, providing real-time AI-assisted coding with comprehensive telemetry collection for academic research.

**Note**: All AI models, server configurations, and module settings are configurable through the `plugin.conf` file, allowing researchers to customize the system for different experiments and deployments.

### Core Features

#### Code Completion
- **AI-Powered Suggestions**: Get intelligent code completions based on your current context
- **Multiple Display Modes**: Choose between inline suggestions (default) or traditional dropdown completions
- **Multi-Model Support**: Choose from multiple AI models (configured in plugin.conf)
- **Context-Aware**: Leverages file content, cursor position, and project structure for relevant suggestions
- **Real-time Generation**: Fast completion suggestions with minimal latency

#### Chat Assistant
- **Conversational Programming**: Interactive chat interface for code discussion and assistance
- **Multi-File Context**: Understands your entire project context across selected files
- **Code Analysis**: Get explanations, refactoring suggestions, and debugging help
- **Session Management**: Persistent chat history with project-specific conversations

#### Agent Mode
- **Participant-ready ACP agent**: The plugin ships no agent. Each study's assigned native agent is installed automatically: the plugin takes it from its verified cache or downloads the exact GitHub Release archive, checks the SHA-256 the study pins, and registers the study's ACP entry in JetBrains AI Assistant.
- **Hosted inference**: The managed runtime authenticates through the signed-in plugin and sends model calls to the Code4Me backend. Participants do not install Python, Node, Docker, a source checkout, or provider keys.
- **Server-controlled study arms**: Model, tools, approval behavior, sampling temperature, context/step budgets, and command policy come from the participant's sticky A/B assignment.
- **Task & telemetry tracking**: Runs and events are scoped to the signed-in user, open project, and ACP session, with participant content stored only according to server-side consent.
- **Goose/Codex retained for development**: Their implementations and relay paths remain available behind explicit developer configuration; managed participant distribution is tracked as follow-up work.

#### Comprehensive Settings Management
- **Complete User Control**: Enable/disable individual modules through intuitive settings interface
- **Granular Data Collection**: Choose exactly what data is collected and transmitted
- **Privacy Controls**: Comprehensive settings for data collection with transparent controls
- **Limited Data Collection Mode**: One-click configuration for minimal data sharing
- **Module-Based Preferences**: Individual control over telemetry, context, and behavioral modules
- **Dependency Management**: Automatic handling of module dependencies when enabling/disabling

## 🚀 Getting Started

### Installation
1. **Download**: Get the plugin from the JetBrains Plugin Repository (coming soon) or build from source
2. **Install**: In IntelliJ IDEA's plugin manager, choose **Install Plugin from Disk** and select the supplied `.zip` file
3. **Restart**: Restart your IDE to activate the plugin

### First-Time Setup
After installation, you'll need to create an account to use Code4Me's AI-powered features:

1. **Open Settings**: Navigate to `Settings > Tools > Code4Me V2 Settings`
2. **Create Account**:
   - Toggle to "Sign Up Mode"
   - Enter your full name, email, and password
   - Review and accept the privacy policy and terms
   - Click "Sign Up" to create your account
3. **Alternative - Login**: If you already have an account, simply enter your email and password in Login Mode

### Initial Configuration
Once authenticated, you can customize your experience:

1. **Choose Your Privacy Level**:
   - Click "Use Limited Data Collection" for minimal data sharing
   - Or configure individual modules for granular control

2. **Select AI Models and Completion Mode**:
   - Access model preferences through the module tree
   - Choose from available models (see plugin.conf for current model list)
   - Toggle between inline completions (default) or dropdown completions

3. **Configure Data Collection**:
   - Enable/disable completion data storage
   - Control contextual and behavioral telemetry
   - Customize individual module preferences

### Start Using Code4Me
With setup complete, you can immediately begin using:

- **Code Completions**: Start typing in any supported language to receive AI-powered suggestions. Choose between inline suggestions (shown directly in your editor) or traditional dropdown completions through the settings
- **Chat Assistant**: Open the Code4Me chat panel (located on the right sidebar) to ask questions and get programming help
- **Context-Aware Features**: The plugin automatically gathers context from your project to provide relevant assistance

The plugin works out-of-the-box with minimal configuration, but offers extensive customization options through the comprehensive settings interface.

## 🏗️ System Architecture

### High-Level Architecture Overview

![img.png](visualizations/component_diagram.png)
![img_1.png](visualizations/frontend_components.png)
### User Flow Architecture
![img_3.png](visualizations/userflow_diagram.png)
## ⚡ Module System Architecture

The Code4Me plugin is built around a sophisticated modular architecture that provides exceptional flexibility, extensibility, and user control over functionality and data collection.

### Modular Design Principles

```
Configuration Layer:
├── plugin.conf (HOCON Configuration)
└── ConfigService (Dynamic Module Loading)
    │
    ▼
Core Interface:
├── PluginModule Interface (Data Collection Contract)
├── PreferenceCapable (Settings Management)
└── Record System (Type-safe Data Storage)
    │
    ▼
Module Categories:
├── Behavioral Telemetry (Typing, Timing, Acceptance)
├── Contextual Telemetry (Editor, File, Position)
├── Context Retrieval (File, Multi-file, Project)
├── Model Configuration (AI Models, Preferences)
├── Aggregators (Data Coordination)
└── After Insertion (Feedback, Ground Truth)
```

### Module Lifecycle Management

The module system follows a sophisticated lifecycle that ensures proper initialization, dependency resolution, and data collection:

**1. Configuration Loading Phase**
- Modules are defined in plugin.conf with hierarchical structure
- Each module specifies its class, dependencies, and submodules
- Configuration supports both hard and soft dependencies
- Enabled/disabled state is configurable per module

**2. Dynamic Module Instantiation**
- ConfigService uses reflection to instantiate module classes
- Modules are loaded based on their dependency order
- Failed module loading doesn't crash the entire system
- Module instances are cached for performance

**3. Dependency Resolution**
- System builds dependency chains and validates relationships
- Hard dependencies must be satisfied for module operation
- Soft dependencies are optional enhancements
- Circular dependencies are detected and prevented

### Module Categories & Implementation

#### Behavioral Telemetry Modules
Track user interaction patterns and typing behavior:

- `TimeSinceLastShownCompletion` - Tracks intervals between completion requests
- `TimeSinceLastAcceptedCompletion` - Measures acceptance timing patterns
- `TypingSpeed` - Calculates characters per second for adaptive debouncing

#### Contextual Telemetry Modules
Gather environment and editor state information:

- `EditorContextRetrievalModule` - Collects editor state, file language, cursor position

#### Context Retrieval Modules
Collect code context from various sources:

- `FileContextRetrievalModule` - Current file content and path
- `MultiFileContextRetrievalModule` - Context from all open editor sessions and project-wide references and relationships

#### Aggregator Modules
Coordinate data collection from multiple submodules:

- `BaseBehavioralTelemetryAggregator` - Coordinates behavioral data collection
- `BaseContextualTelemetryAggregator` - Manages contextual information gathering
- `BaseContextAggregator` - Handles context retrieval coordination
- `BaseAfterInsertionAggregator` - Manages post-completion actions

### Record System & Data Aggregation

The plugin uses a type-safe record system for data collection and aggregation:

```kotlin
data class Record(
    val type: Type,
    internal val expanded: MutableMap<EntryKey, Any> = mutableMapOf()
) {
    enum class Type {
        CONTEXT,
        BEHAVIORAL_TELEMETRY,
        CONTEXTUAL_TELEMETRY,
        MODEL
    }
    
    companion object {
        inline fun <reified T : Any> key(name: String): EntryKey {
            return EntryKey(name, T::class.java)
        }
    }
}

// Usage example - type-safe data storage
val record = Record(Record.Type.BEHAVIORAL_TELEMETRY)
record.put(Record.key<Long>("timing_data"), 1500L)
record.put(Record.key<String>("event_type"), "completion_shown")
```

**Data Aggregation Process:**
```kotlin
fun aggregateByType(): Map<Record.Type, List<Record>> {
    return this.groupBy { it.type }
}

fun toMap(): Map<String, Any> {
    return this.expanded.entries.associate { (key, value) ->
        key.name to value
    }
}
```

## 🔌 Client-Server Communication

### Authentication & Session Management

```
IntelliJ Plugin
      │
      ▼ User Login Request
Authentication Service
      │
      │                              │
      ▼                              ▼
Code4Me Backend ◄── POST /api/user/authenticate
      │
      ▼ Session Tokens
Authentication Service ──► Authentication Success ──► IntelliJ Plugin

Authenticated Communication Flow:
Plugin ──► API Requests with Session Cookies ──► Backend
       ◄── Responses with Token Refresh ────────── Backend
```

### API Communication Patterns

The plugin communicates with the Code4Me backend through a comprehensive REST API with the following characteristics:

**Base Configuration:**
- Server settings loaded from plugin.conf (host, port, timeout)
- Specialized HTTP clients for different operations (chat, completion, authentication)
- Automatic retry logic with exponential backoff
- Connection pooling for improved performance

#### Request/Response Flow

**Completion Request Process:**
1. **Data Collection Phase** - ModuleManager collects data from all enabled modules
2. **Data Aggregation** - Records are grouped by type and converted to maps
3. **API Request Construction** - Request object built with context, telemetry, and user preferences
4. **Server Communication** - HTTP request sent to completion API with authentication
5. **Response Processing** - Completion results integrated back into IDE interface

### Error Handling & Resilience

**Authentication Error Recovery:**
- Automatic detection of invalid or expired tokens
- Graceful fallback to login prompt when authentication fails
- User data cleanup on authentication errors
- Clear notification system for token invalidation

**API Communication Resilience:**
- Automatic token refresh on 401 responses
- Connection retry logic with exponential backoff
- Graceful degradation when backend is unavailable
- Local caching of critical configuration data
- User notification system for connection issues

### Privacy Controls & Data Management

**User Preference System:**
The plugin provides comprehensive privacy controls through the PrefSettings system:
- **Code Context Storage** - Enable/disable storage of file content and snippets
- **Environment Telemetry** - Control collection of editor state and file information
- **User Behavior Analytics** - Manage collection of typing patterns and interaction data
- **Active Module List** - Maintain list of enabled/disabled modules
- **Module Preferences** - Individual settings for each module's behavior

**Limited Data Collection Mode:**
- One-click button applies privacy-focused defaults across all modules
- Disables non-essential data collection while maintaining core functionality
- Provides transparent indication of what settings were changed
- Reversible - users can re-enable specific modules after applying limited mode

### Data Transmission Control

**What Gets Sent to Server:**
- **Code Context**: File content snippets, cursor position, selection (if enabled)
- **Contextual Telemetry**: File paths, language info, editor state (if enabled)
- **Behavioral Telemetry**: Typing patterns, completion acceptance rates (if enabled)
- **Chat Data**: Conversation history for context continuity
- **Feedback Data**: Completion acceptance/rejection for model improvement

**Privacy Safeguards:**
The plugin implements comprehensive data filtering before transmission:
- Context data is filtered based on storeContext preference
- Telemetry data is filtered based on respective telemetry preferences
- Users have granular control over what data leaves their local environment

## ⚙️ Configuration Management

### HOCON Configuration System

The plugin uses HOCON (Human-Optimized Config Object Notation) for configuration management. The configuration includes:

**Server Configuration** (customizable for different backend deployments):
- Backend server host and port settings
- Connection timeout and retry parameters
- Context path and SSL configuration
- Optional `acpRuntimeBaseUrl` override, used only by locally-running ACP agent runtimes that can't reach the resolved `host` as written (e.g. an agent running in a container needing `http://host.docker.internal:8008`)

- Session timeout and renewal settings
- Multi-provider authentication support

**AI Model Configuration** (example models shown - researchers can configure any models):
- Available model definitions with IDs and names
- Chat vs completion model classification
- Default model selection and system prompts
- Custom model parameters and settings

**Module Categories Definition** (researchers can add custom categories):
- Behavioral telemetry modules for user interaction patterns
- Contextual telemetry modules for environment and editor state
- Context retrieval modules for code understanding
- Aggregator modules for data coordination
- Model modules for AI configuration
- After-insertion modules for post-completion actions

**Note**: The specific models and settings shown in plugin.conf are examples from the current configuration. Researchers can modify plugin.conf to use different models, change system prompts, and adjust all settings for their specific experiments.

### Module Configuration Examples

**Complete Module Definition Structure:**
Each module in plugin.conf includes:
- **Identification** - Unique ID, class name, and display name
- **Type Classification** - Module type (aggregator, telemetry, context, etc.)
- **Description** - Human-readable description of module function
- **Enablement State** - Whether module is active by default
- **Submodules** - Nested modules with their own configurations
- **Dependencies** - Hard and soft dependencies on other modules

**Dependency Types:**
- **Soft Dependencies** - Module works without them but with reduced capabilities
- **Hard Dependencies** - Required for basic module operation
- **Dependency Validation** - System prevents circular dependencies and ensures required modules are available

### Runtime Configuration Management

**Dynamic Configuration Loading:**
- HOCON format allows comments, includes, and variable substitution
- Configuration is parsed and validated during plugin startup
- Module configurations are processed hierarchically

## 🔧 Performance Optimization

### Module System Performance

**Parallel Data Collection:**
- Enabled modules process data collection requests in parallel streams
- Failed modules don't block other modules from completing
- Exception handling ensures individual module failures don't crash the system
- Stream-based processing provides efficient resource utilization

**Asynchronous Processing:**
- Non-blocking completion requests with configurable timeouts
- Cancellable operations that respect IDE responsiveness
- Background processing for non-critical operations
- Efficient thread pool management for concurrent requests

### Communication Optimization

**Connection Pooling:**
- HTTP client reuse with connection pooling
- Persistent connections for chat operations
- Connection recovery and retry logic

**Caching Strategies:**
- Local caching of completion results
- Context data caching to avoid redundant collection
- Configuration caching to reduce startup time

## 🛠️ Development Setup

### Prerequisites
- A JDK capable of starting the checked-in Gradle wrapper (the build provisions its declared Java 25 toolchain)
- IntelliJ IDEA 2026.2.2 for the certified baseline
- **Node.js/npm and Goose are optional developer prerequisites only** for the retained, non-managed Codex and Goose integrations described below

### Building the Plugin
```bash
# Clone the repository
git clone https://github.com/AISE-TUDelft/code4me2.git
cd code4me2

# Build the plugin
./gradlew build

# Run tests
./gradlew check

# Run in development IDE ('clean' is required, otherwise the agent proxy isn't started)
./gradlew clean runIde
```

### Agent Mode Setup

Code4Me drives coding agents through the [Agent Client Protocol (ACP)](https://agentclientprotocol.com).

The participant path is the packaged `code4me2-agent`. After sign-in, the plugin verifies the hosted server and assigned study arm, installs the arm's pinned native agent (verified cache, or the exact GitHub Release download checked against its SHA-256), registers the study's ACP entry in `~/.jetbrains/acp.json`, and starts a private loopback authentication bridge. No bearer token or provider credential is written into the project. See [Participant setup](docs/PARTICIPANT_SETUP.md).

Goose and Codex remain explicit developer features. Enable them with the existing `code4me.developerAgents` development property and follow [the Codex development setup](dev/codex-acp-proxy/SETUP.md) where applicable. They are intentionally not installed, repaired, or reported as missing by normal participant setup. The remaining managed-distribution work is listed in [the managed-agent roadmap](docs/MANAGED_AGENT_ROADMAP.md).

### Building a participant ZIP

For a current-platform local test ZIP, run this from the plugin repository:

```bash
./buildzip
```

On Windows, run `buildzip.bat`. This one command fingerprints the current plugin and Python
runtime sources, reuses a cached packaging environment, runs both test suites, builds the native
runtime for the host platform, embeds it with a matching version and checksum, builds the plugin,
and verifies the nested runtime artifact. The final versioned path is printed when it succeeds.
Use `./buildzip --skip-tests` only for rapid local iteration; never distribute a skipped-test build.
Local ZIPs contain only the host platform runtime and are not participant release artifacts. That
embedded runtime serves only the ordinary non-study setup; a study installs its pinned agent from
the IDE cache or its Release (see [Participant plugin and study agents](docs/PARTICIPANT_RELEASE.md)).

Do not distribute a locally built ZIP; it is neither complete nor certified for participants.

Use the **Build participant plugin** workflow. It needs no runtime release: it builds the research proxy for all four platforms from the selected server source tag, runs `buildPlugin` with the study backend's origin, and verifies the ZIP with `scripts/verify-participant-artifact.py --agent-free` (four self-contained proxies, no bundled agent, no secrets or developer paths). Agent versions are released and assigned to studies separately; see [Participant plugin and study agents](docs/PARTICIPANT_RELEASE.md). Only the versioned artifact produced by that workflow is a participant deliverable.

### Publishing to JetBrains Marketplace

Pushing a stable `vX.Y.Z` tag runs `.github/workflows/build-participant-plugin.yml`.
The tag supplies `pluginVersion` (for example, `v0.0.2` builds version `0.0.2`);
`gradle.properties` remains the default for local development. The workflow builds
the native research proxies, runs plugin tests, builds and verifies the plugin ZIP,
publishes that exact ZIP to Marketplace, and attaches it to a GitHub Release for the tag.
Select a pushed server tag for the proxy sources; no server GitHub Release is required. The workflow
resolves that tag to one commit internally for all four builds. Before those
builds start, it checks the source files, starts the proxy from source, and runs
the full proxy test suite against the selected server contracts. Each platform
also tests ACP forwarding through its frozen executable outside the source tree.
Manual runs build downloadable artifacts only. Publishing to Marketplace and
creating a GitHub Release require a stable `vX.Y.Z` tag push.

Before pushing a release tag, configure these repository Actions settings:

- Secret `JETBRAINS_MARKETPLACE_TOKEN`: your Marketplace personal access token.
- Variable `CODE4ME_RELEASE_SERVER_URL`: the backend origin, either public HTTPS
  or `http://localhost:8008` for a backend running on each user's machine.
- Variable `CODE4ME_RELEASE_SERVER_TAG`: the pushed server tag whose
  sources are compatible with the current proxy. There is no default tag;
  select the tag you want. A tag can still be too old for the
  proxy; the compatibility tests reject it. This does not select a study's agent version.
  - **Minimum tag:** it must name a server tag containing
    `packaging/build_embedded_windows.py` (`runtime-v0.0.8-rc.1` or later), whose
    `packaging/requirements-runtime.lock` pins the same versions as
    `telemetry-acp-proxy/requirements-windows-bundle.txt`. Set it **before any `v*` tag**
    and before any pull request into `main` whose branch has no same-named server branch;
    an older tag such as `runtime-v0.0.7` fails every platform's build at
    "Validate and pin the server sources".
  - The variable also drives CI: pushes to `feat/windows-signed-python` and pull
    requests into `main` build from the server branch of the same name when one
    exists, otherwise from this tag. So merge the plugin pull request before deleting
    its server branch, or move the variable first.
- Optional variable `CODE4ME_RELEASE_SERVER_REPOSITORY`: defaults to `AISE-TUDelft/code4me2-server`.
- Optional secret `CODE4ME_RELEASE_TOKEN`: only needed to read a private server
  repository from this plugin repository's workflow. The current public server
  repository does not need it. This token is never packaged or used by participants.

Ordinary plugin tests and all four native proxy tests must pass before Marketplace upload. Marketplace and
GitHub publication are separate jobs: if only GitHub publication fails, rerun
failed jobs to avoid uploading to Marketplace again. Inspect a partially created
GitHub Release before retrying; the workflow does not replace existing releases.

The Marketplace entry with plugin ID `me.code4me` must already exist: JetBrains requires
the first upload to be manual. Updates still require Marketplace approval.
The plugin descriptor's description comes from the marked plugin-description
section in `README.md`; Marketplace uses it unless the listing overrides it.
Change notes come from the matching version in `CHANGELOG.md`, falling
back to `[Unreleased]`. Update these files before tagging; publishing does not rewrite them.
Screenshots are managed separately on Marketplace.

After committing and pushing the release changes, choose an unused version and run:

```bash
git tag -a v0.0.2 -m "Release 0.0.2"
git push origin v0.0.2
```

Set the server source tag before pushing the plugin tag. It must contain
`packaging/build_embedded_windows.py` (`runtime-v0.0.8-rc.1` or later):

```bash
gh variable set CODE4ME_RELEASE_SERVER_TAG --repo AISE-TUDelft/code4me2 --body YOUR_SERVER_TAG
```

For a manual build without publishing, select the server tag through `serverTag`:

```bash
gh workflow run build-participant-plugin.yml --repo AISE-TUDelft/code4me2 --ref test_draft \
  -f serverUrl=http://localhost:8008 -f version=0.0.3-test1 \
  -f serverRepository=AISE-TUDelft/code4me2-server -f serverTag=YOUR_SERVER_TAG
```

The pushed tag must point at a commit containing this workflow. Only stable `vX.Y.Z`
tags publish to Marketplace; prerelease tags and tags with leading zeros are rejected.
Manual builds also run IntelliJ plugin verification before uploading the ZIP.
Verification uses the build's IntelliJ 2026.2.2 rather than downloading other
stable/EAP IDEs. Gradle jobs cache dependencies and IDE artifacts; the first run
still downloads missing files. See `docs/PARTICIPANT_RELEASE.md` for cache scope
and offline local checks.

### Code Quality Standards
The project maintains high code quality through:
- **Kotlin Code Style**: Enforced through ktlint
- **Automated Testing**: JUnit-based test suite
- **Static Analysis**: Gradle Qodana plugin for code quality analysis
- **Documentation**: Dokka for comprehensive API documentation




## Adding New Modules

**1. Implement PluginModule Interface:**
Create a new module class that implements the PluginModule interface with:
- Module name and identification
- Data collection logic in collectData method
- Preference class specification (BEHAVIORAL_TELEMETRY, CONTEXTUAL_TELEMETRY, etc.)
- Preference list definition with keys, types, and descriptions

**2. Add to plugin.conf:**
Register your module in the configuration with:
- Unique module ID and class name
- Module type and description
- Enabled/disabled state
- Dependencies and submodules if applicable
- Register with an Aggregator

### Code Quality Requirements

- **Documentation**: Comprehensive KDoc for all public APIs
- **Error Handling**: Graceful degradation and proper logging
- **Performance**: No blocking operations on UI thread
- **Security**: No sensitive data in logs or debug output

## 📚 API Reference

### Core Plugin APIs

#### ModuleManager
Key interface for module lifecycle management:
- `getAvailableModules()` - Returns list of all available modules
- `collectData(request)` - Triggers data collection from all enabled modules
- `initializeModules()` - Initializes modules and their dependencies
- `storeModules(modules)` - Stores module instances for runtime use

#### ConfigService
Configuration management and module instantiation:
- `getAvailableModules()` - Gets module configurations from plugin.conf
- `getServerConfig()` - Returns server connection settings
- `getModelsConfiguration()` - Returns AI model configuration
- `instantiateModulesFromConfigs()` - Creates module instances from configuration


### REST API Integration

The plugin integrates with the Code4Me backend through these endpoints:

**Authentication:**
- `POST /api/user/authenticate/` - User login
- `POST /api/user/create/` - Account creation
- `GET /api/user/get/` - Current user info

**Completion:**
- `POST /api/completion/request/` - Request code completion
- `POST /api/completion/feedback/` - Submit completion feedback
- `POST /api/completion/multi-file-context/update/` - Update context

**Chat:**
- `POST /api/chat/request/` - Chat completion request

**Agent (ACP):**
- `GET /api/acp/capabilities` - Verify managed-protocol and database readiness
- `GET /api/acp/readiness` - Verify the signed-in participant's assigned runtime and provider configuration
- `POST /api/acp/grant` - Mint a short-lived, launch-scoped grant for the managed runtime
- `POST /api/acp/runs` - Idempotently create a managed run and return its immutable policy snapshot
- `POST /api/acp/inference` - Relay managed Chat Completions inference using the run's server-controlled policy
- `POST /api/agent/events/ingest` - Upload idempotent self-reported managed-runtime events
- `POST /api/agent/task` - Mint (or idempotently re-use) an `AgentTask` before an agent's first inference call
- `POST /api/agent/inference` - Relay endpoint the local proxy forwards third-party agents' (Goose, Codex) LLM calls through
- `POST /api/agent/task/{task_id}/close` - Close a task so the server aggregates its accrued token usage
- `POST /api/agent/task/{task_id}/telemetry` - Upload normalized trajectory telemetry for retained developer integrations

## 📚 Resources

- [IntelliJ Platform SDK](https://plugins.jetbrains.com/docs/intellij/welcome.html) – Plugin development reference
- [Gradle IntelliJ Plugin](https://github.com/JetBrains/gradle-intellij-plugin) – Build & run IntelliJ plugins
- [Kotlin Docs](https://kotlinlang.org/docs/home.html) – Language and standard library
- [HOCON Spec](https://github.com/lightbend/config#using-hocon-the-json-superset) – Plugin configuration format
- [ktlint](https://github.com/pinterest/ktlint) – Kotlin linter
- [TU Delft AISE Lab](https://malihehizadi.github.io/aise/) – Research group behind Code4Me
## 🙏 Acknowledgments

- **TU Delft AISE Laboratory** for research support and academic collaboration
- **JetBrains** for the IntelliJ Platform and development tools
- **Hugging Face** for AI model infrastructure and ecosystem
- **Kotlin Community** for the excellent programming language and ecosystem
