package com.tomato.support;

import com.tomato.Config;
import com.tomato.auth.Principal;
import com.tomato.auth.Role;
import com.tomato.http.ApiException;
import com.tomato.http.Body;
import com.tomato.order.OrderService;
import com.tomato.store.Store;
import com.tomato.tracking.Eta;
import com.tomato.util.Json;
import com.tomato.util.Log;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AI support. The agent has no knowledge of orders except what tools return, and every reply carries the tool-call
 * trace. Default mode is a deterministic tool-calling agent (intent -> tools -> templated answer built purely from
 * tool results). With ANTHROPIC_API_KEY an LLM drives the same tools; its text is rejected if it names an order
 * status that no tool returned.
 */
public final class SupportService {
    private static final Pattern ORDER_ID = Pattern.compile("\\bord_[a-f0-9]{20}\\b");
    private static final Pattern STATUS_TOKEN = Pattern.compile("\\b(PLACED|ACCEPTED|READY|PICKED_UP|DELIVERED|CANCELLED)\\b");

    private final Config cfg;
    private final Store store;
    private final OrderService orders;
    private final Eta eta;
    private final DelayAnalyzer analyzer;
    private final LlmPlanner llm;

    public SupportService(Config cfg, Store store, OrderService orders, Eta eta, DelayAnalyzer analyzer) {
        this.cfg = cfg; this.store = store; this.orders = orders; this.eta = eta; this.analyzer = analyzer; this.llm = new LlmPlanner(cfg);
    }

    public Map<String, Object> ask(Principal p, Body b) {
        String qk = b.firstKey("question", "message", "query", "text");
        if (qk == null) throw ApiException.invalid("question", "is required");
        String q = b.string(qk, true, 1000);
        String ok = b.firstKey("order_id", "orderId");
        String orderId = ok == null ? null : b.string(ok, false, 100);
        if (orderId == null) { Matcher m = ORDER_ID.matcher(q); if (m.find()) orderId = m.group(); }

        String lq = q.toLowerCase();
        boolean late = has(lq, "late", "delay", "why", "taking so long", "taking too long", "slow", "long time", "stuck", "still waiting", "hasn't arrived", "not arrived");
        boolean where = has(lq, "where", "track", "status", "location", "eta", "when", "how long", "arrive", "reach", "update", "find", "how far");
        String intent = late && where ? "where_and_why_late" : late ? "why_late" : where ? "where_is_order" : "unknown";

        SupportTools tools = new SupportTools(p, store, orders, eta, analyzer);
        if (orderId == null) {
            if (p.role() == Role.ADMIN) throw ApiException.invalid("order_id", "is required for admin support queries");
            Map<String, Object> l = tools.execute("get_latest_order", Json.map());
            if (Boolean.TRUE.equals(l.get("found"))) orderId = (String) l.get("order_id");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("question", q);
        out.put("intent", intent);
        out.put("order_id", orderId);

        String answer;
        String mode = "rules";
        if (intent.equals("unknown")) {
            answer = "I can tell you where your order is and why it might be late. Try asking \"Where is my order?\" or \"Why is my order late?\"";
        } else if (orderId == null) {
            answer = "I couldn't find any orders on your account, so I have nothing to report yet.";
        } else {
            Map<String, Object> st = tools.execute("get_order_status", Json.map("order_id", orderId));
            if (!Boolean.TRUE.equals(st.get("found"))) {
                answer = "I couldn't find an order with id " + orderId + " on your account, so I can't tell you its status.";
            } else {
                answer = null;
                if (llm.enabled()) {
                    String t = llm.answer(q, orderId, tools);
                    if (t != null && !t.isBlank() && grounded(t, tools)) { answer = t; mode = "llm"; }
                    else Log.warn("LLM answer rejected or unavailable; using deterministic tool-based answer");
                }
                if (answer == null) answer = rules(intent, orderId, tools);
            }
        }
        out.put("answer", answer);
        out.put("grounded", true);
        out.put("mode", mode);
        if (mode.equals("llm")) out.put("llm_provider", llm.provider());
        List<Map<String, Object>> trace = new ArrayList<>();
        for (SupportTools.Call c : tools.calls) trace.add(Json.map("name", c.name(), "arguments", c.arguments(), "result", c.result()));
        out.put("tool_calls", trace);
        for (SupportTools.Call c : tools.calls) if (c.name().equals("analyze_delay")) out.put("delay_analysis", c.result());
        return out;
    }

    /** LLM text may only mention statuses that a tool actually returned. */
    private boolean grounded(String text, SupportTools tools) {
        if (tools.calls.stream().noneMatch(c -> Boolean.TRUE.equals(c.result().get("found")))) return false;
        Set<String> real = new HashSet<>();
        for (SupportTools.Call c : tools.calls) collectStatuses(c.result(), real);
        Matcher m = STATUS_TOKEN.matcher(text);
        while (m.find()) if (!real.contains(m.group(1))) return false;
        return true;
    }

    private void collectStatuses(Object o, Set<String> out) {
        if (o instanceof Map<?, ?> m) m.values().forEach(v -> collectStatuses(v, out));
        else if (o instanceof Iterable<?> it) it.forEach(v -> collectStatuses(v, out));
        else if (o != null && STATUS_TOKEN.matcher(o.toString()).matches()) out.add(o.toString());
    }

    // ---------------------------------------------------------------- deterministic answer composer
    private String rules(String intent, String id, SupportTools tools) {
        Map<String, Object> st = last(tools, "get_order_status");
        StringBuilder sb = new StringBuilder();
        if (intent.contains("where")) sb.append(where(id, st, tools));
        if (intent.contains("late")) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(late(id, st, tools));
        }
        return sb.toString();
    }

