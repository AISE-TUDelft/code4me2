# Code4Me study setup

## Supported computers

The study release supports **IntelliJ IDEA 2026.3** (the current download) and **IntelliJ IDEA
2026.2**, each with **JetBrains AI Assistant 262.8665.344 or newer** (installed and enabled) on:

- macOS 15 on Apple Silicon or Intel
- Windows 11 x64
- Ubuntu 24.04 x64

WSL, remote development, containers, and Windows/Linux ARM64 are not supported by this release.

AI Assistant is a separate plugin on both versions: install it from **Settings > Plugins**
(Marketplace tab). Once it is installed, the **AI Assistant** tool window is on the right-hand tool
window bar (also under **View > Tool Windows > AI Assistant**); its chat is where you pick the study
agent.

Code4Me checks the AI Assistant requirement every time the study activates.
Without it the study cannot observe anything, so activation is blocked and the
status bar shows **Research: blocked** with the reason code
`AI_ASSISTANT_MISSING` (not installed or disabled) or `AI_ASSISTANT_OUTDATED`
(older than 262.8665.344) and the message *"Install and enable JetBrains AI
Assistant 262.8665.344 or newer from Settings > Plugins, restart the IDE, then
reopen the project."* Older AI Assistant builds on IntelliJ 2026.2 do not read the
agent registry at all, which is why the minimum version is enforced. Every AI Assistant
build for IntelliJ 2026.3 is newer than this minimum.

## Install and start

1. Install or update JetBrains AI Assistant (262.8665.344 or newer) from **Settings > Plugins**.
2. Download the versioned Code4Me ZIP supplied by the study coordinator.
3. In **Settings > Plugins**, choose **Install Plugin from Disk**, select the ZIP, and restart the IDE when prompted.
4. Join the study on the Code4Me website with the link or code from your study coordinator,
   and accept the study consent there.
5. Open the project you will use in the study.
6. Open **Settings > Tools > Code4Me V2** and sign in (**Login**) with the account you joined
   the study with. Code4Me finds your study, activates it for this project and registers a
   **Code4Me Research Proxy** entry for it. The status bar then shows **Research: active**
   once you work in the project.
7. Open the **AI Assistant** chat and choose the Code4Me entry for this project in its agent
   picker (see below).

### Choosing the entry for your project

Code4Me registers one entry per open project window, named after the project:

    Code4Me Research Proxy · <project name> (<short id>)

The project name is cut after 24 characters; the short id tells apart two windows of projects
with the same name. If AI Assistant lists several Code4Me entries (several project windows are
open), choose the one whose name shows the project you are working in. An entry of another
window refuses the chat with this message:

> This Code4Me entry belongs to a different open project window. Select the Code4Me Research
> Proxy entry matching this project.

Nothing is recorded for that chat. Start a new chat and pick the entry with your project's name.

The research activation path is the one authoritative participant entry. While a
study is active for your project, Code4Me does not register or offer the direct
**Code4Me Agent** entry: choosing **Prepare agent** (or the
**Prepare Code4Me Agent Session** action in the **Tools** menu) shows a redirect to the research
entry instead. A session started through any other entry, including AI Assistant's own agents,
is not observed by the study.

The first time your study starts, Code4Me downloads the study's agent runtime from the Code4Me GitHub Release and checks its fingerprint (SHA-256) before running it; later starts reuse the verified copy. Your network must allow HTTPS to `github.com` and GitHub's download hosts (`release-assets.githubusercontent.com`, `objects.githubusercontent.com`) at that first start. You do not need a Code4Me source checkout, Python, Node.js, Docker, or a model-provider API key. Your project may still require its normal compiler or build tools.

If your study runs Goose, the study provides the model access: Code4Me points
Goose at the study's server and hands it a study-issued credential at each
start. Your own Goose provider keys and `~/.config/goose` settings are not used
in a study, and the study's credential is never shown to you. When your study's
AI budget is used up, the status bar shows **Research: AI budget used up**: the
agent refuses new requests until the study team tops the budget up, while
research collection continues.

## Signing in and passwords

- Sign in once in **each** JetBrains IDE you use for the study. The sign-in is stored for that
  IDE only (for example IntelliJ IDEA), so another JetBrains IDE on the same computer asks you to
  sign in to Code4Me there too.
- Code4Me never needs your computer's login password. No macOS password, keychain or Touch ID
  prompt and no Windows administrator prompt is expected at any step. If one appears, cancel it
  and tell the research team.

## Idle periods, sleep and pauses

You never have to act to keep the study collecting. After a break, a laptop
sleep or an expired research session the plugin renews the session by itself
(the status bar briefly shows **Research: reconnecting…**) while the agent entry,
the collector and any queued data stay in place. If the study team pauses the
study temporarily, the status bar shows **Research: paused by the study team**
and collection resumes automatically. Only **Research: blocked** with the
message *"Sign in again to continue the study."* needs you: sign in again from
**Settings > Tools > Code4Me V2**.

## Repair and diagnostics

If the study does not become active, reopen the project, or sign in again from
**Settings > Tools > Code4Me V2**. If the status bar asks you to join or rejoin the study, or to
resume the study consent, do that on the Code4Me website, then choose **Prepare agent** on the
**Settings > Tools > Code4Me V2** page. If it asks you to install the agent your study requires,
install it, then choose **Prepare agent** there. If setup does not reach **Ready**, use **Repair
agent** on that settings page; during an active study that action reports the
research redirect instead of touching the managed entry. Restart the IDE after a
repair if the AI Assistant chat has already been opened.

When reporting a problem, include the Code4Me plugin version, runtime version, the IntelliJ IDEA version (2026.2 or 2026.3), operating system, CPU architecture, and the status message shown in settings. Do not enable extended ACP logging or share project contents unless the study coordinator specifically requests it.

## Developer-only surfaces

These paths are retained for development and are **not participant-ready** in
this release. They are gated, are absent from participant flows, and must never
be used for a study session:

- **Local development proxy** (`LocalProxyServer`): starts only when the
  developer `code4me.developerAgents` system property is enabled.
- **Goose runtime** (`GooseRuntime`) and the **vendored developer Codex**
  integration (`dev/codex-acp-proxy/`): not participant-ready.
- **Developer agents** (`prepareDeveloperAgents()`): a no-op unless
  `-Dcode4me.developerAgents=true` is set, and never run for a study-active
  project.

Study coordinators: distribute only the versioned artifact from the **Build participant plugin** release workflow. A ZIP produced by the ordinary Gradle `buildPlugin` task is a development artifact and must not be shared with participants.
