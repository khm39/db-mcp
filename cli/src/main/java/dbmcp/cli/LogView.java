package dbmcp.cli;

import dbmcp.cli.Terminal.Stop;
import dbmcp.core.config.Home;
import dbmcp.wire.Frames;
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
import java.util.function.Consumer;
import java.util.stream.Stream;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

/** dbmcp log … */
final class LogView {
    private LogView() {}

    static void show(Home home, List<String> args, Consumer<String> out) throws IOException {
        String connection = null, errorsOnly = null;
        LocalDate date = LocalDate.now();
        int count = 50;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals("--errors")) {
                errorsOnly = a;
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
        List<Map<String, Object>> records = new ArrayList<>();
        Path day = home.logs().resolve(date.toString());
        if (Files.isDirectory(day)) {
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
        }
        String wanted = connection;
        boolean errors = errorsOnly != null;
        // 変更の前に書いた記録は、終わった記録があれば出さない。なければ、途中で止まったと分かるように残す。
        java.util.Set<Object> finished = new java.util.HashSet<>();
        for (Map<String, Object> r : records) if (r.get("phase") == null && r.get("callId") != null) finished.add(r.get("callId"));
        records.removeIf(r -> r.get("phase") != null && finished.contains(r.get("callId")));
        records.removeIf(r -> wanted != null && !wanted.equals(r.get("connection")) || errors && r.get("error") == null && r.get("phase") == null);
        records.sort(Comparator.comparing(r -> String.valueOf(r.get("time"))));
        if (records.isEmpty()) out.accept(date + " の記録はありません");
        for (Map<String, Object> r : records.subList(Math.max(0, records.size() - count), records.size())) {
            StringBuilder b = new StringBuilder(OffsetDateTime.parse((String) r.get("time")).format(DateTimeFormatter.ofPattern("HH:mm:ss")));
            b.append("  ").append(r.get("connection") == null ? "-" : r.get("connection")).append("  ").append(r.get("tool"));
            if (r.get("decision") != null) b.append("  ").append(r.get("decision"));
            if (r.get("rows") != null) b.append("  ").append(r.get("rows")).append("行");
            if (r.get("changedRows") != null) b.append("  ").append(r.get("changedRows")).append("行").append(Boolean.TRUE.equals(r.get("committed")) ? "を変更" : "（取り消し）");
            if (r.get("phase") != null) b.append("  実行中か、終わりを記録する前に止まりました。確定したかは分かりません");
            else b.append("  ").append(r.get("elapsedMs")).append("ms");
            if (r.get("error") != null) b.append("  ").append(r.get("error"));
            out.accept(b.toString());
            if (r.get("reason") != null) out.accept("    理由: " + clean(r.get("reason")));
            Object what = r.get("sql") != null ? r.get("sql") : r.get("target");
            // 記録の中の制御文字で、端末の表示を変えられないようにする。
            if (what != null) out.accept("    " + clean(what));
        }
    }

    private static String clean(Object o) { return o.toString().replaceAll("\\s+", " ").replaceAll("[\\p{Cc}\\p{Cf}]", "\uFFFD"); }
}
