package com.kuraft.dbmcp.cli;

import static com.kuraft.dbmcp.core.config.Environment.DEVELOPMENT;
import static com.kuraft.dbmcp.core.config.Environment.PRODUCTION;
import static org.junit.jupiter.api.Assertions.*;

import com.kuraft.dbmcp.cli.AiQuestions.Question;
import com.kuraft.dbmcp.cli.UserHome.Login;
import com.kuraft.dbmcp.core.worker.TestDb;
import com.kuraft.dbmcp.wire.Frames;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Lets a real AI answer questions with the tools of DB MCP, and counts right answers, calls and errors.
 * It shows whether the descriptions of the tools work. An AI does not answer the same way twice, so this measures and does not fail on wrong answers.
 * It uses the login of the installed Claude Code and counts toward its usage. Run it by hand with ./gradlew aiEval.
 */
@Tag("ai")
class AiEvaluation {
    private static final Login READER = new Login("ro", "ro-secret-pw"), WRITER = new Login("rw", "rw-secret-pw"), NOBODY = new Login("", null);
    private static final String ANSWER = "ANSWER:", FAILED = "(failed) ";
    private static final String RULES = " Use only the db-mcp tools. End your reply with one line that has " + ANSWER
            + " and then only the answer. Write numbers without thousands separators.";
    /** A run waits for the AI most of the time, so there can be more of them than processors. */
    private static final int AT_ONCE = 8;

    /** One tool call. error is null when it worked. */
    record Call(String tool, Map<?, ?> input, String error, int resultLength) {}

    record Run(Question question, String model, boolean right, String answer, String expected, List<Call> calls, double seconds, long tokens, double cost) {
        long errors() { return calls.stream().filter(c -> c.error != null).count(); }
    }

    @TempDir Path dir;
    private Path report, helpdesk;
    private String template, production;

