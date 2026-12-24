package com.tomato.payment;

import com.tomato.Config;
import com.tomato.domain.Order;
import com.tomato.http.ApiException;
import com.tomato.http.Body;
import com.tomato.order.OrderService;
import com.tomato.util.Json;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Payment webhook receiver.
 *  1. Signature: header "t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>" over the EXACT raw bytes,
 *     constant-time compare; timestamps outside the tolerance window are rejected (stops replay of old captures).
 *  2. Idempotency: event ids are remembered; a re-delivered event is acknowledged (200, duplicate=true) but applied once.
 *     Independently, a PAID order can never be paid twice.
 *  3. Only payment.succeeded for a full amount moves the order to ACCEPTED.
 */
public final class PaymentService {
    private final Config cfg;
    private final OrderService orders;
    private final ConcurrentHashMap<String, Long> seen = new ConcurrentHashMap<>();

    public PaymentService(Config cfg, OrderService orders) { this.cfg = cfg; this.orders = orders; }

    public static String sign(String secret, String t, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((t + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String header(String secret, long t, byte[] rawBody) {
        return "t=" + t + ",v1=" + sign(secret, String.valueOf(t), rawBody);
    }

    public Map<String, Object> handleWebhook(byte[] raw, String sigHeader) {
        verify(raw, sigHeader);
        Body b;
        try {
            b = new Body(Json.parse(new String(raw, StandardCharsets.UTF_8)));
        } catch (Json.JsonException e) {
            throw ApiException.badRequest("INVALID_JSON", "Malformed JSON: " + e.getMessage());
        }
        String id = b.string("id", true, 200);
        String type = b.string("type", true, 100);
        Body data = b.obj("data", true);

        switch (type) {
            case "payment.succeeded": {
                String orderId = data.string("order_id", true, 100);
                if (!data.has("amount")) throw ApiException.invalid("data.amount", "is required");
                BigDecimal amount = Body.money(data.raw("amount"), "data.amount");
                if (seen.putIfAbsent(id, System.currentTimeMillis()) != null)
                    return Json.map("received", true, "duplicate", true, "event_id", id);
                try {
                    OrderService.PaymentResult r = orders.applyPayment(orderId, amount, id);
                    return Json.map("received", true, "duplicate", r.duplicate(), "event_id", id, "order_id", orderId,
                            "order_status", r.order().status, "payment_status", r.order().paymentStatus);
                } catch (ApiException e) {
                    seen.remove(id); // not applied: let the provider retry after the cause is fixed
                    throw e;
                }
            }
            case "payment.failed": {
                String orderId = data.string("order_id", true, 100);
                if (seen.putIfAbsent(id, System.currentTimeMillis()) != null)
                    return Json.map("received", true, "duplicate", true, "event_id", id);
                try {
                    Order o = orders.applyPaymentFailure(orderId);
                    return Json.map("received", true, "duplicate", false, "event_id", id, "order_id", orderId, "payment_status", o.paymentStatus);
                } catch (ApiException e) {
                    seen.remove(id);
                    throw e;
                }
            }
            default:
                return Json.map("received", true, "ignored", true, "event_id", id);
        }
    }

    private void verify(byte[] raw, String header) {
        if (header == null || header.isBlank()) throw sig("MISSING_SIGNATURE", "X-Signature header is required");
        String t = null;
        List<String> v1 = new ArrayList<>();
        for (String part : header.split(",")) {
            int i = part.indexOf('=');
            if (i <= 0) continue;
            String k = part.substring(0, i).trim(), v = part.substring(i + 1).trim();
            if (k.equals("t") && t == null) t = v;
            else if (k.equals("v1")) v1.add(v.toLowerCase());
        }
        if (t == null || v1.isEmpty()) throw sig("INVALID_SIGNATURE", "X-Signature must look like t=<unix>,v1=<hex>");
        long ts;
        try { ts = Long.parseLong(t); } catch (NumberFormatException e) { throw sig("INVALID_SIGNATURE", "Bad timestamp in X-Signature"); }
        byte[] expected = sign(cfg.webhookSecret, t, raw).getBytes(StandardCharsets.UTF_8);
        boolean ok = false;
        for (String cand : v1) ok |= MessageDigest.isEqual(expected, cand.getBytes(StandardCharsets.UTF_8)); // check all, constant time
        if (!ok) throw sig("INVALID_SIGNATURE", "Signature mismatch");
        if (Math.abs(System.currentTimeMillis() / 1000 - ts) > cfg.webhookToleranceSec)
            throw sig("SIGNATURE_EXPIRED", "Timestamp outside the " + cfg.webhookToleranceSec + "s tolerance window (possible replay)");
    }

    private static ApiException sig(String code, String msg) { return new ApiException(401, code, msg); }

    public void sweep(long ttlMs) {
        long cutoff = System.currentTimeMillis() - ttlMs;
        seen.values().removeIf(t -> t < cutoff);
    }
}
