# Security policy

## Report a vulnerability

Please do not open a public issue for a security problem. [Report it privately on GitHub](https://github.com/khm39/db-mcp/security/advisories/new) instead. You need a GitHub account. Only you and the maintainers can see the report.

Include:

- What an attacker, or an AI using DB MCP, could do
- The steps to reproduce it, with the SQL and the connection settings if they matter
- The DB MCP version or commit, the database and the JDBC driver version

Leave out real passwords and real data. We will reply in the report, and we will publish the details only after a fix is available.

## What counts as a vulnerability

Examples of what we want to hear about:

- SQL that changes data but runs as a read
- An operation that runs although the connection's permissions deny it, or without the confirmation they require
- A change that is committed although it exceeds the row limit or differs from the expected number of rows
- A password that appears in a tool result, a log or an error message

Some limits are already known, such as an AI that reaches the database without going through DB MCP, or schema changes on H2 that cannot be rolled back. They are described in [Security](docs/security.md) and [Writing](docs/writing.md). Anything beyond those limits is worth reporting.

## Supported versions

Fixes are made only to the latest version on `main`.
