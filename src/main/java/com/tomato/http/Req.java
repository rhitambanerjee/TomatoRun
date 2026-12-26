package com.tomato.http;

import com.sun.net.httpserver.Headers;
import com.tomato.auth.Principal;
import com.tomato.util.Json;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

public final class Req {
    public final String method, path, ip, requestId;
    public final Map<String, String> query;
    public final Map<String, String> params = new HashMap<>();
    public final Headers headers;
    public final byte[] body;
    public Principal principal;

    public Req(String method, String path, Map<String, String> query, Headers headers, byte[] body, String ip, String requestId) {
        this.method = method; this.path = path; this.query = query; this.headers = headers;
        this.body = body; this.ip = ip; this.requestId = requestId;
    }

    public String param(String name) { return params.get(name); }
    public String header(String name) { return headers.getFirst(name); }

    public Body json() {
        if (body == null || body.length == 0) throw ApiException.badRequest("INVALID_BODY", "Request body is required");
        try {
            return new Body(Json.parse(new String(body, StandardCharsets.UTF_8)));
        } catch (Json.JsonException e) {
            throw ApiException.badRequest("INVALID_JSON", "Malformed JSON: " + e.getMessage());
        }
    }

    public Body jsonOrEmpty() { return (body == null || body.length == 0) ? Body.empty() : json(); }
}
