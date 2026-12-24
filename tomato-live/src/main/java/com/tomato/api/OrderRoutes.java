package com.tomato.api;

import com.tomato.App;
import com.tomato.auth.Principal;
import com.tomato.auth.Role;
import com.tomato.domain.Order;
import com.tomato.domain.OrderStatus;
import com.tomato.http.ApiException;
import com.tomato.http.Body;
import com.tomato.http.Res;
import com.tomato.http.Router;
import com.tomato.order.Idempotency;
import com.tomato.tracking.TrackingHub;
import com.tomato.util.Json;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class OrderRoutes {
    private OrderRoutes() {}

    public static void register(Router r, App app) {
        r.post("/api/orders", Role.of(Role.CUSTOMER), req -> {
            String key = req.header("Idempotency-Key");
            if (key == null || key.isBlank()) throw ApiException.badRequest("IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key header is required");
            key = key.trim();
            if (key.length() > 255) throw ApiException.invalid("Idempotency-Key", "must be at most 255 characters");
            Body b = req.json();
            Principal p = req.principal;
            Idempotency.Outcome out = app.idempotency.execute(p.id() + "|" + key, Json.canonical(b.map()), () ->
                    new Idempotency.Result(201, app.orders.view(app.orders.create(p, b))));
            Res res = Res.json(out.result().status(), out.result().body());
            if (out.replayed()) res.header("Idempotent-Replayed", "true");
            return res;
        }).tag("Orders").summary("Place an order (idempotent)")
          .desc("Requires an Idempotency-Key header. Retries with the same key and body return the original order; concurrent duplicates "
                  + "yield exactly one order; same key with a different body returns 422. If items carry no price, a flat default price is used.")
          .body(Json.map("restaurant_id", "res_...", "items", List.of(Json.map("name", "Paneer Tikka", "quantity", 2, "price", 220.5)),
                  "delivery_location", Json.map("lat", 12.9716, "lng", 77.5946)));

        r.get("/api/orders", Role.any(), req -> {
            String s = req.query.get("status");
            OrderStatus f = s == null ? null : OrderStatus.parse(s);
            if (s != null && f == null) throw ApiException.invalid("status", "must be one of " + List.of(OrderStatus.values()));
            int limit = 50;
            try { if (req.query.get("limit") != null) limit = Math.max(1, Math.min(200, Integer.parseInt(req.query.get("limit")))); }
            catch (NumberFormatException e) { throw ApiException.invalid("limit", "must be an integer"); }
            return Res.ok(Json.map("orders", app.orders.list(req.principal, f, limit)));
        }).tag("Orders").summary("List my orders (admin: all)");

        r.get("/api/orders/:id", Role.any(), req ->
                Res.ok(app.orders.view(app.orders.getFor(req.principal, req.param("id"))))
        ).tag("Orders").summary("Get an order (status, total, rider, live ETA)");

        r.post("/api/orders/:id/status", Role.any(), req -> {
            Body b = req.json();
            String k = b.firstKey("status", "to", "new_status");
            if (k == null) throw ApiException.invalid("status", "is required");
            String s = b.string(k, true, 30);
            OrderStatus t = OrderStatus.parse(s);
            if (t == null) throw ApiException.invalid("status", "must be one of " + List.of(OrderStatus.values()));
            Order o = app.orders.transition(req.principal, req.param("id"), t, b.string("reason", false, 300));
            return Res.ok(app.orders.view(o));
        }).tag("Orders").summary("Move an order along the state machine")
          .desc("PLACED->ACCEPTED->READY->PICKED_UP->DELIVERED; CANCELLED allowed from PLACED/ACCEPTED/READY (customers only before READY). "
                  + "ACCEPTED needs a successful payment. READY (restaurant) triggers async dispatch. PICKED_UP/DELIVERED are set by the assigned rider.")
          .body(Json.map("status", "READY"));

        r.post("/api/orders/:id/pay", Role.of(Role.CUSTOMER), req -> {
            Body b = req.jsonOrEmpty();
            String outcome = b.has("outcome") ? b.string("outcome", true, 20) : "success";
            if (!outcome.equals("success") && !outcome.equals("failure")) throw ApiException.invalid("outcome", "must be success or failure");
            int delay = b.integer("delay_ms", false, 0, 30_000, app.cfg.mockPaymentDelayMs);
            Order o = app.orders.beginPayment(req.principal, req.param("id"));
            return Res.accepted(app.psp.charge(o, outcome.equals("success"), delay));
        }).tag("Payments").summary("Pay with the mock provider (it will POST a signed webhook to us)")
          .body(Json.map("outcome", "success"));

        r.get("/api/orders/:id/track", Role.any(), req -> {
            Order o = app.orders.getFor(req.principal, req.param("id"));
            return Res.stream(out -> stream(app, o, out));
        }).tag("Tracking").queryToken().exempt().summary("Live tracking (Server-Sent Events)")
          .desc("Text/event-stream. Frames are `id: n` + `data: {json}`; json.type is snapshot | status | rider_assigned | location. "
                  + "Every frame carries status, eta_seconds, rider location. Browsers may pass ?access_token=<jwt>. Heartbeat comment every 15s.");
    }

    private static void stream(App app, Order o, OutputStream out) throws java.io.IOException, InterruptedException {
        TrackingHub.Subscriber sub = app.hub.subscribe(o.id);
        try {
            write(out, "retry: 5000\n\n");
            write(out, app.hub.snapshotFrame(o));
            if (o.status.terminal()) return;
            long deadline = System.currentTimeMillis() + TimeUnit.HOURS.toMillis(2);
            while (System.currentTimeMillis() < deadline) {
                String f = sub.queue.poll(15, TimeUnit.SECONDS);
                if (f == null) { write(out, ": keepalive\n\n"); continue; }
                if (f.equals(TrackingHub.END)) return;
                write(out, f);
            }
        } finally {
            app.hub.unsubscribe(sub);
        }
    }

    private static void write(OutputStream out, String s) throws java.io.IOException {
        out.write(s.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
