# Connections and settings

Everything dbmcp uses is in `~/.dbmcp`. Each connection has its own file, `~/.dbmcp/config/connections/NAME.toml`.

dbmcp's own messages, prompts and forms are in Japanese. This page quotes them as they appear, with an English translation.

## Common tasks

The `dbmcp` command is `~/.dbmcp/bin/dbmcp`. Type the full path, or add `~/.dbmcp/bin` to your `PATH`.

| To do this | Do this |
|---|---|
| Add a JDBC jar | `dbmcp driver install postgresql` (also `sqlite` and `h2`). For any other database, register a jar you already have with `dbmcp driver add FILE` |
| Allow writes | `dbmcp connection write NAME` (not for production; see [Writing](writing.md)) |
| Confirm every read | Set `read` to `"ask"` in `~/.dbmcp/config/connections/NAME.toml` (`"allow"` means no confirmation, `"deny"` means never) |
| Use settings you edited by hand | `dbmcp connection approve NAME`. The connection cannot be used until you run this |
| See what was done | `dbmcp log` (`--errors` shows only failures) |
| Check the Claude Code setup | `dbmcp setup --check`. It changes nothing |
| Use an internal Maven repository | Add `[maven]` and `repository = "https://…"` to `~/.dbmcp/config/settings.toml` (`file:///…` also works) |

## Confirming reads

"このセッション中は許可" (allow for this session) in the confirmation form ends when you run `/clear` or switch conversations. It lasts 8 hours at most.

## Notes for each database

### PostgreSQL

Use an account that can only read. dbmcp also opens the connection as read-only, but permissions in the database itself are the reliable protection.

### SQLite

SQLite has no accounts, so dbmcp opens the database file as read-only. When you add a connection, you only give the location of the file.

### H2

H2 files are opened as read-only, so reading never changes the file. With an administrator account (such as `sa`), dbmcp asks for confirmation before reading. You can turn this off.

You cannot connect to an H2 file while another application has it open. To use it from both, add `;AUTO_SERVER=TRUE` to the connection URL in both the application and dbmcp.
