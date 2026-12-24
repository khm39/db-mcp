# Contributing to DB MCP

Thank you for your interest in DB MCP. Bug reports, ideas, documentation fixes and code are all welcome.

## Report a bug

Do not report a security problem in an issue. Follow the [security policy](SECURITY.md) instead.

For other bugs, check the [existing issues](https://github.com/khm39/db-mcp/issues), then [open a new one](https://github.com/khm39/db-mcp/issues/new) with:

- What you did, what you expected, and what happened instead
- The DB MCP version (`db-mcp version`), your operating system and Java version, and the app you use DB MCP from
- The database and its version, and the JDBC driver version
- The SQL and the error message, if there are any

Issues are public. Remove passwords, host names and real data before you post.

## Suggest a feature

[Open an issue](https://github.com/khm39/db-mcp/issues/new) and describe what you want to do and why the current behavior is not enough. For anything larger than a small fix, please agree on the approach in an issue before you write code.

## Send a pull request

1. Fork the repository and create a branch from `main`.
2. Set up the build by following the [development guide](docs/development.md). It also explains the modules and the rules the code follows.
3. Make your change. Keep each pull request to one purpose.
4. Add or update tests for any change in behavior, and update the documentation if users will notice the change.
5. Run `./gradlew check`. It needs Docker. If you cannot use Docker, run `./gradlew test` and say so in the pull request.
6. Open a pull request against `main`. Explain what changes and why, and link the issue if there is one.

GitHub Actions runs the tests on every pull request. On your first one, it may wait for a maintainer to approve the run. A maintainer reviews the change and merges it once the tests pass.

## Language

Write documentation and pull request descriptions in English. DB MCP's messages and the comments in the code are in Japanese. If you do not write Japanese, write them in English and mention it in the pull request.

## License

DB MCP is licensed under the [Apache License 2.0](LICENSE). As section 5 of the license says, what you send for inclusion in DB MCP is under the same license, unless you state otherwise.
