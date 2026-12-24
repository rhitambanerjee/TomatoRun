package com.tomato.docs;

import com.tomato.http.Router;
import com.tomato.util.Json;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** OpenAPI 3 document and /docs page, generated from the live route table so they can never drift from the code. */
public final class OpenApi {
    private OpenApi() {}

    public static Map<String, Object> spec(Router router) {
        Map<String, Object> paths = new TreeMap<>();
        for (Router.Route r : router.routes()) {
            String oaPath = r.pattern.replaceAll(":(\\w+)", "{$1}");
            Map<String, Object> op = new LinkedHashMap<>();
            op.put("summary", r.summary);
            if (!r.description.isEmpty()) op.put("description", r.description);
            op.put("tags", List.of(r.tag));
            op.put("operationId", (r.method.toLowerCase() + oaPath).replaceAll("[^A-Za-z0-9]+", "_"));
            List<Object> params = new ArrayList<>();
            Matcher m = Pattern.compile(":(\\w+)").matcher(r.pattern);
            while (m.find()) params.add(Json.map("name", m.group(1), "in", "path", "required", true, "schema", Json.map("type", "string")));
            if (r.pattern.equals("/api/orders") && r.method.equals("POST"))
                params.add(Json.map("name", "Idempotency-Key", "in", "header", "required", true, "schema", Json.map("type", "string")));
            if (r.pattern.equals("/api/payments/webhook"))
                params.add(Json.map("name", "X-Signature", "in", "header", "required", true,
                        "description", "t=<unix seconds>,v1=<hex HMAC-SHA256(secret, \"<t>.<raw body>\")>", "schema", Json.map("type", "string")));
            if (r.queryToken)
                params.add(Json.map("name", "access_token", "in", "query", "required", false, "description", "JWT for EventSource clients", "schema", Json.map("type", "string")));
            if (!params.isEmpty()) op.put("parameters", params);
            if (r.bodyExample != null)
                op.put("requestBody", Json.map("required", true, "content", Json.map("application/json",
                        Json.map("schema", Json.map("type", "object"), "example", r.bodyExample))));
            if (r.roles != null) {
                op.put("security", List.of(Json.map("bearerAuth", List.of())));
                List<String> roles = new ArrayList<>();
                r.roles.forEach(x -> roles.add(x.claim()));
                op.put("x-roles", roles);
            }
            Map<String, Object> responses = new LinkedHashMap<>();
            responses.put("200", Json.map("description", r.queryToken ? "text/event-stream" : "Success"));
            String err = "#/components/schemas/Error";
            for (String c : new String[]{"400", "401", "403", "404", "409", "429"})
                responses.put(c, Json.map("description", "Error", "content", Json.map("application/json", Json.map("schema", Json.map("$ref", err)))));
            op.put("responses", responses);
            @SuppressWarnings("unchecked")
            Map<String, Object> item = (Map<String, Object>) paths.computeIfAbsent(oaPath, k -> new LinkedHashMap<>());
            item.put(r.method.toLowerCase(), op);
        }
        Map<String, Object> error = Json.map("type", "object", "properties", Json.map("error", Json.map("type", "object", "properties", Json.map(
                "code", Json.map("type", "string"), "message", Json.map("type", "string"),
                "details", Json.map("type", "array", "items", Json.map("type", "object")), "request_id", Json.map("type", "string")))));
        return Json.map("openapi", "3.0.3",
                "info", Json.map("title", "Tomato Live - dispatch & tracking API", "version", "1.0.0",
                        "description", "Orders, async rider dispatch, rider location ingestion, live tracking (SSE), payments webhook, AI support."),
                "paths", paths,
                "components", Json.map("securitySchemes", Json.map("bearerAuth", Json.map("type", "http", "scheme", "bearer", "bearerFormat", "JWT")),
                        "schemas", Json.map("Error", error)));
    }

    public static String page(Router router) {
        StringBuilder rows = new StringBuilder();
        for (Router.Route r : router.routes()) {
            rows.append("<tr><td><code>").append(r.method).append("</code></td><td><code>").append(esc(r.pattern)).append("</code></td><td>")
                    .append(esc(r.summary)).append("</td><td>")
                    .append(r.roles == null ? "public" : esc(r.roles.size() == 4 ? "any authenticated" : r.roles.toString().toLowerCase())).append("</td></tr>\n");
        }
        return "<!doctype html><html><head><meta charset=utf-8><title>Tomato Live API</title>"
                + "<meta name=viewport content='width=device-width,initial-scale=1'>"
                + "<link rel=stylesheet href='https://cdn.jsdelivr.net/npm/swagger-ui-dist@5/swagger-ui.css'>"
                + "<style>body{margin:0;font-family:system-ui,sans-serif}#fallback{max-width:960px;margin:24px auto;padding:0 16px}"
                + "table{border-collapse:collapse;width:100%}td,th{border-bottom:1px solid #ddd;padding:6px 8px;text-align:left;font-size:14px}</style></head><body>"
                + "<div id=swagger></div><div id=fallback><h2>Endpoint index</h2><p>Machine-readable spec: <a href='/openapi.json'>/openapi.json</a></p>"
                + "<table><tr><th>Method<th>Path<th>Summary<th>Auth</tr>" + rows + "</table></div>"
                + "<script src='https://cdn.jsdelivr.net/npm/swagger-ui-dist@5/swagger-ui-bundle.js'></script>"
                + "<script>if(window.SwaggerUIBundle){SwaggerUIBundle({url:'/openapi.json',dom_id:'#swagger',deepLinking:true});}</script>"
                + "</body></html>";
    }

    private static String esc(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"); }
}
