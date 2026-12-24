package com.kuraft.dbmcp.cli;

import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Shows settings for the user to paste, because each app has its own location and format. */
final class OtherApps {
    private static final String GUIDE = "https://github.com/khm39/db-mcp/blob/main/docs/apps.md";

    private OtherApps() {}

    static List<String> settings(Program program) {
        ObjectNode json = JsonMapper.shared().createObjectNode();
        json.putObject("mcpServers").set(Program.NAME, program.entry().put("type", "stdio"));
        List<String> r = new ArrayList<>(List.of("", "Paste one of the following into the settings of your app. Where to put it and what works differ for each app.", "  " + GUIDE,
                "", "Apps that use JSON (Cursor, VS Code, Gemini CLI and others):"));
        r.addAll(JsonFile.text(json).lines().toList());
        r.addAll(List.of("", "Codex (~/.codex/config.toml):"));
        r.addAll(codex(program.serveCommand()));
        return r;
    }

    /** A change that needs confirmation is tried (up to 5 minutes), waits for the user's answer (up to 10 minutes) and is committed (up to 5 minutes), so the timeout is longer than the total. sync_session is only for Claude Code's hooks, so it is hidden from the AI. */
    private static List<String> codex(List<String> command) {
        // JSON strings and arrays mean the same in TOML.
        JsonMapper json = JsonMapper.shared();
        return List.of("[mcp_servers." + Program.NAME + "]", "command = " + json.writeValueAsString(command.getFirst()),
                "args = " + json.writeValueAsString(command.subList(1, command.size())), "tool_timeout_sec = 1260", "disabled_tools = [\"sync_session\"]");
    }
}
