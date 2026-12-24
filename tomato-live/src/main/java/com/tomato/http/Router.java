package com.tomato.http;

import com.tomato.auth.Role;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Route table. The OpenAPI document and /docs page are generated from these same routes, so docs cannot drift. */
public final class Router {
    public static final class Route {
        public final String method, pattern;
        final String[] segs;
        public final Set<Role> roles; // null => public
        public final Handler handler;
        public String summary = "", description = "", tag = "General";
        public Object bodyExample;
        public boolean queryToken, rateExempt;

        Route(String method, String pattern, Set<Role> roles, Handler handler) {
            this.method = method; this.pattern = pattern; this.roles = roles; this.handler = handler;
            this.segs = split(pattern);
        }
        public Route summary(String s) { this.summary = s; return this; }
        public Route desc(String s) { this.description = s; return this; }
        public Route tag(String t) { this.tag = t; return this; }
        public Route body(Object example) { this.bodyExample = example; return this; }
        /** Allow ?access_token= (browsers' EventSource cannot set headers). */
        public Route queryToken() { this.queryToken = true; return this; }
        public Route exempt() { this.rateExempt = true; return this; }
    }

    public record Match(Route route, Map<String, String> params) {}

    private final List<Route> routes = new ArrayList<>();

    public Route add(String method, String pattern, Set<Role> roles, Handler h) {
        Route r = new Route(method, pattern, roles, h);
        routes.add(r);
        return r;
    }
    public Route get(String p, Set<Role> roles, Handler h) { return add("GET", p, roles, h); }
    public Route post(String p, Set<Role> roles, Handler h) { return add("POST", p, roles, h); }
    public List<Route> routes() { return routes; }

    public Match match(String method, String path) {
        String[] segs = split(path);
        Set<String> allowed = new TreeSet<>();
        for (Route r : routes) {
            Map<String, String> params = tryMatch(r, segs);
            if (params == null) continue;
            if (r.method.equals(method)) return new Match(r, params);
            allowed.add(r.method);
        }
        if (!allowed.isEmpty()) {
            ApiException e = new ApiException(405, "METHOD_NOT_ALLOWED", method + " is not allowed on " + path);
            e.headers.put("Allow", String.join(", ", allowed));
            throw e;
        }
        throw ApiException.notFound("NOT_FOUND", "No route for " + method + " " + path);
    }

    private static Map<String, String> tryMatch(Route r, String[] segs) {
        if (r.segs.length != segs.length) return null;
        Map<String, String> params = null;
        for (int i = 0; i < segs.length; i++) {
            String p = r.segs[i];
            if (p.startsWith(":")) {
                if (params == null) params = new HashMap<>();
                params.put(p.substring(1), URLDecoder.decode(segs[i], StandardCharsets.UTF_8));
            } else if (!p.equals(segs[i])) {
                return null;
            }
        }
        return params == null ? Collections.emptyMap() : params;
    }

    private static String[] split(String path) {
        String p = path;
        while (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p.isEmpty() ? new String[0] : p.split("/");
    }
}
