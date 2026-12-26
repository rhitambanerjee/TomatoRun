package com.tomato.ratelimit;

import com.tomato.Config;
import com.tomato.http.ApiException;
import com.tomato.http.Req;
import com.tomato.http.Router;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Token-bucket limiter keyed by (bucket-class, caller). Caller = authenticated subject, else client IP.
 * Limits are deliberately generous: they stop abuse/brute force, not legitimate dispatch traffic.
 */
public final class RateLimiter {
    private static final class Bucket {
        double tokens; long lastNanos;
        Bucket(double t, long n) { tokens = t; lastNanos = n; }
    }

    private final Config cfg;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public RateLimiter(Config cfg) { this.cfg = cfg; }

    public void check(Req req, Router.Route route) {
        double rps, burst; String cls;
        String p = req.path;
        if (p.startsWith("/api/auth/")) { cls = "auth"; rps = cfg.rlAuthRps; burst = cfg.rlAuthBurst; }
        else if (p.endsWith("/location")) { cls = "ping"; rps = cfg.rlPingRps; burst = cfg.rlPingBurst; }
        else if (req.method.equals("POST") && p.equals("/api/orders")) { cls = "order"; rps = cfg.rlOrderRps; burst = cfg.rlOrderBurst; }
        else { cls = "default"; rps = cfg.rlDefaultRps; burst = cfg.rlDefaultBurst; }
        String who = cls.equals("auth") || req.principal == null ? "ip:" + req.ip : "sub:" + req.principal.id();
        double wait = take(cls + "|" + who, rps, burst);
        if (wait > 0) {
            ApiException e = new ApiException(429, "RATE_LIMITED", "Too many requests, retry in " + (int) Math.ceil(wait) + "s");
            e.headers.put("Retry-After", String.valueOf((int) Math.max(1, Math.ceil(wait))));
            throw e;
        }
    }

    /** @return 0 if allowed, else seconds until a token is available. */
    double take(String key, double rps, double burst) {
        long now = System.nanoTime();
        Bucket b = buckets.computeIfAbsent(key, k -> new Bucket(burst, now));
        synchronized (b) {
            b.tokens = Math.min(burst, b.tokens + (now - b.lastNanos) / 1e9 * rps);
            b.lastNanos = now;
            if (b.tokens >= 1) { b.tokens -= 1; return 0; }
            return (1 - b.tokens) / rps;
        }
    }

    public void sweep() {
        long cutoff = System.nanoTime() - 10L * 60 * 1_000_000_000L;
        buckets.entrySet().removeIf(e -> e.getValue().lastNanos < cutoff);
    }
}
