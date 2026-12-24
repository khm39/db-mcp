# Security

## When the AI accesses a database without DB MCP

DB MCP's permissions and confirmations apply only to access that goes through DB MCP. If the AI runs something like `psql` in Bash, they do not apply. In Claude Code, `db-mcp setup` forbids the AI from reading `~/.db-mcp` and from running the `db-mcp` command, but it cannot stop everything that happens inside Bash. Other apps do not get these rules. We recommend the following measures.

- In Claude Code, use the [Bash sandbox](https://code.claude.com/docs/en/sandboxing). Add the following to `~/.claude/settings.json`. `db-mcp setup --check` and `db-mcp doctor` tell you which settings are missing. DB MCP does not write these settings itself, because they also affect Bash in your other work. Linux and WSL2 need `bubblewrap` and `socat`. On Windows, the sandbox works only inside WSL2.

  ```
  "sandbox": { "enabled": true, "allowUnsandboxedCommands": false, "failIfUnavailable": true }
  ```
- In other apps, use the app's own sandbox or permissions to keep the AI away from `~/.db-mcp`, if its AI can run commands or read your files.
- Do not register a write account for a production connection. The sandbox is not complete protection, so this is the more reliable measure.

## Stored passwords

Passwords are stored encrypted in a file, and the key is stored on the same PC. This does not protect them from other programs running as the same user.