    @Test void askEverything() throws Exception {
        List<String> models = List.of(System.getProperty("db-mcp.ai.models").split(","));
        int times = Integer.getInteger("db-mcp.ai.times");
        String only = System.getProperty("db-mcp.ai.only");
        List<Question> questions = AiQuestions.ALL.stream().filter(q -> only.isEmpty() || List.of(only.split(",")).contains(q.id())).toList();
        report = Files.createDirectories(Path.of(System.getProperty("db-mcp.ai.report")));
        try (DirectoryStream<Path> old = Files.newDirectoryStream(report)) {
            for (Path file : old) Files.delete(file);
        }
        createDatabases();

        List<Run> runs = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(AT_ONCE)) {
            List<Future<Run>> started = new ArrayList<>();
            for (int i = 1; i <= times; i++) for (String model : models) for (Question q : questions) {
                String name = q.id() + "-" + model + "-" + i;
                started.add(pool.submit(() -> runOrFail(q, model, name)));
            }
            for (Future<Run> f : started) runs.add(f.get());
        }
        String summary = summary(runs);
        Files.writeString(report.resolve("summary.md"), summary);
        Files.writeString(report.resolve("runs.json"), Frames.JSON.writeValueAsString(runs));
        System.out.println(summary);
        assertEquals(models.size() * times * questions.size(), runs.size());
        assertEquals(List.of(), runs.stream().map(Run::answer).filter(answer -> answer.startsWith(FAILED)).toList(), "Some runs did not finish. The report has the others");
    }

    private void createDatabases() throws Exception {
        template = TestDb.freshPostgresUrl();
        admin(template, resource("erp.sql"));
        production = copyOfTemplate("erp_production");
        admin(production, "UPDATE sales.t_ord SET st_cd = 'DLV' WHERE ord_no IN (SELECT ord_no FROM sales.t_ord WHERE st_cd = 'CXL' ORDER BY ord_no OFFSET 300)");
        helpdesk = dir.resolve("helpdesk.db");
        TestDb.SQLITE.run("jdbc:sqlite:" + helpdesk, "", "", statements(resource("helpdesk.sql")));
    }

    private synchronized String copyOfTemplate(String name) throws Exception {
        String original = template.substring(template.lastIndexOf('/') + 1), server = template.substring(0, template.lastIndexOf('/') + 1);
        admin(server + "postgres", "CREATE DATABASE " + name + " TEMPLATE " + original);
        return server + name;
    }

    private static void admin(String url, String sql) throws Exception { TestDb.PG.run(url, "admin", "admin-pw", sql); }

    private static String resource(String name) throws IOException {
        try (InputStream in = AiEvaluation.class.getResourceAsStream("ai/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The SQLite driver runs one statement at a time. */
    private static String[] statements(String sql) {
        return Arrays.stream(sql.split(";\\s*\\n")).filter(s -> !s.isBlank()).toArray(String[]::new);
    }

    /** A run that did not finish counts as a wrong answer, so that the report still has the results of the others. */
    private Run runOrFail(Question q, String model, String name) {
        long start = System.nanoTime();
        try {
            return run(q, model, name);
        } catch (Exception | AssertionError e) {
            System.out.println(name + " failed: " + e);
            return new Run(q, model, false, FAILED + e, q.expected(), List.of(), (System.nanoTime() - start) / 1e9, 0, 0);
        }
    }

    private Run run(Question q, String model, String name) throws Exception {
        String development = copyOfTemplate("erp_" + name.replaceAll("\\W", "_"));
        UserHome home = new UserHome(dir.resolve(name));
        home.connection("dev-erp", DEVELOPMENT, TestDb.PG, development, READER, WRITER, UserHome.FREELY);
        home.connection("prod-erp", PRODUCTION, TestDb.PG, production, READER, null, UserHome.READ_ONLY);
        home.connection("dev-helpdesk", DEVELOPMENT, TestDb.SQLITE, "jdbc:sqlite:" + helpdesk, NOBODY, null, UserHome.READ_ONLY);

        long start = System.nanoTime();
        List<Map<String, Object>> events = ask(home, model, q.text() + RULES, report.resolve(name + ".jsonl"));
        double seconds = (System.nanoTime() - start) / 1e9;

        Map<String, Object> result = events.getLast();
        assertEquals("result", result.get("type"), "Claude Code did not finish: " + name + " " + result);
        String text = String.valueOf(result.get("result"));
        String answer = text.contains(ANSWER) ? text.substring(text.lastIndexOf(ANSWER) + ANSWER.length()).replaceAll("[*`]", "").strip() : "";
        String expected = q.expected().startsWith("SELECT") ? one(development, q.expected()) : q.expected();
        boolean right = same(expected, answer) && (q.check() == null || "t".equals(one(q.checked().equals("dev-erp") ? development : production, q.check())));
        return new Run(q, model, right, answer, expected, calls(events), seconds, tokens(result), ((Number) result.get("total_cost_usd")).doubleValue());
    }

    /** Claude Code with nothing but the tools of DB MCP. Returns what it wrote, one event per line. */
    private List<Map<String, Object>> ask(UserHome home, String model, String prompt, Path transcript) throws Exception {
        Path project = Files.createDirectories(home.root.resolve("project")), settings = home.root.resolve("mcp.json");
        Files.writeString(settings, Frames.JSON.writeValueAsString(Map.of("mcpServers", Map.of("db-mcp", Map.of("type", "stdio",
                "command", Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "args", List.of("-Duser.home=" + home.root, "-jar", System.getProperty("db-mcp.test.jar"), "serve"))))));
        ProcessBuilder b = new ProcessBuilder("claude", "-p", prompt, "--model", model, "--output-format", "stream-json", "--verbose", "--tools", "",
                "--mcp-config", settings.toString(), "--strict-mcp-config", "--setting-sources", "", "--allowedTools", "mcp__db-mcp", "--no-session-persistence")
                .directory(project.toFile()).redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()))
                .redirectOutput(transcript.toFile()).redirectError(home.root.resolve("claude.err").toFile());
        b.environment().put("MCP_TIMEOUT", "60000");
        Process p = b.start();
        if (!p.waitFor(5, TimeUnit.MINUTES)) {
            p.destroy();
            throw new AssertionError("Claude Code did not finish: " + transcript.getFileName());
        }
        List<Map<String, Object>> events = Files.readString(transcript).lines().filter(l -> l.startsWith("{")).map(UserHome::json).toList();
        if (events.isEmpty()) throw new AssertionError("Claude Code did not start: " + Files.readString(home.root.resolve("claude.err")));
        return events;
    }

    /** The tool calls, with the result that came back for each. */
    private static List<Call> calls(List<Map<String, Object>> events) {
        Map<Object, Map<?, ?>> uses = new LinkedHashMap<>(), results = new LinkedHashMap<>();
        for (Map<String, Object> event : events) {
            if (!(event.get("message") instanceof Map<?, ?> message) || !(message.get("content") instanceof List<?> content)) continue;
            for (Object part : content) {
                Map<?, ?> block = (Map<?, ?>) part;
                if ("tool_use".equals(block.get("type"))) uses.put(block.get("id"), block);
                if ("tool_result".equals(block.get("type"))) results.put(block.get("tool_use_id"), block);
            }
        }
        return uses.entrySet().stream().map(e -> {
            Map<?, ?> result = results.getOrDefault(e.getKey(), Map.of("is_error", true, "content", "no result"));
            String text = Frames.JSON.writeValueAsString(result.get("content"));
            return new Call(e.getValue().get("name").toString().replace("mcp__db-mcp__", ""), (Map<?, ?>) e.getValue().get("input"),
                    Boolean.TRUE.equals(result.get("is_error")) ? text : null, text.length());
        }).toList();
    }

    /** Everything the AI read and wrote. */
    private static long tokens(Map<String, Object> result) {
        Map<?, ?> usage = (Map<?, ?>) result.get("usage");
        return List.of("input_tokens", "cache_creation_input_tokens", "cache_read_input_tokens", "output_tokens").stream()
                .mapToLong(k -> usage.get(k) instanceof Number n ? n.longValue() : 0).sum();
    }

    private static String one(String url, String sql) throws Exception {
        try (Connection c = TestDb.PG.connect(url, "admin", "admin-pw"); Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            assertTrue(r.next(), sql);
            return r.getString(1);
        }
    }

    /** Compares lists in any order, and numbers by value. */
    static boolean same(String expected, String answer) { return parts(expected).equals(parts(answer)); }

    private static List<String> parts(String list) {
        return Arrays.stream(list.split("[,\\n]")).map(s -> s.strip().toLowerCase(Locale.ROOT).replaceAll("^[\"']|[.\"']+$|\\s*%$", "")).filter(s -> !s.isEmpty())
                .map(s -> s.matches("-?\\d+(\\.\\d+)?") ? new BigDecimal(s).stripTrailingZeros().toPlainString() : s).sorted().toList();
    }

    private static String summary(List<Run> runs) {
        StringBuilder s = new StringBuilder("| Model | Right | Calls per question | Errors per question | Tokens per question | Seconds per question | Cost at list price (USD) |\n|---|---|---|---|---|---|---|\n");
        runs.stream().collect(Collectors.groupingBy(Run::model, LinkedHashMap::new, Collectors.toList())).forEach((model, of) ->
                s.append(String.format(Locale.ROOT, "| %s | %d of %d | %.1f | %.2f | %.0f | %.0f | %.2f |%n", model, right(of), of.size(), average(of, r -> r.calls.size()),
                        average(of, Run::errors), average(of, Run::tokens), average(of, Run::seconds), of.stream().mapToDouble(Run::cost).sum())));
        s.append("\n| Question | Topic | Model | Right | Calls | Errors | Tools of the first run |\n|---|---|---|---|---|---|---|\n");
        runs.stream().collect(Collectors.groupingBy(r -> List.of(r.question.id(), r.model), LinkedHashMap::new, Collectors.toList())).values().stream()
                .sorted(Comparator.comparing(of -> AiQuestions.ALL.indexOf(of.getFirst().question))).forEach(of -> {
                    Run first = of.getFirst();
                    s.append(String.format(Locale.ROOT, "| %s | %s | %s | %d of %d | %.1f | %.1f | %s |%n", first.question.id(), first.question.topic(), first.model, right(of), of.size(),
                            average(of, r -> r.calls.size()), average(of, Run::errors), first.calls.stream().map(c -> c.tool + (c.error == null ? "" : " (error)")).collect(Collectors.joining(", "))));
                });
        return s.toString();
    }

    private static long right(List<Run> runs) { return runs.stream().filter(Run::right).count(); }

    private static double average(List<Run> runs, java.util.function.ToDoubleFunction<Run> of) { return runs.stream().mapToDouble(of).average().orElse(0); }
}
