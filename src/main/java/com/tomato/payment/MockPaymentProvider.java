package com.tomato.payment;

import com.tomato.Config;
import com.tomato.domain.Order;
import com.tomato.util.Ids;
import com.tomato.util.Json;
import com.tomato.util.Log;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Stand-in for a real PSP: after a short delay it SIGNS an event with the shared secret and POSTs it to our own
 * webhook (HTTP when PAYMENT_WEBHOOK_URL is set, otherwise straight into the same verification code path).
 */
public final class MockPaymentProvider {
    private final Config cfg;
    private final PaymentService payments;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ScheduledExecutorService pool = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "mock-psp"); t.setDaemon(true); return t;
    });

    public MockPaymentProvider(Config cfg, PaymentService payments) { this.cfg = cfg; this.payments = payments; }

    public Map<String, Object> charge(Order o, boolean success, long delayMs) {
        String paymentId = Ids.newId("pay");
        pool.schedule(() -> deliver(o, paymentId, success), delayMs, TimeUnit.MILLISECONDS);
        return Json.map("payment_id", paymentId, "order_id", o.id, "amount", o.total, "currency", "INR", "status", "PROCESSING");
    }

    private void deliver(Order o, String paymentId, boolean success) {
        try {
            String body = Json.stringify(Json.map(
                    "id", Ids.newId("evt"),
                    "type", success ? "payment.succeeded" : "payment.failed",
                    "data", Json.map("order_id", o.id, "amount", o.total, "currency", "INR", "payment_id", paymentId)));
            byte[] raw = body.getBytes(StandardCharsets.UTF_8);
            String sig = PaymentService.header(cfg.webhookSecret, System.currentTimeMillis() / 1000, raw);
            if (cfg.paymentWebhookUrl != null) {
                try {
                    HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(cfg.paymentWebhookUrl))
                            .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json").header("X-Signature", sig)
                            .POST(HttpRequest.BodyPublishers.ofByteArray(raw)).build(), HttpResponse.BodyHandlers.ofString());
                    if (r.statusCode() / 100 == 2) return;
                    Log.warn("mock PSP webhook got HTTP " + r.statusCode() + ", falling back to in-process delivery");
                } catch (Exception e) {
                    Log.warn("mock PSP webhook POST failed (" + e + "), falling back to in-process delivery");
                }
            }
            payments.handleWebhook(raw, sig);
        } catch (Throwable t) {
            Log.error("mock PSP delivery failed", t);
        }
    }
}
