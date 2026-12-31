# Architecture

How Varro OpenJet maps upstream Varro onto the IntelliJ Platform.

## Reusing the webview

The port keeps the upstream browser UI and implements the IDE host in Kotlin:

| Upstream layer | This port |
| --- | --- |
| `src/webview`, Solid and Tailwind chat UI | Vendored browser sources |
| `src/shared`, protocol, domain types and helpers | Vendored for the webview; host behavior implemented in Kotlin |
| `src/extension`, VS Code host | Kotlin IDE integration, persistence, session orchestration and provider quotas |

The browser UI talks to its host through globals. Upstream's VS Code bootstrap installs this contract:

```js
const vscode = acquireVsCodeApi();
window.__initialWebviewState = initialState;
window.__initialTheme = window.__initialWebviewState.theme;
window.__sendToExtension = (msg) => vscode.postMessage(msg);
window.__vscodeWebviewState = { getState, setState };
```

Upstream host-to-webview traffic uses `window.postMessage`, which `src/webview/lib/bridge.ts` listens for. The JetBrains bridge delivers the same message events through `window.__varroReceive`.

`webview/upstream.json` selects the sync source and excludes upstream test files. Its current ref is `main`; `webview/vendor/UPSTREAM.json` records the commit copied by the last sync. Normal builds use that committed snapshot. JetBrains adaptations belong in the host and bridge; syncing replaces the vendored directories.

The bridge registers Varro host API version 1 before importing the UI. Metadata, detached-editor
capability, storage, native file paths, drag previews, and attachment presentation use typed adapter
options. `src/database-extension.ts` supplies the namespaced `openjet.database` context provider.
It translates native database updates and restored queues into Varro's generic context envelopes,
and reads the older database transcript format. Unknown captured envelopes remain readable without
the provider. No vendored files are rewritten during sync or transformed for host wording in Vite.

`npm run sync:check` verifies the vendored content hash recorded in `vendor/UPSTREAM.json`.
The upstream contract is documented in Varro's `docs/host-extensions.md`.

## File citations

File citations first use `POST /varro/citation-paths` for exact metadata checks, with bounded positive/negative caches and session-directory authorization. Missing names and relative aliases outside the root remain plain code. Validated links use `exact: true`, so a later deletion cannot redirect a click to a namesake. File citations carry their owning session and directory through `vscode/open`.
`FileReferences.kt` validates the requested range and authorizes the directory against
the open roots and current history scope. Nested folders and project worktrees require
fresh session records. Legacy non-exact open actions prefer an exact session-relative path, then a five-second, 20,000-entry
suffix search within that session, then its containing workspace. Discovery respects generated-directory defaults and JetBrains project exclusions. It does not search an
unrelated workspace for a missing citation. `EditorIntegration.kt` offers a native chooser
for ambiguous matches and selects the clamped, inclusive line range. Cancelling returns
`cancelled`, so the webview does not mark the citation unavailable. Markdown and HTML
links carry their decoded fragment separately from the path, preserving literal `#`
characters in filenames. The Markdown plugin previews headings. For `.html` and `.htm`
anchors, OpenJet opens the resolved file URL in the IDE's JCEF preview, separate
from the chat bridge. If preview is unavailable, OpenJet uses the registered editor.

## Schedules and quota continuations

`Schedules.kt` reads the V2 server-wide automation list with a 4 MiB response
limit. `SchedulesDialog.kt` uses native JetBrains controls instead of upstream's
VS Code editor webview. Each row shows the folder and last run separately from
the schedule status, so an active schedule can show a failed run. The composer
receives only folder-scoped counts of active schedules.
Polling is 30 seconds for visible chats, 5 seconds for the open dialog and
1.5 seconds while a listed job is running. Hidden chats skip reads. Controls
re-read the exact job before one mutation; active or running jobs cannot be
deleted. Each row carries the connection that supplied it. Reconnecting invalidates
pending confirmations and late control results, even if the URL and job ID match.
Polling and event-stream health changes keep controls on the same connection valid.
Missing routes and V1 remain explicit unsupported states.

`ContinuationPool.kt` shares `session-marks/continuations.json` with VS Code
and Varro Remote. Under the shared file lock, OpenJet imports the old project
journal once and retires it after saving. `QuotaContinuations.kt` shows and
runs only entries for this project's open roots. `RestProxy.kt` checks
fresh session location, model and agent, history, activity, permissions,
questions and the V2 inbox before preparing a Continue. Admission removes the
entry durably before sending, so only one host can send it. The session, failed
message and reset time must still match. A failed write delays only that entry
for 30 seconds. Preparation failures get three attempts, 30 seconds apart,
before the host reports the error and consumes the entry. Read-only preparation
can resume after reconnect. The host never replays an uncertain send.

`POST /varro/session/:id/retry` reserves or claims a retry against the last
message on the server. A clean assistant finish rules out a retry. A claim
names the reservation's `messageId` as `failed`. The host waits up to 20 seconds,
checks the last message again after waiting, then checks the due time under the
file lock with 50 ms tolerance. Hosts share three attempts at 5, 10 and 20 seconds.
A matching `unsent` spends that attempt. The budget starts over after a person's
prompt or when a new failure occurs at least 30 minutes after the last attempt's
`at`. Assistant progress leaves the budget intact.

Stop takes effect locally at receipt. The host waits up to 250 ms for the
shared write before interrupting. Projects poll every two seconds and read
the file before automatic queue claims. Retries, queued prompts, scheduled
Continues and V1 interrupted recovery check again immediately before the HTTP
POST. If the file is unreadable, the host withholds the send. If another app
stopped the chat during the POST, the host repeats the interrupt with the
original `hold` setting. V2 handles interrupted recovery itself.

With `hold: true`, Stop also ends related Ralph runs and parks queued prompts.
The queue journal records the Stop time as `heldAt`. A view can resume a
message only by returning that timestamp. Replaying the same Stop leaves a
resumed message alone. Revoking a lease prevents a pending POST but preserves
the completion record of a prompt already sent.

Automatic prompt IDs end in `VrAuto`. Their server events never clear a Stop.
The host records accepted user and queued prompts using the request time,
so a late response cannot undo a newer Stop. Starting or resuming Ralph
clears its manager's Stop. Each child checks cancellation before posting.

`OutdatedServiceMonitor.kt` separately inspects the private current-user default
service registration, authenticates only to its loopback URL and checks its HTTP
PID. It skips custom databases, attach-only connections and the connected
service. `OutdatedServices.kt` starts delayed background checks and cross-window
notice markers. Stop targets the process shown in the notification. It checks
the registration fingerprint, process start time, sole listener, account and
active sessions before SIGTERM. Discovery alone never grants normal server
ownership or restart rights. About remains read-only and always reports the
observation.

## Layout

```
webview/
  vendor/webview     vendored upstream src/webview
  vendor/shared      vendored upstream src/shared
  src/host-bridge.ts the JetBrains bridge shim
  src/project-storage.ts project-backed browser preferences
  vite.config.mts    builds into src/main/resources/webview/

src/main/kotlin/varro/
  server/            OpenCode process, transport, lifecycle, path identity
  host/              webview host, routing, IDE integration
  host/quota/        native HTTP, credential lookup, quota adapters and parsers
  store/             persistence
  settings/          settings model and UI
  toolwindow/        tool window
  actions/           IDE commands
  protocol/          JSON helpers
```

## Boot sequence

1. The user opens the **Varro** tool window. `VarroToolWindowFactory` asks `VarroProjectService` for a webview surface.
2. `WebviewHost` creates a `JBCefBrowser`, a `JBCefJSQuery` for the inbound channel, and a request handler for assets, then loads `http://varro.localhost/index.html`.
3. The request handler calls `WebviewHtml.render(...)` to generate the page shell with theme variables, the boot snapshot and the bridge primitive.
4. `src/host-bridge.ts` installs the messaging and per-view state channels, project-backed storage, and navigation and drag handling before importing the vendored entry point.
5. The webview mounts and sends `ready`.
6. `VarroProjectService` replays status, context, config and persisted state, then calls `ensureServerStarted()`.
7. `OpenCodeServer` probes health, adopts or spawns `opencode serve`, and opens the SSE stream.
8. The webview loads sessions, agents, providers and MCP status through `api/request`.

Server startup is lazy. Several projects can connect to one server. Automatic startup can be disabled while still allowing connection to an existing server.

### Shared Varro server ownership

`ServerOwnership` uses the same version-1 records as Varro for VS Code, with no OpenJet-specific
ownership namespace. Production records live in `~/Library/Application Support/Varro/servers` on
macOS, `%LOCALAPPDATA%/Varro/servers` on Windows, and `$XDG_STATE_HOME/varro/servers` on Linux,
defaulting to `~/.local/state/varro/servers`. A surviving legacy temporary-directory record remains
its process's coordination point. A configured-port filename can contain a different actual port.
Discovery verifies registrations under other keys and retains their original lease/marker/claim path.
Conflicting process registrations fail without rewriting either record.

`OpenCodeServiceRouting` keeps new managed V2 service registration under the shared
`servers/opencode-service/` directory. Only the child process receives that
`XDG_STATE_HOME`; configuration, authentication, and database paths are not moved.
Private service selection survives verified lease or marker restoration and stays
private through recovery. Startup waits for that registration's credentials and
matching PID/version before confirming ownership. Existing global services can still
be adopted before private selection, and V1 launches retain their original behavior.

The `.claim` stays held across spawn, listener confirmation and publication, as well as stop and
handoff operations. Lifecycle authority requires the sole listener PID, normalized executable,
process birth identity and current host lease. Failed inspection is not proof of retirement.
POSIX records must be regular files private to the current user. Writes use exclusive private
temporary files and atomic replacement. Corrupt or uncertain ownership records are retained.

