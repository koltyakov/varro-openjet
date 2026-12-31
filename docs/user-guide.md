# OpenJet user guide

For installation and your first chat, see [Getting started](../README.md#getting-started). Open **Settings > Tools > Varro** in your IDE to find the settings mentioned below.

- [Chat and shortcuts](#chat-and-shortcuts)
- [Files and database context](#files-and-database-context)
- [Git changes](#git-changes)
- [Sessions and worktrees](#sessions-and-worktrees)
- [Background processes and schedules](#background-processes-and-schedules)
- [Permissions](#permissions)
- [MCP servers and skills](#mcp-servers-and-skills)
- [Provider limits and usage](#provider-limits-and-usage)
- [Network and credentials](#network-and-credentials)
- [OpenCode server](#opencode-server)

## Chat and shortcuts

Chat in the tool window or an editor tab. To detach a chat, choose **Open in Window** on IDE 2026.1 or later. On older IDEs, drag an editor tab into a separate window. Your draft follows you when you switch sessions. To give each chat its own draft, set **Chat > Unsent drafts** to `perSession`. Each view and workspace keeps separate drafts.

Select a suggestion in an empty chat to start an editable draft. Suggestions use the current file, project markers and local Git status.

### While the agent is working

| To | Use |
| --- | --- |
| Queue a message for the next turn | **Enter** or **Send** |
| Give the agent instructions for the current turn | **Ctrl+Enter** or **Cmd+Enter** on macOS |
| Ask a side question without interrupting the turn | `/btw`, or Ctrl+/ (Cmd+/ on macOS), on OpenCode V2 |

Set **Chat > Enter while working** to `steer` to swap the first two actions. Both shortcuts queue the message if approval is pending or you change the agent, model or reasoning level.

`/btw` accepts up to 8,000 characters. The question, captured file context and previous answers have a combined limit of 128,000 characters.

### Models and agents

Choose a model and agent in chat. **New Chat** remembers your last model for each agent. Pin an agent to keep it at the top across chat views.

With five or more visible primary or `all` agents, the picker groups them by folder. Search by name, description, provider or model.

**Ask** answers questions without editing files or running commands. It can send web requests without asking you, including requests that change data on a website or another service. Don't give it addresses or tokens you wouldn't want used that way. Turn it off under **Agents**.

To share model preferences across JetBrains IDEs, open **Shared OpenJet settings** and choose **Use this IDE's settings to initialize sharing**. Appearance and session selections stay local.

### Reading replies

- Hold **Ctrl**, or **Cmd** on macOS, and scroll over an answer to jump to its start or end. Turn this gesture off under **Chat** if you use it for zoom.
- To hide scrollbars in narrow chats and session lists until the pointer is near the right edge, enable **Chat > Hide scrollbars in narrow chats and session lists**.
- To fold finished file edits into **Explored** while a turn runs, enable **Chat > Group finished edits in Explored during the running turn**.
- On wide layouts, press **Ctrl+L**, or **Cmd+L** on macOS, to move the sessions pane between right, left and hidden.
- To change how wide the chat and its input can grow, set **Chat > Maximum chat width** and **Maximum input width**.
- Follow a local HTML link such as `report.html#results` to preview that section in the IDE.

### Dictation

Open [Hex](https://github.com/anomalyco/hex), [Handy](https://github.com/cjpais/Handy) or, on macOS, Wispr Flow. Click the microphone in chat to start dictation, then **Done** to finish or **Cancel** to discard the recording. You can also press **Ctrl+Alt+M** (**Control+Option+M** on macOS) to start and finish. To change the shortcut, search for **Toggle Varro Dictation** in **Settings > Keymap**.

- **Hex with a local model:** each phrase appears in your draft after a short pause, and the microphone stays on until you finish. Hiding the chat stops recording and keeps the text already added. Recordings stop after 10 minutes. Varro keeps audio in memory and doesn't download models.
- **Handy, or Hex without phrase support:** the app inserts the text when you finish. Disable Handy's **Auto Submit** to review it before sending.
- **Wispr Flow:** the first time, allow Varro's link when Flow asks, then click the microphone again. To cancel, use Flow.

To remove filler words and fix grammar, click the icon left of **Cancel** instead of **Done**. Only the text from this recording changes, and Undo brings back your own words. This sends the dictated text and up to 2,000 characters of the draft on each side to a [small model](#small-models).

[Side questions](#while-the-agent-is-working) take dictation too. Click the check mark to finish or X to discard. There is no AI cleanup there. Only one input can record at a time, and minimizing or closing the side question stops its recording.

Varro looks in standard installation locations and on `PATH`. It prefers a running app, in the order Hex, Handy, Wispr Flow. Dictation is unavailable on remote IDE hosts.

## Files and database context

Varro attaches the active file or selection automatically. IDE problems are off by default. Change either option under **Chat**. To include other files, drop them into chat or choose **Add to Varro Context** in the editor or Project view.

On OpenCode V2, click the context meter to see token usage and which categories take up the most space.

With Database Tools installed, you can attach table metadata, SQL and selected rows. Choose **Add to Varro Context** in a result grid to save a snapshot, drag tables from Database Explorer into chat or type `@` to search tables. Varro uses data already loaded in the IDE and excludes connection URLs and credentials.

## Git changes

Choose **Tools > Varro > Walk Through Changes with Varro** or use **Find Action**. On OpenCode V2, Varro can suggest a reading order for staged, unstaged or all uncommitted changes in a Markdown walkthrough.

Select **Use for reviews** in **Models** to assign a walkthrough model. Otherwise, Varro uses the sidebar chat's model and reasoning level. Walkthroughs run only on request. Varro checks the diff size before sending anything and rejects oversized diffs.

In V2 Claude Agent chats, shell steps separate changed files named in the command from other files changed during the step. Expand a file to see its diff when local OpenCode snapshots are available. An attached server shows paths only.

Use the commit toolbar to generate a commit message. This leaves staging and committing to you.

## Sessions and worktrees

- Choose **Mark as ToDo** in the session menu to flag a chat for later. Saving a paused prompt with **Ctrl+S**, or **Cmd+S** on macOS, also sets the mark. Sending a prompt or deleting the last paused one clears it.
- Right-click a status badge in the header to list the chats behind all badges, then choose one to open it.
- Pins and ToDo marks are shared by your projects and by Varro in VS Code on the same computer.
- Reading a reply in one project window clears its unread marker in the other windows. Replies that arrive while you are away stay unread.
- Expand **Archive** to browse archived chats. It appears when the selected scope has archived chats.
- Restore deleted sessions from the recycle bin for up to seven days. A chat with OpenCode side threads stays there until you delete it. Chats deleted in VS Code also appear there, but VS Code decides when they expire.
- Folder and worktree headers show the statuses of their chats, even when the group is collapsed. In **Worktree** scope, each group shows up to five chats until you choose **Show more**.
- Chats saved under a symlinked path to the project folder appear with the project's other chats.
- On OpenCode V2, a message sent by an agent in another chat names that chat. Click the name to open it, in its own project window if needed.

Choose **Nested** to include subfolders or **Worktree** to group chats by Git checkout. Search for `*` on its own to show only subfolders or only other worktrees. The picker appears when another scope has chats or there is older history to check.

From a chat or group menu, open a terminal in its folder. For a worktree outside the project, **Worktree Files** browses its files in a separate tool window. Use its toolbar to find a file or select the one open in the editor. It follows the editor when the Project view is set to **Always Select Opened File**. You can also open the worktree's uncommitted changes in the diff viewer. None of these work with an attached server.

Use the group menu to archive all chats in a folder or worktree. On OpenCode V2, **Remove worktree…** archives the chats and removes the clean worktree. Varro keeps worktrees with uncommitted changes or running chats, and any worktree open in this project.

## Background processes and schedules

On OpenCode V2, **Stop** in chat ends the agent, its subagents and their background commands. Services keep running. If something could not be stopped, Varro names it. Choose **Wait for completion** to make the chat wait for a process, even after a reload. **Stop process** stops only the selected process, including a service. On OpenCode V2 2.4.0 or later, OpenJet cancels the running job so the agent can tell a manual stop from a shell failure.

Under **Notifications**, enable desktop alerts or a sound when a process the chat is waiting for may be stuck. Alerts are off by default and leave the process running.

### Schedules

Open **Tools > Varro > Show OpenCode Schedules** or click the schedule count in chat. OpenCode runs the schedules. The dialog lets you manage existing schedules only.

- On V2 2.3.1 or later, view schedules, filter by project and inspect output. The list shows the last run separately from the current status.
- Pause or resume timer schedules and delete paused or completed jobs.
- On V2 2.4.5 or later, choose **Run now** to start a timer schedule immediately.

## Permissions

Set rules for a session or project in **Permissions**. Varro starts in `auto` mode. Choose `default` to follow OpenCode's rules or `full` to allow actions without confirmation.

Chats started by another OpenCode client, such as the CLI, copy the mode of the chat open in this project. **This can grant full access.** Without an open chat, they use your default mode. To always use one mode, change **Permissions > Permission mode for chats started elsewhere**. This applies once to new chats started while a Varro chat is open. Subagents and chats with their own rules keep theirs.

Deny rules that you add to a session stay in force when you change its mode, including in `full`. A mode change resets the session's approvals.

On OpenCode V2, `auto` also keeps what your OpenCode config denies. If all agents share a denial, the tool or skill stays hidden and blocked. Otherwise Varro rejects the call when the agent that makes it is not allowed to. A subagent follows its own rules, so it can use a tool that its parent is denied. Varro reads the config before each message.

Under **Permissions > Decision model**, select a direct TypeSafe Jev route such as `typesafe/jev-latest` or an OpenCode-hosted decision model for automatic reviews. The reviewer receives permission details and prior rejection feedback. If the reviewer fails, the chat model reviews the request.

- Enable **Show review dots next to Auto approve** to see which requests the reviewer checked this turn. Hover over a dot for details.
- Under **Rejected-permission guidance**, keep the built-in instructions, write your own or omit them.

## MCP servers and skills

Use `/mcp` or `/mcps` to select MCP servers for a chat. To add one, open **Manage Varro MCPs** in the tool-window menu and choose global or project scope. Describe the server in a setup chat or paste a JSON or JSONC snippet. Imports preserve existing servers, comments and unrelated settings. You can also open a server's entry in its config file or delete the server.

For OAuth-enabled remote servers, you can sign in, sign out or switch accounts. Attached servers cannot open or edit local configuration.

### Skills

Open **Manage Varro Skills** in the tool-window menu to see the skills OpenCode discovered. Turn them on or off for **Global** or **This project**. Turning a skill off adds a `skill` deny rule to OpenCode's permissions. **Use global** removes the project rule.

Start a setup chat in skill settings to install a skill. Project skills go in `.opencode/skills`. Global skills go in `skills` in your OpenCode config directory. The chat remembers the target on subsequent turns.

Deleting a skill moves its folder to the Trash after you confirm. Varro cannot delete skills added by OpenCode, a plugin or an MCP server.

## Provider limits and usage

Quota badges show remaining allowances and reset times when available. Supported providers include Anthropic/Claude Code, OpenAI Codex, GitHub Copilot, OpenRouter, Gemini, Antigravity, Ollama Cloud, OpenCode Go, Z.ai, MiniMax, Kimi and xAI. Availability depends on the provider and account type.

### Status bar quotas

Pin providers in the chat provider list to see remaining quotas in the IDE status bar, even with chat closed. You can give each provider a custom display name. Under **Usage and Limits > Pinned provider quotas**, show all providers at once or rotate every 15 seconds.

The status bar skips providers already selected in visible chats. Hover to see the remaining pinned providers. Quotas refresh every two minutes, or about every five for Claude Agent, without running model inference.

Anthropic's weekly Fable allowance appears in the limits popup but not in inline or status-bar summaries. Claude Code logins also report their Pro or Max plan.

Claude Agent's limits popup includes saved full, Fable, weekly and 5-hour reset grants when the usage API reports them. OpenJet does not redeem reset grants.

If Anthropic refuses a usage check, Claude Agent keeps its last known limits for up to 24 hours. A warning icon marks them, and each limit disappears once it resets. They stay when Claude Code renews its login and are cleared when the IDE restarts. OpenJet reads the account ID from `~/.claude.json` to avoid showing another account's limits.

### Tokens used today

Enable **Usage and Limits > Show the tokens used today in the status bar** to see today's total for all projects. Hover for provider totals, or click to open the usage report. The total refreshes at most every 30 seconds after a response finishes and starts again at midnight. Responses that are still running are not counted. It is hidden when Varro is connected to a server it does not manage.

### Continue after a quota reset

If a quota error includes a reset time, choose **Continue at reset** to resume that chat once. This can consume paid tokens or subscription quota. Varro uses the same model, reasoning and agent. New activity, changing the selection or cancelling the request clears the automatic continuation.

Keep the project open and connected. Varro checks for overdue requests after reconnecting. It records each continuation as used before sending, so a crash or missing response won't trigger a duplicate.

### Usage reports

Open usage reports from the tool-window menu to see prompt counts, tokens, cache usage and assistant duration by provider and model. Duration leaves out paused time and time spent only waiting for you to answer a question. For a single conversation, open the report from the chat context popup. It covers the root session and all nested sessions, grouped by model and session.

If OpenCode's local database can't be read, the report uses the API and reads up to 256 MiB for each chat. If a chat is larger or can't be read, the report says that totals are incomplete and lists the chat under **Warnings**.

- **Yesterday** covers the previous local calendar day, including daylight-saving transitions.
- **Input** includes cache writes. Enable **Usage and Limits > Show cache write tokens in usage reports** for a separate column.
- **Unattributed usage** includes V2 auxiliary generation, titles and compactions without a recorded model. Other compactions count toward the model that ran them, without adding prompts or duration.
- **Undated usage** covers totals without a retained dated record. These do not count as extra user prompts.

V2 subagent task cards show recorded usage for each delivered follow-up. Prompts delivered together share an interval. Missing usage and truncated history are marked unavailable or incomplete, not counted as zero; compaction stays in session totals.

Use **Tools > Varro** to export all-time usage as CSV, clean up old sessions or compact the database offline. Cleanup requires confirmation, preserves usage and can save parent transcripts. See [session cleanup and usage export](session-cleanup.md) for archive locations, safeguards and limits.

## Network and credentials

OpenCode sends your request and attached context to the selected provider. Varro checks quotas directly with providers. Credentials stay in the IDE host, outside the chat webview.

By default, Varro asks before loading remote images in Markdown. Loading an image contacts its server from the IDE host. Change this under **Remote Markdown images** in settings.

### Chat titles and prompt completion

If OpenCode leaves a chat untitled or gives a new screenshot chat a generic name like "Check this", Varro can ask the model for a more specific title. For screenshots, this extra request uses the chat model and the opening images. To turn it off, clear **Settings > Tools > Varro > Agents > Generate a fallback title for untitled sessions**.

Choose **Use for prompt completion** in the Models menu to send your unfinished draft and recent chat directly to the provider for suggestions. This requires V2 and a model with an API key. OAuth subscriptions are unsupported. Press **Tab** to accept a suggestion or **Escape** to dismiss it.

### Follow-up suggestions

After a Build response, Varro sends the current request and final answer to a model to suggest next steps. This extra request may consume paid tokens or subscription quota. Suggestions are on by default when V2 supports stateless generation. To turn them off, clear **Utilities > Suggest follow-up actions after Build responses**.

Varro uses the session's model and reasoning unless you assign **Use for follow-ups** in Models.

- Hover over a suggestion to preview its prompt. Click to send it without changing your permissions, draft or attachments.
- Use the action menu to copy the prompt, queue it paused for review or run it in a background fork. The link to that chat survives a reload.
- Choose **All** to send two or more compatible suggestions as one request.

### Command descriptions

On V2, a shell command that runs in the background or for more than 3 seconds shows a short description, for example "Running the parser tests". Hover over the row or expand it to see the command. Finished commands show their own text again.

Each description is an extra request to a [small model](#small-models). Varro asks only for commands that are on screen and removes credentials it recognizes, but it cannot recognize every secret. To turn descriptions off, clear **Utilities > Describe running commands in a few words**.

### Small models

Commit messages, dictation cleanup, command descriptions and missing chat titles use the first model that is available:

1. For commit messages, the model set for them in Varro's settings
2. OpenCode's `small_model`
3. The newest small model of your chat's provider: Claude Haiku for a Claude subscription or GitHub Copilot, GPT Luna for OpenAI
4. The newest GPT Luna if OpenAI is connected, then the newest Claude Haiku if a Claude subscription is connected
5. Your chat's model

Commit messages follow the sidebar chat. A model you set yourself is never replaced, even when it is unavailable, because another one could send your text to a different provider.

### Prompt cache warnings

The composer warns when an idle session's prompt cache has likely expired and its context holds at least 300,000 tokens. Change the threshold under **Usage and Limits > Expired prompt cache warning**, or set it to 0 to turn the warning off. Cache estimates use provider defaults, model `cache.ttl`, and observations from real requests. OpenJet no longer sends keep-alives or edits OpenCode's `warming` setting. An existing `warming` value in OpenCode's config still applies. See upstream's [prompt cache lifetimes](https://github.com/koltyakov/varro/blob/main/docs/usage.md#prompt-cache-lifetimes).

### Prompt tracing

**Utilities > Trace auxiliary inference prompts** is off by default. It adds a `VARRO_TRACE_V1` line with purpose and session identifiers, or a workspace hash, for compatible accounting proxies. The proxy must strip the line before inference; otherwise the model receives it. Tracing does not enable inference or change permissions.

## OpenCode server

Varro looks for OpenCode on `PATH` and reuses a local service or starts one as needed. You can set the CLI path, port and startup policy in **Settings > Tools > Varro**. Automatic CLI updates are on by default for Varro-managed servers.

When Varro starts a managed V2 server, it sets web search to `random` only if you have no configuration or saved preference. It respects explicit choices, including `false`, and leaves external servers and reused services unchanged.

### Connection approval

Varro asks before it connects to a server that runs as another OS user, or whose owner it cannot verify. Such a server can read your prompts and attached files, and its tools run under its own account. Servers that you or Varro started connect without a question.

- **Connect** approves this connection. If the owner is unknown, Varro asks again when the connection drops.
- **Always connect in this workspace** saves the choice for this project. It also covers later servers at the same address that have the same owner. If the owner is unknown, that includes any server whose owner Varro cannot verify. Varro asks again if the owner changes.
- **Cancel** leaves the server running and blocks chat. Varro asks again when you choose **Restart OpenCode** in chat, which does not restart that server, or when you use a command that needs OpenCode, such as a usage report, a commit message or a walkthrough. Opening a chat from a notification or link also asks again.
- **Check again** appears if looking up the owner took too long, which can happen on a busy computer. Varro cannot save your choice until the lookup finishes.
- **Start my own server** appears when Varro chooses the port and starts servers itself. Varro then uses another port.

To remove all saved choices in a project, use **Tools > Varro > Forget Trusted Servers**. Varro asks again on the next request, also for the connected server. The menu item is disabled while nothing is saved.

#### Docker and other accounts

Connections that worked without a question before 0.21 can now need approval once in each project:

| Server | What Varro sees |
| --- | --- |
| Docker on Linux | Unknown owner, because Docker publishes the port as root |
| Another account on macOS or Linux, including `sudo` | Unknown owner, because the system hides other users' processes |
| Another account on Windows | Unknown owner, or another OS user if the IDE runs as administrator |
| Docker Desktop or an SSH tunnel that you started | Usually your own process, so no question |

For a server you run yourself, enter its port under **OpenCode Server > Port**, or turn off automatic startup. Then choose **Always connect in this workspace** once, and Varro reconnects without asking when the container restarts. If Varro chooses the port, it cannot save the choice and asks each time.

### Automatic restarts

If a managed server crashes, Varro shares the restart count across open windows. After three quick relaunches, it shows the failure in chat and waits longer between attempts. If you disable automatic restarts, a window can still reconnect to a replacement started elsewhere.

### Outdated services

Varro warns when a separate terminal or desktop OpenCode service shares its default database and is older than the installed CLI. **About** lists the service even with warnings disabled.

Choose **Tools > Varro > Stop Outdated OpenCode Service** to see the version and process ID. **Stop server** checks that the displayed process still owns the listener, belongs to you and is idle. It skips the connected server.

For connection errors, see [Troubleshooting](troubleshooting.md#server-does-not-start-or-connect).
