package com.tomato.support;

import com.tomato.auth.Principal;
import com.tomato.domain.*;
import com.tomato.geo.Geo;
import com.tomato.http.ApiException;
import com.tomato.order.OrderService;
import com.tomato.store.Store;
import com.tomato.tracking.Eta;
import com.tomato.util.Json;

import java.time.Instant;
import java.util.*;

/** The ONLY way the support agent can learn anything about an order. Every tool is scoped to the caller. */
public final class SupportTools {
    public record Call(String name, Map<String, Object> arguments, Map<String, Object> result) {}

    private final Principal who;
    private final Store store;
    private final OrderService orders;
    private final Eta eta;
    private final DelayAnalyzer analyzer;
    public final List<Call> calls = new ArrayList<>();

    public SupportTools(Principal who, Store store, OrderService orders, Eta eta, DelayAnalyzer analyzer) {
        this.who = who; this.store = store; this.orders = orders; this.eta = eta; this.analyzer = analyzer;
    }

    public static List<Map<String, Object>> specs() {
        Map<String, Object> idProp = Json.map("order_id", Json.map("type", "string", "description", "Order id, e.g. ord_ab12..."));
        List<Map<String, Object>> l = new ArrayList<>();
        l.add(spec("get_latest_order", "Find the caller's most recent order id when they did not name one.", Json.map()));
        l.add(spec("get_order_status", "Current status, payment state and timestamps of an order.", idProp));
        l.add(spec("get_rider_location", "Live location of the rider carrying an order, if any.", idProp));
        l.add(spec("get_eta", "Current estimated time of arrival for an order.", idProp));
        l.add(spec("analyze_delay", "Per-stage timings, SLA overruns and the ranked reasons an order is late.", idProp));
        return l;
    }

    private static Map<String, Object> spec(String name, String desc, Map<String, Object> props) {
        Map<String, Object> schema = Json.map("type", "object", "properties", props);
        if (!props.isEmpty()) schema.put("required", List.of("order_id"));
        return Json.map("name", name, "description", desc, "input_schema", schema);
    }

    public Map<String, Object> execute(String name, Map<String, Object> args) {
        Map<String, Object> res;
        try {
            res = switch (name) {
                case "get_latest_order" -> latest();
                case "get_order_status" -> status(order(args));
                case "get_rider_location" -> rider(order(args));
                case "get_eta" -> etaOf(order(args));
                case "analyze_delay" -> analyzer.analyze(order(args)).toMap();
                default -> Json.map("error", "unknown_tool");
            };
        } catch (ApiException e) {
            // 403 is reported exactly like 404 so another customer's order id reveals nothing
            res = Json.map("found", false, "error", "order_not_found");
        }
        calls.add(new Call(name, args, res));
        return res;
    }

    private Order order(Map<String, Object> args) {
        Object id = args.get("order_id");
        if (!(id instanceof String s) || s.isBlank()) throw ApiException.notFound("ORDER_NOT_FOUND", "no id");
        return orders.getFor(who, s.trim());
    }

    private Map<String, Object> latest() {
        List<Map<String, Object>> l = orders.list(who, null, 1);
        if (l.isEmpty()) return Json.map("found", false, "error", "no_orders");
        return Json.map("found", true, "order_id", l.get(0).get("id"));
    }

    private Map<String, Object> status(Order o) {
        List<Map<String, Object>> hist = new ArrayList<>();
        for (Order.StatusChange c : o.history) hist.add(Json.map("status", c.status(), "at", Instant.ofEpochMilli(c.at())));
        return Json.map("found", true, "order_id", o.id, "status", o.status, "payment_status", o.paymentStatus,
                "rider_assigned", o.riderId != null, "total", o.total, "created_at", Instant.ofEpochMilli(o.createdAt),
                "updated_at", Instant.ofEpochMilli(o.updatedAt), "history", hist);
    }

    private Map<String, Object> rider(Order o) {
        Rider r = o.riderId == null ? null : store.riders.get(o.riderId);
        if (r == null) return Json.map("found", true, "order_id", o.id, "rider_assigned", false);
        Map<String, Object> m = Json.map("found", true, "order_id", o.id, "rider_assigned", true, "online", r.online);
        if (r.hasLocation()) {
            boolean toDrop = o.status == OrderStatus.PICKED_UP;
            m.put("lat", r.lat);
            m.put("lng", r.lng);
            m.put("seconds_since_last_ping", (System.currentTimeMillis() - r.lastSeenMs) / 1000);
            m.put("heading_to", toDrop ? "customer" : "restaurant");
            m.put("distance_km", Math.round(Geo.km(r.lat, r.lng, toDrop ? o.dropLat : o.pickupLat, toDrop ? o.dropLng : o.pickupLng) * 100) / 100.0);
        }
        return m;
    }

    private Map<String, Object> etaOf(Order o) {
        Eta.Result e = eta.compute(o);
        return Json.map("found", true, "order_id", o.id, "status", o.status, "eta_known", e.known(),
                "eta_seconds", e.known() ? e.seconds() : null, "eta_minutes", e.known() ? Math.max(0, Math.round(e.seconds() / 60.0)) : null, "phase", e.phase());
    }
}