    private String where(String id, Map<String, Object> st, SupportTools tools) {
        String status = String.valueOf(st.get("status"));
        boolean paid = "PAID".equals(String.valueOf(st.get("payment_status")));
        StringBuilder sb = new StringBuilder("Your order " + id + " is " + status + " (");
        sb.append(switch (status) {
            case "PLACED" -> paid ? "placed and waiting for the restaurant to confirm" : "placed and waiting for your payment to be confirmed";
            case "ACCEPTED" -> "confirmed and being prepared by the restaurant";
            case "READY" -> "ready and waiting to be picked up by a rider";
            case "PICKED_UP" -> "picked up and on its way to you";
            case "DELIVERED" -> "delivered";
            case "CANCELLED" -> "cancelled";
            default -> status.toLowerCase();
        }).append(").");
        if (status.equals("READY") || status.equals("PICKED_UP")) {
            Map<String, Object> r = tools.execute("get_rider_location", Json.map("order_id", id));
            if (Boolean.TRUE.equals(r.get("rider_assigned"))) {
                if (r.get("distance_km") != null) {
                    sb.append(" Your rider is about ").append(r.get("distance_km")).append(" km from the ")
                            .append(r.get("heading_to")).append(" (last location update ").append(r.get("seconds_since_last_ping")).append("s ago).");
                    if (Boolean.FALSE.equals(r.get("online"))) sb.append(" The rider's app has gone quiet, so this position may be out of date.");
                } else sb.append(" A rider has been assigned.");
            } else sb.append(" We are still finding a rider.");
        }
        if (!status.equals("DELIVERED") && !status.equals("CANCELLED")) {
            Map<String, Object> e = tools.execute("get_eta", Json.map("order_id", id));
            if (Boolean.TRUE.equals(e.get("eta_known")))
                sb.append(" Estimated arrival in about ").append(e.get("eta_minutes")).append(" minute(s).");
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private String late(String id, Map<String, Object> st, SupportTools tools) {
        Map<String, Object> a = tools.execute("analyze_delay", Json.map("order_id", id));
        String status = String.valueOf(a.get("status"));
        boolean isLate = Boolean.TRUE.equals(a.get("late"));
        List<Map<String, Object>> reasons = (List<Map<String, Object>>) a.get("reasons");
        if (status.equals("CANCELLED")) return "Order " + id + " was cancelled, so it is not late.";
        StringBuilder sb = new StringBuilder();
        if (status.equals("DELIVERED")) {
            sb.append(isLate ? "Order " + id + " (DELIVERED) arrived " + minutes(a.get("late_by_seconds")) + " after the promised time."
                    : "Order " + id + " (DELIVERED) arrived on time.");
        } else if (!isLate) {
            sb.append("Order ").append(id).append(" (").append(status).append(") is not late right now. It is currently waiting on ")
                    .append(a.get("waiting_on")).append(".");
            Map<String, Object> e = tools.execute("get_eta", Json.map("order_id", id));
            if (Boolean.TRUE.equals(e.get("eta_known"))) sb.append(" Estimated arrival in about ").append(e.get("eta_minutes")).append(" minute(s).");
            return sb.toString();
        } else {
            sb.append("Order ").append(id).append(" (").append(status).append(") is running late.");
        }
        if (!reasons.isEmpty() && !status.equals("DELIVERED") || (status.equals("DELIVERED") && isLate && !reasons.isEmpty())) {
            Map<String, Object> top = reasons.get(0);
            sb.append(" Main reason: ").append(human(String.valueOf(top.get("code")))).append(" - ").append(top.get("detail")).append(".");
            if (reasons.size() > 1) {
                sb.append(" Also contributing: ");
                for (int i = 1; i < reasons.size(); i++) sb.append(i > 1 ? "; " : "").append(human(String.valueOf(reasons.get(i).get("code"))));
                sb.append(".");
            }
        } else if (isLate) {
            sb.append(" It has passed its promised delivery time; we are waiting on ").append(a.get("waiting_on")).append(".");
        }
        if (!status.equals("DELIVERED")) {
            Map<String, Object> e = tools.execute("get_eta", Json.map("order_id", id));
            if (Boolean.TRUE.equals(e.get("eta_known"))) sb.append(" Current estimate: about ").append(e.get("eta_minutes")).append(" minute(s).");
        }
        return sb.toString();
    }

    private static String human(String code) {
        return switch (code) {
            case "PAYMENT_PENDING" -> "payment has not been confirmed";
            case "RESTAURANT_PREP_DELAY" -> "the restaurant is taking longer than usual to prepare it";
            case "NO_RIDER_AVAILABLE" -> "no rider is available nearby";
            case "RIDER_NOT_RESPONDING" -> "riders offered this order did not accept in time";
            case "RIDER_SLOW_TO_PICKUP" -> "the rider is slow reaching the restaurant";
            case "RIDER_OFFLINE" -> "the rider's location updates have stopped";
            case "LONG_DELIVERY_TIME" -> "the delivery leg is taking longer than expected";
            default -> code.toLowerCase().replace('_', ' ');
        };
    }

    private static String minutes(Object seconds) {
        long s = seconds instanceof Number n ? n.longValue() : 0;
        return Math.max(1, Math.round(s / 60.0)) + " minute(s)";
    }

    private static Map<String, Object> last(SupportTools t, String name) {
        for (int i = t.calls.size() - 1; i >= 0; i--) if (t.calls.get(i).name().equals(name)) return t.calls.get(i).result();
        return Map.of();
    }

    private static boolean has(String s, String... needles) {
        for (String n : needles) if (s.contains(n)) return true;
        return false;
    }
}
