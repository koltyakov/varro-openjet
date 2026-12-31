# Troubleshooting

Start with the message shown in the Varro tool window. Server startup, missing browser runtime, and missing browser assets have separate error states.

## OpenCode CLI is missing

Check that OpenCode runs in your terminal:

```bash
opencode --version
```

If it is not installed, choose **Set up OpenCode** in chat or install V2 through npm:

```bash
npm install -g --allow-scripts=@opencode/cli @opencode/cli
```

The flag lets npm 12 run OpenCode's installer. After installation, choose **Check again**. If your terminal finds OpenCode but Varro does not, choose **I already have OpenCode** or set **Settings > Tools > Varro > CLI path**. Use `command -v opencode` on macOS or Linux, or `where.exe opencode` on Windows, to locate it. The setting accepts a command name or executable path, not a shell command with arguments.

On Windows, enter the path without quotes, even if it contains spaces. If startup rejects a path containing `^`, `%`, a line break, or a trailing dot or whitespace, choose an OpenCode installation whose full path avoids those characters. The same check applies to shims found on `PATH`.

GUI-launched IDEs may inherit a different `PATH` from your terminal. Varro searches the inherited path and common global install locations, including OpenCode, Bun, Volta, pnpm, and Homebrew locations. It does not enumerate every Node version managed by nvm, fnm, or asdf. An explicit CLI path is useful for those installations.

After correcting the path, use **Restart OpenCode Server** from Find Action. If the executable is a script or shim, its interpreter must also be available to the IDE process.

## OpenCode update required

The minimum versions are V2 2.0.6 and V1 1.17.0. Use the suggested upgrade command or the original package manager. For npm, run the command for the installed version:

```bash
npm install -g --allow-scripts=@opencode/cli @opencode/cli@latest  # V2
npm install -g --allow-scripts=opencode-ai opencode-ai@latest      # V1
opencode --version
```

Restart the server after upgrading. Updating the executable does not change the version of an already-running server.

Varro checks an existing server's reported version too. If another terminal or IDE project started that server, restart it from its owner. Varro's restart action does not stop an adopted running server.

Background updates apply only while a managed server is running and idle. They do not repair a startup blocked by an old CLI version.

## Server does not start or connect

1. Check **Settings > Tools > Varro > OpenCode Server > Port**. A blank field selects a port automatically, starting at `4096`.
2. If automatic startup is disabled, either enable it or start OpenCode yourself on the fixed port, or on `4096` if the field is blank:

   ```bash
   opencode serve --port 4096
   ```

3. Read the tool-window error and IDE log for startup output. A missing executable, early process exit, and incompatible server require different fixes.
4. Reopen the project after changing the port. If the CLI path changes, restart the managed server. For an externally managed server, restart it from its owner.

