# Contributing

See [Development](README.md#development) for how to build and test.

## Rules for making changes

- Only `mcp` uses classes from the official SDK, and only `worker` uses JDBC. Keep the differences between database products in `Profile` in `worker` and `Dialect` in `core`.
- When SQL classification (`sql` in `core`) is unsure, it must refuse. If you relax it, also add examples that must be refused to `SqlClassifierTest`.
- When you add an item to the connection settings, include it in `ConnectionConfig.canonical` only when it differs from the default. If it is always included, every registered connection has to be approved again.
- Keep Jackson on 3.1. With 3.2.1, the confirmation form in SDK 2.2.1 stopped working without any error. If you upgrade it, run `./gradlew claudeE2e` and check that the form appears.
- `StdioTransport` exists because SDK 2.2.1 discards the notification sent when Esc is pressed. When you move to SDK 3.0, first check whether it can be removed.
- `main` in this repository is the authoritative copy of the code and its history. Make changes on a branch and merge them into `main` with a pull request.
- Write documentation in English, including the README and pull request descriptions.
- Put build settings that modules share in the convention plugins in `build-logic`, and every version in `gradle/libs.versions.toml`.
- Before a release, run `./gradlew check` and `./gradlew claudeE2e`.
