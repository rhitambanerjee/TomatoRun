package com.tomato.sim;

import com.tomato.payment.PaymentService;
import com.tomato.util.Json;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * One-command happy-path walkthrough (works on Windows/macOS/Linux, no curl/jq needed):
 *   java -cp out com.tomato.sim.Demo [--base http://localhost:8080] [--secret whsec_aiopen_r2_test]
 * Target must run with EVAL_HOOKS_ENABLED=true and the same WEBHOOK_SECRET.
 */
public final class Demo {
    static int failures;

    @SuppressWarnings("unchecked")
    public static void main(String[] a) throws Exception {
        String base = "http://localhost:8080", secret = System.getenv().getOrDefault("WEBHOOK_SECRET", "whsec_aiopen_r2_test");
        for (int i = 0; i + 1 < a.length; i += 2) {
            if (a[i].equals("--base")) base = a[i + 1]; else if (a[i].equals("--secret")) secret = a[i + 1];
        }
        Simulator.base = base;

        step("1. create test actors (3 riders, 1 restaurant, 1 customer)");
        Simulator.Resp ar = Simulator.call("POST", "/api/eval/actors", null, Json.map("riders", 3, "restaurants", 1, "customers", 1,
                "near", Json.map("lat", 12.9716, "lng", 77.5946), "rider_capacity", 2));
        if (ar.status() != 200) {
            System.out.println("  cannot create actors: HTTP " + ar.status() + " " + ar.body() + "\n  (is the server running with EVAL_HOOKS_ENABLED=true?)");
            System.exit(2);
        }
        Map<String, Object> actors = (Map<String, Object>) ar.json();
        List<Simulator.Actor> riders = Simulator.actors("riders", actors);
        Simulator.Actor rest = Simulator.actors("restaurants", actors).get(0), cust = Simulator.actors("customers", actors).get(0);
        check("actors created", riders.size() == 3);

        step("2. customer places an order");
        String key = "demo-" + System.nanoTime();
        Map<String, Object> body = Json.map("restaurant_id", rest.id(), "items", List.of(Json.map("name", "Paneer Tikka", "quantity", 2, "price", 220.5)));
        Simulator.Resp o1 = Simulator.call("POST", "/api/orders", cust.token(), body, "Idempotency-Key", key);
        Map<String, Object> order = (Map<String, Object>) o1.json();
        String id = (String) order.get("id");
        System.out.println("  order " + id + " status=" + order.get("status") + " total=" + order.get("total"));
        check("201 PLACED", o1.status() == 201 && "PLACED".equals(order.get("status")));
        Simulator.Resp o2 = Simulator.call("POST", "/api/orders", cust.token(), body, "Idempotency-Key", key);
        check("same Idempotency-Key returns the SAME order", id.equals(((Map<String, Object>) o2.json()).get("id")));
        Map<String, Object> pk = (Map<String, Object>) order.get("pickup");
        double pLat = ((Number) pk.get("lat")).doubleValue(), pLng = ((Number) pk.get("lng")).doubleValue();

        // live tracking in the background
        List<String> events = new CopyOnWriteArrayList<>();
        Thread.ofVirtual().start(() -> {
            try {
                Simulator.http.send(HttpRequest.newBuilder(URI.create(Simulator.base + "/api/orders/" + id + "/track"))
                        .header("Authorization", "Bearer " + cust.token()).build(), HttpResponse.BodyHandlers.ofLines())
                        .body().forEach(l -> {
                            if (l.startsWith("data:")) {
                                Map<String, Object> e = (Map<String, Object>) Json.parse(l.substring(5));
                                events.add(e.get("type") + " / " + e.get("status") + " / eta=" + e.get("eta_seconds") + "s");
                            }
                        });
            } catch (Exception ignored) { }
        });

        step("3. payment rules");
        Simulator.Resp early = Simulator.call("POST", "/api/orders/" + id + "/status", rest.token(), Json.map("status", "ACCEPTED"));
        check("accept before payment -> 409 PAYMENT_REQUIRED", early.status() == 409);
        byte[] raw = Json.stringify(Json.map("id", "evt-" + key, "type", "payment.succeeded",
                "data", Json.map("order_id", id, "amount", order.get("total")))).getBytes(StandardCharsets.UTF_8);
        Simulator.Resp forged = Simulator.call("POST", "/api/payments/webhook", null, raw, "X-Signature", "t=" + (System.currentTimeMillis() / 1000) + ",v1=" + "0".repeat(64));
        check("forged webhook -> 401", forged.status() == 401);
        long t = System.currentTimeMillis() / 1000;
        String sig = "t=" + t + ",v1=" + PaymentService.sign(secret, String.valueOf(t), raw);
        Simulator.Resp good = Simulator.call("POST", "/api/payments/webhook", null, raw, "X-Signature", sig);
        if (good.status() == 401) System.out.println("  (401 on a correctly signed webhook: the server's WEBHOOK_SECRET differs from '" + secret + "')");
        check("signed webhook -> 200", good.status() == 200);
        Simulator.Resp dup = Simulator.call("POST", "/api/payments/webhook", null, raw, "X-Signature", sig);
        check("same event again -> duplicate, applied once", dup.status() == 200 && Boolean.TRUE.equals(((Map<String, Object>) dup.json()).get("duplicate")));
        check("order is now ACCEPTED", "ACCEPTED".equals(get(id, cust.token()).get("status")));

        step("4. riders appear at 0.3 km / 1.2 km / 2.5 km from the restaurant");
        double[] km = {0.3, 1.2, 2.5};
        for (int i = 0; i < 3; i++) {
            Simulator.call("POST", "/api/riders/" + riders.get(i).id() + "/location", riders.get(i).token(), Json.map("lat", pLat + km[i] / 111.0, "lng", pLng));
            System.out.println("  rider " + (i + 1) + " is " + km[i] + " km away");
        }

        step("5. restaurant marks READY -> async dispatch offers it to the nearest rider");
        check("READY accepted", Simulator.call("POST", "/api/orders/" + id + "/status", rest.token(), Json.map("status", "READY")).status() == 200);
        int winner = -1;
        String offerId = null;
        for (int tries = 0; tries < 30 && winner < 0; tries++) {
            Thread.sleep(200);
            for (int i = 0; i < 3; i++) {
                List<Object> offs = (List<Object>) ((Map<String, Object>) Simulator.call("GET", "/api/riders/" + riders.get(i).id() + "/offers", riders.get(i).token(), null).json()).get("offers");
                if (!offs.isEmpty()) { winner = i; offerId = (String) ((Map<String, Object>) offs.get(0)).get("offer_id"); }
            }
        }
        check("the NEAREST rider (rider 1) got the offer", winner == 0);
        if (winner < 0) { System.out.println("\nNo offer arrived; stopping."); System.exit(1); }
        Simulator.Actor w = riders.get(winner), other = riders.get((winner + 1) % 3);

        step("6. accept rules");
        check("another rider cannot accept it -> 404", Simulator.call("POST", "/api/riders/" + other.id() + "/offers/" + offerId + "/accept", other.token(), null).status() == 404);
        Simulator.Resp acc = Simulator.call("POST", "/api/riders/" + w.id() + "/offers/" + offerId + "/accept", w.token(), null);
        check("owner accepts -> 200", acc.status() == 200);
        check("accepting again is idempotent -> 200", Simulator.call("POST", "/api/riders/" + w.id() + "/offers/" + offerId + "/accept", w.token(), null).status() == 200);

        step("7. rider rides toward the restaurant (ETA should shrink), then picks up");
        double prev = Double.MAX_VALUE;
        boolean shrinking = true;
        for (double d : new double[]{1.5, 0.6, 0.05}) {
            Simulator.call("POST", "/api/riders/" + w.id() + "/location", w.token(), Json.map("lat", pLat + d / 111.0, "lng", pLng));
            Object eta = get(id, cust.token()).get("eta_seconds");
            System.out.println("  rider at " + d + " km -> order eta_seconds=" + eta);
            double e = ((Number) eta).doubleValue();
            if (e >= prev) shrinking = false;
            prev = e;
            Thread.sleep(1100);
        }
        check("ETA decreased as the rider approached", shrinking);
        check("PICKED_UP", Simulator.call("POST", "/api/orders/" + id + "/status", w.token(), Json.map("status", "PICKED_UP")).status() == 200);

        step("8. support agent");
        Map<String, Object> sup = (Map<String, Object>) Simulator.call("POST", "/api/support/ask", cust.token(), Json.map("question", "Where is my order? Why is it late?")).json();
        System.out.println("  mode=" + sup.get("mode") + (sup.get("llm_provider") != null ? "  provider=" + sup.get("llm_provider") : ""));
        System.out.println("  answer: " + sup.get("answer"));
        check("answer mentions the real status PICKED_UP", String.valueOf(sup.get("answer")).contains("PICKED_UP"));

        step("9. deliver + state machine");
        check("DELIVERED", Simulator.call("POST", "/api/orders/" + id + "/status", w.token(), Json.map("status", "DELIVERED")).status() == 200);
        check("DELIVERED -> READY is illegal (409)", Simulator.call("POST", "/api/orders/" + id + "/status", rest.token(), Json.map("status", "READY")).status() == 409);
        Thread.sleep(500);
        System.out.println("\n  live-tracking events received by the customer (" + events.size() + "):");
        events.forEach(e -> System.out.println("    " + e));
        check("tracking stream delivered events", events.size() >= 5);

        System.out.println("\n" + (failures == 0 ? "ALL CHECKS PASSED" : failures + " CHECK(S) FAILED"));
        System.exit(failures == 0 ? 0 : 1);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> get(String id, String token) {
        return (Map<String, Object>) Simulator.call("GET", "/api/orders/" + id, token, null).json();
    }

    static void step(String s) { System.out.println("\n== " + s); }

    static void check(String what, boolean ok) {
        if (!ok) failures++;
        System.out.println("  " + (ok ? "[ OK ] " : "[FAIL] ") + what);
    }
}
