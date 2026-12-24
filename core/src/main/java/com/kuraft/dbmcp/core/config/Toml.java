package com.kuraft.dbmcp.core.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.dataformat.toml.TomlMapper;

/** Reads one TOML table. Collects mistakes in problems instead of throwing exceptions. */
final class Toml {
    private static final TomlMapper MAPPER = TomlMapper.builder().build();

    private final Map<String, Object> values;
    private final String path;
    private final List<String> problems;

    private Toml(Map<String, Object> values, String path, List<String> problems) {
        this.values = values;
        this.path = path;
        this.problems = problems;
    }

    static Toml read(Path file, List<String> problems) {
        Map<String, Object> values = Map.of();
        try {
            values = MAPPER.readValue(Files.readAllBytes(file), new TypeReference<Map<String, Object>>() {});
        } catch (JacksonException e) {
            problems.add("This is not valid TOML (line " + e.getLocation().getLineNr() + ")");
        } catch (IOException e) {
            problems.add("The file cannot be read");
        }
        return new Toml(values == null ? Map.of() : values, "", problems);
    }

    void allow(String... keys) {
        for (String k : values.keySet())
            if (!Arrays.asList(keys).contains(k)) problems.add("Unknown item: " + path + k);
    }

    boolean has(String key) { return values.containsKey(key); }

    String text(String key, String fallback) {
        Object v = values.get(key);
        if (v == null) return fallback;
        if (v instanceof String s && !s.isBlank()) return s;
        problems.add(path + key + " must be a string");
        return fallback;
    }

    /** A string that may be empty, such as a user name. */
    String textOrEmpty(String key) { return "".equals(values.get(key)) ? "" : text(key, ""); }

    String required(String key) {
        if (!has(key)) problems.add("A required item is missing: " + path + key);
        return text(key, "");
    }

    boolean bool(String key, boolean fallback) {
        Object v = values.get(key);
        if (v == null) return fallback;
        if (v instanceof Boolean b) return b;
        problems.add(path + key + " must be true or false");
        return fallback;
    }

    int integer(String key, int fallback, int min, int max) {
        Object v = values.get(key);
        if (v == null) return fallback;
        if (v instanceof Integer n && n >= min && n <= max) return n;
        problems.add(path + key + " must be an integer from " + min + " to " + max);
        return fallback;
    }

    <E extends Enum<E>> E choice(String key, Class<E> type, E fallback) {
        String s = text(key, null);
        if (s == null) return fallback;
        for (E e : type.getEnumConstants())
            if (e.name().toLowerCase(Locale.ROOT).equals(s)) return e;
        problems.add(path + key + " must be one of " + String.join(", ", Arrays.stream(type.getEnumConstants()).map(e -> e.name().toLowerCase(Locale.ROOT)).toList()));
        return fallback;
    }

    List<String> texts(String key) {
        Object v = values.get(key);
        if (v == null) return List.of();
        if (v instanceof List<?> l && !l.isEmpty() && l.stream().allMatch(x -> x instanceof String)) return l.stream().map(String.class::cast).toList();
        problems.add(path + key + " must be a list of strings");
        return List.of();
    }

    Toml table(String key) {
        Object v = values.get(key);
        if (v instanceof Map<?, ?> m) return new Toml(cast(m), path + key + ".", problems);
        if (v != null) problems.add("[" + path + key + "] is not written correctly");
        return new Toml(Map.of(), path + key + ".", problems);
    }

    List<Toml> tables(String key) {
        List<Toml> r = new ArrayList<>();
        if (values.get(key) instanceof List<?> l)
            for (Object o : l)
                if (o instanceof Map<?, ?> m) r.add(new Toml(cast(m), path + key + ".", problems));
        if (r.isEmpty()) problems.add("A required item is missing: [[" + path + key + "]]");
        return r;
    }

    /** Names and values, with all values as strings. */
    Map<String, String> strings() {
        Map<String, String> r = new LinkedHashMap<>();
        values.forEach((k, v) -> {
            if (v instanceof Map || v instanceof List) problems.add(path + k + " must be a single value");
            else r.put(k, String.valueOf(v));
        });
        return r;
    }

    void problem(String text) { problems.add(text); }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> m) { return (Map<String, Object>) m; }

    /** Turns a string into a quoted TOML string. */
    static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20 || c == 0x7f) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }
}
