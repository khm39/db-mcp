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

/** TOMLの1つの表を読む。間違いは例外にせず、problems に集める。 */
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
            problems.add("TOMLとして読めません（" + e.getLocation().getLineNr() + "行目）");
        } catch (IOException e) {
            problems.add("ファイルを読めません");
        }
        return new Toml(values == null ? Map.of() : values, "", problems);
    }

    void allow(String... keys) {
        for (String k : values.keySet())
            if (!Arrays.asList(keys).contains(k)) problems.add("知らない項目です: " + path + k);
    }

    boolean has(String key) { return values.containsKey(key); }

    String text(String key, String fallback) {
        Object v = values.get(key);
        if (v == null) return fallback;
        if (v instanceof String s && !s.isBlank()) return s;
        problems.add(path + key + " には文字列を書いてください");
        return fallback;
    }

    /** ユーザー名のように、空でもよい文字列。 */
    String textOrEmpty(String key) { return "".equals(values.get(key)) ? "" : text(key, ""); }

    String required(String key) {
        if (!has(key)) problems.add("必要な項目がありません: " + path + key);
        return text(key, "");
    }

    boolean bool(String key, boolean fallback) {
        Object v = values.get(key);
        if (v == null) return fallback;
        if (v instanceof Boolean b) return b;
        problems.add(path + key + " には true か false を書いてください");
        return fallback;
    }

    int integer(String key, int fallback, int min, int max) {
        Object v = values.get(key);
        if (v == null) return fallback;
        if (v instanceof Integer n && n >= min && n <= max) return n;
        problems.add(path + key + " には " + min + " から " + max + " までの整数を書いてください");
        return fallback;
    }

    <E extends Enum<E>> E choice(String key, Class<E> type, E fallback) {
        String s = text(key, null);
        if (s == null) return fallback;
        for (E e : type.getEnumConstants())
            if (e.name().toLowerCase(Locale.ROOT).equals(s)) return e;
        problems.add(path + key + " に使える値は " + String.join("、", Arrays.stream(type.getEnumConstants()).map(e -> e.name().toLowerCase(Locale.ROOT)).toList()) + " です");
        return fallback;
    }

    List<String> texts(String key) {
        Object v = values.get(key);
        if (v == null) return List.of();
        if (v instanceof List<?> l && !l.isEmpty() && l.stream().allMatch(x -> x instanceof String)) return l.stream().map(String.class::cast).toList();
        problems.add(path + key + " には文字列の並びを書いてください");
        return List.of();
    }

    Toml table(String key) {
        Object v = values.get(key);
        if (v instanceof Map<?, ?> m) return new Toml(cast(m), path + key + ".", problems);
        if (v != null) problems.add("[" + path + key + "] の書き方が違います");
        return new Toml(Map.of(), path + key + ".", problems);
    }

    List<Toml> tables(String key) {
        List<Toml> r = new ArrayList<>();
        if (values.get(key) instanceof List<?> l)
            for (Object o : l)
                if (o instanceof Map<?, ?> m) r.add(new Toml(cast(m), path + key + ".", problems));
        if (r.isEmpty()) problems.add("必要な項目がありません: [[" + path + key + "]]");
        return r;
    }

    /** 値をすべて文字列にした、名前と値の並び。 */
    Map<String, String> strings() {
        Map<String, String> r = new LinkedHashMap<>();
        values.forEach((k, v) -> {
            if (v instanceof Map || v instanceof List) problems.add(path + k + " には1つの値を書いてください");
            else r.put(k, String.valueOf(v));
        });
        return r;
    }

    void problem(String text) { problems.add(text); }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> m) { return (Map<String, Object>) m; }

    /** 文字列を、TOMLの引用符付きの形にする。 */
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
