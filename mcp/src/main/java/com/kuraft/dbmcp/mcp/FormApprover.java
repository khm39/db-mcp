package com.kuraft.dbmcp.mcp;

import com.kuraft.dbmcp.core.service.Approver;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema.ElicitRequest;
import io.modelcontextprotocol.spec.McpSchema.ElicitResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** MCPのフォームで人に確認する。 */
final class FormApprover implements Approver {
    private final McpSyncServerExchange exchange;

    FormApprover(McpSyncServerExchange exchange) { this.exchange = exchange; }

    @Override public boolean available() {
        var c = exchange.getClientCapabilities();
        return c != null && c.elicitation() != null;
    }

    @Override public Answer ask(String message, boolean offerSession) {
        List<Map<String, Object>> choices = new ArrayList<>();
        choices.add(Map.of("const", "once", "title", "今回だけ許可"));
        if (offerSession) choices.add(Map.of("const", "session", "title", "このセッション中は許可"));
        choices.add(Map.of("const", "deny", "title", "拒否"));
        // 初めから選んでおくことはしない。
        Map<String, Object> schema = Map.of("type", "object", "required", List.of("decision"),
                "properties", Map.of("decision", Map.of("type", "string", "title", "この操作を許可しますか", "oneOf", choices)));
        ElicitResult r;
        try {
            r = exchange.createElicitation(ElicitRequest.builder(message, schema).build());
        } catch (RuntimeException e) {
            // 時間切れ、または相手が途中でいなくなった。どちらも実行しない。
            System.err.println("db-mcp: 確認の答えがありませんでした: " + e.getClass().getSimpleName());
            return Answer.NO_ANSWER;
        }
        if (r.action() == ElicitResult.Action.DECLINE) return Answer.DECLINED;
        if (r.action() != ElicitResult.Action.ACCEPT || r.content() == null) return Answer.NO_ANSWER;
        Object decision = r.content().get("decision");
        if ("once".equals(decision)) return Answer.ONCE;
        if ("session".equals(decision) && offerSession) return Answer.SESSION;
        return Answer.DENIED;
    }
}
