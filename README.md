# dbmcp

dbmcp is an MCP server that lets Claude Code read databases. It can connect to any database that has a JDBC jar.
The current version (0.1.0) is **read-only**. Writing is not available yet.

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
| Add a JDBC jar | `dbmcp driver install postgresql` (also `mysql`, `mariadb`, `sqlserver`, `oracle` and `h2`). For a jar you already have, `dbmcp driver add FILE` |
| Confirm every read | Set `read` to `"ask"` in `~/.dbmcp/config/connections/NAME.toml` (`"allow"` means no confirmation, `"deny"` means never) |
| Use settings you edited by hand | `dbmcp connection approve NAME`. The connection cannot be used until you run this |
| See what was done | `dbmcp log` (`--errors` shows only failures) |
| Use an internal Maven repository | Add `[maven]` and `repository = "https://…"` to `~/.dbmcp/config/settings.toml` (`file:///…` also works) |

- "このセッション中は許可" (allow for this session) in the confirmation form ends when you run `/clear` or switch conversations. It lasts 8 hours at most.
- Use a database account that can only read. dbmcp also opens the connection as read-only, but permissions in the database itself are the reliable protection.
- Passwords are stored encrypted in a file, and the key is stored on the same PC. This does not protect them from other programs running as the same user.

## What has and has not been tested

| | |
|---|---|
| Tested | Linux, PostgreSQL 16, MySQL 8, H2. With Claude Code 2.1.357: registration, the confirmation form, "このセッション中は許可" (allow for this session), and `/clear` |
| Not tested | macOS and Windows. Connecting to MariaDB, SQL Server or Oracle (only registering their jars was checked). Calls from subagents |

The tests with Claude Code used a fake AI that gives scripted responses.

## Development

```
mvn install -DskipTests        # Build. Creates cli/target/dbmcp.jar
dev/testdb.sh start            # Disposable PostgreSQL and MySQL (in /tmp)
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
