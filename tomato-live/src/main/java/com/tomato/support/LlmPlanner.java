package com.tomato.support;

import com.tomato.Config;
import com.tomato.util.Json;
import com.tomato.util.Log;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/**
 * Optional LLM mode (set ANTHROPIC_API_KEY): the model chooses which SupportTools to call and writes the reply.
 * Any failure returns null and the caller falls back to the deterministic tool-calling agent, so support never breaks.
 */
public final class LlmPlanner {
    private static final String SYSTEM = "You are Tomato's delivery support assistant. Answer ONLY from tool results. "
            + "Never state an order status, time, rider position or delay reason you did not receive from a tool. "
            + "If a tool says the order was not found, say you could not find it. Be brief and friendly. "
            + "When naming a status use the exact tool value (e.g. PICKED_UP).";

    private final Config cfg;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public LlmPlanner(Config cfg) { this.cfg = cfg; }

    public boolean enabled() { return cfg.llmApiKey != null; }

    @SuppressWarnings("unchecked")
    public String answer(String question, String orderHint, SupportTools tools) {
        try {
            List<Object> messages = new ArrayList<>();
            String user = question + (orderHint != null ? "\n(order_id: " + orderHint + ")" : "");
            messages.add(Json.map("role", "user", "content", user));
            for (int turn = 0; turn < 5; turn++) {
                Map<String, Object> req = Json.map("model", cfg.llmModel, "max_tokens", 600, "system", SYSTEM,
                        "tools", SupportTools.specs(), "messages", messages);
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://api.anthropic.com/v1/messages"))
                        .timeout(Duration.ofSeconds(20)).header("content-type", "application/json")
                        .header("x-api-key", cfg.llmApiKey).header("anthropic-version", "2023-06-01")
                        .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(req))).build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() / 100 != 2) { Log.warn("LLM HTTP " + r.statusCode()); return null; }
                Map<String, Object> resp = (Map<String, Object>) Json.parse(r.body());
                List<Object> content = (List<Object>) resp.get("content");
                messages.add(Json.map("role", "assistant", "content", content));
                if (!"tool_use".equals(resp.get("stop_reason"))) {
                    StringBuilder sb = new StringBuilder();
                    for (Object b : content) {
                        Map<String, Object> blk = (Map<String, Object>) b;
                        if ("text".equals(blk.get("type"))) sb.append(blk.get("text"));
                    }
                    return sb.toString().trim();
                }
                List<Object> results = new ArrayList<>();
                for (Object b : content) {
                    Map<String, Object> blk = (Map<String, Object>) b;
                    if (!"tool_use".equals(blk.get("type"))) continue;
                    Map<String, Object> out = tools.execute((String) blk.get("name"), (Map<String, Object>) blk.get("input"));
                    results.add(Json.map("type", "tool_result", "tool_use_id", blk.get("id"), "content", Json.stringify(out)));
                }
                messages.add(Json.map("role", "user", "content", results));
            }
        } catch (Exception e) {
            Log.warn("LLM planner failed: " + e);
        }
        return null;
    }
}