Varro connects to a healthy OpenCode server already listening at the configured address, after [your approval](user-guide.md#connection-approval) if it may belong to someone else. Automatic selection can try subsequent ports after a collision; a fixed port never falls back. The server status shows the actual URL.

If the message says that you have not approved the server, it runs as another OS user or Varro cannot verify its owner. This is expected for Docker on Linux. Choose **Restart OpenCode** to be asked again. See [connection approval](user-guide.md#connection-approval).

If chat cannot authenticate with a provider, run `opencode auth login` or use `/connect` in chat. Provider authentication is separate from starting the local server.

**Settings > Tools > Varro > Agents** can add an Ask agent to a server started by Varro. If the connection is attach-only, configure Ask on the server instead. Varro preserves existing Ask definitions.

## Embedded browser is unavailable

The message **Varro needs the embedded browser** means JCEF is missing, disabled, or unsupported by the current runtime.

Open Find Action, select **Choose Boot Java Runtime for the IDE**, and choose a runtime with JCEF. Restart the IDE. Use a supported IDE build from the range in [getting started](../README.md#getting-started).

## Webview bundle is missing or chat is blank

The message **The Varro webview bundle is missing** usually means a development build skipped browser compilation. From the checkout root, rebuild without `-PskipWebview=true`:

```bash
./gradlew buildPlugin
```

Or use `./scripts/build.sh`. Install the newly built ZIP and restart the IDE. A Gradle `clean` removes compiled browser assets, so a clean followed by a build with `skipWebview` cannot produce a complete plugin.

If the browser opens but remains blank, use **Open Varro Developer Tools** from Find Action and inspect the Console. Also inspect the IDE log for JCEF or `varro` errors. Record whether the problem affects both the tool window and editor chat tabs.

## Provider quotas are missing or stale

Chat and quota polling use different paths. Chat goes through OpenCode; quota polling runs in the Kotlin host and contacts provider endpoints directly. A working chat connection does not establish that quota polling has credentials or network access.

- Confirm that the provider supports quota reporting. See [provider limits and usage](user-guide.md#provider-limits-and-usage) for the supported adapters.
- Check the provider's existing login or API-key configuration. Supported adapters can refresh OAuth tokens, but invalid or revoked credentials need a new login.
- Managed/local V2 quota polling reads `opencode.db` read-only, not V1's `auth.json`. The IDE must use the same `OPENCODE_DB` or `XDG_DATA_HOME` as OpenCode. Credentials are selected by active status, then newest creation time and ID. OpenCode manages V2 OAuth rotation.
- Attach-only V2 supports OpenAI subscription quotas through the connected server's authenticated `/api/credential` endpoint. Only its active OpenAI OAuth account is used. An unavailable endpoint, inactive account or API-key login cannot fall back to the IDE's database, local Codex login or environment tokens. Other attached providers and V1 remain unsupported.
- ChatGPT token sharing cannot read numeric usage limits or reset credits. Reconnect OpenAI using **Codex browser (legacy)** to display them.
- Check the IDE's HTTP proxy and certificate settings if the quota error concerns connectivity or TLS.
- After a failed poll, a badge may show the last successful snapshot for up to 15 minutes, or 24 hours for Z.ai and Claude Agent. Rate-limit responses trigger backoff, so repeated requests may not immediately produce a new poll.

Antigravity requires a detected local language-server port or both `ANTIGRAVITY_BASE_URL` and `ANTIGRAVITY_CSRF_TOKEN` in the IDE's environment. The URL must use a loopback IP address. Setting these only in a terminal after the IDE starts does not update the IDE's environment.

Claude Agent limits are checked about every five minutes and can lag a finished turn by that long. If they stay stale, run `claude auth login`.

Except for Claude Agent, quota caches belong to each project. Different project windows may temporarily display snapshots from different polls.

## Sessions or preferences look wrong

Check the session history scope and visible filters first. The catalog can show the current directory, descendants, or project scope. Deleted sessions are hidden from the catalog and retained in the recycle bin for 7 days; restore them from there before they expire. Chats deleted by Varro in VS Code follow that editor's shorter retention.

Model preferences are shared across projects in one IDE. A session's selected model and permission mode belong to its project. Drafts and editor routes belong to individual views. These differences can explain why one setting follows you to another project while another does not.

After reconnecting, queued sends are reconciled with OpenCode history. If a send's result is uncertain, the host does not automatically retry it. Check the transcript before manually resending.

Before resetting state, identify the affected store in [persistence and recovery](architecture.md#persistence-and-recovery). Clearing JCEF's browser cache does not reset project-backed preferences. Varro state includes drafts, queue recovery, and recycle-bin records; deleting all of it is not a targeted fix for a display problem. If a specific store needs repair, close the IDE and keep a backup before editing it.

## Docker build runs out of space

If Gradle fails to create a directory while extracting an IntelliJ archive, check
Docker's disk usage with `docker system df`. On Docker Desktop, the VM disk can be
full even when the host has free space. Check it with:

```bash
docker run --rm --entrypoint sh varro-openjet-build -c 'df -h /; df -i /'
```

`./scripts/build.sh` automatically removes dangling OpenJet images and trims its
dedicated `varro-openjet` builder cache to a 4 GB target before and after builds.
You can run this maintenance separately with `./scripts/build.sh prune`.
The builder also runs garbage collection and tries to leave 10 GB free, while
retaining at least 1 GB of build cache. In-use cache entries can exceed these targets.

Gradle checks its Docker cache after every build. Unused downloads and released
wrappers expire after 14 days; generated resources, build-cache entries and snapshot
wrappers expire after 7 days. The `gradle-cache` and `npm-cache` volumes remain in
place for incremental builds. These settings do not change the host's Gradle cache.

Plugin compilation runs at container startup so it can use those cache volumes.
Older build images also contain a full Gradle cache and extracted IntelliJ platform;
removing unused older images can recover that duplicated space. Builds made before
the dedicated builder was introduced may still have layers in Docker's shared builder
cache. Review and remove those old cache entries through Docker Desktop once; the
project's automatic cleanup only manages its dedicated builder. If other Docker data
still fills the disk, free that space or increase Docker Desktop's disk allocation,
then retry `./scripts/build.sh`.

## Logs and bug reports

To diagnose a queued message, open **Open Varro Developer Tools** from Find Action. In the affected chat's Console, run `window.varroQueueTrace = []` before reproducing the issue. Inspect `window.varroQueueTrace` for status changes, queue claims and dispatch results. The trace holds up to 4,096 events in memory and records IDs, not prompt or attachment contents. Run `delete window.varroQueueTrace` to stop tracing and discard it.

Use the IDE's Help menu or Find Action to locate **Show Log in Finder** on macOS or **Show Log in Explorer** on Windows. On Linux, look for **Show Log in Files**. Inspect `idea.log` near the time of the failure for `varro`, OpenCode startup, or JCEF messages.

For browser-side failures, open **Open Varro Developer Tools** and capture the relevant Console error. Host API calls use the Kotlin bridge, so the browser Network panel alone does not show every OpenCode or quota request.

Include these details in a [bug report](https://github.com/koltyakov/varro-openjet/issues):

- IDE product and full build number, operating system, and runtime from Help > About.
- Varro plugin version and `opencode --version` output.
- The exact error, reproduction steps, and whether the issue occurs in a tool window or editor chat.
- Whether Varro started the server or connected to one already running.
- Relevant log excerpts and screenshots, with credentials and private prompt content removed.
