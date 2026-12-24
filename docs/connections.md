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

## Passing values as arguments

Every value that `connection add`, `connection write` and `driver add` ask for can also be an argument. DB MCP asks only for what is missing. For example:

```
db-mcp connection add dev-pg --environment development --driver postgresql \
  --url jdbc:postgresql://localhost:5432/app --user reader --secret vault \
  --permissions read-only --no-allow-unverified
```

| Argument | Value |
|---|---|
| `--environment` | `development`, `staging` or `production` |
| `--url`, `--file` | The connection URL. For SQLite, use `--file` with the location of the file instead |
| `--user`, `--secret` | The account for reading. `--secret` is `vault` (type the password in the terminal; DB MCP stores it encrypted), `command` (take it from another command) or `none` |
| `--secret-command` | The command that prints the password, as in `--secret-command op read op://dev/pg/password` |
| `--permissions` | `read-only`, `write-freely` or `write-carefully`. See [Writing](writing.md) |
| `--write-user`, `--write-secret`, `--write-secret-command` | The account for writing, in the same form |
| `--allow-unverified` | Read without confirmation even if DB MCP cannot tell that the account is read-only. `--no-allow-unverified` asks before each read |

Some things always need a person at a terminal, and no argument skips them:

- **A final confirmation.** `connection add`, `connection write`, `connection review`, `connection remove`, `driver install` and `driver add` show what will change and wait for your answer. Without a terminal, they stop. If `connection add` also has to download the driver, it confirms the download separately.
- **Passwords.** There is no argument for a password, because it would stay in your shell history and be visible to other programs.

`--secret-command` and `--write-secret-command` take everything up to the next argument in the table, so put the connection name before them. If the command itself has an argument with the same name as one in the table, such as `--secret` in `gcloud secrets versions access latest --secret=dev-pg`, pass only `--secret command` (or `--write-secret command`) and type the command when DB MCP asks for it.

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
