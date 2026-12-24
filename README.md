# DB MCP

DB MCP is an MCP server that lets Claude Code read and write your databases. You ask in plain language, Claude writes the SQL, and DB MCP decides whether it may run.

It works with PostgreSQL, SQLite and H2. Other databases can be connected by adding their JDBC jar, but they are not guaranteed to work.

## About this project

Giving an AI direct access to a database is risky. DB MCP sits between the two and adds the checks:

- **Read-only by default.** Writing works only on the connections where you turn it on.
- **Permissions for each connection.** Reads, data changes, risky changes and schema changes can each be allowed, confirmed every time, or denied.
- **Changes are checked before they are committed.** Claude states how many rows it expects to change. If the real number differs, or is over the limit, DB MCP rolls the change back. A few changes cannot be rolled back, such as schema changes on H2; see [Writing](docs/writing.md).
- **You stay in control of the setup.** You add connections, drivers and passwords from a terminal. DB MCP gives Claude no tool for it.
- **Everything is logged.** `db-mcp log` shows what was run.

DB MCP runs on your own PC and needs no other application to be open.

### Before you use it

DB MCP is at version 0.3.1 and has only been tested on Linux. Try it on a development database first. See [what has been tested](#what-has-and-has-not-been-tested) and [security](docs/security.md) for its limits.

DB MCP's own messages, prompts and forms are in Japanese.

## Getting started

You need Java 21 or later, Git and Claude Code. The build downloads Gradle by itself.

**1. Build DB MCP**

```
git clone https://github.com/khm39/db-mcp.git
cd db-mcp
./gradlew assemble
```

**2. Set it up in Claude Code**

```
java -jar cli/build/libs/db-mcp.jar setup
```

This installs DB MCP in `~/.db-mcp`, registers it with Claude Code, and adds the permission rules and hooks it needs. It shows you the changes to your Claude Code settings first, and writes them only after you confirm. It keeps a copy of your original settings files.

**3. Add a database**

```
~/.db-mcp/bin/db-mcp connection add
```

Answer the prompts. If the JDBC driver is missing, DB MCP offers to download it. Then check the connection, using the name you gave it:

```
~/.db-mcp/bin/db-mcp doctor dev-pg
```

**4. Ask Claude**

Restart Claude Code and ask something like:

> How many rows are in orders on dev-pg?

To remove DB MCP from Claude Code, run `~/.db-mcp/bin/db-mcp setup --remove`.

## What Claude can do

| Task | Tools |
|---|---|
| Find connections and check them | `list_database_connections`, `test_database_connection` |
| Explore tables and other objects | `list_database_schemas`, `list_schema_object_kinds`, `list_schema_objects`, `get_database_object_description`, `search_database_objects` |
| Read data | `preview_table_data`, `execute_sql_query`, `fetch_query_result` |
| Change data | `preview_sql_change`, `execute_sql_change` |
| Manage running SQL | `list_recent_sql_queries`, `cancel_sql_query` |

## Documentation

- [Connections and settings](docs/connections.md): adding drivers, changing permissions, notes for each database
- [Writing](docs/writing.md): turning on writes, and what happens when Claude changes data
- [Security](docs/security.md): what DB MCP can and cannot protect
- [Contributing](CONTRIBUTING.md): rules for making changes

## What has and has not been tested

| | |
|---|---|
| Tested | Linux, PostgreSQL 16, SQLite 3.55, H2 2.6. Outside the supported list, MySQL 8.4. With Claude Code 2.1.357: registration, the confirmation forms for reads and changes, "このセッション中は許可" (allow for this session), `/clear`, and Esc during a change |
| Not tested | macOS and Windows. Running with the Bash sandbox enabled. Connecting to MariaDB, SQL Server or Oracle. Writing to a production database. Calls from subagents |

The tests with Claude Code used a fake AI that gives scripted responses.

## Development

```
./gradlew assemble          # Build. Creates cli/build/libs/db-mcp.jar
./gradlew test              # Unit tests
./gradlew integrationTest   # Connections and SQL on real databases (needs Docker)
./gradlew e2eTest           # The built jar: terminal commands and all tools (needs Docker)
./gradlew check             # All of the above
```

- The tests start PostgreSQL and MySQL in containers with [Testcontainers](https://testcontainers.com/), and create SQLite and H2 files themselves. Each test uses its own database and settings folder.
- GitHub Actions runs all of these tests on every pull request.
- Two checks are not part of `check`. Run them by hand:
  - `./gradlew claudeE2e` runs the real Claude Code against the built jar. It needs `claude`, `tmux`, Python 3 and Docker. Run it before a release.
  - `./gradlew :cli:networkTest` checks that every jar a driver depends on is listed. It downloads from Maven Central. Run it after you raise a version in `Catalog.java`, and set the same version in `gradle/libs.versions.toml`.

| Module | Role |
|---|---|
| `wire` | The format of messages between processes |
| `worker` | A separate process for each connection that loads and runs the JDBC jar |
| `core` | Settings, permissions, SQL classification, passwords, logs |
| `mcp` | The MCP server and its tools |
| `cli` | Terminal commands |
