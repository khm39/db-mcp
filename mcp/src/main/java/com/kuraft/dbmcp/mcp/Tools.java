package com.kuraft.dbmcp.mcp;

import com.kuraft.dbmcp.core.DbmcpException;
import com.kuraft.dbmcp.core.service.Caller;
import com.kuraft.dbmcp.core.service.Service;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The names, descriptions and inputs of the 14 tools for the AI. */
final class Tools {
    interface Call { Map<String, Object> run(Service s, Caller c, Args a) throws DbmcpException; }

    record Definition(String name, String title, String description, Map<String, Object> properties, List<String> required, Call call) {
        /** Tools that could change data. A preview also runs the change before rolling it back. */
        boolean writes() { return name.endsWith("_change"); }

        Map<String, Object> schema() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "object");
            m.put("properties", properties);
            m.put("required", required);
            m.put("additionalProperties", false);
            return m;
        }
    }

    private static final Map<String, Object> CONNECTION = text("The name of the connection. Pass the connectionId from list_database_connections as it is. Example: dev-orders");
    private static final Map<String, Object> DATABASE = text("The database name. If omitted, the connected database. Not needed for SQLite or H2 when the database file is opened directly. Example: shop");
    private static final Map<String, Object> SCHEMA = text("The schema name. If omitted, all schemas. Example: public");
    private static final Map<String, Object> OFFSET = integer("Where to continue reading. Pass the nextOffset of the previous result as it is. Omit it the first time", 0, null);
    private static final Map<String, Object> ROWS = integer("The maximum number of rows to return. If omitted, the connection's setting (100 by default). Example: 20", 1, 1000);

    private static final Map<String, Object> CHANGE = text("One SQL statement that makes a change. Write values as ? and pass them as parameters. Example: UPDATE orders SET status = ? WHERE id = ?");

    private Tools() {}

    static final List<Definition> ALL = List.of(
        new Definition("list_database_connections", "List connections",
            "Lists the database connections that the user has registered. For any work with a database, call this first and pass the returned connectionId to the other tools. "
            + "Also shows the environment (development, staging, production), the permission for each kind of operation (allow, ask, deny), whether writing is possible (canWrite), and why a connection cannot be used. "
            + "It cannot add connections or change permissions. If that is needed, ask the user to do it in a terminal.",
            Map.of(), List.of(), (s, c, a) -> s.listConnections()),
        new Definition("test_database_connection", "Test a connection",
            "Checks whether the connection works. Also returns the product and version, whether it was verified that the read account cannot write, the quotes to put around names, "
            + "and how upper and lower case are treated in unquoted names. Use it to learn the product or the quotes before writing SQL, or to investigate a failed connection. "
            + "It runs only fixed checks and does not read the contents of tables.",
            props("connectionId", CONNECTION), List.of("connectionId"), (s, c, a) -> s.testConnection(c, a.required("connectionId"))),
        new Definition("list_database_schemas", "List schemas",
            "Lists the names of the schemas and databases on the connection. Use it before looking for tables, to learn which schemas exist. "
            + "isDefault marks the one used when no schema name is written. isSystem marks those that the product uses itself. "
            + "If you know part of the table's name, search_database_objects is faster.",
            props("connectionId", CONNECTION), List.of("connectionId"),
            (s, c, a) -> s.metadata(c, a.required("connectionId"), "List schemas", request("schemas"))),
        new Definition("list_schema_object_kinds", "List kinds of objects",
            "Lists the kinds of objects available on the connection (TABLE, VIEW, FUNCTION, PROCEDURE and so on). "
            + "The names of the kinds differ between products, so use it when you do not know what to pass as kind to list_schema_objects. "
            + "If you only want to see tables and views, you do not need to call it.",
            props("connectionId", CONNECTION), List.of("connectionId"),
            (s, c, a) -> s.metadata(c, a.required("connectionId"), "List kinds of objects", request("kinds"))),
        new Definition("list_schema_objects", "List tables and other objects",
            "Returns the names and comments of up to 200 tables, views, functions and procedures in a schema. Use it to get an overview of a whole schema. "
            + "If there are more, nextOffset is returned. Pass it as offset and call again. Indexes, sequences and so on are returned only if you specify kind. "
            + "It does not return columns. To see columns, use get_database_object_description. To search by name, use search_database_objects.",
            props("connectionId", CONNECTION, "databaseName", DATABASE, "schemaName", SCHEMA,
                "kind", text("The kind. If omitted, tables, views, functions and procedures. Example: TABLE"), "offset", OFFSET), List.of("connectionId"),
            (s, c, a) -> s.metadata(c, a.required("connectionId"), "List: " + place(a, a.text("kind")), located(a, "objects"))),
        new Definition("get_database_object_description", "Describe a table or function",
            "Returns the columns, types, primary key, foreign keys, tables that refer to this one, indexes and comments of tables and views. Use it to check the names and types of columns before writing SQL. "
            + "It also returns what values are accepted (allowedValues of enum columns, checkConstraints) and the SQL of a view (definition). For SQLite, definition is the CREATE statement, which includes the CHECK constraints. "
            + "To join several tables, describe them all in one call with objectNames. "
            + "If you pass FUNCTION or PROCEDURE as kind, it returns the types of the arguments and the return value. If several functions have the same name, it returns all of them. "
            + "Items that the product could not provide are listed in unavailable. Note that this does not mean the same as empty. It does not return the contents of the table.",
            props("connectionId", CONNECTION, "databaseName", DATABASE, "schemaName", SCHEMA,
                "kind", text("The kind. Can be omitted for tables and views. FUNCTION for a function, PROCEDURE for a procedure"),
                "objectName", text("The name of one table or function, without quotes. Example: orders"),
                "objectNames", names("The names of several tables or functions, up to " + Args.MAX_NAMES + ", instead of objectName. If they are in different schemas, omit schemaName and put the schema in front. Example: [\"sales.orders\", \"stock.products\"]")),
            List.of("connectionId"),
            (s, c, a) -> s.metadata(c, a.required("connectionId"), "Describe: " + place(a, String.join(", ", a.names("objectName", "objectNames"))), located(a, "describe"))),
        new Definition("preview_table_data", "Preview table rows",
            "Reads the first rows of a table or view without writing SQL. Use it for a quick look at what values it contains. The rows are in no particular order. "
            + "If you need conditions, sorting, aggregation or joins, use execute_sql_query. "
            + "If more rows remain, resultSetId and nextOffset are returned, and you can read on with fetch_query_result.",
            props("connectionId", CONNECTION, "databaseName", DATABASE, "schemaName", SCHEMA,
                "tableName", text("The name of the table or view, without the schema name and without quotes. Example: orders"), "maxRowCount", ROWS), List.of("connectionId", "tableName"),
            (s, c, a) -> s.preview(c, a.required("connectionId"), a.text("databaseName"), a.text("schemaName"), a.required("tableName"), a.integer("maxRowCount"))),
        new Definition("execute_sql_query", "Run a read query",
            "Runs one SQL statement that reads (SELECT, WITH, SHOW, EXPLAIN and so on) and returns its columns and rows. To change data or the schema, use execute_sql_change. EXPLAIN ANALYZE cannot be used. "
            + "Do not write values directly in the SQL. Write ? and pass them in queryParameters. Example: queryText is SELECT id FROM orders WHERE status = ? and queryParameters is [\"paid\"]. "
            + "For large tables, narrow the result down with conditions or aggregation. If more rows remain, resultSetId and nextOffset are returned, so read on with fetch_query_result. "
            + "When a word such as update is the name of a column, put it in quotes. Write the ? operator of JSONB in PostgreSQL as ??. "
            + "Numbers with many digits are returned as strings, and binary data only as its size.",
            props("connectionId", CONNECTION, "queryText", text("One SQL statement. Example: SELECT status, count(*) FROM orders GROUP BY status"),
                "queryParameters", parameters(), "maxRowCount", ROWS), List.of("connectionId", "queryText"),
            (s, c, a) -> s.query(c, a.required("connectionId"), a.required("queryText"), a.list("queryParameters"), a.integer("maxRowCount"))),
        new Definition("preview_sql_change", "Preview a change",
            "Runs one SQL statement that changes data or the schema, rolls it back at once, and returns the number of rows that would change. The data does not change. Use it before execute_sql_change to check that the conditions are correct. "
            + "For UPDATE and DELETE, returns some of the affected rows in sampleRows, with their values before the change. Always look at them to check that they are all rows you want to change. "
            + "If other rows also change through triggers or foreign keys, their number is in otherChangedRowCount. The number of rows that DROP or TRUNCATE deletes is in removedRowCount. "
            + "While it runs, rows or tables are locked, and sequences advance and do not go back. It cannot be used for changes that DB MCP cannot confirm can be rolled back (such as CREATE and TRUNCATE on H2).",
            props("connectionId", CONNECTION, "queryText", CHANGE, "queryParameters", parameters(), "queryParameterSets", parameterSets()),
            List.of("connectionId", "queryText"), (s, c, a) -> s.previewChange(c, a.required("connectionId"), a.required("queryText"), a.sets())),
        new Definition("execute_sql_change", "Run a change",
            "Runs and commits one SQL statement that changes data (INSERT, UPDATE, DELETE, MERGE, TRUNCATE) or the schema (CREATE, ALTER, DROP). "
            + "For data changes, always put the number of rows that should change in expectedRowCount. If the actual number differs or is over the limit, the change is rolled back instead of committed, and an error is returned. "
            + "After a mismatch, you cannot retry with only the number changed. First use preview_sql_change to check that the affected rows are the intended ones. "
            + "To repeat the same SQL with different values, put them together in queryParameterSets. They are committed only if all of them succeed. "
            + "For INSERT, the keys that the database generated are in generatedKeys. RETURNING also works (PostgreSQL and SQLite). "
            + "On connections whose permission is ask, a confirmation form is shown to the user. BEGIN, COMMIT, GRANT and procedure calls are not possible. "
            + "If OUTCOME_UNKNOWN is returned, check the current values before trying again.",
            props("connectionId", CONNECTION, "queryText", CHANGE, "queryParameters", parameters(), "queryParameterSets", parameterSets(),
                "expectedRowCount", integer("The number of rows that should change. With queryParameterSets, the total. Does not include rows that change as a side effect. Omit it for schema changes and TRUNCATE. Example: 1", 0, null),
                "reason", text("What the change is for. Used for the user's confirmation and the log. Example: Correct the status of order 42 to paid")),
            List.of("connectionId", "queryText", "reason"),
            (s, c, a) -> s.change(c, a.required("connectionId"), a.required("queryText"), a.sets(), a.required("reason"), a.count("expectedRowCount"))),
        new Definition("fetch_query_result", "Read more of a result",
            "Returns the next rows of a result from execute_sql_query or preview_table_data. It does not run the SQL again but reads from the result stored the first time (up to 1,000 rows, for 10 minutes), so the rows do not shift even if the data changes meanwhile. "
            + "Pass the resultSetId and nextOffset of the previous result. When nextOffset is no longer returned, you have reached the end. "
            + "If you get RESULT_EXPIRED, run the SQL again if you need to.",
            props("resultSetId", text("The ID of the result. Example: r-17"), "offset", integer("The row to start reading from. Pass the nextOffset of the previous result as it is. Example: 100", 0, null)),
            List.of("resultSetId", "offset"), (s, c, a) -> s.fetch(c, a.required("resultSetId"), a.offset())),
        new Definition("list_recent_sql_queries", "List running and recent SQL",
            "Returns up to 50 running and recent SQL statements that were run from this conversation's server, newest first. Shows their status, elapsed time and number of rows, and the sessionId used to stop them. "
            + "Use it to investigate SQL that takes a long time, or to look back at SQL that was run before. SQL from other programs or other users is not shown.",
            props("connectionId", CONNECTION), List.of("connectionId"), (s, c, a) -> s.recentQueries(a.required("connectionId"))),
        new Definition("cancel_sql_query", "Stop SQL",
            "Stops running SQL. Pass the sessionId from list_recent_sql_queries. sessionId is the ID of the running SQL, not the ID of the Claude Code conversation. "
            + "Only SQL that was run from this server can be stopped. If it has already ended, stopped is false.",
            props("sessionId", text("The ID of the SQL to stop. Example: q-3")), List.of("sessionId"), (s, c, a) -> s.cancel(c, a.required("sessionId"))),
        new Definition("search_database_objects", "Search by name or comment",
            "Searches the names and comments of tables, views, columns, functions and procedures in all schemas, and returns up to 200 of them. Matches in the name come first. Use it when you do not know where something is, as in \"Which table has the customers' email addresses?\". "
            + "Upper and lower case are treated the same. Part of a word is enough, so one short word without * finds the most. If you pass several words, all of them must appear. If you use *, it is compared with the whole name, or with a word of the comment (example: order_*). "
            + "Names are often abbreviated, and comments can be in the language of the user, so also try the user's own words. It does not search the contents of tables. Schemas that the product uses itself are searched only if you specify them in schemaName.",
            props("connectionId", CONNECTION, "namePattern", text("What to search for in names and comments. Examples: email, order_*"), "databaseName", DATABASE, "schemaName", SCHEMA,
                "kind", text("The kind. If omitted, all kinds. COLUMN for columns only, TABLE for tables only"), "offset", OFFSET), List.of("connectionId", "namePattern"),
            (s, c, a) -> s.metadata(c, a.required("connectionId"), "Search: " + a.required("namePattern"), located(a, "search"))));

    private static Map<String, Object> request(String what) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("what", what);
        return m;
    }

    private static Map<String, Object> located(Args a, String what) throws DbmcpException {
        Map<String, Object> m = request(what);
        m.put("databaseName", a.text("databaseName"));
        m.put("schemaName", a.text("schemaName"));
        m.put("kind", a.text("kind"));
        m.put("objectName", a.text("objectName"));
        if (a.has("objectNames")) m.put("objectNames", a.names("objectName", "objectNames"));
        m.put("namePattern", a.text("namePattern"));
        m.put("offset", a.offset());
        return m;
    }

    private static String place(Args a, String name) throws DbmcpException {
        List<String> parts = new ArrayList<>();
        for (String p : new String[] {a.text("databaseName"), a.text("schemaName"), name}) if (p != null) parts.add(p);
        return parts.isEmpty() ? "everything" : String.join(".", parts);
    }

    private static Map<String, Object> text(String description) { return Map.of("type", "string", "description", description); }

    private static Map<String, Object> names(String description) {
        return Map.of("type", "array", "items", Map.of("type", "string"), "maxItems", Args.MAX_NAMES, "description", description);
    }

    private static Map<String, Object> integer(String description, Integer min, Integer max) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "integer");
        m.put("description", description);
        if (min != null) m.put("minimum", min);
        if (max != null) m.put("maximum", max);
        return m;
    }

    private static Map<String, Object> parameters() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "array");
        m.put("description", "The values for the ? marks, in the order they appear. Write strings, numbers, booleans and null as they are. For values whose type matters, such as dates, write "
                + "{\"type\": \"timestamp\", \"value\": \"2026-12-01T00:00:00\"}. Available types: string, integer, decimal, boolean, date, time, timestamp, timestamptz, uuid, binary (Base64)");
        m.put("items", Map.of());
        return m;
    }

    private static Map<String, Object> parameterSets() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "array");
        m.put("description", "A list of parameter sets for repeating the same SQL (up to 1,000 sets). Do not use it together with queryParameters. Example: [[\"paid\", 1], [\"paid\", 2]]");
        m.put("items", Map.of("type", "array", "items", Map.of()));
        return m;
    }

    private static Map<String, Object> props(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
