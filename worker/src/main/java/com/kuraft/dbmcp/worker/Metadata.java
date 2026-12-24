package com.kuraft.dbmcp.worker;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Reads information about schemas and tables in the way all JDBC drivers share. */
final class Metadata {
    private static final int PAGE = 200;
    private static final int MAX_TEXT = 1000;
    private static final int MAX_DEFINITION = 10_000;

    private final Connection c;
    private final DatabaseMetaData d;
    private final Profile profile;

    Metadata(Connection c, Profile profile) throws SQLException {
        this.c = c;
        this.d = c.getMetaData();
        this.profile = profile;
    }

    Map<String, Object> answer(Map<String, Object> m) throws SQLException, Failure {
        String database = (String) m.get("databaseName");
        String schema = (String) m.get("schemaName");
        String kind = (String) m.get("kind");
        int offset = m.get("offset") instanceof Integer i ? i : 0;
        // In a database without schemas, the AI can put the name in either field with the same meaning.
        if (profile.usesCatalogOnly() && database == null) database = schema;
        if (profile.usesCatalogOnly()) schema = null;
        return switch (String.valueOf(m.get("what"))) {
            case "schemas" -> schemas();
            case "kinds" -> Map.of("kinds", kinds());
            case "objects" -> page(objects(database, schema, kind, (name, comment) -> true, true), offset);
            case "describe" -> m.get("objectNames") instanceof List<?> names ? describeAll(database, schema, kind, names)
                    : describe(database, schema, kind, (String) m.get("objectName"));
            case "search" -> search(database, schema, kind, (String) m.get("namePattern"), offset);
            case "locate" -> locate(database, schema, (String) m.get("objectName"));
            default -> throw new Failure("DRIVER_FAILED", "Unknown kind of information: " + m.get("what"));
        };
    }

    private Map<String, Object> schemas() throws SQLException {
        String currentDatabase = c.getCatalog();
        String currentSchema = null;
        try {
            currentSchema = c.getSchema();
        } catch (SQLException | AbstractMethodError ignored) {
            // A database without schemas.
        }
        List<Map<String, Object>> list = new ArrayList<>();
        if (!profile.usesCatalogOnly()) {
            try (ResultSet r = d.getSchemas()) {
                while (r.next()) {
                    String name = r.getString("TABLE_SCHEM");
                    if (name.matches("pg_(toast|temp|toast_temp)(_\\d+)?")) continue;
                    String catalog = r.getString("TABLE_CATALOG");
                    list.add(schema(catalog == null ? currentDatabase : catalog, name, name.equals(currentSchema)));
                }
            }
        }
        if (list.isEmpty()) {
            try (ResultSet r = d.getCatalogs()) {
                while (r.next()) {
                    String name = r.getString("TABLE_CAT");
                    list.add(schema(name, null, name.equals(currentDatabase)));
                }
            }
        }
        if (list.isEmpty() && profile.onlySchema() != null) list.add(schema(null, profile.onlySchema(), true));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schemas", list);
        return m;
    }

