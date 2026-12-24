# dbmcp

dbmcp is an MCP server that lets Claude Code read and write databases. It supports **PostgreSQL, SQLite and H2**. You can connect other databases by registering their JDBC jar, but they are not guaranteed to work.
The current version is 0.2.0. Connections start out read-only, and writing works only on the connections where you allow it.

dbmcp's own messages, prompts and forms are in Japanese. This document quotes them as they appear, with an English translation.

## Requirements

- Java 21 or later
- Claude Code

## Installation

```
java -jar dbmcp.jar setup
```

This puts the program in `~/.dbmcp`, registers it with Claude Code, and sets up the permission rules and hooks. It shows you the changes first and writes them only after you confirm. It keeps a copy of your original settings files.

- `~/.dbmcp/bin/dbmcp setup --check` only checks whether the settings are complete. It changes nothing.
- `~/.dbmcp/bin/dbmcp setup --remove` removes dbmcp from Claude Code.

Next, add a connection by answering the prompts.

```
~/.dbmcp/bin/dbmcp connection add
~/.dbmcp/bin/dbmcp doctor CONNECTION_NAME
```

Restart Claude Code, then ask for something like "How many rows are in orders on dev-pg?"

## Usage

| To do this | Do this |
|---|---|
| Add a JDBC jar | `dbmcp driver install postgresql` (also `sqlite` and `h2`). For any other database, register a jar you already have with `dbmcp driver add FILE` |
| Allow writes | `dbmcp connection write NAME` (not for production; see "Writing" below) |
| Confirm every read | Set `read` to `"ask"` in `~/.dbmcp/config/connections/NAME.toml` (`"allow"` means no confirmation, `"deny"` means never) |
| Use settings you edited by hand | `dbmcp connection approve NAME`. The connection cannot be used until you run this |
| See what was done | `dbmcp log` (`--errors` shows only failures) |
| Use an internal Maven repository | Add `[maven]` and `repository = "https://…"` to `~/.dbmcp/config/settings.toml` (`file:///…` also works) |

- "このセッション中は許可" (allow for this session) in the confirmation form ends when you run `/clear` or switch conversations. It lasts 8 hours at most.
- For PostgreSQL, use an account that can only read. dbmcp also opens the connection as read-only, but permissions in the database itself are the reliable protection.
- SQLite has no accounts, so dbmcp opens the database file as read-only. When you add a connection, you only give the location of the file.
- H2 files are also opened as read-only, so reading never changes the file. With an administrator account (such as `sa`), dbmcp asks for confirmation before reading. You can turn this off.
- You cannot connect to an H2 file while another application has it open. To use it from both, add `;AUTO_SERVER=TRUE` to the connection URL in both the application and dbmcp.
- Passwords are stored encrypted in a file, and the key is stored on the same PC. This does not protect them from other programs running as the same user.

## Writing

`dbmcp connection write NAME` registers an account for writing and its permissions. You can also register them when you add the connection. You can change the permission for each kind of change in `~/.dbmcp/config/connections/NAME.toml`.

| Kind | Setting | Examples | If you choose "データの変更は確認なし" (no confirmation for data changes) |
|---|---|---|---|
| Data change | `change` | INSERT, and UPDATE or DELETE with a WHERE clause | No confirmation |
| Risky change | `risky_change` | UPDATE or DELETE without a WHERE clause, TRUNCATE, an INSERT that replaces rows, changes that cannot be rolled back | Confirmation every time |
| Schema change | `schema` | CREATE, ALTER, DROP | Confirmation every time |

- The AI states how many rows it expects to change when it requests a change. If the actual number differs, or exceeds the limit (`max_changed_rows` in `[limits]`, 1,000 rows by default), dbmcp rolls the change back instead of committing it.
- The confirmation form shows the number of rows, counted by trying the change first and rolling it back. The form names a file where you can see the reason and the parameters.
- On PostgreSQL and SQLite, rows changed by triggers and foreign keys are also counted and included in the limit. On H2 they cannot be counted.
- On H2, TRUNCATE and schema changes cannot be rolled back. They cannot be previewed, and the form says "取り消せません" (cannot be undone).
- Even a preview locks rows while it runs, and sequences advance. dbmcp cannot undo what a trigger does outside the database.
- You cannot use a statement that contains two or more changes, procedure calls, GRANT, or BEGIN and COMMIT. CREATE TRIGGER on SQLite and CREATE INDEX CONCURRENTLY on PostgreSQL are not available either.
- For production connections, writing is denied by default and cannot be enabled with a command. It works only after you edit the settings file by hand and approve it with `dbmcp connection approve NAME`.
- If dbmcp cannot tell whether a change was committed, for example because the connection dropped, it returns `OUTCOME_UNKNOWN`. It also writes a record before each change, so you can find these cases with `dbmcp log`.

## What has and has not been tested

| | |
|---|---|
| Tested | Linux, PostgreSQL 16, SQLite 3.55, H2 2.6. Outside the supported list, MySQL 8. With Claude Code 2.1.357: registration, the confirmation forms for reads and changes, "このセッション中は許可" (allow for this session), and `/clear` |
| Not tested | macOS and Windows. Connecting to MariaDB, SQL Server or Oracle. Writing to a production database. Calls from subagents |

The tests with Claude Code used a fake AI that gives scripted responses.

## Development

```
mvn install -DskipTests        # Build. Creates cli/target/dbmcp.jar
dev/testdb.sh start            # Disposable PostgreSQL and MySQL (in /tmp). The tests create SQLite and H2 themselves
mvn test                       # Unit tests
python3 dev/e2e_cli.py WORK_DIR      # Terminal commands
python3 dev/e2e_mcp.py WORK_DIR      # All tools
python3 dev/e2e_claude.py WORK_DIR   # The real Claude Code
dev/testdb.sh stop
```

- The terminal tests use a repository built from the jars in `dev/jars/`. Downloading from Maven Central too often hits its rate limit and returns 404 or 429.
- After you raise a version in `Catalog.java`, run `mvn -pl cli test -Dtest=CatalogTest -Dnetwork=true` once to check that every jar it depends on is listed.

| Module | Role |
|---|---|
| `wire` | The format of messages between processes |
| `worker` | A separate process for each connection that loads and runs the JDBC jar |
| `core` | Settings, permissions, SQL classification, passwords, logs |
| `mcp` | The MCP server and its tools |
| `cli` | Terminal commands |