`RegisteredConnectionVerifier` provides a separate read-only fallback for private lease credentials
or the `.credentials` companion. Within a three-second total deadline, the health route must reject
anonymous and incorrect-password requests before accepting the saved username/password and a
supported API family. Credential-only admission never rewrites old process evidence or grants
stop, restart, config repair or maintenance authority. Requests recheck at least once per second;
SSE reconnects force fresh verification. Endpoint or saved-record changes invalidate attachment.
Unconfirmable fresh launches can retain a private companion and detach their process handle instead
of claiming ownership. Startup restores private credentials before consulting the IDE vault.

Registered process exits trigger at most three recovery attempts. Followers wait one second before
rerunning startup, acquire the original launch claim before registration or health reads, and
compete under that claim if no owner replaces the server. External and credential-only connections
are never implicitly relaunched.
Background registration checks run every thirty seconds. A verified replacement triggers recovery;
failed inspection is logged without disconnecting an established connection.
An empty listener result while the registered PID remains alive is inconclusive,
not replacement proof. Startup and lifecycle operations still require a matching
listener. Credential-only startup schedules one private-registration recheck.
Fresh original PID, executable and birth evidence can restore ordinary ownership
recovery; changed records, replacement processes and PID-free companions cannot.
`VARRO_TEST_STATE_ROOT`, when set to an absolute path, isolates server records in its `servers`
directory and disables legacy server-record discovery. Unit fixtures can also supply a server-state
directory explicitly; they do not use production records.

Explicit V2 service discovery can recover lifecycle ownership after a CLI replacement changes
PID or port. The discovered credentials must match a private retired Varro lease, the executable
must match, and the sole listener's PID and birth identity must survive reinspection under the
original claim. Known foreign users are rejected; unknown account evidence is not same-user proof.
The authenticated V2 HTTP PID must match the OS listener, with `/api/status` fallback on unsupported 2.0.5 services.
Recovery publishes a new owner and drops obsolete injected configuration. Generic private-credential
attachment and PID-free companions remain read-only and do not rewrite ownership evidence.

