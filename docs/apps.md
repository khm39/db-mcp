# Using DB MCP from each app

DB MCP is a standard MCP server that an app starts on your PC and talks to over standard input and output (stdio). Any app that supports stdio MCP servers can use it. What differs is how you register it, and whether the app can show DB MCP's confirmation form.

## What works in each app

| App | How to register | Reads and changes set to `allow` | Confirmation form (`ask`) | "Allow for this session" | Checked with |
|---|---|---|---|---|---|
| Claude Code | `setup --client claude-code` | Yes | Yes | Yes | The real app, 2.1.358 |
| Claude Desktop (chat) | `setup --client claude-desktop` | Yes | Do not rely on it | No | Its documentation only |
| Codex | Paste the TOML | Yes | Yes | No | The real CLI, 0.180.0 |
| Gemini CLI | Paste the JSON | Yes | No | No | The real CLI, 0.74.1: connecting only |
| Cursor (editor) | Paste the JSON | Yes | Yes | No | Its documentation only |
| VS Code (GitHub Copilot) | Paste the JSON | Yes | Yes | No | Its documentation only |

- **When the form cannot be shown, DB MCP does not run the operation.** It tells the AI so. Risky changes and schema changes ask by default, so they cannot be made from such an app. Neither can reads with an account that might be able to write, such as `sa` on H2.
- Some apps say that they support the form but refuse every request without showing it. The Cursor CLI [did this in November 2026](https://forum.cursor.com/t/cursor-agent-declares-mcp-form-elicitation-but-declines-every-elicitation-create-without-showing-it/177509), and Codex does it when approvals are turned off (`--dangerously-bypass-approvals-and-sandbox`). DB MCP treats this as a refusal.
- "Allow for this session" needs to know which conversation a call belongs to. Only Claude Code tells DB MCP, through its hooks. In other apps the choice is not shown, and DB MCP asks every time.

## Registering

`db-mcp setup` asks which apps to use. To choose with arguments instead, list the apps:

```
db-mcp setup --client claude-code,claude-desktop
```

- It shows what it will change and asks before writing. Add `--yes` to skip the question, for example in a script.
- `db-mcp setup --check` looks for missing settings, and `db-mcp setup --remove` undoes the registration. Both work on every app that is registered, or only on the ones you name with `--client`. Removing always asks for confirmation in a terminal.
- `--client other` prints the settings to paste into any other app.

### Claude Code

`setup` also adds permission rules that keep the AI away from `~/.db-mcp`, and the hooks for "Allow for this session". The Code tab of the Claude desktop app reads the same settings as Claude Code.

### Claude Desktop

Quit Claude Desktop before you run `setup`. The app can write back its old settings while it is open, and the registration is then lost. If that happens, quit the app and run `setup` again.

The settings file is `claude_desktop_config.json`:

| System | Location |
|---|---|
| macOS | `~/Library/Application Support/Claude/` |
| Windows | `%APPDATA%\Claude\`. Some installations are reported to read a copy under `%LOCALAPPDATA%` instead, so `setup` writes to every copy it finds |
| Linux | `~/.config/Claude/` |

Anthropic's documentation says [not to rely on forms](https://claude.com/docs/connectors/building/elicitation) with the MCP version that DB MCP uses (2025-11-25).

The Code tab also loads the servers registered here, but it takes permission rules and hooks only from the Claude Code settings. If you use the Code tab, register with Claude Code as well.

### Codex

Add the TOML that `--client other` prints to `~/.codex/config.toml`. The Codex CLI, its IDE extension and the ChatGPT desktop app share this file. The settings hide `sync_session`, a tool that only Claude Code's hooks use, and let a call run long enough to try a change, wait for your answer and commit it.

### Other apps

Add the JSON that `--client other` prints to the app's settings:

| App | File |
|---|---|
| Cursor | `~/.cursor/mcp.json` |
| Gemini CLI | `~/.gemini/settings.json` |
| VS Code (GitHub Copilot) | `~/.copilot/mcp-config.json` |

If the file already has `mcpServers`, add only the `db-mcp` part to it. The AI in these apps may see a tool named `sync_session`. Only Claude Code's hooks use it, and calling it from another app has no effect.

## Protecting the settings

Only Claude Code gets rules that forbid the AI from reading `~/.db-mcp`. In an app whose AI can run commands or read your files, set up that app's own sandbox or permissions to do the same. See [Security](security.md).
