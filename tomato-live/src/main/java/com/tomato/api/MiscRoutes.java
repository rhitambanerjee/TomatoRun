package com.tomato.api;

import com.tomato.App;
import com.tomato.auth.Role;
import com.tomato.domain.*;
import com.tomato.geo.Geo;
import com.tomato.http.ApiException;
import com.tomato.http.Body;
import com.tomato.http.Res;
import com.tomato.http.Router;
import com.tomato.payment.PaymentService;
import com.tomato.support.DelayAnalyzer;
import com.tomato.util.Json;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/** Webhook, support, admin/ops, health and the eval hooks. */
public final class MiscRoutes {
    private MiscRoutes() {}

    public static void register(Router r, App app) {
        r.get("/health", null, req -> Res.ok(Json.map("status", "ok", "time", Instant.now()))).exempt().tag("Ops").summary("Liveness");
        r.get("/api/health", null, req -> Res.ok(Json.map("status", "ok", "time", Instant.now()))).exempt().tag("Ops").summary("Liveness");

        r.post("/api/payments/webhook", null, req ->
                Res.ok(app.payments.handleWebhook(req.body, req.header("X-Signature")))
        ).exempt().tag("Payments").summary("Payment provider webhook (HMAC-SHA256 signed, idempotent)")
          .desc("Header X-Signature: t=<unix>,v1=hex(HMAC_SHA256(secret, \"<t>.<raw body>\")). 401 for forged/expired signatures. "
                  + "Re-delivered event ids return 200 with duplicate=true and are applied once.")
          .body(Json.map("id", "evt_123", "type", "payment.succeeded", "data", Json.map("order_id", "ord_...", "amount", 440)));

        r.post("/api/support/ask", Role.of(Role.CUSTOMER, Role.ADMIN), req ->
                Res.ok(app.support.ask(req.principal, req.json()))
        ).tag("Support").summary("AI support: 'where is my order?' / 'why is it late?' (grounded via tool calls)")
          .body(Json.map("question", "Where is my order?", "order_id", "ord_... (optional)"));

        r.get("/api/admin/metrics", Role.of(Role.ADMIN), req -> {
            Map<String, Integer> byStatus = new TreeMap<>();
            for (Order o : app.store.orders.values()) byStatus.merge(o.status.name(), 1, Integer::sum);
            int online = 0;
            for (Rider rd : app.store.riders.values()) if (rd.online) online++;
            return Res.ok(Json.map("orders_by_status", byStatus, "orders_total", app.store.orders.size(),
                    "riders_total", app.store.riders.size(), "riders_online", online, "riders_indexed", app.index.size(),
                    "sse_subscribers", app.hub.subscriberCount(), "dispatch", app.dispatch.metrics()));
        }).tag("Ops").summary("Operational metrics incl. dispatch latency and surge ratio");

        r.get("/api/admin/delay-reasons", Role.of(Role.ADMIN), req -> {
            Map<String, Integer> counts = new TreeMap<>();
            List<Map<String, Object>> late = new ArrayList<>();
            for (Order o : app.store.orders.values()) {
                DelayAnalyzer.Analysis a = app.analyzer.analyze(o);
                if (!a.late()) continue;
                counts.merge(a.primary(), 1, Integer::sum);
                if (late.size() < 50) late.add(Json.map("order_id", o.id, "status", o.status, "primary_reason", a.primary(), "late_by_seconds", a.lateBySeconds()));
            }
            return Res.ok(Json.map("reason_counts", counts, "late_orders", late));
        }).tag("Ops").summary("Delay reasons across orders, classified for ops");

        r.post("/api/eval/actors", null, req -> {
            if (!app.cfg.evalHooks) throw ApiException.notFound("NOT_FOUND", "Eval hooks are disabled (set EVAL_HOOKS_ENABLED=true)");
            Body b = req.json();
            int nr = b.integer("riders", false, 0, 10_000, 0), nrest = b.integer("restaurants", false, 0, 10_000, 0);
            int nc = b.integer("customers", false, 0, 10_000, 0), na = b.integer("admins", false, 0, 10, 0);
            int cap = b.integer("rider_capacity", false, 1, 10, app.cfg.defaultRiderCapacity);
            double lat = 12.9716, lng = 77.5946;
            Body near = b.obj("near", false);
            if (near != null) { lat = near.number("lat", true, -90, 90); lng = near.number("lng", true, -180, 180); }
            long ttl = com.tomato.auth.AuthService.EVAL_TTL_SECONDS;
            List<Map<String, Object>> riders = new ArrayList<>(), rests = new ArrayList<>(), custs = new ArrayList<>(), admins = new ArrayList<>();
            for (int i = 0; i < nr; i++) {
                double[] p = jitter(lat, lng, 2.0);
                Account a = app.auth.createActor(Role.RIDER, "Rider " + (i + 1), p[0], p[1], cap);
                app.riders.seed(app.store.riders.get(a.id), p[0], p[1]); // online at its spot until it starts pinging
                riders.add(Json.map("id", a.id, "token", app.auth.token(a, ttl), "capacity", cap));
            }
            for (int i = 0; i < nrest; i++) {
                double[] p = jitter(lat, lng, 1.5);
                Account a = app.auth.createActor(Role.RESTAURANT, "Restaurant " + (i + 1), p[0], p[1], 0);
                rests.add(Json.map("id", a.id, "token", app.auth.token(a, ttl)));
            }
            for (int i = 0; i < nc; i++) {
                double[] p = jitter(lat, lng, 1.5);
                Account a = app.auth.createActor(Role.CUSTOMER, "Customer " + (i + 1), p[0], p[1], 0);
                custs.add(Json.map("id", a.id, "token", app.auth.token(a, ttl)));
            }
            Map<String, Object> out = Json.map("riders", riders, "restaurants", rests, "customers", custs);
            if (na > 0) {
                for (int i = 0; i < na; i++) {
                    Account a = app.auth.createActor(Role.ADMIN, "Admin " + (i + 1), Double.NaN, Double.NaN, 0);
                    admins.add(Json.map("id", a.id, "token", app.auth.token(a, ttl)));
                }
                out.put("admins", admins);
            }
            return Res.ok(out);
        }).exempt().tag("Eval").summary("Test hook: create riders/restaurants/customers with tokens (enabled by EVAL_HOOKS_ENABLED)")
          .body(Json.map("riders", 3, "restaurants", 1, "customers", 2, "near", Json.map("lat", 12.9716, "lng", 77.5946), "rider_capacity", 2));
    }

    private static double[] jitter(double lat, double lng, double radiusKm) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double d = radiusKm * Math.sqrt(rnd.nextDouble()), a = rnd.nextDouble() * 2 * Math.PI;
        double nl = lat + d / 111.0 * Math.sin(a);
        double ng = lng + d / (111.0 * Math.max(0.05, Math.cos(Math.toRadians(lat)))) * Math.cos(a);
        return new double[]{Math.max(-90, Math.min(90, nl)), Math.max(-180, Math.min(180, ng))};
    }
}
