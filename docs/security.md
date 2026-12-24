# Security

## When the AI accesses a database without dbmcp

dbmcp's permissions and confirmations apply only to access that goes through dbmcp. If the AI runs something like `psql` in Bash, they do not apply. `dbmcp setup` forbids the AI from reading `~/.dbmcp` and from running the `dbmcp` command, but it cannot stop everything that happens inside Bash. We recommend the following two measures.

- Use Claude Code's [Bash sandbox](https://code.claude.com/docs/en/sandboxing). Add the following to `~/.claude/settings.json`. `dbmcp setup --check` and `dbmcp doctor` tell you which settings are missing. dbmcp does not write these settings itself, because they also affect Bash in your other work. Linux and WSL2 need `bubblewrap` and `socat`. On Windows, the sandbox works only inside WSL2.

  ```
  "sandbox": { "enabled": true, "allowUnsandboxedCommands": false, "failIfUnavailable": true }
  ```
- Do not register a write account for a production connection. The sandbox is not complete protection, so this is the more reliable measure.

## Stored passwords

Passwords are stored encrypted in a file, and the key is stored on the same PC. This does not protect them from other programs running as the same user.