    private Map<String, Object> schema(String database, String name, boolean isDefault) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("databaseName", database);
        m.put("schemaName", name);
        if (isDefault) m.put("isDefault", true);
        if (profile.isSystemSchema(database, name)) m.put("isSystem", true);
        return m;
    }

    private List<String> kinds() throws SQLException {
        List<String> r = new ArrayList<>();
        try (ResultSet t = d.getTableTypes()) {
            while (t.next()) r.add(t.getString(1).strip());
        }
        if (profile.hasRoutines()) {
            r.add("FUNCTION");
            r.add("PROCEDURE");
        }
        return r;
    }

    /** If kind is null, tables, views, functions and procedures. Indexes, types and so on are returned only when asked for. */
    private List<Map<String, Object>> objects(String database, String schema, String kind, BiPredicate<String, String> filter, boolean system)
            throws SQLException, Failure {
        List<Map<String, Object>> list = new ArrayList<>();
        String wanted = kind == null ? null : kind.strip().toUpperCase(Locale.ROOT);
        if (wanted == null || !wanted.equals("FUNCTION") && !wanted.equals("PROCEDURE")) {
            String[] types = tableTypes(wanted);
            try (ResultSet r = d.getTables(database, pattern(schema), "%", types)) {
                while (r.next()) {
                    String type = r.getString("TABLE_TYPE");
                    add(list, r.getString("TABLE_CAT"), r.getString("TABLE_SCHEM"), type == null ? "TABLE" : type.strip(),
                            r.getString("TABLE_NAME"), null, r.getString("REMARKS"), filter, system);
                }
            }
        }
        if (!profile.hasRoutines()) {
            if (wanted != null && (wanted.equals("FUNCTION") || wanted.equals("PROCEDURE")))
                throw new Failure("SQL_ERROR", "This product does not store functions or procedures in the database");
            sort(list);
            return list;
        }
        if (wanted == null || wanted.equals("FUNCTION")) {
            try (ResultSet r = d.getFunctions(database, pattern(schema), "%")) {
                while (r.next())
                    add(list, r.getString("FUNCTION_CAT"), r.getString("FUNCTION_SCHEM"), "FUNCTION", r.getString("FUNCTION_NAME"),
                            r.getString("SPECIFIC_NAME"), r.getString("REMARKS"), filter, system);
            } catch (SQLException | AbstractMethodError e) {
                if (wanted != null) throw e;
            }
        }
        if (wanted == null || wanted.equals("PROCEDURE")) {
            // Some drivers return functions as procedures too. Their type column is unreliable, so remove what the list of functions contains.
            Set<String> functions = functionNames(database, schema);
            try (ResultSet r = d.getProcedures(database, pattern(schema), "%")) {
                while (r.next()) {
                    if (functions.contains(r.getString("PROCEDURE_CAT") + "\0" + r.getString("PROCEDURE_SCHEM") + "\0" + r.getString("SPECIFIC_NAME"))) continue;
                    add(list, r.getString("PROCEDURE_CAT"), r.getString("PROCEDURE_SCHEM"), "PROCEDURE", r.getString("PROCEDURE_NAME"),
                            r.getString("SPECIFIC_NAME"), r.getString("REMARKS"), filter, system);
                }
            } catch (SQLException | AbstractMethodError e) {
                if (wanted != null) throw e;
            }
        }
        sort(list);
        return list;
    }

    private Set<String> functionNames(String database, String schema) throws SQLException {
        Set<String> names = new HashSet<>();
        try (ResultSet r = d.getFunctions(database, pattern(schema), "%")) {
            while (r.next()) names.add(r.getString("FUNCTION_CAT") + "\0" + r.getString("FUNCTION_SCHEM") + "\0" + r.getString("SPECIFIC_NAME"));
        } catch (SQLException | AbstractMethodError e) {
            // If the driver cannot list functions, return everything.
        }
        return names;
    }

    private String[] tableTypes(String wanted) throws SQLException, Failure {
        List<String> all = kinds();
        if (wanted == null)
            return all.stream().filter(t -> t.matches("(BASE |PARTITIONED |FOREIGN |VIRTUAL )?TABLE|(MATERIALIZED )?VIEW")).toArray(String[]::new);
        // H2 and some others call a table BASE TABLE.
        for (String t : wanted.equals("TABLE") ? List.of("TABLE", "BASE TABLE") : List.of(wanted))
            if (all.contains(t)) return new String[] {t};
        throw new Failure("SQL_ERROR", "This connection has no such kind: " + wanted + ". Available kinds: " + String.join(", ", all));
    }

    private void add(List<Map<String, Object>> list, String database, String schema, String kind, String name, String specific,
            String comment, BiPredicate<String, String> filter, boolean system) {
        // MySQL returns VIEW as the comment of a view.
        if (comment != null && (comment.isBlank() || comment.equals(kind))) comment = null;
        if (!filter.test(name, comment) || !system && profile.isSystemSchema(database, schema)) return;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("databaseName", database);
        m.put("schemaName", schema);
        m.put("kind", kind);
        m.put("name", name);
        // Where functions with the same name can differ by their arguments, also return a name that tells them apart.
        if (specific != null && !specific.equals(name)) m.put("specificName", specific);
        if (comment != null) m.put("comment", Values.cut(comment, 200));
        list.add(m);
    }

    private static void sort(List<Map<String, Object>> list) {
        Comparator<Map<String, Object>> by = Comparator.comparing(m -> String.valueOf(m.get("databaseName")));
        for (String key : List.of("schemaName", "kind", "table", "name", "specificName"))
            by = by.thenComparing(m -> String.valueOf(m.get(key)));
        list.sort(by);
    }

    private static Map<String, Object> page(List<Map<String, Object>> all, int offset) {
        int from = Math.clamp(offset, 0, all.size());
        int to = Math.min(from + PAGE, all.size());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("objects", new ArrayList<>(all.subList(from, to)));
        m.put("total", all.size());
        if (to < all.size()) m.put("nextOffset", to);
        return m;
    }

    /** Whether a text has * or %, so that it is compared with a whole name, comment or word of a comment. */
    private static boolean isPattern(String text) { return text.contains("*") || text.contains("%"); }

    /** Ignores case. A pattern is compared with the whole text. Otherwise, every word must appear somewhere in the text. */
    static Predicate<String> matcher(String text) {
        if (!isPattern(text)) {
            List<String> words = List.of(text.strip().toLowerCase(Locale.ROOT).split("\\s+"));
            return s -> words.stream().allMatch(s.toLowerCase(Locale.ROOT)::contains);
        }
        StringBuilder regex = new StringBuilder();
        for (String part : text.replace('%', '*').splitWithDelimiters("\\*", -1))
            regex.append(part.equals("*") ? ".*" : Pattern.quote(part));
        Pattern p = Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.DOTALL);
        return s -> p.matcher(s).matches();
    }

    /** Finds objects whose name or comment matches. Those whose name matches come first. */
    private Map<String, Object> search(String database, String schema, String kind, String text, int offset) throws SQLException, Failure {
        Predicate<String> matcher = matcher(text);
        BiPredicate<String, String> filter = (name, comment) -> comment == null ? matcher.test(name)
                : isPattern(text) ? matcher.test(name) || matcher.test(comment) || Stream.of(comment.split("[^\\p{L}\\p{N}_]+")).anyMatch(matcher)
                // One word can be in the name and another in the comment.
                : matcher.test(name + "\n" + comment);
        boolean column = "COLUMN".equalsIgnoreCase(kind);
        List<Map<String, Object>> list = column ? new ArrayList<>() : objects(database, schema, kind, filter, database != null || schema != null);
        if (kind == null || column) {
            try (ResultSet r = d.getColumns(database, pattern(schema), "%", "%")) {
                while (r.next()) {
                    String cat = r.getString("TABLE_CAT"), sch = r.getString("TABLE_SCHEM"), table = r.getString("TABLE_NAME");
                    String columnName = r.getString("COLUMN_NAME"), type = r.getString("TYPE_NAME"), comment = r.getString("REMARKS");
                    if (!filter.test(columnName, comment) || database == null && schema == null && (profile.isSystemSchema(cat, sch) || profile.isSystemTable(table))) continue;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("databaseName", cat);
                    m.put("schemaName", sch);
                    m.put("kind", "COLUMN");
                    m.put("table", table);
                    m.put("name", columnName);
                    m.put("type", type);
                    if (comment != null && !comment.isBlank()) m.put("comment", Values.cut(comment, 200));
                    list.add(m);
                }
            }
            sort(list);
        }
        list.sort(Comparator.comparing(m -> !matcher.test((String) m.get("name"))));
        return page(list, offset);
    }

    /** Finds the actual name so that it can be quoted. */
    private Map<String, Object> locate(String database, String schema, String table) throws SQLException, Failure {
        Map<String, Object> found = find(database, schema, null, table);
        String quote = d.getIdentifierQuoteString();
        found.put("identifierQuote", quote == null || quote.isBlank() ? null : quote);
        found.put("catalogInSelect", profile.usesCatalogOnly() || d.supportsCatalogsInDataManipulation());
        found.put("catalogSeparator", d.getCatalogSeparator());
        return found;
    }

    /** Narrows the name down to one table. Finds it even if the case differs. */
    private Map<String, Object> find(String database, String schema, String kind, String name) throws SQLException, Failure {
        String[] types = kind == null ? null : tableTypes(kind.strip().toUpperCase(Locale.ROOT));
        List<Map<String, Object>> exact = new ArrayList<>(), similar = new ArrayList<>();
        for (String variant : new String[] {name, name.toLowerCase(Locale.ROOT), name.toUpperCase(Locale.ROOT)}) {
            try (ResultSet r = d.getTables(database, pattern(schema), pattern(variant), types)) {
                while (r.next()) {
                    String type = String.valueOf(r.getString("TABLE_TYPE")).strip();
                    String found = r.getString("TABLE_NAME");
                    if (types == null && (type.contains("INDEX") || type.equals("SEQUENCE") || type.equals("TYPE"))) continue;
                    if (!found.equalsIgnoreCase(name)) continue;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("databaseName", r.getString("TABLE_CAT"));
                    m.put("schemaName", r.getString("TABLE_SCHEM"));
                    m.put("kind", type);
                    m.put("name", found);
                    String comment = r.getString("REMARKS");
                    if (comment != null && !comment.isBlank()) m.put("comment", Values.cut(comment, MAX_TEXT));
                    List<Map<String, Object>> to = found.equals(name) ? exact : similar;
                    if (!to.contains(m)) to.add(m);
                }
            }
        }
        if (exact.isEmpty() && similar.isEmpty())
            similar.addAll(objects(database, schema, kind == null || types == null ? null : kind, (n, comment) -> n.equalsIgnoreCase(name), true).stream()
                    .filter(m -> !"FUNCTION".equals(m.get("kind")) && !"PROCEDURE".equals(m.get("kind"))).toList());
        List<Map<String, Object>> hits = exact.isEmpty() ? similar : exact;
        if (hits.size() > 1) {
            // If the schema is not given, choose the current one.
            String catalog = c.getCatalog(), current = profile.usesCatalogOnly() ? null : c.getSchema();
            List<Map<String, Object>> here = hits.stream().filter(m -> profile.usesCatalogOnly()
                    ? String.valueOf(m.get("databaseName")).equals(catalog) : String.valueOf(m.get("schemaName")).equals(current)).toList();
            if (here.size() == 1) hits = here;
        }
        if (hits.isEmpty()) throw new Failure("SQL_ERROR", "Not found: " + name + ". Look for it with search_database_objects");
        if (hits.size() > 1)
            throw new Failure("SQL_ERROR", "Several objects have this name. Specify databaseName and schemaName: "
                    + String.join(", ", hits.stream().limit(5).map(m -> m.get("databaseName") + "." + m.get("schemaName") + "." + m.get("name")).toList()));
        return new LinkedHashMap<>(hits.getFirst());
    }

    /** Describes several objects. One that cannot be described does not spoil the others. */
    private Map<String, Object> describeAll(String database, String schema, String kind, List<?> names) throws SQLException {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Object name : names) {
            try {
                list.add(describe(database, schema, kind, (String) name));
            } catch (Failure e) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", name);
                m.put("error", e.getMessage());
                list.add(m);
            }
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("descriptions", list);
        return r;
    }

    /** A name can have its schema in front, as in SQL. */
    private Map<String, Object> describe(String database, String schema, String kind, String name) throws SQLException, Failure {
        Failure failure;
        try {
            return describeExactly(database, schema, kind, name);
        } catch (Failure e) {
            failure = e;
        }
        String given = profile.usesCatalogOnly() ? database : schema;
        boolean split = false;
        // The name of the table can have dots too, so try every dot.
        for (int dot = name.lastIndexOf('.'); dot > 0; dot = name.lastIndexOf('.', dot - 1)) {
            String owner = name.substring(0, dot), own = name.substring(dot + 1);
            if (own.isEmpty() || given != null && !given.equalsIgnoreCase(owner)) continue;
            // The schema can be given both ways. Then it is the same one.
            if (given != null) owner = given;
            try {
                return profile.usesCatalogOnly() ? describeExactly(owner, null, kind, own) : describeExactly(database, owner, kind, own);
            } catch (Failure e) {
                if (!split) failure = e;
                split = true;
            }
        }
        throw failure;
    }

    private Map<String, Object> describeExactly(String database, String schema, String kind, String name) throws SQLException, Failure {
        if ("FUNCTION".equalsIgnoreCase(kind) || "PROCEDURE".equalsIgnoreCase(kind))
            return routine(database, schema, kind.equalsIgnoreCase("FUNCTION"), name);
        Map<String, Object> m = find(database, schema, kind, name);
        String cat = (String) m.get("databaseName"), sch = (String) m.get("schemaName"), table = (String) m.get("name");
        List<String> unavailable = new ArrayList<>();
        part(m, unavailable, "columns", () -> columns(cat, sch, table));
        part(m, unavailable, "primaryKey", () -> primaryKey(cat, sch, table));
        part(m, unavailable, "foreignKeys", () -> keys(d.getImportedKeys(cat, sch, table), "FK", "PK"));
        part(m, unavailable, "referencedBy", () -> keys(d.getExportedKeys(cat, sch, table), "PK", "FK"));
        part(m, unavailable, "indexes", () -> indexes(cat, sch, table));
        part(m, unavailable, "allowedValues", () -> allowedValues(cat, sch, table));
        part(m, unavailable, "checkConstraints", () -> profile.checkConstraints(c, cat, sch, table));
        part(m, unavailable, "definition", () -> definition(cat, sch, String.valueOf(m.get("kind")), table));
        if (!unavailable.isEmpty()) m.put("unavailable", unavailable);
        return m;
    }

    private interface Part { Object get() throws SQLException; }

    /** Adds one item. Leaves it out if it is null, which means that it does not apply here. */
    private void part(Map<String, Object> m, List<String> unavailable, String name, Part part) {
        try {
            Object value = part.get();
            if (value != null) m.put(name, value);
        } catch (SQLException | RuntimeException | AbstractMethodError e) {
            unavailable.add(name);
            // Some products refuse every further statement of the transaction after an error.
            try {
                c.rollback();
            } catch (SQLException | RuntimeException ignored) {
                // A database without transactions.
            }
        }
    }

    /** The values of each enum column by the name of the column, or null if there are none. */
    private Map<String, List<String>> allowedValues(String cat, String sch, String table) throws SQLException {
        Map<String, List<String>> r = profile.allowedValues(c, cat, sch, table);
        return r.isEmpty() ? null : r;
    }

    private String definition(String cat, String sch, String kind, String table) throws SQLException {
        String text = profile.definition(c, cat, sch, kind, table);
        if (text == null || text.length() <= MAX_DEFINITION) return text;
        return Values.cut(text, MAX_DEFINITION) + "\n… (the first " + MAX_DEFINITION + " of " + text.length() + " characters)";
    }

    private List<Map<String, Object>> columns(String cat, String sch, String table) throws SQLException {
        List<Map<String, Object>> list = new ArrayList<>();
        try (ResultSet r = d.getColumns(cat, pattern(sch), pattern(table), "%")) {
            while (r.next()) {
                // Some drivers allow each column to be read only once and in order. Read them in the order of the JDBC specification.
                String columnName = r.getString("COLUMN_NAME"), type = r.getString("TYPE_NAME");
                int size = r.getInt("COLUMN_SIZE"), digits = r.getInt("DECIMAL_DIGITS");
                int nullable = r.getInt("NULLABLE");
                String comment = r.getString("REMARKS"), def = r.getString("COLUMN_DEF");
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", columnName);
                m.put("type", type);
                if (size > 0 && size < Integer.MAX_VALUE) m.put("size", size);
                if (digits > 0) m.put("scale", digits);
                m.put("nullable", nullable == DatabaseMetaData.columnNullable ? Boolean.TRUE : nullable == DatabaseMetaData.columnNoNulls ? false : null);
                if (def != null) m.put("default", Values.cut(def, MAX_TEXT));
                if (comment != null && !comment.isBlank()) m.put("comment", Values.cut(comment, MAX_TEXT));
                list.add(m);
            }
        }
        return list;
    }

    private List<String> primaryKey(String cat, String sch, String table) throws SQLException {
        TreeMap<Integer, String> keys = new TreeMap<>();
        try (ResultSet r = d.getPrimaryKeys(cat, sch, table)) {
            while (r.next()) {
                String column = r.getString("COLUMN_NAME");
                keys.put((int) r.getShort("KEY_SEQ"), column);
            }
        }
        return new ArrayList<>(keys.values());
    }

    /** mine is the side of this table, other the side of the other table. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> keys(ResultSet rs, String mine, String other) throws SQLException {
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        try (rs) {
            Set<String> seen = new HashSet<>();
            int unnamed = 0;
            while (rs.next()) {
                String cat = rs.getString(other + "TABLE_CAT"), sch = rs.getString(other + "TABLE_SCHEM"), table = rs.getString(other + "TABLE_NAME");
                String from = rs.getString(mine + "COLUMN_NAME"), to = rs.getString(other + "COLUMN_NAME");
                short seq = rs.getShort("KEY_SEQ");
                String name = rs.getString("FK_NAME");
                if (name == null && seq == 1) unnamed++;
                String key = cat + "\0" + sch + "\0" + table + "\0" + (name == null ? unnamed : name);
                // The MySQL driver repeats a row when the other table has several unique indexes.
                if (!seen.add(key + "\0" + seq + "\0" + from + "\0" + to)) continue;
                Map<String, Object> m = byName.computeIfAbsent(key, k -> {
                    Map<String, Object> n = new LinkedHashMap<>();
                    n.put("name", name);
                    n.put("columns", new ArrayList<String>());
                    n.put("table", (sch != null ? sch : cat) == null ? table : (sch != null ? sch : cat) + "." + table);
                    n.put("tableColumns", new ArrayList<String>());
                    return n;
                });
                ((List<String>) m.get("columns")).add(from);
                ((List<String>) m.get("tableColumns")).add(to);
            }
        }
        return new ArrayList<>(byName.values());
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> indexes(String cat, String sch, String table) throws SQLException {
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        // approximate = true avoids heavy work such as recalculating statistics.
        try (ResultSet r = d.getIndexInfo(cat, sch, table, false, true)) {
            while (r.next()) {
                boolean nonUnique = r.getBoolean("NON_UNIQUE");
                String index = r.getString("INDEX_NAME");
                short type = r.getShort("TYPE");
                String column = r.getString("COLUMN_NAME");
                if (type == DatabaseMetaData.tableIndexStatistic || index == null) continue;
                Map<String, Object> m = byName.computeIfAbsent(index, k -> {
                    Map<String, Object> n = new LinkedHashMap<>();
                    n.put("name", k);
                    n.put("unique", !nonUnique);
                    n.put("columns", new ArrayList<String>());
                    return n;
                });
                ((List<String>) m.get("columns")).add(column);
            }
        }
        return new ArrayList<>(byName.values());
    }

    private Map<String, Object> routine(String database, String schema, boolean function, String name) throws SQLException, Failure {
        String own = function ? "FUNCTION" : "PROCEDURE";
        List<Map<String, Object>> hits = objects(database, schema, own, (n, comment) -> n.equalsIgnoreCase(name), true);
        if (hits.isEmpty()) hits = objects(database, schema, own, (n, comment) -> true, true).stream()
                .filter(m -> name.equals(m.get("specificName"))).toList();
        if (hits.isEmpty()) throw new Failure("SQL_ERROR", "Not found: " + name + ". Look for it with search_database_objects");
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> hit : hits.subList(0, Math.min(hits.size(), 20))) {
            Map<String, Object> m = new LinkedHashMap<>(hit);
            List<String> unavailable = new ArrayList<>();
            String cat = (String) hit.get("databaseName"), sch = (String) hit.get("schemaName");
            Object specific = hit.getOrDefault("specificName", hit.get("name"));
            part(m, unavailable, "arguments", () -> arguments(m, function, cat, sch, (String) hit.get("name"), specific));
            if (!unavailable.isEmpty()) m.put("unavailable", unavailable);
            list.add(m);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("routines", list);
        return r;
    }

    private List<Map<String, Object>> arguments(Map<String, Object> routine, boolean function, String cat, String sch, String name, Object specific)
            throws SQLException {
        List<Map<String, Object>> list = new ArrayList<>();
        List<Map<String, Object>> resultColumns = new ArrayList<>();
        try (ResultSet r = function ? d.getFunctionColumns(cat, pattern(sch), pattern(name), "%")
                : d.getProcedureColumns(cat, pattern(sch), pattern(name), "%")) {
            while (r.next()) {
                String column = r.getString("COLUMN_NAME");
                short mode = r.getShort("COLUMN_TYPE");
                String type = r.getString("TYPE_NAME");
                String found = r.getString("SPECIFIC_NAME");
                if (found != null && !found.equals(specific)) continue;
                // The numbers for the direction differ between functions and procedures.
                String direction = switch (mode) {
                    case 1 -> "in";
                    case 2 -> "inout";
                    case 3 -> function ? "out" : "resultColumn";
                    case 4 -> function ? "return" : "out";
                    case 5 -> function ? "resultColumn" : "return";
                    default -> "unknown";
                };
                if (direction.equals("return")) {
                    routine.put("returns", type);
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", column);
                m.put("type", type);
                if (direction.equals("resultColumn")) {
                    resultColumns.add(m);
                    continue;
                }
                m.put("direction", direction);
                list.add(m);
            }
        }
        if (!resultColumns.isEmpty()) routine.put("resultColumns", resultColumns);
        return list;
    }

    /** Escapes a name for the arguments that JDBC reads as a name pattern. */
    private String pattern(String name) throws SQLException {
        if (name == null) return null;
        String escape = d.getSearchStringEscape();
        if (escape == null || escape.isEmpty()) return name;
        return name.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
    }
}