Servers of another OS user, or whose owner cannot be verified, need [approval](server-ownership.md#connection-approval) before the first authenticated request. They are attach-only.

With automatic startup disabled and no managed process, the connection is attach-only. It uses the configured port and skips local service discovery, ownership recovery and CLI maintenance. Model routing reads the server's configuration, and summaries and usage reports use API history rather than local databases. Usage reports support up to 250 sessions through the API. File-based configuration, quota polling with local credentials, local CLI actions and local history import report that the action must run on the server host. Session permissions and API-backed Markdown transcript export remain available.

Attach-only V2 connections can read OpenAI subscription quotas using the active
OpenAI OAuth credential from the authenticated server's `/api/credential` endpoint.
This exception never reads the IDE's credential database, Codex files or environment
tokens, and never grants stop, restart or maintenance rights. Console/Go providers
also support server-owned limits on 2.2.0 and newer. Other attached
providers and V1 still report unsupported. Missing API support or a failed credential
read does not fall back to a local account.

## Component map

| Upstream | This port |
| --- | --- |
| `extension.ts`, `sidebar-provider.ts` | `host/VarroProjectService.kt` |
| `webview-session.ts`, `sidebar-provider-bridge.ts` | `host/WebviewHost.kt` |
| `webview-html.ts` | `host/WebviewHtml.kt` |
| - (VS Code serves webview assets) | `host/WebviewAssets.kt` |
| - (VS Code injects theme variables) | `host/ThemeBridge.kt` |
| `message-router.ts`, `sidebar-provider-actions.ts` | `VarroProjectService.handleMessage` |
| `rest-proxy.ts` | `host/RestProxy.kt` + `host/OpenCodeHostServices.kt` |
| `util/webview-message.ts` (`isAllowedApiRequest`) | `host/ApiRoutes.kt` |
| `context-provider.ts` | `host/ContextProvider.kt`, `host/TerminalService.kt` |
| `file-search-service.ts`, document providers | `host/EditorIntegration.kt` |
| `open-code-process.ts` | `server/OpenCodeCli.kt`, `server/OpenCodeProcess.kt` |
| `open-code-transport.ts` | `server/OpenCodeTransport.kt` |
| `server.ts`, `server-lifecycle.ts` | `server/OpenCodeServer.kt` |
| `shared/protocol.ts` (event parsing) | `server/ServerEvents.kt` |
| `shared/workspace-path.ts` | `server/WorkspacePaths.kt` |
| `util/opencode-request.ts` | `server/OpenCodeRequestScope.kt` |
| `util/opencode-path-aliases.ts`, `local-session-directories.ts` | `server/OpenCodePathAliases.kt`, `server/RealPaths.kt`, `host/LocalSessionDirectories.kt` |
| `commit-message-service.ts` | `host/CommitMessageService.kt` |
| `dictation-polish-service.ts`, `shared/dictation-polish.ts` | `host/DictationPolishService.kt` |
| `shell-title-service.ts`, `shared/shell-title.ts` | `host/ShellTitleService.kt` |
| `provider-limit-service.ts`, `provider-limits/` | `host/ProviderQuotaBackend.kt` and `host/quota/` |
| Workspace Memento stores | `store/VarroStore.kt`, `store/JsonJournal.kt` |
| Shared model preferences | `store/VarroModelStore.kt` |
| Model assignments | `host/ModelRoutingService.kt` |
| `prompt-completion-service.ts` | `host/PromptCompletionService.kt` |
| `followup-service.ts`, `followup-cache.ts`, `shared/followups.ts` | `host/FollowupService.kt`, `host/FollowupCache.kt`, `protocol/Followups.kt` |
| `file-lock.ts` | `store/NativeFileLock.kt`, shared by follow-ups and V2 annotations |
| `handy-integration.ts` | `host/HandyIntegration.kt` |
| `hex-local-api.ts`, `hex-phrases.ts`, `hex-recording.ts` | `host/HexLocalApi.kt`, `host/HexPhrases.kt`, `host/HexRecording.kt` |
| `wispr-integration.ts` | `host/WisprIntegration.kt` |
| `session-transfer-catalog.ts` and move handling | `host/SessionTransfers.kt` |
| Native session goals and kickoff projection | `protocol/SessionGoal.kt`, `server/OpenCodeV2Adapter.kt`, `server/OpenCodeV2Projection.kt`, `server/OpenCodeV2Events.kt` |
| Permission rules and review | `host/PermissionService.kt`, `host/ProjectPermissionConfig.kt`, `host/PermissionJudge.kt` |
| `permission-rules.ts`, `v1-session-rules.ts` and the session rule methods of `sidebar-provider.ts` | `host/SessionPermissionRules.kt`, `host/V1SessionRules.kt`, `host/SessionRules.kt`, `host/NativePermissionRules.kt` |
| Queued sends and Ralph orchestration | `host/QueuedDispatches.kt`, `host/RalphRunner.kt` |
| `attention-notifications.ts`, `native-notifications.ts` | `host/AttentionNotifications.kt`, `host/ProjectNotifications.kt` |
| Recycle bin and transcript export | `host/SessionTrash.kt`, `host/SessionTranscript.kt` |
| Session summaries and usage reports | `host/SessionSummaryService.kt`, `host/LocalSessionSummary.kt`, `host/UsageReport.kt`, `host/LocalUsageDatabase.kt`, `host/QuestionWait.kt` |
| Session cleanup, usage/timing archives and CSV export | `host/HistoryMaintenance.kt`, `host/SessionCleanup.kt`, `host/LegacySessionCleanup.kt`, `host/UsageArchive.kt`, `host/OriginalUsageTiming.kt`, `host/TranscriptArchive.kt`, `host/ArtifactCleanup.kt`, `host/UsageCsv.kt` |
| Offline database maintenance and diagnostics | `server/OpenCodeServer.kt`, `server/OfflineMaintenancePreflight.kt`, `host/DatabaseMaintenance.kt`, `host/AboutDatabase.kt` |
| `shared-marks-store.ts`, `pinned-session-manager.ts`, `todo-session-manager.ts` | `store/SharedMarksFile.kt`, `store/SharedSessionMarks.kt` |
| `prompt-admissions.ts` | `server/PromptAdmissions.kt` |
| `session-open-requests.ts`, opening another folder's window | `host/ProjectWindows.kt`, `VarroProjectService.revealReferencedSession` |
| Worktree file search, changes and skill deletion | `host/WorktreeGit.kt`, `host/WorktreeFilePicker.kt`, `host/WorktreeChanges.kt`, `host/SkillDeletion.kt` |
| `package.json` `contributes.configuration` | `settings/VarroSettings.kt`, `VarroConfigurable.kt` |

## Webview hosting

Each empty chat can subscribe to `starters/watch` for one workspace folder. `StarterContext` matches the path against IDE roots and reports recognized project markers, branch names and change status in `starters/update`. It runs Git only in trusted projects, compares the selected file with Git records without reading that file, and never sends a directory listing. These snapshots guide local draft suggestions and are separate from prompt context. Reloading or closing a view cancels its watch.

`server/setup` accepts a fixed action while the CLI is missing or the configured path is invalid. The IDE picker supplies the path. Clearing it requires confirmation. Detection checks the installed version before restarting and never reruns installation. Attach-only connections cannot change the local CLI through this flow. `server/restart/check` goes through `RestartCheck`, which restarts OpenCode, never forced, once no chat is running. It never sends a count of zero, because the page rejects one.

**Asset serving.** A `CefRequestHandler` on the browser's own `JBCefClient` intercepts the synthetic origin and answers from plugin resources. A custom CEF *scheme* would have to be registered before the platform initializes CEF, which a plugin cannot reliably order; a per-client request handler works against an already-running CEF and is plain JCEF API.

The synthetic origin gives dynamic `import()` a resolvable base URL. `webview.version` contains a bundle hash used for cache invalidation after updates. Browser cache storage is not the persistence backend. The bridge replaces `localStorage` with a project-backed implementation, and drafts use the separate per-view state channel.

**Messaging.** Webview to host is a `JBCefJSQuery`, injected as `window.__varroHostSend`. Host to webview uses `executeJavaScript` with ordered `window.__varroReceiveBatch` calls. The shim preserves the upstream individual `MessageEvent` contract. Shared broadcasts serialize once for all views. Drains use an eight-millisecond scheduling window, at most 64 messages and a 256 KiB character target per batch. Adjacent complete context, configuration, and editor-tab snapshots may replace each other. Events, commands, and acknowledgements retain their order.

Readiness and queue transitions share one lock. Before the UI's `ready` handshake, buffering is limited to 2,048 messages and four million characters. Overflow discards the incomplete stream and reloads from host/server state after the handshake. A ready view drains immediately under pressure; a single oversized response bypasses the queue. Reload and disposal invalidate pending drains.

Versioned entry assets and hashed chunks use immutable browser caching; HTML uses `no-store`. The build emits `webview.imports.json` for static entry dependencies. The host validates those paths and emits module-preload hints without modifying their hashed URLs. Dynamic diagram and highlighter imports remain lazy.

Markdown math uses bundled KaTeX and local fonts, without a CDN. CSS splitting is disabled so the shell's `webview.css` includes chat and math styles together. `WebviewAssets` serves the emitted WOFF2, WOFF and TTF assets with font MIME types and hashed-asset caching. The upstream screen-reader-dependent MathML optimization requires VS Code's theme identity attribute, which OpenJet does not set; JCEF retains the complete semantic math tree.

`link-integration.ts` handles unclaimed clicks and context menus after the transcript's own handlers. This prevents duplicate external opens and preserves the selection menu. It translates upstream's `data-vscode-context` into `host/link-context-menu`. `WebviewHost` offers to copy the URL, full file path, or quoted Markdown to the IDE clipboard. A link inside a blockquote offers both actions. Both layers validate the context, and copying never opens its target.

**Theme.** `ThemeBridge` derives `--vscode-*` custom properties from IntelliJ UI keys, the editor color scheme and the console ANSI palette. Theme changes update variables without reloading the page.

## Background notification state

`VarroProjectService` feeds workspace-scoped events and observed session metadata to one
`ProjectNotifications` instance per project. `AttentionNotifications` tracks pending requests,
live root-turn completions and batching on the EDT. This state is notification-only and does not
write session data or change permission handling. It survives webview disposal but ends with the project.

Permissions wait for `permission/reveal` or a 20-second fallback. Successful reply requests and
authoritative reply events remove alerts. Reconnect reads of `/permission` and `/question` use
mutation revisions so late snapshots cannot overwrite newer asks, replies or session deletions.
Completion alerts exclude failed, interrupted, child and blocked turns; terminal tool steps wait
for authoritative idle while the server is busy. V2 interruptions emit `MessageAbortedError`
before idle, so both unread markers and notifications distinguish cancellation from completion.

A fixed 300 ms batch window and five-second cooldown group delivery. Focus, scope and settings
are checked again before delivery. macOS also checks Cocoa window occlusion, including detached
windows. Desktop alerts use JetBrains `SystemNotifications`; a log-only notification group holds
an **Open chat** action. It opens the session in the project that sent the notification, using its existing conversation tab or the Varro tool window. JVM audio plays the bundled CC0 recording independently of banners.
If a chat's title is unknown, a desktop alert waits up to two seconds for it, and later events join the batch. Replies stay unread while nobody is looking: `ViewAttention` tells each view whether its project window is active and whether the IDE had input in the last 60 seconds.
Notification preferences use the IDE-local settings component and are excluded from shared settings.

`NotificationWindows` lets the window that has a moved chat's destination folder open announce it.
Each IDE window writes an empty marker with hashed names and its process ID under
`notification-windows/`, next to the shared settings. Markers of ended processes are removed.
JetBrains IDEs see each other's markers. VS Code windows keep their own.

Focus return expires only that project's IDE notification, once per transition,
without answering pending permissions or questions. Inter-project focus changes
are observed even when the application stays active. OS banners cannot be retracted
through `SystemNotifications`; retaining this transport is an accepted platform difference.

Other JetBrains plugins can call `VarroProjectService.getInstance(project).openSession(sessionId, directory)` and await the returned `CompletableFuture<Void>`. The directory is optional. OpenJet looks up the session and rejects a different directory or a chat outside this project's open roots. Only notification actions may also use the project's existing catalog or transfer grants for a worktree chat.

## Local dictation and server diagnostics

`DictationIntegration` validates `dictation/request` and replies with correlated `dictation/result` messages. One application-level guard covers Hex, Handy and Wispr Flow across projects and views. Selection takes the first running app in that order, then the first installed one. Each recording belongs to the view that started it. Other views show the microphone as disabled until it ends. Finish/cancel stays with the app that accepted capture. Concurrent status requests share the pending result; overlapping mutations are rejected rather than queued. Host revisions order observations across providers and discard stale callbacks. Both integrations discover standard installation locations and absolute PATH entries, use fixed arguments without a shell and require the app to be running already. The retired `dictationHandyPath` field is retained in persisted IDE settings but no longer used or exposed.

`HandyIntegration` retains its two-second command timeout, 64 KiB output bound and optional log watcher. `HexIntegration` uses typed, versioned JSON replies with a 1 MiB stdout bound, two-second status probes and twelve-second explicit command deadlines. Commands are `dictation start`, `stop` or `cancel`, never toggles or retries after uncertain delivery. Explicit captures poll once a second through recording/processing and stop at idle, after five failed observations in a row or at disposal. While Hex does not answer, or once the owning view is closed, any view may check or stop the recording. Windows managed-install pointers cannot escape the versions directory. Remote IDE hosts neither discover nor activate either app.

With a local Hex model, `HexRecording` streams audio from Hex's loopback API, and `HexPhrases` cuts it at pauses of 600 ms. A separate Hex child process transcribes each phrase, which arrives as `dictation/phrase`. If Hex cannot do this, the CLI commands are used, but never after a capture was requested. Audio stays in memory, requests bypass the IDE proxy, and errors never quote tokens or responses. Hiding, reloading or closing the view calls `DictationIntegration.release`, which frees the microphone. `ViewPresence` also refuses a start that was still queued when its page went away.

`WisprIntegration` runs on macOS only. Flow has no documented API, so OpenJet opens its hands-free links and reads only the active-dictation flag from Flow's `config.json`.

`IdeHostEnvironment` reads the public `IdeProductMode.isBackend` API reflectively on IDE 253 and newer. IDE 252 lacks that API, so it checks the current process's launcher arguments for that branch's remote and split-mode commands. Unavailable launcher evidence or a failed product-mode read disables dictation. The UI's remote-host flag and both native dictation guards use this same check.

`OpenCodeServer.readVersionInfo` refreshes read-only health and process diagnostics off the EDT, with a one-minute cache and a two-second health bound. The connected server's HTTP PID takes precedence over the registered process PID, so CLI wrappers and forwarded connections do not report the forwarding process. Local uptime is omitted when that PID differs from the local listener. Status tooltips and About display the PID when known. Changed connection generations discard late results; unhealthy refreshes clear the PID. Diagnostic PIDs grant no lifecycle authority.

## Persistence and recovery

| State | Owner and storage |
| --- | --- |
| IDE settings and shared model preferences | Application-level `VarroSettings` and `VarroModelStore`, in the IDE configuration's `varro-openjet.xml` |
| Session models, permission modes, plan state and project UI preferences | Project-level `VarroStore`, in the project's workspace file (`.idea/workspace.xml`). Earlier versions used the shared `.idea/varro-openjet.xml`, which is migrated on first load |
| Shared session read times | Application-level `SessionReadStore`, in the IDE configuration's `varro-openjet-session-reads.xml` (not roamed). Monotonic per-session timestamps from `session-read-state/update`, bounded to the newest 8,192. Every project window receives changes as `session-read-state/sync` and suppresses completion alerts the read already covers |
| Pinned chats, ToDo marks and Varro's recycle bin | Application-level `SharedSessionMarks`, in `session-marks/{pins,todos,trash}.json` under the shared native Varro state root, or under `$VARRO_TEST_STATE_ROOT`. Varro in VS Code reads and writes the same files |
| Drafts and view snapshots | `VarroStore.viewStates`, keyed by view ID, through `host/view-state` |
| Pasted images in unsent drafts | `DraftImageStore`, one file per view and draft under `<IDE config>/varro/<project location hash>/draft-images/`, at most 512 MB per project |
| Editor chat routes | `VarroStore.editorRoutes` |
| Queued dispatches, Ralph runs and recycle-bin entries | JSON journals under `<IDE config>/varro/<project location hash>/`, with project-store snapshots |
| Attachments | `<IDE system>/varro/attachments/<project location hash>/` |
| Follow-up admission, suggestions and dismissals | `followups/cache.json` under the shared native Varro state root, or `$VARRO_TEST_STATE_ROOT/followups/cache.json` for isolated fixtures |

Composer text is shared across root, child, New Chat and session-picker navigation
within one view and workspace. It stays in `view-state.ts`, not project-wide
storage. Older session-scoped drafts move into empty shared input; conflicting
text stays stored until it can be adopted without overwriting current input.
With **Unsent drafts** set to `perSession`, each session and New Chat has its own
draft instead. The webview names the selected draft through `composer/draft-select`,
and `DraftAttachments` returns that key as `draftKey` beside each attachment reply,
so a file read for one chat never lands in another.
Workspace switches and view IDs keep separate drafts. Clearing or sending input
does not restore it when returning to another session.

Session selection prefetches native todos alongside transcript loading and reuses
the result only for the same session, directory and todo-state generation. Reset
or directory changes cancel stale prefetches. A one-second post-transcript
deadline bounds the final native read. Restored todos skip entrance animation
while the transcript hydrates. The V2 adapter reads newest-first native history
and ignores streaming, malformed or non-tool todo entries.

`FollowupService` shares pending inference across project chat surfaces and checks the latest completed Build response, parent prompt and idle status against server history. Only an explicit live-turn request can start stateless inference. Cache-only history reads never generate. Opening probes with `cacheOnly: true` also never join local pending inference or wait for another host's pending admission, even when `allowGenerate` is true. Completed cached actions still require current server history. A persisted claim precedes inference, so reloads, model changes, failures and cancellation cannot bill the same turn again. Native owner-directory locks coordinate with other IDE processes and Varro's TypeScript host. Atomic replacement retries bounded Windows sharing violations without deleting committed state. Only the latest 512 presentations retain generated text; admission does not expire. Dismissal and the next accepted prompt erase old generated text while retaining admission. OpenJet has no legacy workspace follow-up cache to migrate.

Follow-up settings are application-only, with optional cross-IDE sharing through `SharedCoreSettings`. Requests preserve the session model and reasoning unless a model override is set. Inference has a 30-second total deadline and no helper-session fallback. The server stores clicked-action labels in native message metadata, separate from delivery mode, for history, direct-message and inbox projection. Logs exclude conversation text and provider error bodies.

V2 may reject a follow-up before the base location has loaded its models. Only an exact model lookup failure permits one more attempt. The host waits up to five seconds for that model in the base catalog and rechecks the turn, model and server before resubmitting. Provider failures and uncertain requests never trigger a retry.

`project-storage.ts` serves synchronous reads from the boot snapshot and mirrors writes through `host/storage`. The host broadcasts changes to other views. `VarroStore` broadcasts session model and permission-mode changes through selection listeners. `VarroModelStore` uses an application message-bus topic to sync model preferences across projects.

Model preference updates merge each view's changes against its base snapshot. Explicit catalog removals persist in `removedModels`, so refreshes and stale chat views do not restore models the user removed.

Legacy browser session selections migrate into the project store before boot snapshots are built. Legacy project model preferences migrate into the application store only if shared preferences have not been established.

`SessionSelections` persists access mode, agent, model and reasoning under OpenCode's `metadata.varro` object. Writes set `schemaVersion: 1` and merge `permissionMode`, `agent` and `model`, preserving workspace scope and unrelated metadata at both levels. The stored model uses `provider`, `model` and an optional reasoning `variant`. The bridge and local stores still use `providerID` and `modelID`. Replacing a model without a variant clears the previous reasoning selection. A slow session read can return after a newer selection was confirmed, and V2 does not advance `updated` for metadata writes, so `ReadOrder` numbers each request before it is sent and older reads are ignored. Before it changes a session's rules it records the session in `PermissionModeFallbacks`, a journal on disk. The session counts as `default` until OpenCode confirms the rules and the mode, because V2 applies the rules first and the mode is saved separately. If that confirmation fails, `PermissionModeRecovery` installs the rules that ask, after 5 seconds and then at growing intervals up to 5 minutes, or at once after a reconnect.

The composer follows each agent's configured model and remembers per-agent
choices within its browser instance. Editing a prompt starts with that prompt's
original agent. The V2 catalog merge retains the native resolved model and
reasoning variant when an agent configuration omits its model.

Plan menus can prepare an editable implementation prompt or hand the plan to a
new chat. Revised V2 plans use the existing bounded side-question generation
route for a consolidated Markdown attachment. Handoff markers are keyed by plan
message in project browser storage, separately from skipped-plan session state.

The view snapshot also holds a prompt that is being sent, with its message ID, until
OpenCode confirms it. After a restart the page looks for that ID in the chat's history.
If the prompt did not arrive, its text and files return to the composer.

`OpenCodeApiCapabilities` reads optional archive and saved-permission PATCH fields from the connected server's OpenAPI schemas. `OpenCodeV2Adapter` uses native boolean archive writes when available and keeps local fallback annotations intact. Native archive state, including an absent timestamp after restore, overrides stale local archives. Reads never migrate sessions. `ServerEvents` forwards archive/restore events for the webview's guarded header refresh.

`OpenCodeSavedPermissions` tracks observed allowances only after acknowledged Always replies. V2's native approvals persist in the database; they are not temporary server memory. Its project-checked list separates observed approvals from `untrackedRules`, whose origin is unknown. Unknown rows are never adopted or edited, but explicit user-confirmed removal is available. Mutations require a fresh validated list and the same URL, API version and connection generation. Removal succeeds only after another list proves that exact ID is absent. Cached observations carry a stale warning and cannot authorize mutations. `ServerMemoryPermissionStore` records native IDs immediately after approval in `VarroStore`, scoped by server URL, API version and project. Host reloads retain those links, including other clients' edits. Reconciliation discards removed IDs and never adopts a replacement just because its scope matches. Edits require advertised support and a matching acknowledgement. Legacy V1 restart-only observations stay in memory and clear on protocol reset. These links remain separate from session and config rules; storage failures do not turn successful approvals into failed replies.

```json
{
  "metadata": {
    "varro": {
      "schemaVersion": 1,
      "workspaceScope": "folder",
      "permissionMode": "auto",
      "agent": "build",
      "model": {
        "provider": "openai",
        "model": "your-model-id",
        "variant": "high"
      }
    }
  }
}
```

Session reads and events restore valid nested metadata into the local stores and broadcast changes to open views without patching the session or changing its timestamp. Missing or invalid fields retain local and history-based fallbacks. The old top-level selection fields are not read or migrated, matching upstream. Writes share locks across views and publish confirmed selections only after OpenCode accepts the update. Access-mode updates save rules and metadata together; preconfigured sessions save metadata without appending rules again.

`PromptAdmissions` orders each session's prompt admissions and interrupts, shared by every view of a project. Stop waits for admissions already on the wire and withholds sends still being prepared, which fail with `Stopped before sending.` so the page can restore the text. `session/send-pending` tracks a prompt while the page prepares it.

`QueuedDispatches` journals admission before sending and reconciles dispatches with OpenCode history after reconnecting. It does not automatically retry ambiguous sends. `RalphRunner` journals orchestration state and reattaches when the server becomes available. `SessionTrash` records a session tree before archiving it; restore unarchives it, while permanent deletion removes it from OpenCode. Recycle-bin retention is 7 days, with expiry processed when the bin is listed.

Expiry also keeps a chat that has OpenCode side threads, because deleting it would delete them unseen. The user can still delete it from the bin.

Permanent deletion and expiry retain the recycle entry until OpenCode returns `true` or a follow-up session read returns 404.

Before automatic expiry, OpenJet checks tree membership and each session's archive and update timestamps against the records returned by archiving. If another client changed the tree, OpenJet drops its recycle entry without deleting the sessions. Failed reads leave the entry available for a later check. Automatic expiry never deletes a session without recorded post-archive timestamps, so these entries stay in the bin until the user deletes or restores them:

- older multi-session entries recorded before post-archive timestamps existed;
- entries from a recycle that failed or was interrupted before every session was archived;
- sessions whose archive response lacked the session ID, `time.updated` or `time.archived`.

## Model and permission controls

`VarroModelStore` merges `providerLimitPins` per provider so stale views cannot undo another view's rename, pin or removal. `PinnedProviderLimits` polls the current workspace's provider catalog and provider-wide quotas every 120 seconds through the existing `ProviderQuotaBackend`, including with no open chat. Native status widgets read snapshots without waiting on HTTP, rotate every 15 seconds or show all, and exclude providers selected in ready, visible chat views through `commands/state.modelVisible`. Provider order and hidden-model policies match the browser list. Connection generations and disposal reject late polls; model-specific or foreign-workspace quota updates cannot replace provider-wide summaries. This reuses the existing project-local quota coordination, not upstream's separate cross-host coordinator.

OpenJet stores model assignments in global OpenCode configuration. The Models menu writes `small_model` on V1. On V2, **Use for session titles** writes `agents.title.model` for a new configuration and edits an existing native or legacy assignment in place. Clearing the native assignment keeps an empty `agents.title` when needed to mask a legacy value in the same file. Commit-message, review, auto-approve and prompt-completion model assignments update `VarroSettings`. Routes ignore a `#variant` suffix when matching Models chips.

`Walkthrough` and `WalkThroughChangesAction` port upstream's changes walkthrough. Git capture shells out like commit-message generation and includes bounded untracked-file patches. Staged and unstaged changes are captured separately, each at most 4 MB of diff, and unstaged capture refuses more than 4,096 untracked files. A scope over a limit is never truncated or offered in the scope popup. If only the other scope has changes, OpenJet names the limit and asks before walking through that scope alone. The review model, or the sidebar chat's exact `commands/state` model selection, sizes the digest from `/config/providers`; tests and docs are omitted first and an oversized diff is refused before any request. Generation uses V2 one-shot generation with purpose `walkthrough` and opens a Markdown preview. The report has no file links, because JetBrains Markdown previews cannot open upstream's `vscode://` links.

`PromptCacheObserver` learns from live V2 model steps and validated history samples. `PromptCacheLearner` stores observations in the application-level `PromptCacheLearningStore`, deduplicating samples sent by multiple views. The host publishes `promptCache/learned`; the webview combines it with the model's `cache.ttl` and provider defaults for expiry estimates. The observer skips samples when OpenCode's effective config has `warming` enabled, because native keep-alives can renew a cache without a visible request. OpenJet does not write `warming` or schedule its own keep-alives.

`SharedSessionMarks` keeps ToDo marks with the time each was set. `session.next.prompt.admitted`, a newer user `message.updated` or `session.deleted` clears a mark, and `todo-sessions/sync` publishes every change.

Prompt completion uses V2 provider/config catalogs and credentials read through the selected authenticated server. Credentials never reach the webview or come from a local database. The host admits only checked provider packages with a resolved API key and HTTPS or explicit loopback HTTP endpoints. It chooses the lowest advertised reasoning effort, strips tools and competing output budgets, and makes one non-streaming inference request with an eight-second total deadline. Catalogs are cached for thirty seconds by server and directory; credentials refresh on every request. Refresh, authentication and config events invalidate the cache. Response bodies are bounded, redirects and retries are disabled, and errors never expose arbitrary provider bodies. Autocomplete never creates helper sessions. The host and browser both remove duplicate completion separators when the draft already ends in whitespace, preserving intentional line breaks and partial-word continuations. Legacy helper metadata or exact helper titles plus deny-all rules keep older Varro utility sessions out of catalogs and notifications.

`SessionTransfers` persists at most 512 server-bound summaries in the originating project's store. A verified move updates the local link and publishes `session/transferred`, without patching the server session. Stale durable move events cannot reopen an obsolete destination, and older catalog snapshots cannot undo a confirmed move. `SessionLocations` verifies the retained session's canonical ID, project and exact directory through an open origin. Non-Git destinations and unavailable worktree metadata do not block that verification. Failed verification keeps the conversation read-only. Verification never loads destination configuration, and it runs outside the `SessionTransfers` monitor so catalog and routing reads never wait on it. The grant belongs to the retained conversation and, through `SessionGrants`, to the subagents it runs in that exact destination. It does not widen history scope, authorize unrelated sessions in the destination or grant filesystem access. Reads use the destination scope without activating that folder. Status snapshots also poll retained destinations so a folder-scoped omission cannot erase their activity.

`SessionGrants` derives per-session access on every check. A visible link whose destination is verified grants its own session. A descendant inherits the nearest linked ancestor's grant only while its own known location is that destination; an ancestor in an open root ends the walk, so its children elsewhere inherit nothing. Hiding or losing a link, failed verification, a reconnect or a closed origin root revokes every child too. Parents come from complete session records in events and REST responses. Missing ancestry is learned from canonical unscoped session reads, at most eight per walk and only for directories a visible link names, so unrelated server traffic never triggers reads. Concurrent walks share one result, and an unrelated result is remembered for 60 seconds. A failed read, the read bound or a connection change is inconclusive, never unrelated. Session requests without a directory use the grant's directory, writes to a subagent also require its moved conversation to be writable, and permission or question replies for granted sessions are sent in their own location. Directory-less `/permission` and `/question` snapshots add requests from each verified destination for granted sessions only, excluding hidden or recycled lineages; an inconclusive ancestry rejects the snapshot, because the webview treats an omission as resolution.

`GET /varro/session/:id/location` returns the canonical directory, verified worktree flag and optional project directory for the worktree merge/migrate prompts. V2 catalogs share a short-lived inventory read per project for presentation-only Git icons. That cache never authorizes execution. Merge and migrate actions submit ordinary permission-controlled prompts without consuming the composer draft; the host does not execute Git itself.

`POST /varro/session/:id/terminal` and `/files` reread and authorize the session's folder in the same way, then act on that folder only. The first opens a shell there. The second opens `WorktreeFilesView`, a tool window hidden until it is needed, which lists one folder outside the project. While visible, it checks the modification time of the folders the user has expanded once a second, because the IDE can report changes outside the project late. Its toolbar finds files through `git ls-files`, changed files first, and reveals the file open in the editor. `/changes` opens the folder's uncommitted changes against `HEAD` in the IDE diff viewer. It does not use the Commit tool window, which would need the worktree added to the project's shared VCS mappings. Failures return to the chat. Attach-only connections refuse all three.

On OpenCode V2, worktree group menus offer **Remove worktree…**. The webview archives the group's root sessions, then calls `DELETE /varro/session/:id/worktree`, and restores the archive flags if removal fails. The host rechecks the session's location and authorization, rejects a worktree that is open as a root of this project, asks OpenCode to refresh its saved worktree inventory and verifies the Git worktree against a fresh read. It closes the Worktree Files view of that folder and then removes it through OpenCode's worktree API with `force: false`, so a worktree with uncommitted changes is kept. V1 servers are refused because their worktree API force-removes the folder and deletes its branch. List reads never refresh OpenCode's saved inventory. When a view loads or the project's IDE frame is activated, the host asks OpenCode to reconcile each open Git root's worktrees, at most once every 30 seconds per project. OpenCode reports changes with `worktree.updated`. The host then drops that project's cached inventories and reloads only views that had read them, so a worktree deleted outside OpenCode loses its label. Opening a destination uses an explicit `session/open-transferred` or session-bound `vscode/open-folder` action, a fresh location check and a locally available folder. The folder opens in a new IDE window. Attach-only connections do not translate remote server paths into local projects.

`POST /varro/session-transfer/hide` saves a per-origin list preference and broadcasts `session/catalog-invalidated` to every project view. An optional directory must be an open project root. Hiding never deletes or archives the conversation, hides its destination, changes its timestamp or revokes history access. Persistence must succeed before the preference becomes visible. Catalog pages and direct session reads retain `hiddenOrigins` and the scoped `hidden` flag so stale browser state cannot restore the origin link. Later moves preserve those preferences.

Every pin and ToDo change rereads its shared file under a cross-process lock and replaces it atomically. `SharedSessionMarks` then notifies each `VarroProjectService`, which broadcasts `pinned-sessions/sync` or `todo-sessions/sync` to every view, so a timed-out RPC cannot leave another view with an obsolete order. Changes by other processes are picked up every two seconds and when a view loads. A file that is damaged or has an unsupported version is never replaced.

Each removal is recorded with its time, up to 10,000, so a project that migrates its older saved marks later cannot bring removed ones back. `VarroStore` keeps those older marks, still shown, until the import succeeds.

`SessionTrash` also lists the chats Varro moved to the shared bin when the open roots or the history scope cover them. Every list hides them. Restoring one removes its entry, because Varro does not archive binned sessions. Permanent deletion first checks the root's project, folder and creation time on the connected server, since another server can own the chat, and holds the bin's lock until OpenCode confirms. OpenJet never expires these entries, and its own seven-day bin stays private to the project. Single and bulk deletion name each entry by the time it was moved to the bin, so a stale list cannot delete a chat that was restored and moved again.

`LocalSessionSummary` reads V1 or native V2 history in a read-only SQLite snapshot. `LocalV2SessionSummary` validates stored-part schemas, ownership and ordinals, then appends inline content after stored parts. It retains only summary metadata, context character counts and file-change inputs, not transcript text or tool output. Text, tool output, attachments and progress logs are measured or dropped inside SQLite, so they neither enter the JVM nor use the byte limit. Character counts and each session's latest input-token count produce `nestedContextBreakdown` without retaining large bodies. Reads have a two-second deadline and limits of 10,000 sessions, 100,000 messages, 250,000 parts, 64 MiB per row and 128 MiB total data. The root reads first within one shared budget; a subagent that does not fit loses its history but keeps its token snapshot, and the summary reports `historyLimit: "subagent"`. After a size failure of the root, local reads of that session are skipped for five minutes. Forks, staged reverts and malformed/oversized histories fall back to the API. Mixed storage on older or unidentified servers also uses the API because pre-2.2.6 hydration differs. V2 never substitutes a legacy namesake. Attached servers remain API-only; a V2 session metadata read keeps shared pause annotations authoritative.

`GET /varro/session/:id/reference` resolves pasted session IDs through an already-open
root with a five-second deadline and bounded response. It returns only the ID, title,
directory and an external flag. Hidden helpers and recycled session trees cannot be
resolved. Lookup does not load the destination's configuration or grant catalog,
event or mutation access. POST repeats the lookup before opening the local folder
in a new IDE frame. With `reveal: true` in the body it also opens the chat: in this
window if its folder is an open root, otherwise in the window of its folder. That
window checks the session's current folder again before showing it. Attach-only
connections cannot open remote paths as local projects.

`SessionRules` owns every write to a session's rule list: mode changes, approvals and edits from the Permissions screen. It shares its per-session locks with `SessionSelections`, so neither can overwrite the other's metadata.

- **Layers.** The list holds the mode's rules, then the user's own. `SessionPermissionRules.split` is the only place that separates them, by content or by the start recorded in `metadata.varro.permissionRulesStart`. A mode change keeps the user's denials and resets their approvals.
- **V1 appends.** V2 replaces the list, but V1 adds each update to it and copies old denials into new subagents. When a save removes a denial or an `external_directory` rule, `V1SessionRules` replaces the list through an empty `noReply` message and then deletes that message. The new rules are first stored in `metadata.varro.permissionRulesReplacement`, so a failure or restart can finish the change. `OpenCodeTransport` drops the event for that message.
- **Sends wait.** `RestProxy` and `RalphRunner` call `prepareTurn` before every prompt or command. On V1 it finishes any open replacement and removes agent rules that a change to Default left behind, because they would apply to whichever agent runs next. If a running turn blocks this, it retries for up to 10 seconds outside the lock, then fails the send. V1 before 1.18.15 never answers a message whose ID is older than the last reply, so a held message fails with `HeldBeforeAdmissionException` and its sender renews the ID.
- **V2 Auto keeps denials.** Auto starts with `* -> ask`, which on its own lifts every configured denial. `AutoPermissionRules` therefore stores the denials that all agents share after the Auto rules, behind a `varro_auto_v1_<count>` marker. Only `OpenCodeV2Adapter` knows about them: it adds them on create and update and removes them from every session it returns. `prepareTurn` saves the Auto rules again before each send, so config changes apply. OpenCode can list agents before it has added the configured rules, so the adapter waits up to 20 seconds for them. If it cannot read them, the save or the send fails.
- **V1 server approvals.** V1 checks its server-wide approvals after all session rules. When an `always` reply would override a session denial, `RestProxy` adds the approval to the asking session and replies `once`.

`ProjectPermissionConfig` writes project rules to an existing `opencode.jsonc`, otherwise `opencode.json`. It edits only the effective permission property, preserving unrelated JSONC comments and formatting. Permission and provider-policy writers share per-path locks, prepare an atomic replacement, and reject a file changed externally before replacement.

Scoped Always Allow approvals resolve the owning session before reading pending permissions. An explicit directory must match the session's directory, and the pending permission must belong to that session. V2 reviews may replace only the resource patterns, with 1-50 nonempty strings of at most 2000 characters. The action and request ownership remain server-authoritative. Session rules and project configuration writes use that owning directory, including sessions in other content roots or repository subdirectories. Project and V2-only global config approvals reply once, so the config is the standing grant and deleting it does not leave database approvals behind. V1 retains its existing project `always` reply and temporary server-memory scope. Attach-only connections support session approvals but cannot write project or global files.

`GlobalPermissionConfig` edits only the last global `config.json`, `opencode.json` or `opencode.jsonc`, creating `opencode.json` when none exists. Project/global permission writers preserve comments and unrelated settings, use native arrays for new V2 configs, and retain existing legacy syntax. Native arrays allow URL-specific WebFetch patterns; legacy scalar-only fields keep their restrictions. Canonical paths coordinate local writers, owner-directory locks serialize permission writers across processes, and dirty documents, changed targets or concurrent file edits reject the save. Saving permissions never restarts or disposes a V2 instance holding a pending request.

Only ready views can own automatic permission handling, with the tool window preferred over editor views. Hidden editor views retain their JCEF document, events and requests but cannot own automation. Hiding, reloading or disposing an owner transfers its lease. `RestProxy` checks the current view and lease before judging or sending automatic replies, including subsequent transport requests. Manual replies remain available without a lease. A non-owner retains actionable prompts and tells the owner to reconcile them; rejected stale leases leave requests pending without a chat-wide error.

`PermissionJudge` handles known read-only tools locally and can review other requests through a hidden child session with tools denied except structured output. It asks on invalid responses or review failures. The model selection checks the configured judge model, OpenCode's `small_model`, then a supplied fallback.

Before other Auto reviewers, V2 requests are checked against the rules of the agent that asked, read in the permission-owning session's directory. Its assistant message names the agent. The last matching rule decides. `deny` rejects any tool. For shell and custom tools, an `allow` that names a tool or server, or scopes the shell command, approves the request, and an `ask` exception to a config allowance goes to the user. Allowances of other built-in tools still need a review. Ordinary ask-by-default and unconfigured resources continue through the reviewers. If the rules cannot be read within two seconds per request, the user decides. If the agent is unknown, config alone decides, and a grant needs every agent to allow it.

The host checks the requesting assistant message against the resolved agent permissions from `/api/agent`. If the requesting agent is unknown, every agent must allow the request. Failed configuration checks ask the user. Effective configuration concatenates native permission arrays across sources. `NativePermissionRules` skips redundant project or global grants without crossing later overlapping ask or deny exceptions.

Auto mode selects at most one decision reviewer before the chat model. A `typesafe/<model>` route
uses the TypeSafe client and the existing password-safe or environment credential; other routes go
to `NativeDecisions`, which uses the server's base config and credentials. Endpoint and catalog
discovery are bounded to five seconds. The decision reviewers share their questions and
probability gates. Failures fall back to the chat judge; `ask` is terminal.
The saved route stays under `chatAutoApproveDecisionModel` for compatibility with shared settings.
An existing native selection takes precedence over the legacy local Jev opt-in; an explicit
selection or clear replaces that opt-in. The experimental Models section is an IDE-local toggle.

`PermissionReviewPolicy` bounds rejection feedback to 500 characters before sending it to a
reviewer and keeps the 20 most recent valid decisions. The reviewer treats feedback as evidence
of intent and checks alternatives independently. The rejection guidance added to chat prompts
has default, custom and off modes and is read only from IDE settings. For managed V1 launches,
the temporary config defaults `experimental.continue_loop_on_deny` to `true`. V2 uses the server's
own continuation behavior.

On OpenCode 2.2.0 and newer, native chat catalogs are authoritative. Config fallback cannot restore
non-chat models or unavailable providers, or replace server-projected model limits. Older V2
retains custom model fallback but skips explicit non-chat types. Config source labels and deny
filters still apply. Session catalog responses omit private `generationTiming` annotations without
changing their stored transcript data.

## Session summaries and usage

`SessionSummaryService` tries local SQLite history through `LocalSessionSummary` and can fall back to REST. `SessionSummary` computes session-tree token totals, duration and file changes, including edits by subagents outside the root diff. REST reads accept up to 256 MiB for the root and 16 MiB for each subagent; `HistoryProjection` drops attachments and file bodies while reading and keeps at most 16 MiB. An oversized root returns only the diff's file counts with `historyLimit: "session"`. Oversized histories are not read again for five minutes. `UsageReport` reads retained cross-project history through `LocalUsageDatabase` without starting OpenCode, with a bounded REST fallback when local history is unavailable. The fallback reads up to 256 MiB per chat within two minutes. With `historyUsageOnly`, `HistoryProjection` also drops text and tool bodies, so at most 16 MiB of usage records stay in memory. A chat beyond a limit, or one that cannot be read, makes the report say that its totals are incomplete.

Usage tables use compact token counts and compute cache rate from summed cache-read tokens divided by summed input, cache-read and cache-write tokens. Output and reasoning tokens do not enter that rate. CSV exports retain exact counts.

Usage-report windows include Yesterday, from the previous local midnight up to
but not including today's midnight. Calendar dates, not a fixed 24-hour subtraction,
handle daylight-saving transitions. Local SQLite, preserved statistics and REST
fallback records pass through the same bounded-window aggregation. Undated native
usage remains separate and is never assigned to Yesterday.

Configured V2 agent catalogs preserve native resolved permissions when the
configuration omits or nulls its permission list. An explicit empty native list
still overrides the resolved rules. Missing permission data stays absent rather
than becoming a fabricated empty list, so the composer can show only the agent role.

`GET /varro/session/:id/followup-usage` verifies the canonical session and open-root or retained-transfer scope before reading native inbox/history. `OpenCodeV2FollowupUsage` reads at most ten 200-record pages and 8 MiB, returning only prompt identities and usage totals. Persisted delivery order groups prompts admitted before the same assistant step. Compaction is excluded, retried step identities count once, and absent usage stays missing or active rather than becoming recorded zero. Idle settles unfinished records; truncated oldest boundaries remain uncertain. V1 reports unsupported. Reads never generate, admit input or modify session state.

V2 pause markers live in `metadata.varro.pauses`, backed by the shared per-session annotation files. `SessionPauses` caps work periods at these markers in summaries and usage reports. REST summaries read current session metadata, and local usage reads V2 annotations alongside database records.

`CommitMessageService` probes `/openapi.json` on V2 and prefers `/api/experimental/generate/text`, using the legacy `/api/experimental/generate` path only when the canonical path is absent. It uses the existing helper-session flow when the operation is absent or the server rejects the selected model before generation with the exact 400 unavailable or 404 model-not-found result. Provider errors, malformed replies and ambiguous failures do not trigger a second generation, including through the alias. `DictationPolishService` follows the same rules. It never logs the dictated text, stops after 90 seconds and rejects output that is empty or much longer than the dictation. `ShellTitleService` describes running commands and has no helper-session fallback. All views share one request per command, which ends after 15 seconds. It removes recognized credentials first and never logs the command.

## Authorization boundary

`ApiRoutes` implements the route allowlist corresponding to upstream's `isAllowedApiRequest`. Each route states its methods and accepted query keys, because several OpenCode endpoints change scope based on query parameters. Validation checks encoded path segments, so `%2f` cannot insert a separator into a captured ID.

Two request kinds share the channel:

- Paths under `/varro` are the host's namespace. Handlers use IDE state, stores, local history and OpenCode requests as needed.
- Everything else is forwarded to OpenCode after the allowlist approves it, except the host's deferred-content reads described below.

`POST /varro/copied-selection/match` matches pasted text against the selected saved workspace editor or, for plain-text clipboard content, available open-terminal output. Reads run on the EDT and do not change the clipboard. Matching files return line-range attachments; unsaved selections remain plain text.

`GET /varro/model-pricing` requires `providerID` and `modelID`. `ModelPricingCatalog` fetches public API rates from models.dev through the IDE HTTP client and caches the catalog for one hour. The model picker uses these rates when available and falls back to OpenCode's model costs if the catalog request fails. These are per-token API prices, not subscription charges.

`GET/POST /varro/mcp-defaults` reads and edits file-based global/project MCP defaults through `McpDefaults`. It preserves JSONC comments, connection settings and V1/V2 flag conventions. V2 project overrides copy the complete server entry; choosing the inherited value removes only redundant copies. Distinct project connections and overrides in another project config are never silently deleted. Atomic writes reject concurrent disk changes and unsaved IDE buffers. Defaults can be saved during running/retrying work or pending permissions/questions, including work in other projects. Only runtime reload waits for a successful server-wide idle preflight. The server retries deferred reloads on its 30-second maintenance tick. Global changes reload V2 locations; V1 uses an ownership-checked managed restart because global disposal leaves its global-config cache intact. Project changes dispose only the owning location. Attached servers expose read-only effective defaults and never read or write local configuration.

`POST /varro/mcp-config` imports bounded JSONC through `McpConfigSnippet` and `McpDefaults`. It accepts common server-map wrappers or an explicitly named bare server, normalizes command/args/env, validates names, URLs, string maps and flags, and keeps secret references literal. Imports preserve existing V1/V2 nesting, convert enabled/disabled flags, reject the whole batch on a duplicate in the selected scope and share atomic-write, dirty-buffer and concurrency checks with default edits. Runtime reload can be deferred until idle. No unrelated top-level settings are imported. `POST /varro/mcp-config/open` opens the highest-precedence existing file without parsing it, so invalid JSON remains repairable. Missing files get only a schema scaffold; open unsaved files are never overwritten. `EditorIntegration.openConfiguration` opens the host-computed path directly instead of searching citations. Opening one server selects its entry. `DELETE /varro/mcp-config` confirms natively, then removes that entry from the selected scope and keeps the surrounding comments. All of these reject attached servers before local file access.

`DELETE /varro/skill` takes a skill ID and resolves its path from OpenCode's own catalog, never from the page. After a native confirmation it moves the skill's folder to the Trash, or only its Markdown file when the folder holds anything else that matters, such as another skill or a project. Permanent deletion needs a second confirmation.

MCP defaults include only the names of effective remote servers whose OAuth is not explicitly disabled. Header values and credential material are not exposed by this metadata. The unchanged V2 adapter maps disconnect and auth removal to the selected MCP integration, and sign-in to scoped native OAuth attempts. The vendored UI disconnects before credential removal, refreshes authoritative status and starts account switching only after removal succeeds. Manual-code fallback retains attempt/workspace correlation; browser completion is observed through MCP status without a chat prompt or session mutation.

`POST /varro/citation-symbols` resolves standalone calls and class-like names through JetBrains language plugins' symbol indexes. `RestProxy` authorizes the owning session directory as it does for exact file citations. `CitationSymbols` accepts at most 32 symbols of 128 characters, links only one exact existing definition inside that directory, and returns `pending` for unsettled calls. It deduplicates lookups and bounds cache size, response wait time and outstanding provider calls. `IndexedCitationSymbols` uses non-blocking read actions and leaves code inert when indexes or language support are unavailable. It never scans files for guessed definitions. The prompt also asks agents to cite verified paths and lines explicitly.

## Native session goals

`GET /session/:id/goal` is the only public goal-inspection route. The V2 adapter
calls the location-scoped `POST /api/rpc/opencode.goal/get` with the session ID in
its input, validates the returned `output`, and distinguishes explicit null from
invalid data. Direct plugin RPCs are not exposed to the browser. Native
`rpc.opencode.goal.changed` events become `session.goal.updated` through the
existing workspace/session filters. The browser keeps goals optional when the
plugin is absent and sends Pause, Resume and Clear through native `goal` commands.
Completed goals show Close, which still sends `goal clear`. The row-width
objective/reason panel and inline `/goal` chip are browser presentation, with no
additional host request.

Goal kickoffs use native metadata and a nonempty description to establish a user
prompt. The adapter extracts the full objective, decodes escaped text once and
keeps the message/part identities and attachments. Pending inbox kickoffs retain
those identities after delivery and own following assistant replies. Internal
goal continuations remain invisible and cannot replace that parent.

## Deferred message content and thumbnails

History file parts and tool attachments carry scoped `varro-content:` references. `GET /session/:id/message/:messageId/part/:partId` retrieves the original from the V1 or V2 adapter and checks its session, message and part identities. The `view=thumbnail` query returns a bounded preview or `url: null`. Original image bytes stay out of history responses and streamed tool-content aliases. Opening previews and editing messages use the original-content endpoint.

`MessageContent` also defers completed reasoning and large general-tool bodies. Question, todo and file-edit schemas retain their complete data for visible summaries. `StreamingToolContent` bounds pending input and general-tool details without changing event IDs, sequence numbers or routing. Text and live reasoning continue streaming normally.

Task child-session and admitted-prompt identities survive the shared summary budget, including failed streamed tools. On V2, valid reserved pasted-text and annotation files travel as trailing length-prefixed prompt-text blocks so native compaction preserves their content. `PromptTextAttachments` uses JavaScript-compatible UTF-16 lengths. History, inbox and direct-message projection restore file parts; transcript archives preserve the same text as attachments. Malformed blocks remain ordinary prompt text, other files remain native attachments, and command attachments are not inlined.

Already-deferred tool events retain their marker even when the visible payload is small. The host reconstructs its content route from the current session, message, call and directory rather than trusting an embedded route.

`ImageThumbnails` is an application service shared by IDE views and projects. It serializes original retrieval and decoding off the UI thread. It accepts embedded PNG, JPEG, GIF and WebP, reads the first frame, applies EXIF orientation, converts to sRGB and strips metadata. WebP uses the bundled pure-Java TwelveMonkeys decoder. Output is PNG with alpha, at most 384 pixels on its longest edge and 256 KiB. It never upscales small images. AVIF has no bundled JVM decoder and retains a placeholder; original-content reads still work.

Inputs are limited to 24 MiB, 16 million pixels and 16,384 pixels per dimension. Decode progress checks cancellation and a ten-second cooperative deadline. Unlike upstream's separately terminable WASM worker, a JVM reader must cooperate with abort requests. Waiting requests check cancellation before loading originals. Memory-backed ImageIO streams avoid temporary image files.

The memory cache holds at most 64 successful thumbnails and 4 MiB of accounted string storage. Scoped references avoid repeated original reads, and content hashes reuse conversions across views. Entries have a fixed five-minute TTL with a one-minute sweep; hits do not extend expiry. Failed conversions are retryable, eviction regenerates from OpenCode, and application disposal clears the cache. Codec dependencies and their license notices ship in the plugin's library JARs.

`POST /varro/local-image` loads Markdown images independently of remote-image consent. `LocalImages` validates the optional session/directory, rejects network/device paths and parent traversal before filesystem resolution, and checks canonical containment in open content roots. Relative lookup tries the selected root before sibling roots. A retained conversation grant does not open a closed destination to file reads. Reads reject non-regular, empty and over-24-MiB files, use a no-follow final open and bound allocation even if the file grows. macOS/Linux opens also use `O_NONBLOCK` so a last-moment FIFO replacement cannot block. The opened descriptor must seek to a bounded size before allocation. Raster signatures determine MIME type. A file without one is returned unchanged as SVG only when `SvgImages` accepts it: valid UTF-8, up to 256 KB, a root `svg` element in the SVG namespace and no custom entities. The webview shows it in an image element, so its scripts do not run. Previews use the existing JVM codecs and PNG output; an explicit `original: true` returns the raster original. Attached servers cannot map remote paths onto local files.

## Provider quota backend

`OpenCodeHostServices.providerLimit` delegates to the project-owned Kotlin `ProviderQuotaBackend`. It runs polls on virtual threads and uses IntelliJ `HttpRequests`, including the IDE's HTTP proxy and certificate configuration. Requests have connection/read timeouts, bounded response bodies, and disabled redirects.

Metadata reads and V1 xAI refreshed-auth writes go through `OpenCodeTransport`, preserving workspace scope. V1 reads `auth.json` from OpenCode's XDG data directory. Like upstream Varro, V2 opens `opencode.db` read-only, using `OPENCODE_DB` when set or the OpenCode XDG data directory otherwise. `OpenCodeV2QuotaCredentials` selects by active status, newest creation time, then descending ID. It scopes queries to the requested provider's integration and shared credential aliases, maps integration IDs to providers, and preserves OAuth account metadata. V2 never substitutes stale V1 credentials, and OpenCode owns its OAuth rotation. Metadata-only and local IPC adapters do not need the OpenCode credential store. Adapters also support provider configuration/environment and provider credential files. Local Claude credential refresh compares the previous refresh token and replaces the file atomically while preserving unrelated fields. Credentials never enter the webview.

The official `claude-agent` provider instead reads Claude Code's login, in order:
`CLAUDE_CODE_OAUTH_TOKEN`, macOS Keychain's `Claude Code-credentials` entry, then
`~/.claude/.credentials.json`. Keychain lookup has a two-second timeout and a
256 KiB output limit. It never substitutes the separate OpenCode Anthropic account,
refreshes a token or writes credentials. Quota authentication failures direct the
user to `claude auth login`, which the native terminal allowlist accepts.
Credential identity is re-read before cache reuse, including after a failed poll.
Attach-only connections do not read local Claude credentials or start local login.

`ClaudeQuotaCoordinator` shares Claude Agent polls between all projects and models in one
IDE process, because Anthropic rate-limits frequent usage checks for hours. A successful
poll holds for five minutes, or until a window resets, but at least 30 seconds. HTTP 429
waits one minute and rejected credentials wait five. Both double up to an hour if repeated.
Polling follows the token, so a renewed token is polled at once.

The last quotas follow the account ID in `~/.claude.json`, so they outlive the token. They
are kept in memory for 24 hours, marked `stale`, without windows that have since reset. They
are stored only if the login is the same after the poll. Without a known account, including
with `CLAUDE_CODE_OAUTH_TOKEN`, they stay with the token. Signing out or switching accounts
hides them. Tokens and account IDs are held as hashes.

V2 Console/Go providers and providers with the `opencode` integration first request
`/api/experimental/usage/limits` with their workspace directory and a 1 MiB response limit.
This works in attach-only mode and precedes all local credential reads. Only the exact generic
route 404 permits a legacy local adapter. A location 404, malformed payload, sign-out or other
server error cannot switch accounts. `OpenCodeUsageLimits` validates finite allowance/budget
values, keeps Go windows separate from Console-wide budgets and uses the selected model's
spend for per-model budgets, including zero for an absent counter. Sign-out clears the last-good
snapshot. Server failures may retain a bounded prior snapshot, never local-account data.

Caches are model/workspace scoped and fingerprint credential identity before reuse. Concurrent requests for the same key share a poll. HTTP 429 errors use exponential backoff, and provider errors can use a last-successful snapshot for at most 15 minutes, or 24 hours for Z.ai and Claude Agent. Configuration changes retire in-flight generations so their results cannot overwrite refreshed state. Except for Claude Agent, caches are project-local. None are shared through upstream's cross-process snapshot files.

Quota lookups have a 12-second total deadline, including catalog and credential reads.
Z.ai failures expose the next retry time and mark retained quotas stale. Authentication
rejection clears other model snapshots for that provider. Reset credits have their own
original check time and 15-minute retention bound; fresh quota checks do not extend it.
Confirmed zero credits and access denial clear retained credits rather than reporting
an outage. Timed-out polls cannot publish late cache results.

`Json.stringifyMessage` preserves explicit null fields in API responses and quota events. The webview rejects quota windows when required nullable fields such as `limit` and `resetAt` are omitted.

`npm run build` builds only the browser bundle. Kotlin tests cover the quota backend, and `npm run test:host` checks the webview quota event contract. The Kotlin port used [upstream quota sources at revision `6f0d0f9ffd1f`](https://github.com/koltyakov/varro/tree/6f0d0f9ffd1f69290bdcd5c1ab0c7dca6e94c8ef/src/extension) as its reference.

### Remaining quota parity differences

The V2 credential reader follows `src/extension/provider-v2-auth-store.ts` at vendored revision `6dcb5e2eb9de`. Tests cover all 13 credential-backed provider IDs on V1 and V2 with isolated SQLite and HTTP fixtures, plus local and metadata adapters. Live provider responses, IDE badge rendering, and every provider-specific fallback branch have not been verified.

| Behavior not fully ported | Upstream implementation | OpenJet implementation and user impact |
| --- | --- | --- |
| Strict local Claude response validation | `src/extension/provider-limits/adapters/opencode-claude.ts`, descriptor-provided loopback endpoint | `QuotaAdapters.kt` checks the envelope but does not validate every window, nullable field, or reset credit. A malformed response can reach the webview and fail its contract checks instead of producing a host error. |
| Configured header-probe base URLs | `src/extension/util/provider-limit.ts` and `provider-limits/adapters/header-probe.ts`, configured base URL plus `/models` | `QuotaAdapters.kt` uses fixed OpenAI and xAI `/v1/models` endpoints. Custom proxy or API base URLs are not honored for header quota probes. |
| xAI monthly fallback preserves earlier windows on non-auth HTTP failures | `src/extension/provider-limits/adapters/xai.ts`, `/v1/billing` | `QuotaAdapters.kt` rejects any failed monthly response, even if the first billing request supplied usable non-credit windows. Those limits may be hidden or replaced with an older cached snapshot. |
| Cross-process polling and snapshot observations | `src/extension/provider-limit-service.ts`, its quota coordinator and `provider-limit/updated` events | `ProviderQuotaBackend.kt` shares in-flight polls and caches only within one project. Multiple IDE projects or hosts may duplicate quota HTTP requests and observe updates at different times. `ClaudeQuotaCoordinator.kt` covers all projects in one IDE process, but not VS Code or another IDE. Its retained limits are lost when the IDE restarts. |

These differences are separate from the V2 credential-source fix and remain unported.

## Server ownership and workspace scope

**Project roots.** The catalog uses the JetBrains project's primary root and content roots. The history scope can be `directory`, `descendants` or `project`.

On macOS and Linux, `OpenCodePathAliases` sends managed servers the physical,
symlink-resolved workspace path so terminal OpenCode and the IDE share session
history. The transport translates directory query parameters and path values in
JSON requests, then restores the IDE spelling in responses and SSE events before
adapter projection. Matching uses whole path segments and the longest known root;
multiline tool output is unchanged. Windows and attach-only connections retain
exact paths, including when a managed connection becomes attach-only.
Local database cleanup and transcript archival use `RequestOptions.nativePaths`
to retain exact stored paths for inventory checks and requests. Those reads do
not replace the transport's IDE-spelled session-directory observations.

OpenCode can also save a chat under a symlinked spelling of the workspace, such as
`/home/me/app` for `/var/home/me/app`. It matches directories by exact text, so
`OpenCodeTransport` finds those spellings in the local database (cached for 30 seconds)
and, on V2, in the server's loaded locations. Session lists read every spelling and merge
the results. V1 resolves symlinks before filtering, so its lists come from a server-wide
scan instead. V2 keeps pending requests and shells per spelling: snapshots read each
loaded one and fail if any read fails, because the UI treats a missing request as
answered. `RequestOptions.sessionLocation` reads configuration from the directory a
session was saved under. `RealPaths` resolves symlinks off the calling thread with a
two-second limit, so a disconnected mount cannot block requests.

**Server ownership.** Varro products coordinate through the shared leases and launch claims described above. Lifecycle operations require independently verified current-host ownership; external and credential-only servers cannot be stopped. Managed startup retries subsequent ports after a port-in-use failure.

**CLI maintenance.** `IdleMaintenance` installs background CLI updates only for managed servers when enabled and idle. Busy sessions, queued messages and active Ralph runs prevent maintenance. The updated CLI is used on the next start.

**Event routing.** Upstream routes detailed events to the endpoint owning their execution directory and projects safe lifecycle summaries elsewhere. Here an event is forwarded when it belongs to one of this project's open roots or carries no directory at all. An event from another directory is forwarded only when every session in it holds a `SessionGrants` grant or is owned by this window's `SessionCatalog` for that directory, and no session in its lineage is hidden or recycled; other folders' events stay with the window that owns them. When a visible link names the directory but a session's ancestry is unknown, as after a reload, `GrantedEventRouter` resolves it off the event thread. Catalog and attention events wait in an ordered per-session queue and are delivered once access is granted, skipping asks answered meanwhile; later catalog or attention events for that session queue behind them. Transcript deltas are never replayed late, so they are dropped until access is known and history reloads supply them. One lock serializes every delivery.

**Session catalog.** `SessionCatalog` applies the history scope beyond the exact roots. Nested includes subfolders and independent repositories under an open root. Worktree includes the selected Git project across checkouts. A non-Git root falls back to Nested. V2 `/project/current` omits `vcs`, so `SessionCatalog.currentProject` completes it from `/project`. File references and location checks use the same record. A single Git project uses OpenCode's `project` filter. Nested and combined lists page through server-wide V2 results, newest first. The host drops duplicates, hidden and recycled sessions, and rows owned by other windows. It stops after one extra visible session or 20 pages of up to 1,000 rows. A partial result reports `incomplete` and `hasMore`. If a root's project cannot be read, its list covers the folder and its subfolders and reports `folderOnly`. Pending snapshots then name undecided sessions as unavailable. Later reads retry in the background, and a recovery broadcasts `session/catalog-invalidated`.

**History picker and search.** `SessionHistory` checks which scopes have visible root sessions independently of catalog access. Managed servers use a read-only SQLite query with path alias translation. Attached servers and failed local reads use bounded API pages. The picker caches results for 30 seconds. An unchecked option is `null` until the user checks older sessions. A new root session can refresh the picker without discarding a search. A standalone `*` searches only subfolders in Nested or other checkouts in Worktree. The host keeps server cursors and buffered rows per view. Initial discovery reads up to four pages. Further checks and searches each allow ten pages of up to 250 rows, five seconds and 16 MiB including metadata. A scope or connection change cancels the old search.

**Window ownership.** Several windows can admit one session, so `CatalogOwners` gives it to exactly one: an exact open root beats a containing root, a deeper containing root beats a shallower one, both beat a project match, and ties go to the lowest root identity. A window that closes hands its sessions on. Claims never perform I/O; a root's project identity loads off the event thread, and a session's unknown project is read once from its canonical record, with 60-second negative caching. Owned sessions get the same treatment as granted ones: routed events, pending requests, replies and directory-less requests in their own folder, and IDE notifications. OpenCode lists pending requests only per location and has no server-wide list, so a directory-less `/permission` or `/question` snapshot queries the folders of candidate sessions:
- on V2, every server-wide active session (`/api/session/active`), since a prompt blocks its session;
- sessions with a prompt this host already saw;
- up to 64 recently seen owned folders.

Only candidates this window owns or is granted count. Their folders come from known records or one canonical read each, at most 128 per snapshot. An unlocatable candidate rejects the snapshot rather than dropping its prompt. A prompt asked before an IDE restart or webview reload is therefore recovered however long ago its folder was last seen. Retained-transfer grants belong to the origin window's link and are not arbitrated.

## Threading

The IntelliJ Platform's threading rules do not match Node's single-threaded host, so the boundaries are explicit:

- `JBCefJSQuery` callbacks enqueue inbound messages on a per-view single-thread executor, preserving their order.
- The SSE stream owns a dedicated daemon thread, because reads block.
- `api/request` admission registers cancellation before dispatch to the IDE pooled executor. Requests share a monotonic deadline across adapter HTTP operations and check cancellation through response-body reads. Body readers use virtual threads and close their streams on cancellation.
- Slow file and selection actions use a view-owned ordered worker, separate from the inbound message queue. File searches use latest-only cancellable workers and non-blocking project read actions, including during indexing. The router locks individual shared-state mutations rather than whole operations.
- Editor and UI work is marshalled with `invokeLater`/`invokeAndWait`; context snapshots are built inside a `ReadAction`.
- Editor context refreshes coalesce at 75 ms and skip idle projects without views or pending dispatches. Document changes are filtered to the tracked editor. Bounded text slices avoid copying a whole large unsaved buffer. Root hierarchy and diagnostic snapshots have independent caches; document/selection changes and daemon completion invalidate diagnostics. Editor state reads stay on the EDT.
- Quota polling uses virtual threads; Ralph orchestration uses its own executor.
