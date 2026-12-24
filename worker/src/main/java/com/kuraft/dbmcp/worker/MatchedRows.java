package com.kuraft.dbmcp.worker;

import com.kuraft.dbmcp.wire.Frames;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the rows that an UPDATE or DELETE affects, in the same transaction before changing them. Used to show them in a preview and to keep the old values.
 * This is only an aid, so the change goes on even if they cannot be read.
 */
final class MatchedRows {
    private static final int MAX_SAVED_BYTES = 16 * 1024 * 1024;
    private static final int MAX_SAVED_VALUE = 1_000_000;

    private final Session session;
    private final Profile profile;
    private final Connection c;
    /** The SELECT that DB MCP built, and which of the original parameters it uses. */
    private final String sql;
    private final List<?> numbers;

    MatchedRows(Session session, Profile profile, Connection c, Map<?, ?> matched) {
        this.session = session;
        this.profile = profile;
        this.c = c;
        // A SELECT joined with other tables would lock rows in unrelated tables too.
        this.sql = matched.get("sql") + (Boolean.TRUE.equals(matched.get("joined")) ? "" : profile.lockRows());
        this.numbers = (List<?>) matched.get("parameters");
    }

    /** The first few rows, or null if they cannot be read. */
    Map<String, Object> sample(List<?> sets, int rows, int maxBytes, int maxValueChars) throws SQLException, Failure {
        try {
            return read(sets, rows, maxBytes, new Values.Reader(maxValueChars, false));
        } catch (Unreadable e) {
            return null;
        }
    }

    /** Appends all rows to the file. If they cannot be written, this fails and the change is not made. Returns what to add to the reply. */
    Map<String, Object> save(List<?> sets, int maxRows, Path file) throws SQLException, Failure {
        Map<String, Object> rows;
        try {
            rows = read(sets, maxRows, MAX_SAVED_BYTES, new Values.Reader(MAX_SAVED_VALUE, true));
        } catch (Unreadable e) {
            return Map.of("savedRowsProblem", "The rows as they were before the change could not be read, so they were not kept: " + e.getMessage());
        }
        List<?> all = (List<?>) rows.get("rows");
        List<String> lines = new ArrayList<>();
        lines.add(Frames.JSON.writeValueAsString(Map.of("columns", rows.get("columns"))));
        for (Object row : all) lines.add(Frames.JSON.writeValueAsString(row));
        try {
            Files.write(file, lines, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new Failure("INTERNAL_ERROR", "Nothing was changed because the rows as they were before the change could not be saved to a file: " + e.getMessage());
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("savedRows", all.size());
        if (rows.get("truncatedBy") != null) r.put("savedRowsProblem", "There were too many rows to keep them all as they were before the change. Rows kept: " + all.size());
        else if (all.stream().anyMatch(row -> ((List<?>) row).stream().anyMatch(Values::isPartial))) r.put("savedRowsProblem", "Some values in the rows as they were before the change were too long to be kept in full");
        return r;
    }

    private static final class Unreadable extends Exception {
        Unreadable(String message) { super(message, null, false, false); }
    }

    private Map<String, Object> read(List<?> sets, int maxRows, int maxBytes, Values.Reader reader) throws SQLException, Failure, Unreadable {
        // On PostgreSQL a failure makes the whole transaction unusable, so prepare to return to this point.
        Savepoint before = c.getAutoCommit() ? null : c.setSavepoint();
        try (PreparedStatement s = c.prepareStatement(sql)) {
            session.running(s);
            Map<String, Object> all = null;
            int left = maxRows;
            for (Object set : sets) {
                Values.bind(s, numbers.stream().map(n -> ((List<?>) set).get((Integer) n)).toList(), profile.typedByValue());
                Map<String, Object> part;
                try (ResultSet rs = s.executeQuery()) {
                    part = Values.read(rs, left, maxBytes, reader, profile.typedByValue());
                }
                all = Values.merge(all, part);
                left = maxRows - ((List<?>) all.get("rows")).size();
                if (all.get("truncatedBy") != null) break;
            }
            return all;
        } catch (SQLException | IndexOutOfBoundsException e) {
            session.checkCancelled();
            if (before != null) c.rollback(before);
            throw new Unreadable(e instanceof SQLException x ? session.sqlFailure(x).getMessage() : "The number of parameters does not match the number of ? marks");
        }
    }
}
