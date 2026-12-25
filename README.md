![Varro: OpenJet](https://raw.githubusercontent.com/koltyakov/varro-openjet/main/assets/banner.jpg)

# Varro: OpenJet

OpenJet lets you use [OpenCode](https://opencode.ai) in JetBrains IDEs through [Varro](https://github.com/koltyakov/varro)'s chat interface. You can keep using your existing providers, models, agents, commands, skills and MCP servers.

[Download the plugin](https://github.com/koltyakov/varro-openjet/releases) · [User guide](docs/user-guide.md) · [Troubleshooting](docs/troubleshooting.md)

![Varro chat alongside code in a JetBrains IDE](https://raw.githubusercontent.com/koltyakov/varro-openjet/main/assets/demo.jpg)

## Getting started

You'll need a JetBrains IDE **2025.2 or later** with the embedded browser (JCEF) enabled. OpenJet supports **OpenCode V2 2.0.6+** and **V1 1.17.0+**. You can install OpenCode from chat during setup.

1. Download the plugin ZIP from [GitHub Releases](https://github.com/koltyakov/varro-openjet/releases).
2. In **Settings > Plugins**, open the gear menu, choose **Install Plugin from Disk** and select the ZIP.
3. Restart the IDE and open the **Varro** tool window on the right.
4. If Varro can't find OpenCode, choose **Set up OpenCode** to install it or **I already have OpenCode** to locate it.
5. Pick a model and start chatting. Use `/connect` to add a provider, or try a free model if available.

Prefer the terminal? Follow the [OpenCode installation guide](https://opencode.ai/v2/docs/cli) or install V2 with npm:

```bash
npm install -g --allow-scripts=@opencode/cli @opencode/cli
```

## Using Varro

Select a function in the editor and ask: "Where is this called, and what happens if it returns an error?"

Varro includes your selection or active file by default. You can turn this off in **Settings > Tools > Varro > Chat**.

| Task | Shortcut or menu |
| --- | --- |
| Include more files | Drag them into chat or choose **Add to Varro Context** in the editor or Project view. |
| Queue a follow-up while the agent works | Press **Enter**. |
| Redirect the current task | Press **Ctrl+Enter** or **Cmd+Enter** on macOS. |
| Ask a side question without interrupting the task | Type `/btw` followed by your question. Requires V2. |
| Review uncommitted changes | Choose **Tools > Varro > Walk Through Changes with Varro**. Requires V2. |
| Draft a commit message | Use the commit toolbar. This won't stage files or commit changes. |

## Settings and privacy

Open **Settings > Tools > Varro** to change models, permissions and server startup. Varro reuses a local OpenCode service or starts one as needed. Automatic CLI updates are on by default for managed servers.

OpenCode sends attached context to your model provider. On supported V2 servers, follow-up suggestions after Build responses are on by default and may use paid tokens or subscription quota. See [what Varro sends and how to change it](docs/user-guide.md#network-and-credentials).

## Documentation

- [User guide](docs/user-guide.md) for shortcuts, permissions, MCP servers, skills and usage reports
- [Troubleshooting](docs/troubleshooting.md) and [OpenCode compatibility](docs/opencode-v2-support.md)
- [Session cleanup and usage export](docs/session-cleanup.md)
- [Contributing and building](CONTRIBUTING.md), [architecture](docs/architecture.md) and [releases](docs/ci-and-releases.md)

## License

OpenJet and the bundled [Varro](https://github.com/koltyakov/varro) UI are [MIT-licensed](LICENSE).
