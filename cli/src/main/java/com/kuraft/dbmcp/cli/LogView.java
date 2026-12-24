package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.wire.Frames;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

/** db-mcp log … */
final class LogView {
    private LogView() {}

    /** Which records to show. If connection is null, those of all connections. */
    record Filter(String connection, LocalDate date, int count, boolean errors) {
        boolean accepts(Map<String, Object> r) {
            return (connection == null || connection.equals(r.get("connection"))) && (!errors || r.get("error") != null || unfinished(r));
        }
    }

    static void show(Home home, Filter filter, Consumer<String> out) throws IOException {
        List<Map<String, Object>> records = read(home.logs().resolve(filter.date.toString()));
        // Leaves out the record written before a change if there is one for its end. Otherwise keeps it, to show that the change was interrupted.
        Set<Object> finished = records.stream().filter(r -> !unfinished(r)).map(r -> r.get("callId")).collect(Collectors.toSet());
        List<Map<String, Object>> shown = records.stream().filter(r -> !(unfinished(r) && finished.contains(r.get("callId")))).filter(filter::accepts)
                .sorted(Comparator.comparing(r -> String.valueOf(r.get("time")))).toList();
        if (shown.isEmpty()) out.accept("There are no records for " + filter.date);
        for (Map<String, Object> r : shown.subList(Math.max(0, shown.size() - filter.count), shown.size())) print(home, r, out);
    }

    private static boolean unfinished(Map<String, Object> r) { return r.get("phase") != null; }

    private static List<Map<String, Object>> read(Path day) throws IOException {
        List<Map<String, Object>> records = new ArrayList<>();
        if (!Files.isDirectory(day)) return records;
        try (Stream<Path> files = Files.list(day)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".jsonl")).toList())
                for (String line : Files.readAllLines(f)) {
                    try {
                        records.add(Frames.JSON.readValue(line, new TypeReference<Map<String, Object>>() {}));
                    } catch (JacksonException e) {
                        // Skip a line that is still being written.
                    }
                }
        }
        return records;
    }

    private static void print(Home home, Map<String, Object> r, Consumer<String> out) {
        String result = Boolean.TRUE.equals(r.get("committed")) ? "" : Boolean.FALSE.equals(r.get("committed")) ? " (rolled back)" : " (not known whether it was committed)";
        List<String> line = new ArrayList<>();
        line.add(OffsetDateTime.parse((String) r.get("time")).format(DateTimeFormatter.ofPattern("HH:mm:ss")));
        line.add(r.get("connection") == null ? "-" : clean(r.get("connection")));
        line.add(r.get("tool").toString());
        if (r.get("decision") != null) line.add(r.get("decision").toString());
        if (r.get("rows") != null) line.add("rows: " + r.get("rows"));
        if (r.get("changedRows") != null) line.add("changed rows: " + r.get("changedRows") + result);
        if (r.get("emptiedRows") != null) line.add("deleted rows: " + r.get("emptiedRows") + result);
        if (Boolean.TRUE.equals(r.get("cancelRequested"))) line.add("asked to stop partway");
        line.add(unfinished(r) ? "Still running, or stopped before its end was recorded. It is not known whether it was committed" : r.get("elapsedMs") + "ms");
        if (r.get("error") != null) line.add(r.get("error").toString());
        out.accept(String.join("  ", line));
        if (r.get("reason") != null) out.accept("    Reason: " + clean(r.get("reason")));
        Object what = r.get("sql") != null ? r.get("sql") : r.get("target");
        if (what != null) out.accept("    " + clean(what));
        if (r.get("valuesFile") != null) out.accept("    Parameters and earlier rows: " + home.display(home.root().resolve(r.get("valuesFile").toString())));
    }

    /** Keeps control characters in the records from changing what the terminal shows. */
    private static String clean(Object o) { return o.toString().replaceAll("\\s+", " ").replaceAll("[\\p{Cc}\\p{Cf}]", "\uFFFD"); }
}
