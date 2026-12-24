package com.kuraft.dbmcp.cli;

import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 設定の場所や書き方がアプリごとに違うので、人が貼り付ける設定を見せる。 */
final class OtherApps {
    private static final String GUIDE = "https://github.com/khm39/db-mcp/blob/main/docs/apps.md";

    private OtherApps() {}

    static List<String> settings(Program program) {
        ObjectNode json = JsonMapper.shared().createObjectNode();
        json.putObject("mcpServers").set(Program.NAME, program.entry().put("type", "stdio"));
        List<String> r = new ArrayList<>(List.of("", "使うアプリの設定に、次のどちらかを貼り付けてください。書く場所と使える機能は、アプリごとに違います。", "  " + GUIDE,
                "", "JSONで書くアプリ（Cursor、VS Code、Gemini CLIなど）:"));
        r.addAll(JsonFile.text(json).lines().toList());
        r.addAll(List.of("", "Codex（~/.codex/config.toml）:"));
        r.addAll(codex(program.serveCommand()));
        return r;
    }

    /** 確認の要る変更は、試す（最長5分）、人の答えを待つ（最長10分）、確定する（最長5分）の順に進むので、その合計より長く待たせる。sync_session はClaude Codeのフック専用なので、AIに見せない。 */
    private static List<String> codex(List<String> command) {
        // JSONの文字列と配列は、TOMLでも同じ意味になる。
        JsonMapper json = JsonMapper.shared();
        return List.of("[mcp_servers." + Program.NAME + "]", "command = " + json.writeValueAsString(command.getFirst()),
                "args = " + json.writeValueAsString(command.subList(1, command.size())), "tool_timeout_sec = 1260", "disabled_tools = [\"sync_session\"]");
    }
}
