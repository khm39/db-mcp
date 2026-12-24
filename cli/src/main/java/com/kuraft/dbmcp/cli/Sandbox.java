package com.kuraft.dbmcp.cli;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Checks the settings of the Bash sandbox in Claude Code. DB MCP recommends it because it makes it harder for the AI to reach the settings or the database from Bash without DB MCP.
 * These settings also affect Bash in other work, so DB MCP does not write them.
 */
final class Sandbox {
    private static final String GUIDE = "https://code.claude.com/docs/en/sandboxing";

    /** Turn it on, do not allow requests to run outside it, and do not run outside it when it is unavailable. */
    private static final Map<String, Boolean> WANTED = new LinkedHashMap<>();
    static {
        WANTED.put("enabled", true);
        WANTED.put("allowUnsandboxedCommands", false);
        WANTED.put("failIfUnavailable", true);
    }

    private Sandbox() {}

    /** The missing settings. settings are in order of priority, the highest first. */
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
        if (missing.isEmpty()) return List.of("✓ The Bash sandbox is on");
        List<String> r = new ArrayList<>();
        r.add("- Recommended: with Claude Code's Bash sandbox, it is harder for the AI to change the settings or connect to the database from Bash without going through DB MCP");
        r.add("    Add to \"sandbox\" in " + settingsFile + ": " + String.join(", ", missing));
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (os.contains("windows")) r.add("    On Windows, it works only inside WSL2");
        else if (os.contains("linux")) r.add("    On Linux, it needs bubblewrap and socat");
        r.add("    It also affects Bash in your other work, so DB MCP does not write it. It is not complete protection, so do not register a write account for production");
        r.add("    Details: " + GUIDE);
        return r;
    }
}
