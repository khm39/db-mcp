# Development guide

This guide is for people who change the code of DB MCP. For how to report a problem or send a pull request, see [Contributing](../CONTRIBUTING.md).

## Set up

You need Git, Java 21 or later, and Docker for the tests that use real databases. The build downloads Gradle by itself, and a Java 21 toolchain if your Java is a different version.

```
git clone https://github.com/khm39/db-mcp.git
cd db-mcp
./gradlew assemble
```

This creates the application in `cli/build/libs/db-mcp.jar`. Run it with `java -jar cli/build/libs/db-mcp.jar`.

## Test

| Command | What it tests | Docker |
|---|---|---|
| `./gradlew test` | Unit tests | Not needed |
| `./gradlew integrationTest` | Connections and SQL on real databases | Needed |
| `./gradlew e2eTest` | The built jar: terminal commands and all tools | Needed |
| `./gradlew check` | All of the above | Needed |

To run one test class, name its module and the class:

```
./gradlew :core:test --tests '*SqlClassifierTest'
```

The tests start PostgreSQL and MySQL in containers with [Testcontainers](https://testcontainers.com/), and create SQLite and H2 files themselves. Each test uses its own database and settings folder, so your own `~/.db-mcp` is not touched.

GitHub Actions runs `test`, `integrationTest` and `e2eTest` on every pull request. Three more checks are run by hand:

| Command | What it checks | When to run it |
|---|---|---|
| `./gradlew claudeE2e` | The built jar with the real Claude Code and a fake AI. Needs `claude`, `tmux` and Docker | Before a release, and after you upgrade Jackson or the MCP SDK |
| `./gradlew :cli:aiEval` | How well a real AI uses the tools. Needs `claude` and Docker, and counts toward the usage of your Claude Code login | Before and after you change a tool or its description |
| `./gradlew :cli:networkTest` | Every jar a driver depends on is listed. Downloads from Maven Central | After you raise a driver version in `Catalog.java` |

### Measure with a real AI

`aiEval` asks an AI 22 questions about sample databases and gives it only the tools of DB MCP. It counts right answers, tool calls and errors, and writes them to `cli/build/reports/ai-eval`, with a transcript of every run. The questions are in `AiQuestions.java`.

```
./gradlew :cli:aiEval -PaiModels=claude-sonnet-5-6,claude-haiku-5-5 -PaiTimes=3
```

The AI does not answer the same way every time, so ask several times and compare the averages before and after your change. To ask only some questions, add `-PaiOnly=low-stock,late-fee`.

## Modules

| Module | Role |
|---|---|
| `wire` | The format of messages between processes |
| `worker` | A separate process for each connection that loads and runs the JDBC jar |
| `core` | Settings, permissions, SQL classification, passwords, logs |
| `mcp` | The MCP server and its tools |
| `cli` | Terminal commands |

Two boundaries keep the modules separate:

- Only `mcp` uses classes from the official MCP SDK, and only `worker` uses JDBC.
- Differences between database products belong in `Profile` in `worker` and `Dialect` in `core`, not in the code that calls them.

## Rules that protect users

- **SQL classification must refuse when it is unsure.** It is in the `sql` package of `core`. If you relax it, also add examples that must still be refused to `SqlClassifierTest`.
- **A new connection setting must not invalidate existing connections.** Include it in `ConnectionConfig.canonical` only when it differs from the default. If it is always included, DB MCP treats every registered connection as changed, and users have to confirm each one again.

## Dependencies

Every version is in `gradle/libs.versions.toml`. Build settings that modules share are in the convention plugins in `build-logic`.

- **Jackson** stays on 3.1. With 3.2.1, the confirmation form in MCP SDK 2.2.1 stopped working without any error. If you upgrade it, run `./gradlew claudeE2e` and check that the form appears.
- **MCP SDK**: `StdioTransport` exists because SDK 2.2.1 discards the notification sent when Esc is pressed. When you move to SDK 3.0, first check whether `StdioTransport` can be removed.
- **JDBC drivers**: PostgreSQL, SQLite and H2 have their versions in both `Catalog.java` and `gradle/libs.versions.toml`. Keep them the same.

## Before a release

Run `./gradlew check` and `./gradlew claudeE2e`.
