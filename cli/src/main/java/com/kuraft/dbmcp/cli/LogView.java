package com.kuraft.dbmcp.cli;

import com.kuraft.dbmcp.cli.Terminal.Stop;
import com.kuraft.dbmcp.core.config.Home;
import com.kuraft.dbmcp.wire.Frames;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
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

    /** どの記録を見せるか。connection が null なら、すべての接続先。 */
    private record Filter(String connection, LocalDate date, int count, boolean errors) {
        static Filter of(List<String> args) {
            String connection = null;
            LocalDate date = LocalDate.now();
            int count = 50;
            boolean errors = false;
            for (int i = 0; i < args.size(); i++) {
                String a = args.get(i);
                if (a.equals("--errors")) {
                    errors = true;
                    continue;
                }
                if (i + 1 >= args.size()) throw new Stop("値がありません: " + a);
                String v = args.get(++i);
                try {
                    switch (a) {
                        case "--connection" -> connection = v;
                        case "--date" -> date = LocalDate.parse(v);
                        case "--count" -> count = Integer.parseInt(v);
                        default -> throw new Stop("知らない指定です: " + a);
                    }
                } catch (DateTimeParseException | NumberFormatException e) {
                    throw new Stop("値の形が違います: " + a + " " + v);
                }
            }
            return new Filter(connection, date, count, errors);
        }

        boolean accepts(Map<String, Object> r) {
            return (connection == null || connection.equals(r.get("connection"))) && (!errors || r.get("error") != null || unfinished(r));
        }
    }

    static void show(Home home, List<String> args, Consumer<String> out) throws IOException {
        Filter filter = Filter.of(args);
        List<Map<String, Object>> records = read(home.logs().resolve(filter.date.toString()));
        // 変更の前に書いた記録は、終わった記録があれば出さない。なければ、途中で止まったと分かるように残す。
        Set<Object> finished = records.stream().filter(r -> !unfinished(r)).map(r -> r.get("callId")).collect(Collectors.toSet());
        List<Map<String, Object>> shown = records.stream().filter(r -> !(unfinished(r) && finished.contains(r.get("callId")))).filter(filter::accepts)
                .sorted(Comparator.comparing(r -> String.valueOf(r.get("time")))).toList();
        if (shown.isEmpty()) out.accept(filter.date + " の記録はありません");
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
                        // 書いている途中の行は飛ばす。
                    }
                }
        }
        return records;
    }

    private static void print(Home home, Map<String, Object> r, Consumer<String> out) {
        String result = Boolean.TRUE.equals(r.get("committed")) ? "" : Boolean.FALSE.equals(r.get("committed")) ? "（取り消し）" : "（確定したかは不明）";
        List<String> line = new ArrayList<>();
        line.add(OffsetDateTime.parse((String) r.get("time")).format(DateTimeFormatter.ofPattern("HH:mm:ss")));
        line.add(r.get("connection") == null ? "-" : clean(r.get("connection")));
        line.add(r.get("tool").toString());
        if (r.get("decision") != null) line.add(r.get("decision").toString());
        if (r.get("rows") != null) line.add(r.get("rows") + "行");
        if (r.get("changedRows") != null) line.add(r.get("changedRows") + "行を変更" + result);
        if (r.get("emptiedRows") != null) line.add(r.get("emptiedRows") + "行が消える変更" + result);
        if (Boolean.TRUE.equals(r.get("cancelRequested"))) line.add("途中で止めるよう頼まれた");
        line.add(unfinished(r) ? "実行中か、終わりを記録する前に止まりました。確定したかは分かりません" : r.get("elapsedMs") + "ms");
        if (r.get("error") != null) line.add(r.get("error").toString());
        out.accept(String.join("  ", line));
        if (r.get("reason") != null) out.accept("    理由: " + clean(r.get("reason")));
        Object what = r.get("sql") != null ? r.get("sql") : r.get("target");
        if (what != null) out.accept("    " + clean(what));
        if (r.get("valuesFile") != null) out.accept("    値と変更前の行: " + home.display(home.root().resolve(r.get("valuesFile").toString())));
    }

    /** 記録の中の制御文字で、端末の表示を変えられないようにする。 */
    private static String clean(Object o) { return o.toString().replaceAll("\\s+", " ").replaceAll("[\\p{Cc}\\p{Cf}]", "\uFFFD"); }
}
