# Connections and settings

Everything DB MCP uses is in `~/.db-mcp`. Each connection has its own file, `~/.db-mcp/config/connections/NAME.toml`.

DB MCP's own messages, prompts and forms are in Japanese. This page quotes them as they appear, with an English translation.

## Common tasks

The `db-mcp` command is `~/.db-mcp/bin/db-mcp`. Type the full path, or add `~/.db-mcp/bin` to your `PATH`.

| To do this | Do this |
|---|---|
| Add a JDBC jar | `db-mcp driver install postgresql` (also `sqlite` and `h2`). For any other database, register a jar you already have with `db-mcp driver add FILE` |
| Allow writes | `db-mcp connection write NAME` (not for production; see [Writing](writing.md)) |
| Confirm every read | Set `read` to `"ask"` in `~/.db-mcp/config/connections/NAME.toml` (`"allow"` means no confirmation, `"deny"` means never) |
| Use settings you edited by hand | `db-mcp connection review NAME`. It shows what changed and asks you to confirm. The connection cannot be used until you do |
| See what was done | `db-mcp log` (`--errors` shows only failures) |
| Check the registration with your apps | `db-mcp setup --check`. It changes nothing |
| See the options of a command | Add `--help`, as in `db-mcp connection --help` |
| Complete commands with the Tab key | Add `source <(db-mcp completion)` to `~/.bashrc` or `~/.zshrc`, with `~/.db-mcp/bin` in your `PATH` |
| Use an internal Maven repository | Add `[maven]` and `repository = "https://…"` to `~/.db-mcp/config/settings.toml` (`file:///…` also works) |

## Confirming reads

"このセッション中は許可" (allow for this session) in the confirmation form ends when you run `/clear` or switch conversations. It lasts 8 hours at most. Only [Claude Code](apps.md) can offer this choice.

## Notes for each database

### PostgreSQL

Use an account that can only read. DB MCP also opens the connection as read-only, but permissions in the database itself are the reliable protection.

### SQLite

SQLite has no accounts, so DB MCP opens the database file as read-only. When you add a connection, you only give the location of the file.

### H2

H2 files are opened as read-only, so reading never changes the file. With an administrator account (such as `sa`), DB MCP asks for confirmation before reading. You can turn this off.

You cannot connect to an H2 file while another application has it open. To use it from both, add `;AUTO_SERVER=TRUE` to the connection URL in both the application and DB MCP.
