package com.kuraft.dbmcp.cli;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Claude Codeの、Bashのサンドボックスの設定を調べる。AIがBashから、DB MCPを通さずに設定やDBに触ることを、起きにくくするために勧める。
 * ほかの作業のBashにも効く設定なので、DB MCPからは書かない。
 */
final class Sandbox {
    private static final String GUIDE = "https://code.claude.com/docs/en/sandboxing";

    /** 有効にする、外での実行を頼めなくする、使えないときに外で動かさない。 */
    private static final Map<String, Boolean> WANTED = new LinkedHashMap<>();
    static {
        WANTED.put("enabled", true);
        WANTED.put("allowUnsandboxedCommands", false);
        WANTED.put("failIfUnavailable", true);
    }

    private Sandbox() {}

    /** 足りない設定。settings は、優先されるものから順に並べる。 */
    static List<String> missing(List<JsonNode> settings) {
        List<String> r = new ArrayList<>();
        WANTED.forEach((key, wanted) -> {
            Boolean value = settings.stream().map(s -> s.path("sandbox").path(key)).filter(JsonNode::isBoolean).map(JsonNode::booleanValue).findFirst().orElse(null);
            if (!wanted.equals(value)) r.add("\"" + key + "\": " + wanted);
        });
        return r;
    }

    static List<String> advice(List<JsonNode> settings, String settingsFile) {
        List<String> missing = missing(settings);
        if (missing.isEmpty()) return List.of("✓ Bashのサンドボックスは有効です");
        List<String> r = new ArrayList<>();
        r.add("- おすすめ: Claude CodeのBashのサンドボックスを使うと、AIがBashからDB MCPを通さずに、設定を変えたりDBにつないだりしにくくなります");
        r.add("    " + settingsFile + " の \"sandbox\" に足すもの: " + String.join(", ", missing));
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (os.contains("windows")) r.add("    WindowsではWSL2の中でだけ使えます");
        else if (os.contains("linux")) r.add("    Linuxでは bubblewrap と socat が要ります");
        r.add("    ほかの作業のBashにも効くので、DB MCPからは書きません。完全には防げないので、本番には書き込み用アカウントを登録しないでください");
        r.add("    説明: " + GUIDE);
        return r;
    }
}
