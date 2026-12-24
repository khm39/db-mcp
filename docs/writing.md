# Writing

Writing is off until you turn it on for a connection.

DB MCP's own messages, prompts and forms are in Japanese. This page quotes them as they appear, with an English translation.

## Turning it on

`db-mcp connection write NAME` registers an account for writing and its permissions. You can also register them when you add the connection. As an argument, `--permissions write-freely` allows data changes without confirmation, and `write-carefully` confirms them. You can change the permission for each kind of change in `~/.db-mcp/config/connections/NAME.toml`.

| Kind | Setting | Examples | If you choose "データの変更は確認なし" (no confirmation for data changes) |
|---|---|---|---|
| Data change | `change` | INSERT, and UPDATE or DELETE with a WHERE clause | No confirmation |
| Risky change | `risky_change` | UPDATE or DELETE without a WHERE clause, TRUNCATE, an INSERT that replaces rows, changes that cannot be rolled back | Confirmation every time |
| Schema change | `schema` | CREATE, ALTER, DROP | Confirmation every time |

## Row counts

- The AI states how many rows it expects to change when it requests a change. If the actual number differs, or exceeds the limit (`max_changed_rows` in `[limits]`, 1,000 rows by default), DB MCP rolls the change back instead of committing it. After a mismatch, DB MCP refuses a retry that only changes the expected number until the affected rows have been checked again with a preview.
- On PostgreSQL and SQLite, rows changed by triggers and foreign keys are also counted and included in the limit. On H2 they cannot be counted.
- For TRUNCATE and DROP, DB MCP first counts the rows that would be lost and also checks them against the limit. On PostgreSQL it includes the tables that CASCADE reaches. On H2 it counts only the tables named in the SQL. If it cannot count the rows, it does not run the change unless a person confirms it. It cannot tell how much data other schema changes would lose, such as dropping a column.

## Previews and confirmation

- A preview (`preview_sql_change`) returns the number of rows that would change and the current values of some of them. It returns values only for connections that can be read without confirmation.
- The confirmation form shows the number of rows, counted by trying the change first and rolling it back. If the number has changed by the time you confirm, DB MCP does not commit. The form names a file where you can see the reason, the parameters, and messages from the database, such as what CASCADE would also delete.
- Even a preview locks rows or tables while it runs, and sequences advance. While a DROP TABLE preview runs, nobody else can use the table. DB MCP cannot undo what a trigger does outside the database.

## Stopping and undoing a change

- If you press Esc during a change, DB MCP asks the database to cancel it and rolls back instead of committing. This can be too late if the request arrives after the commit, or if the change cannot be rolled back.
- The parameters of each change, and the rows as they were before an UPDATE or DELETE, are kept in `~/.db-mcp/changes/` for 14 days so that you can undo a mistake by hand. To change the number of days, set `keep_changes_days` in `[log]` in `settings.toml`. To keep nothing for a connection, set `keep_changes = false` in `[log]` in `NAME.toml`. `db-mcp log` shows where the files are. Rows lost to TRUNCATE and DROP are not kept.
- On H2, TRUNCATE and schema changes cannot be rolled back. They cannot be previewed, and the form says "取り消せません" (cannot be undone).
- If DB MCP cannot tell whether a change was committed, for example because the connection dropped, it returns `OUTCOME_UNKNOWN`. It also writes a record before each change, so you can find these cases with `db-mcp log`.

## What is not allowed

- For production connections, writing is denied by default and cannot be enabled with a command. It works only after you edit the settings file by hand and confirm the changes with `db-mcp connection review NAME`.
- You cannot use a statement that contains two or more changes, procedure calls, GRANT, or BEGIN and COMMIT. CREATE TRIGGER on SQLite and CREATE INDEX CONCURRENTLY on PostgreSQL are not available either.
