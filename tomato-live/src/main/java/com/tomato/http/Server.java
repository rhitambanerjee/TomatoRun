package com.tomato.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tomato.Config;
import com.tomato.auth.Principal;
import com.tomato.ratelimit.RateLimiter;
import com.tomato.util.Ids;
import com.tomato.util.Json;
import com.tomato.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/** Thin HTTP shell: request id, CORS, rate limit, auth, routing, single error format. Runs on virtual threads. */
public final class Server {
    public interface Authenticator { Principal authenticate(String token); }

    private static final int MAX_BODY = 1_000_000;
    private final Config cfg;
    private final Router router;
    private final Authenticator auth;
    private final RateLimiter limiter;
    private HttpServer http;

    public Server(Config cfg, Router router, Authenticator auth, RateLimiter limiter) {
        this.cfg = cfg; this.router = router; this.auth = auth; this.limiter = limiter;
    }

    public int start() throws IOException {
        http = HttpServer.create(new InetSocketAddress(cfg.port), 1024);
        http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        http.createContext("/", this::handle);
        http.start();
        return http.getAddress().getPort();
    }

    public void stop() { if (http != null) http.stop(0); }

    private void handle(HttpExchange ex) throws IOException {
        long t0 = System.nanoTime();
        String rid = ex.getRequestHeaders().getFirst("X-Request-Id");
        if (rid == null || rid.isBlank() || rid.length() > 64) rid = Ids.newId("req");
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        int status = 500;
        try {
            if ("OPTIONS".equals(method)) {
                cors(ex);
                ex.sendResponseHeaders(204, -1);
                status = 204;
                return;
            }
            byte[] body = new byte[0];
            if (method.equals("POST") || method.equals("PUT") || method.equals("PATCH")) {
                body = ex.getRequestBody().readNBytes(MAX_BODY + 1);
                if (body.length > MAX_BODY) throw new ApiException(413, "PAYLOAD_TOO_LARGE", "Request body exceeds 1 MB");
            }
            Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());
            Req req = new Req(method, path, query, ex.getRequestHeaders(), body, clientIp(ex), rid);

            Router.Match m = router.match(method, path);
            req.params.putAll(m.params());
            Router.Route route = m.route();

            if (route.roles != null) {
                String token = bearer(req.header("Authorization"));
                if (token == null && route.queryToken) {
                    token = query.getOrDefault("access_token", query.get("token"));
                }
                if (token == null) {
                    ApiException e = ApiException.unauthorized("Missing bearer token");
                    e.headers.put("WWW-Authenticate", "Bearer");
                    throw e;
                }
                Principal p = auth.authenticate(token);
                if (!route.roles.contains(p.role()))
                    throw ApiException.forbidden("Role '" + p.role().claim() + "' may not call " + method + " " + route.pattern);
                req.principal = p;
            }
            if (cfg.rateLimitEnabled && !route.rateExempt) limiter.check(req, route);

            Res res = route.handler.handle(req);
            status = write(ex, res, rid);
        } catch (ApiException e) {
            status = e.status;
            writeError(ex, e, rid);
        } catch (Throwable t) {
            Log.error("unhandled error rid=" + rid + " " + method + " " + path, t);
            status = 500;
            writeError(ex, new ApiException(500, "INTERNAL_ERROR", "Unexpected server error"), rid);
        } finally {
            ex.close();
            if (!path.endsWith("/location") && !path.equals("/health") && !path.startsWith("/docs")) {
                Log.info(method + " " + path + " -> " + status + " " + (System.nanoTime() - t0) / 1_000_000 + "ms rid=" + rid);
            }
        }
    }

    private int write(HttpExchange ex, Res res, String rid) throws IOException {
        cors(ex);
        ex.getResponseHeaders().set("X-Request-Id", rid);
        res.headers.forEach((k, v) -> ex.getResponseHeaders().set(k, v));
        ex.getResponseHeaders().set("Content-Type", res.contentType);
        if (res.stream != null) {
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            ex.getResponseHeaders().set("X-Accel-Buffering", "no");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream os = ex.getResponseBody()) {
                res.stream.write(os);
            } catch (IOException | InterruptedException ignored) {
                // client went away or server stopping: normal end of a stream
            }
            return 200;
        }
        byte[] bytes = (res.body instanceof String s && res.contentType.startsWith("text/"))
                ? s.getBytes(StandardCharsets.UTF_8)
                : Json.stringify(res.body).getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(res.status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
        return res.status;
    }

    private void writeError(HttpExchange ex, ApiException e, String rid) throws IOException {
        cors(ex);
        ex.getResponseHeaders().set("X-Request-Id", rid);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        e.headers.forEach((k, v) -> ex.getResponseHeaders().set(k, v));
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", e.code);
        err.put("message", e.getMessage());
        err.put("details", e.details);
        err.put("request_id", rid);
        byte[] bytes = Json.stringify(Json.map("error", err)).getBytes(StandardCharsets.UTF_8);
        try {
            ex.sendResponseHeaders(e.status, bytes.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
        } catch (IOException ignored) {
            // headers may already be sent for a stream that failed late
        }
    }

    private static void cors(HttpExchange ex) {
        var h = ex.getResponseHeaders();
        h.set("Access-Control-Allow-Origin", "*");
        h.set("Access-Control-Allow-Headers", "Authorization, Content-Type, Idempotency-Key, X-Signature, X-Request-Id, Last-Event-ID");
        h.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        h.set("Access-Control-Expose-Headers", "Retry-After, Idempotent-Replayed, X-Request-Id");
    }

    private static String bearer(String h) {
        if (h == null) return null;
        h = h.trim();
        return h.regionMatches(true, 0, "Bearer ", 0, 7) ? h.substring(7).trim() : null;
    }

    private static String clientIp(HttpExchange ex) {
        String xff = ex.getRequestHeaders().getFirst("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) return xff.split(",")[0].trim();
        return ex.getRemoteAddress().getAddress().getHostAddress();
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> q = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return q;
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            String k = URLDecoder.decode(i < 0 ? kv : kv.substring(0, i), StandardCharsets.UTF_8);
            String v = i < 0 ? "" : URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8);
            q.putIfAbsent(k, v);
        }
        return q;
    }
}
