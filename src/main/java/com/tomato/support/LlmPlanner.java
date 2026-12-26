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
 * Optional LLM mode: the model chooses which SupportTools to call and writes the reply. Providers: Google Gemini
 * (function calling) and Anthropic (tool use). Any failure returns null and the caller falls back to the
 * deterministic tool-calling agent, so support never breaks. The key is read from the environment only.
 */
public final class LlmPlanner {
    private static final String SYSTEM = "You are Tomato's delivery support assistant. Answer ONLY from tool results. "
            + "Never state an order status, time, rider position or delay reason you did not receive from a tool. "
            + "If a tool says the order was not found, say you could not find it. Be brief and friendly. "
            + "When naming a status use the exact tool value (e.g. PICKED_UP).";

    private final Config cfg;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public LlmPlanner(Config cfg) { this.cfg = cfg; }

    public String provider() { return cfg.llmProvider + ":" + cfg.llmModel; }

    public boolean enabled() { return cfg.llmApiKey != null && cfg.llmProvider != null; }

    public String answer(String question, String orderHint, SupportTools tools) {
        try {
            String user = question + (orderHint != null ? "\n(order_id: " + orderHint + ")" : "");
            return "gemini".equals(cfg.llmProvider) ? gemini(user, tools) : anthropic(user, tools);
        } catch (Exception e) {
            Log.warn("LLM planner failed (" + cfg.llmProvider + "): " + e);
            return null;
        }
    }

    // ------------------------------------------------------------------ Google Gemini (generateContent + function calling)
    @SuppressWarnings("unchecked")
    private String gemini(String user, SupportTools tools) throws Exception {
        String model = cfg.llmModel.startsWith("models/") ? cfg.llmModel.substring(7) : cfg.llmModel;
        String base = cfg.llmBaseUrl != null ? cfg.llmBaseUrl : "https://generativelanguage.googleapis.com";
        String url = base + "/v1beta/models/" + model + ":generateContent";

        List<Object> decls = new ArrayList<>();
        for (Map<String, Object> spec : SupportTools.specs()) {
            Map<String, Object> d = Json.map("name", spec.get("name"), "description", spec.get("description"));
            Map<String, Object> schema = (Map<String, Object>) spec.get("input_schema");
            Map<String, Object> props = (Map<String, Object>) schema.get("properties");
            if (!props.isEmpty()) d.put("parameters", Json.map("type", "object", "properties", props, "required", schema.get("required")));
            decls.add(d);
        }
        List<Object> contents = new ArrayList<>();
        contents.add(Json.map("role", "user", "parts", List.of(Json.map("text", user))));

        for (int turn = 0; turn < 5; turn++) {
            Map<String, Object> req = Json.map(
                    "systemInstruction", Json.map("parts", List.of(Json.map("text", SYSTEM))),
                    "contents", contents,
                    "tools", List.of(Json.map("functionDeclarations", decls)),
                    "generationConfig", Json.map("temperature", 0, "maxOutputTokens", 700));
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(25))
                    .header("content-type", "application/json").header("x-goog-api-key", cfg.llmApiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(req))).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 != 2) { Log.warn("Gemini HTTP " + r.statusCode() + ": " + trim(r.body())); return null; }
            Map<String, Object> resp = (Map<String, Object>) Json.parse(r.body());
            List<Object> cands = (List<Object>) resp.get("candidates");
            if (cands == null || cands.isEmpty()) return null;
            Map<String, Object> content = (Map<String, Object>) ((Map<String, Object>) cands.get(0)).get("content");
            if (content == null || content.get("parts") == null) return null;
            List<Object> parts = (List<Object>) content.get("parts");
            // echo the model turn back verbatim (keeps any thought signatures Gemini 3 models attach to function calls)
            contents.add(content.containsKey("role") ? content : Json.map("role", "model", "parts", parts));

            List<Object> responses = new ArrayList<>();
            StringBuilder text = new StringBuilder();
            for (Object o : parts) {
                Map<String, Object> part = (Map<String, Object>) o;
                if (part.get("functionCall") instanceof Map<?, ?> fc) {
                    String name = String.valueOf(fc.get("name"));
                    Map<String, Object> args = fc.get("args") instanceof Map<?, ?> a ? (Map<String, Object>) a : new LinkedHashMap<>();
                    Map<String, Object> out = tools.execute(name, args);
                    responses.add(Json.map("functionResponse", Json.map("name", name, "response", Json.map("result", out))));
                } else if (part.get("text") instanceof String t && !Boolean.TRUE.equals(part.get("thought"))) {
                    text.append(t);
                }
            }
            if (responses.isEmpty()) return text.toString().trim();
            contents.add(Json.map("role", "user", "parts", responses));
        }
        return null;
    }

    // ------------------------------------------------------------------ Anthropic (tool use)
    @SuppressWarnings("unchecked")
    private String anthropic(String user, SupportTools tools) throws Exception {
        String base = cfg.llmBaseUrl != null ? cfg.llmBaseUrl : "https://api.anthropic.com";
        List<Object> messages = new ArrayList<>();
        messages.add(Json.map("role", "user", "content", user));
        for (int turn = 0; turn < 5; turn++) {
            Map<String, Object> req = Json.map("model", cfg.llmModel, "max_tokens", 600, "system", SYSTEM,
                    "tools", SupportTools.specs(), "messages", messages);
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/v1/messages"))
                    .timeout(Duration.ofSeconds(20)).header("content-type", "application/json")
                    .header("x-api-key", cfg.llmApiKey).header("anthropic-version", "2023-06-01")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(req))).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 != 2) { Log.warn("Anthropic HTTP " + r.statusCode()); return null; }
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
        return null;
    }

    private static String trim(String s) { return s.length() > 300 ? s.substring(0, 300) + "..." : s; }
}
