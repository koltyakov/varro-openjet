![Varro: OpenJet](https://raw.githubusercontent.com/koltyakov/varro-openjet/main/assets/banner.jpg)

# Varro: OpenJet

Run [OpenCode](https://opencode.ai) in JetBrains IDEs with [Varro](https://github.com/koltyakov/varro)'s chat UI. Use your existing providers, models, agents, commands, skills and MCP servers.

![Varro OpenJet in a JetBrains IDE](https://raw.githubusercontent.com/koltyakov/varro-openjet/main/assets/demo.jpg)

## Getting started

Requires a JetBrains IDE from 2025.2 onward with a JCEF-enabled runtime, plus OpenCode v2 2.0.6+ or v1 1.16.0+.

You can set up OpenCode in chat, follow its [installation guide](https://opencode.ai/v2/docs/cli), or use npm:

```bash
npm install -g --allow-scripts=@opencode/cli @opencode/cli
```

Download the plugin ZIP from [GitHub Releases](https://github.com/koltyakov/varro-openjet/releases). In the IDE:

1. Open **Settings > Plugins > Install Plugin from Disk** and select the ZIP.
2. Restart and open the **Varro** tool window on the right.

Varro finds OpenCode on `PATH`, reuses a local service or starts one when needed. Set an explicit CLI path, server port or startup policy in **Settings > Tools > Varro**.

If Varro cannot find OpenCode, choose an installed copy or follow the installation steps in chat. On first use, connect a provider or try a free model if OpenCode offers one.

Automatic CLI updates are enabled by default for Varro-managed servers. You can disable them in settings.

If a managed server crashes, Varro shares the restart count with other open windows. After three quick relaunches it shows the failure in chat and waits longer between attempts. Disable automatic restarts in **Settings > Tools > Varro** to leave relaunches to you. A window can still reconnect to a replacement started elsewhere.

Varro warns when a separate terminal or desktop OpenCode service sharing its default database is older than the installed CLI. About lists that service even with warnings disabled. **Tools > Varro > Stop Outdated OpenCode Service** shows the version and process ID. **Stop server** checks that the displayed process still owns the listener, belongs to you and is idle. It skips the connected server.

## Using Varro

Chat in the tool window, an editor tab or a detached window. **Open in Window** requires IDE 2026.1+; on older IDEs, drag an editor tab into a separate window. Unsent text follows session navigation within each view and workspace. Other views and workspaces keep separate drafts.

- Select a suggestion in an empty chat to insert a draft. Suggestions use the current file, project markers and local Git status. You can edit the draft before sending.
- Add context by dropping files into the composer or choosing **Add to Varro Context** in the editor or Project view.
- On OpenCode V2, click the context meter to see token usage and the largest context categories.
- While a task runs, **Enter** and **Send** queue a follow-up. **Ctrl+Enter** steers the current turn. **Cmd+Enter** also works on macOS. To swap these actions, set **Settings > Tools > Varro > Chat > Enter while working** to `steer`. Both shortcuts queue while approval is pending or if you change the agent, model or reasoning level.
- On v2, `/btw` asks a side question without interrupting the current turn. The question can use up to 8,000 characters. Captured file context and previous answers share a separate 128,000-character limit with the question.
- Choose models and agents in chat. With five or more visible primary or `all` agents, the picker groups them by folder and lets you search by name, description, provider or model. Pin an agent to keep it at the top across chat views.
- Set session or project permission rules in Permissions.
- Generate commit messages from the commit toolbar. Generation does not stage files or commit changes.
- Choose **Tools > Varro > Walk Through Changes with Varro**, or find it with **Find Action**, for an AI-guided Markdown reading order through staged, unstaged or all uncommitted Git changes. It requires v2 and uses the walkthrough model (**Use for reviews** in Models) or the sidebar chat's selected model and reasoning. Nothing runs automatically, and oversized diffs are refused before any request.
- Use **Mark as ToDo** in the session menu for sessions to come back to. The mark clears when the next prompt reaches the session or the session is deleted.
- Restore deleted sessions from the recycle bin for up to seven days.
- Open **Tools > Varro > Show OpenCode Schedules**, or the composer's schedule count, to inspect existing V2 automations. The list shows the last run separately from the schedule's current status. Filter by project, inspect output, pause, resume or run timer schedules, and delete paused or completed jobs. OpenCode owns execution; this dialog does not create schedules. Listing needs V2 2.3.1+, and Run now needs 2.4.5+.
- Follow a local HTML link with a fragment, such as `report.html#results`, to preview that section in the IDE.

### Settings

Open **Settings > Tools > Varro** for server startup, models, fonts and chat options.

- Hold Ctrl, or Cmd on macOS, and scroll over an answer to jump to its start or end. Turn this gesture off under **Chat** if you use it for zoom.
- Expand **Archive** in the session list to browse archived chats. The section appears only when there are archived chats in the selected scope.
- Choose **Nested** to include subfolders or **Worktree** to group chats by Git checkout. Search for `*` on its own to see only subfolders or only other worktrees. The picker appears when another scope has chats or there is older history to check.
- Reading a reply in one project window clears its unread marker in the IDE's other windows. **New Chat** remembers the last model you chose for each agent.
- Group menus can archive a folder's or worktree's chats in bulk. On OpenCode V2, **Remove worktree…** archives a worktree's chats and removes the clean worktree. A worktree with uncommitted changes, running chats, or one open in this project is kept.
- The active file or selection is attached automatically. IDE problems are off by default. Both have separate toggles under **Chat**.
- Enable **Permissions > Show review dots next to Auto approve** to see which requests were reviewed this turn. Hover over a dot for details.
- To fold finished file edits into **Explored** while a turn is running, enable **Chat > Group finished edits in Explored during the running turn**.
- In V2 Claude Agent chats, shell steps list the changed files named in the command separately from other files changed during the same step. Expand a file to see its diff when local OpenCode snapshots are available. An attached server shows paths only.
- Permission mode starts at `auto`. `default` follows OpenCode's rules; `full` allows actions without confirmation. Use **Permissions > Rejected-permission guidance** to keep the built-in instructions, write your own, or omit them.
- **Permissions > Decision model** selects one reviewer for Auto mode: a direct TypeSafe Jev route such as `typesafe/jev-latest`, or an OpenCode-hosted decision model. Reviewer failures fall back to the chat model judge. Permission details and prior rejection feedback go to the selected reviewer.
- Notifications are off by default. Under **Notifications**, you can enable desktop alerts or a sound when a background process the chat is waiting for may be stuck. The warning leaves the process running.
- Chat **Stop** leaves persistent shells running. Choose **Wait for completion** to make the chat wait for one, even after a reload. **Stop process** targets only the selected process, including services. On OpenCode V2 2.4.0 and later, OpenJet cancels its running job so the agent can distinguish a manual stop from a shell failure.
- To share model preferences across JetBrains IDEs, open **Shared OpenJet settings** and choose **Use this IDE's settings to initialize sharing**. Appearance and session selections stay local.

### Database context

With Database Tools installed, Varro can attach loaded table metadata, SQL and selected rows. Use **Add to Varro Context** in a result grid to save a snapshot, or drag tables from Database Explorer into chat. Type `@` to search tables. Context capture uses data already loaded in the IDE and excludes connection URLs and credentials.

### MCP servers

Use `/mcp` or `/mcps` to select MCP servers for a chat, or **Manage Varro MCPs** in the tool-window menu. To add a server, choose global or project scope, then describe the server in a guided setup chat or paste a JSON or JSONC snippet. Importing a snippet preserves existing servers, comments and unrelated settings. For OAuth-enabled remote servers, separate controls handle sign-in, sign-out and switching accounts. Attached servers cannot open or edit local configuration.

Skill settings can also start a setup chat. Choose project scope to install under `.opencode/skills`, or global scope to install under `skills` in your OpenCode config directory. The chat remembers the target on subsequent turns.

Use **Manage Varro Skills** in the tool-window menu to see the skills OpenCode discovered and turn them on or off for **Global** or **This project**. Turning a skill off adds a `skill` deny rule to OpenCode permission configuration; **Use global** removes the project rule.

### Dictation

Start Hex with control CLI support or [Handy](https://github.com/cjpais/Handy), then use the composer's microphone to start or stop dictation. Running Hex takes priority when both apps are running. Right-click to cancel. Apps are discovered in standard installation locations and PATH. Disable Handy's **Auto Submit** to review text before sending. Dictation is unavailable on remote IDE hosts.

### Provider limits and usage

Quota badges show remaining allowances and reset times when available. Supported providers include Anthropic/Claude Code, OpenAI Codex, GitHub Copilot, OpenRouter, Gemini, Antigravity, Ollama Cloud, OpenCode Go, Z.ai, MiniMax, Kimi and xAI. Availability depends on the provider and account type.

Pin providers in the chat provider list to show remaining quotas in the IDE status bar, including while chats are closed. Custom display names are optional. **Settings > Tools > Varro > Usage and Limits > Pinned provider quotas** chooses 15-second rotation or all providers at once. Providers selected in visible chats are excluded; the tooltip lists the remaining pinned providers. Quotas refresh every two minutes without running model inference.

Open usage reports from the tool-window menu for prompt counts, tokens, cache usage and assistant duration by provider and model. V2 auxiliary generation, titles and compaction appear as unattributed usage. Native totals with no retained dated record appear separately as undated usage, not as additional user prompts. The chat context popup opens a session usage report covering the conversation's root session and all nested sessions, by model and by session. Cache write tokens are included in Input unless **Settings > Tools > Varro > Usage and Limits > Show cache write tokens in usage reports** gives them a separate column.

Anthropic's weekly Fable allowance appears in the limits popup but not in inline or status-bar summaries. Claude Code logins also report their Pro or Max plan.

Claude Agent's limits popup includes saved full, Fable, weekly and 5-hour reset grants when the usage API reports them. OpenJet does not redeem reset grants.

After a quota error with a known reset time, **Continue at reset** opts that chat into one automatic Continue. It uses the same model, reasoning and agent, and can consume paid tokens or subscription quota. New activity, a changed selection or cancellation retires the opt-in. The project must remain open and connected; overdue entries reconcile after reconnect. Entries are consumed durably before sending, so a crash or uncertain response never repeats a send.

The Yesterday section covers the previous local calendar day, including daylight-saving transitions.

V2 subagent task cards show recorded usage for each delivered follow-up. Prompts delivered together share an interval. Missing usage and truncated history are marked unavailable or incomplete, not counted as zero; compaction stays in session totals.

Tools > Varro also provides all-time usage CSV export, confirmed cleanup of old sessions with usage preservation and optional parent transcripts, and separate offline database compaction. See [session cleanup and usage export](docs/session-cleanup.md) for archive locations, safeguards and limits.

### Network and credentials

OpenCode handles model requests. Attached context goes to the selected provider. Quota polling contacts providers directly; credentials stay in the IDE host, not the chat webview.

Remote Markdown images ask before loading by default. Loading one contacts the image server from the IDE host. Change this under **Remote Markdown images** in settings.

If OpenCode leaves a chat untitled or gives a new screenshot chat a generic name like "Check this", Varro can ask the model for a more specific title. For screenshots, this extra request uses the chat model and the opening images. To turn it off, clear **Settings > Tools > Varro > Agents > Generate a fallback title for untitled sessions**.

Enable prompt completion with **Use for prompt completion** in the Models menu. It requires v2 and an API-key model, not an OAuth subscription, and sends your unfinished draft and recent chat directly to the provider. Tab accepts a suggestion; Escape dismisses it.

Follow-up suggestions are enabled by default after completed Build responses when V2 supports stateless generation. They send the current request and final answer for extra inference, which may consume paid tokens or subscription quota. Disable **Suggest follow-up actions after Build responses** under **Settings > Tools > Varro > Utilities** to opt out. The session's model and reasoning are used unless you assign **Use for follow-ups** in Models. Hover an action to preview its prompt; clicking sends it without changing your permissions, draft or attachments. The action menu can copy a suggestion, queue it paused for review, or run it in a background fork. Started actions retain a link to that chat after reload. When two or more suggestions are compatible, **All** sends them as one combined request.

The composer warns when an idle session's prompt cache has likely expired and its context holds at least 300,000 tokens. Change the threshold under **Usage and Limits > Expired prompt cache warning**, or set it to 0 to turn the warning off. Cache estimates use provider defaults, model `cache.ttl`, and observations from real requests. OpenJet no longer sends keep-alives or edits OpenCode's `warming` setting. An existing `warming` value in OpenCode's config still applies. See upstream's [prompt cache lifetimes](https://github.com/koltyakov/varro/blob/main/docs/usage.md#prompt-cache-lifetimes).

**Utilities > Trace auxiliary inference prompts** is off by default. It adds a `VARRO_TRACE_V1` line with purpose and session identifiers, or a workspace hash, for compatible accounting proxies. The proxy must strip the line before inference; otherwise the model receives it. It does not enable inference or change permissions.

Managed V2 launches default web search to `random` only when no configuration or saved interactive preference exists. Explicit selections and opt-outs, including `false`, remain authoritative. External servers and reused services are not changed.

## Documentation

- [Contributing and building](CONTRIBUTING.md)
- [Troubleshooting](docs/troubleshooting.md)
- [OpenCode v2 support and compatibility](docs/opencode-v2-support.md)
- [Architecture](docs/architecture.md)
- [CI and releases](docs/ci-and-releases.md)

## License

[MIT](LICENSE). The vendored [Varro](https://github.com/koltyakov/varro) UI is also MIT-licensed. [OpenCode](https://opencode.ai) supplies the agent runtime.
