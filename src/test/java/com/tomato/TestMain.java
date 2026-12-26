package com.tomato;

import com.tomato.payment.PaymentService;
import com.tomato.util.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Dependency-free integration tests: boots the real App on an ephemeral port and drives it over HTTP.
 * Each test uses its own geographic region so tests cannot influence each other's dispatch.
 * Run: scripts/test.sh
 */
public final class TestMain {
    static final String SECRET = "whsec_aiopen_r2_test";
    static App app;
    static String base;
    static final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    static int passed, failed;
    static final List<String> failures = new ArrayList<>();

    record R(int status, Object json, HttpHeaders headers) {
        @SuppressWarnings("unchecked") Map<String, Object> m() { return (Map<String, Object>) json; }
        @SuppressWarnings("unchecked") String err() { return json instanceof Map<?, ?> mm && mm.get("error") instanceof Map<?, ?> e ? String.valueOf(((Map<String, Object>) e).get("code")) : null; }
        String s(String k) { return String.valueOf(m().get(k)); }
    }
    record Actor(String id, String token) {}
    record Fx(List<Actor> riders, Actor rest, Actor cust) {}

    // ------------------------------------------------------------------ http helpers
    static R call(String method, String path, String tok, Object body, String... hdr) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20));
            if (tok != null) b.header("Authorization", "Bearer " + tok);
            for (int i = 0; i + 1 < hdr.length; i += 2) b.header(hdr[i], hdr[i + 1]);
            byte[] data = body == null ? null : (body instanceof byte[] bb ? bb : Json.stringify(body).getBytes(StandardCharsets.UTF_8));
            if (data != null) b.header("Content-Type", "application/json");
            b.method(method, data == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(data));
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            Object j = null;
            try { if (!r.body().isBlank() && r.headers().firstValue("Content-Type").orElse("").contains("json")) j = Json.parse(r.body()); } catch (Exception ignore) { }
            return new R(r.statusCode(), j, r.headers());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @SuppressWarnings("unchecked")
    static Fx fixture(int region, int riders, int cap) {
        double lat = 10 + region * 2.5, lng = 70 + region * 1.0;
        R r = call("POST", "/api/eval/actors", null, Json.map("riders", riders, "restaurants", 1, "customers", 1,
                "near", Json.map("lat", lat, "lng", lng), "rider_capacity", cap));
        check(r.status == 200, "eval actors: " + r.status);
        List<Actor> rs = new ArrayList<>();
        for (Object o : (List<Object>) r.m().get("riders")) { Map<String, Object> m = (Map<String, Object>) o; rs.add(new Actor((String) m.get("id"), (String) m.get("token"))); }
        Map<String, Object> rest = (Map<String, Object>) ((List<Object>) r.m().get("restaurants")).get(0);
        Map<String, Object> cus = (Map<String, Object>) ((List<Object>) r.m().get("customers")).get(0);
        return new Fx(rs, new Actor((String) rest.get("id"), (String) rest.get("token")), new Actor((String) cus.get("id"), (String) cus.get("token")));
    }

    static final AtomicInteger KEY = new AtomicInteger();
    static R placeOrder(Fx fx) {
        return call("POST", "/api/orders", fx.cust.token, Json.map("restaurant_id", fx.rest.id, "items", List.of(Json.map("name", "Dosa", "quantity", 1, "price", 100))),
                "Idempotency-Key", "k-" + KEY.incrementAndGet() + "-" + System.nanoTime());
    }

    static R webhook(String id, String orderId, Object amount, long t, String secret) {
        byte[] raw = Json.stringify(Json.map("id", id, "type", "payment.succeeded", "data", Json.map("order_id", orderId, "amount", amount))).getBytes(StandardCharsets.UTF_8);
        return call("POST", "/api/payments/webhook", null, raw, "X-Signature", "t=" + t + ",v1=" + PaymentService.sign(secret, String.valueOf(t), raw));
    }
    static R pay(R order) { return webhook("evt-" + order.s("id") + "-" + System.nanoTime(), order.s("id"), order.m().get("total"), System.currentTimeMillis() / 1000, SECRET); }

    /** Place, pay (webhook), restaurant marks READY. Returns the order id. */
    static String readyOrder(Fx fx) {
        R o = placeOrder(fx);
        check(o.status == 201, "create order " + o.status + " " + o.json);
        check(pay(o).status == 200, "pay order");
        R s = call("POST", "/api/orders/" + o.s("id") + "/status", fx.rest.token, Json.map("status", "READY"));
        check(s.status == 200, "READY " + s.status + " " + s.json);
        return o.s("id");
    }

    static void ping(Actor rider, double lat, double lng) {
        R r = call("POST", "/api/riders/" + rider.id + "/location", rider.token, Json.map("lat", lat, "lng", lng));
        check(r.status == 200, "ping " + r.status + " " + r.json);
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> offers(Actor rider) {
        R r = call("GET", "/api/riders/" + rider.id + "/offers", rider.token, null);
        check(r.status == 200, "offers " + r.status);
        return (List<Map<String, Object>>) r.m().get("offers");
    }

    static R accept(Actor rider, String offerId) { return call("POST", "/api/riders/" + rider.id + "/offers/" + offerId + "/accept", rider.token, null); }

    static boolean waitFor(BooleanSupplier c, long ms) {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) { if (c.getAsBoolean()) return true; try { Thread.sleep(50); } catch (InterruptedException e) { return false; } }
        return c.getAsBoolean();
    }

    static void check(boolean c, String msg) { if (!c) throw new AssertionError(msg); }

    interface T { void run() throws Exception; }
    static void test(String name, T t) {
        long t0 = System.currentTimeMillis();
        try { t.run(); passed++; System.out.printf("  PASS  %-62s %5dms%n", name, System.currentTimeMillis() - t0); }
        catch (Throwable e) { failed++; failures.add(name); System.out.printf("  FAIL  %-62s %s%n", name, e); if (!(e instanceof AssertionError)) e.printStackTrace(System.out); }
    }

    static double dLat(double km) { return km / 111.0; }
    static double[] pickup(R order) {
        Map<?, ?> pk = (Map<?, ?>) order.m().get("pickup");
        return new double[]{((Number) pk.get("lat")).doubleValue(), ((Number) pk.get("lng")).doubleValue()};
    }

    // ------------------------------------------------------------------ main
    public static void main(String[] args) throws Exception {
        Config cfg = Config.fromEnv();
        cfg.port = 0; cfg.evalHooks = true; cfg.rateLimitEnabled = false; cfg.webhookSecret = SECRET;
        cfg.offerTtlSec = 2; cfg.riderOfflineAfterSec = 3; cfg.dispatchTickMs = 300; cfg.mockPaymentDelayMs = 200;
        cfg.adminPassword = "admin-pass-123";
        app = new App(cfg);
        base = "http://localhost:" + app.start();
        System.out.println("Running against " + base);

        authAndValidation();
        orderStateMachine();
        idempotency();
        webhooks();
        dispatchBasics();
        dispatchRaces();
        tracking();
        support();
        geminiMode();
        surgeAndBatching();
        rateLimiting();
        realTimings();

        System.out.println("\n" + passed + " passed, " + failed + " failed" + (failed > 0 ? " -> " + failures : ""));
        app.stop();
        System.exit(failed == 0 ? 0 : 1);
    }

    // ================================================================== M1
    static void authAndValidation() {
        System.out.println("[M1] auth, roles, validation, error format");
        Fx fx = fixture(0, 1, 2);
        test("no token -> 401 in the standard error format", () -> {
            R r = call("GET", "/api/orders/x", null, null);
            check(r.status == 401 && "UNAUTHORIZED".equals(r.err()), r.status + " " + r.json);
            Map<?, ?> e = (Map<?, ?>) r.m().get("error");
            check(e.containsKey("message") && e.containsKey("request_id") && e.containsKey("details"), "error shape");
        });
        test("tampered / garbage tokens -> 401", () -> {
            check(call("GET", "/api/orders", fx.cust.token + "x", null).status == 401, "tampered");
            check(call("GET", "/api/orders", "abc.def.ghi", null).status == 401, "garbage");
        });
        test("wrong role -> 403 (customer cannot ping as rider)", () ->
                check(call("POST", "/api/riders/" + fx.riders.get(0).id + "/location", fx.cust.token, Json.map("lat", 1, "lng", 1)).status == 403, "expected 403"));
        test("rider cannot act for another rider -> 403", () -> {
            Fx other = fixture(0, 1, 2);
            check(call("POST", "/api/riders/" + other.riders.get(0).id + "/location", fx.riders.get(0).token, Json.map("lat", 1, "lng", 1)).status == 403, "expected 403");
        });
        test("validation: missing/invalid fields -> 400 VALIDATION_ERROR with details", () -> {
            R r = call("POST", "/api/orders", fx.cust.token, Json.map("items", List.of()), "Idempotency-Key", "v1");
            check(r.status == 400 && "VALIDATION_ERROR".equals(r.err()), r.status + " " + r.json);
            R p = call("POST", "/api/riders/" + fx.riders.get(0).id + "/location", fx.riders.get(0).token, Json.map("lat", 200, "lng", 5));
            check(p.status == 400, "lat 200 should be 400 got " + p.status);
            R bad = call("POST", "/api/orders", fx.cust.token, "{not json".getBytes(StandardCharsets.UTF_8), "Idempotency-Key", "v2");
            check(bad.status == 400 && "INVALID_JSON".equals(bad.err()), "bad json " + bad.status);
            check(call("POST", "/api/orders", fx.cust.token, Json.map("restaurant_id", fx.rest.id)).status == 400, "missing idempotency key");
        });
        test("register + login + role enforcement via real JWT", () -> {
            String email = "c" + System.nanoTime() + "@example.com";
            R reg = call("POST", "/api/auth/register", null, Json.map("role", "customer", "name", "T", "email", email, "password", "longenough1"));
            check(reg.status == 201 && reg.m().get("token") != null, "register " + reg.status + reg.json);
            check(call("POST", "/api/auth/register", null, Json.map("role", "customer", "name", "T", "email", email, "password", "longenough1")).status == 409, "dup email");
            R login = call("POST", "/api/auth/login", null, Json.map("email", email, "password", "longenough1"));
            check(login.status == 200, "login");
            check(call("POST", "/api/auth/login", null, Json.map("email", email, "password", "wrongpass12")).status == 401, "bad password");
            check(call("POST", "/api/auth/register", null, Json.map("role", "admin", "name", "T", "email", "a" + email, "password", "longenough1")).status == 400, "admin self-register blocked");
            check(call("GET", "/api/admin/metrics", login.s("token"), null).status == 403, "customer on admin route");
        });
        test("openapi.json and /docs are served", () -> {
            R r = call("GET", "/openapi.json", null, null);
            check(r.status == 200 && r.m().get("paths") != null, "openapi");
            check(((Map<?, ?>) r.m().get("paths")).containsKey("/api/orders/{id}/track"), "track documented");
            HttpResponse<String> d;
            try { d = http.send(HttpRequest.newBuilder(URI.create(base + "/docs")).build(), HttpResponse.BodyHandlers.ofString()); } catch (Exception e) { throw new RuntimeException(e); }
            check(d.statusCode() == 200 && d.body().toLowerCase().contains("swagger"), "docs page");
        });
    }

    // ================================================================== M2
    static void orderStateMachine() {
        System.out.println("[M2] state machine");
        Fx fx = fixture(1, 1, 2);
        Actor rider = fx.riders.get(0);
        test("illegal transitions are rejected with 409", () -> {
            R o = placeOrder(fx);
            String id = o.s("id");
            for (String bad : new String[]{"READY", "PICKED_UP", "DELIVERED"}) {
                R r = call("POST", "/api/orders/" + id + "/status", fx.rest.token, Json.map("status", bad));
                check(r.status == 409 || r.status == 403, bad + " from PLACED -> " + r.status);
            }
            check(call("POST", "/api/orders/" + id + "/status", fx.rest.token, Json.map("status", "READY")).status == 409, "PLACED->READY is 409");
            check(call("POST", "/api/orders/" + id + "/status", fx.rest.token, Json.map("status", "NOPE")).status == 400, "unknown status");
        });
        test("ACCEPTED requires payment; works after payment webhook", () -> {
            R o = placeOrder(fx);
            R r = call("POST", "/api/orders/" + o.s("id") + "/status", fx.rest.token, Json.map("status", "ACCEPTED"));
            check(r.status == 409 && "PAYMENT_REQUIRED".equals(r.err()), "unpaid accept " + r.status + " " + r.json);
            check(pay(o).status == 200, "pay");
            check("ACCEPTED".equals(call("GET", "/api/orders/" + o.s("id"), fx.cust.token, null).s("status")), "paid order accepted");
            check(call("POST", "/api/orders/" + o.s("id") + "/status", fx.rest.token, Json.map("status", "ACCEPTED")).status == 200, "accept is idempotent after payment");
            R skip = call("POST", "/api/orders/" + o.s("id") + "/status", fx.rest.token, Json.map("status", "DELIVERED"));
            check(skip.status == 409 || skip.status == 403, "skip ahead " + skip.status);
        });
        test("only the right actor can move each state", () -> {
            R o = placeOrder(fx); pay(o);
            check(call("POST", "/api/orders/" + o.s("id") + "/status", fx.cust.token, Json.map("status", "READY")).status == 403, "customer READY");
            check(call("POST", "/api/orders/" + o.s("id") + "/status", rider.token, Json.map("status", "READY")).status == 403, "rider READY");
            Fx other = fixture(1, 0, 2);
            check(call("POST", "/api/orders/" + o.s("id") + "/status", other.rest.token, Json.map("status", "READY")).status == 403, "other restaurant");
            check(call("GET", "/api/orders/" + o.s("id"), other.cust.token, null).status == 403, "other customer read");
        });
        test("cancellation rules", () -> {
            R a = placeOrder(fx);
            check(call("POST", "/api/orders/" + a.s("id") + "/status", fx.cust.token, Json.map("status", "CANCELLED")).status == 200, "customer cancels PLACED");
            check(call("POST", "/api/orders/" + a.s("id") + "/status", fx.rest.token, Json.map("status", "ACCEPTED")).status == 409, "cancelled is terminal");
            String ready = readyOrder(fx);
            R c = call("POST", "/api/orders/" + ready + "/status", fx.cust.token, Json.map("status", "CANCELLED"));
            check(c.status == 409 && "CANCELLATION_NOT_ALLOWED".equals(c.err()), "customer cancel READY " + c.status);
            R rc = call("POST", "/api/orders/" + ready + "/status", fx.rest.token, Json.map("status", "CANCELLED", "reason", "out of stock"));
            check(rc.status == 200 && "REFUND_PENDING".equals(rc.s("refund_status")), "restaurant cancels READY, paid -> refund pending " + rc.json);
        });
        test("full happy path through DELIVERED, history recorded", () -> {
            Fx f = fixture(1, 1, 2);
            R probe = placeOrder(f);
            double[] pk = pickup(probe);
            ping(f.riders.get(0), pk[0] + dLat(0.5), pk[1]);
            String id = readyOrder(f);
            check(waitFor(() -> !offers(f.riders.get(0)).isEmpty(), 4000), "rider got offer");
            check(accept(f.riders.get(0), (String) offers(f.riders.get(0)).get(0).get("offer_id")).status == 200, "accept");
            check(call("POST", "/api/orders/" + id + "/status", f.riders.get(0).token, Json.map("status", "PICKED_UP")).status == 200, "picked up");
            R d = call("POST", "/api/orders/" + id + "/status", f.riders.get(0).token, Json.map("status", "DELIVERED"));
            check(d.status == 200 && "DELIVERED".equals(d.s("status")) && d.m().get("total") != null, "delivered " + d.json);
            check(((List<?>) d.m().get("status_history")).size() >= 5, "history");
        });
    }

    // ================================================================== M2 idempotency
    static void idempotency() {
        System.out.println("[M2] idempotent order creation");
        Fx fx = fixture(2, 0, 2);
        test("same key + body returns the same order (replay header set)", () -> {
            Map<String, Object> body = Json.map("restaurant_id", fx.rest.id, "items", List.of(Json.map("name", "A", "quantity", 1, "price", 50)));
            R a = call("POST", "/api/orders", fx.cust.token, body, "Idempotency-Key", "same-1");
            R b = call("POST", "/api/orders", fx.cust.token, body, "Idempotency-Key", "same-1");
            check(a.status == 201 && b.status == 201 && a.s("id").equals(b.s("id")), "ids " + a.json + b.json);
            check("true".equals(b.headers.firstValue("Idempotent-Replayed").orElse("")), "replay header");
        });
        test("same key, different body -> 422", () -> {
            call("POST", "/api/orders", fx.cust.token, Json.map("restaurant_id", fx.rest.id, "items", List.of(Json.map("name", "A", "quantity", 1, "price", 50))), "Idempotency-Key", "diff-1");
            R r = call("POST", "/api/orders", fx.cust.token, Json.map("restaurant_id", fx.rest.id, "items", List.of(Json.map("name", "B", "quantity", 9, "price", 50))), "Idempotency-Key", "diff-1");
            check(r.status == 422 && "IDEMPOTENCY_KEY_REUSED".equals(r.err()), r.status + " " + r.json);
        });
        test("50 concurrent requests with one key create exactly ONE order", () -> {
            Map<String, Object> body = Json.map("restaurant_id", fx.rest.id, "items", List.of(Json.map("name", "C", "quantity", 1, "price", 70)));
            int before = ((List<?>) call("GET", "/api/orders?limit=200", fx.cust.token, null).m().get("orders")).size();
            try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<R>> fs = new ArrayList<>();
                for (int i = 0; i < 50; i++) fs.add(ex.submit(() -> call("POST", "/api/orders", fx.cust.token, body, "Idempotency-Key", "race-key")));
                Set<String> ids = new HashSet<>();
                for (Future<R> f : fs) { R r = f.get(); check(r.status == 201, "status " + r.status); ids.add(r.s("id")); }
                check(ids.size() == 1, "distinct ids: " + ids.size());
            }
            int after = ((List<?>) call("GET", "/api/orders?limit=200", fx.cust.token, null).m().get("orders")).size();
            check(after == before + 1, "orders created: " + (after - before));
        });
    }

    // ================================================================== M6
    static void webhooks() {
        System.out.println("[M6] payment webhook");
        Fx fx = fixture(3, 0, 2);
        test("forged, missing, malformed and wrong-secret signatures are rejected (401)", () -> {
            R o = placeOrder(fx);
            long now = System.currentTimeMillis() / 1000;
            check(webhook("e1", o.s("id"), o.m().get("total"), now, "wrong-secret").status == 401, "wrong secret");
            byte[] raw = Json.stringify(Json.map("id", "e2", "type", "payment.succeeded", "data", Json.map("order_id", o.s("id"), "amount", o.m().get("total")))).getBytes(StandardCharsets.UTF_8);
            check(call("POST", "/api/payments/webhook", null, raw).status == 401, "missing header");
            check(call("POST", "/api/payments/webhook", null, raw, "X-Signature", "garbage").status == 401, "garbage header");
            String sig = PaymentService.sign(SECRET, String.valueOf(now), raw);
            byte[] tampered = new String(raw, StandardCharsets.UTF_8).replace("payment.succeeded", "payment.succeedeX").getBytes(StandardCharsets.UTF_8);
            check(call("POST", "/api/payments/webhook", null, tampered, "X-Signature", "t=" + now + ",v1=" + sig).status == 401, "tampered body");
            check("PENDING".equals(call("GET", "/api/orders/" + o.s("id"), fx.cust.token, null).s("payment_status")), "still unpaid");
        });
        test("replay of an old (validly signed) capture is rejected", () -> {
            R o = placeOrder(fx);
            R r = webhook("old-evt", o.s("id"), o.m().get("total"), System.currentTimeMillis() / 1000 - 3600, SECRET);
            check(r.status == 401 && "SIGNATURE_EXPIRED".equals(r.err()), r.status + " " + r.json);
        });
        test("valid event accepts the order; re-delivery is idempotent (applied once)", () -> {
            R o = placeOrder(fx);
            long now = System.currentTimeMillis() / 1000;
            R a = webhook("evt-dup", o.s("id"), o.m().get("total"), now, SECRET);
            check(a.status == 200 && Boolean.FALSE.equals(a.m().get("duplicate")), "first " + a.json);
            R b = webhook("evt-dup", o.s("id"), o.m().get("total"), now, SECRET);
            check(b.status == 200 && Boolean.TRUE.equals(b.m().get("duplicate")), "second " + b.json);
            R c = webhook("evt-other-id", o.s("id"), o.m().get("total"), now, SECRET);
            check(c.status == 200 && Boolean.TRUE.equals(c.m().get("duplicate")), "same order, new event id " + c.json);
            R g = call("GET", "/api/orders/" + o.s("id"), fx.cust.token, null);
            check("ACCEPTED".equals(g.s("status")) && "PAID".equals(g.s("payment_status")), "state " + g.json);
            check(((List<?>) g.m().get("status_history")).size() == 2, "accepted exactly once");
        });
        test("underpayment is rejected (422) and the order stays unpaid", () -> {
            R o = placeOrder(fx);
            R r = webhook("evt-low", o.s("id"), 1, System.currentTimeMillis() / 1000, SECRET);
            check(r.status == 422 && "AMOUNT_MISMATCH".equals(r.err()), r.status + " " + r.json);
            check("PENDING".equals(call("GET", "/api/orders/" + o.s("id"), fx.cust.token, null).s("payment_status")), "unpaid");
        });
        test("mock provider: /pay triggers a signed webhook that accepts the order", () -> {
            R o = placeOrder(fx);
            check(call("POST", "/api/orders/" + o.s("id") + "/pay", fx.cust.token, null).status == 202, "pay 202");
            check(waitFor(() -> "ACCEPTED".equals(call("GET", "/api/orders/" + o.s("id"), fx.cust.token, null).s("status")), 4000), "accepted via mock PSP");
        });
    }

    // ================================================================== M3 + M4 basics
    static void dispatchBasics() {
        System.out.println("[M3/M4] locations and dispatch");
        test("nearest available rider gets the offer first", () -> {
            Fx fx = fixture(4, 3, 2);
            R o = placeOrder(fx);
            double[] pk = pickup(o);
            ping(fx.riders.get(0), pk[0] + dLat(2.5), pk[1]);
            ping(fx.riders.get(1), pk[0] + dLat(0.3), pk[1]);   // nearest
            ping(fx.riders.get(2), pk[0] + dLat(1.2), pk[1]);
            pay(o);
            call("POST", "/api/orders/" + o.s("id") + "/status", fx.rest.token, Json.map("status", "READY"));
            check(waitFor(() -> !offers(fx.riders.get(1)).isEmpty(), 3000), "nearest rider offered");
            check(offers(fx.riders.get(0)).isEmpty() && offers(fx.riders.get(2)).isEmpty(), "others not offered yet");
            check(o.s("id").equals(offers(fx.riders.get(1)).get(0).get("order_id")), "offer references the order");
        });
        test("rider outside the radius is never offered the order", () -> {
            Fx fx = fixture(5, 1, 2);
            R o = placeOrder(fx);
            double[] pk = pickup(o);
            ping(fx.riders.get(0), pk[0] + dLat(40), pk[1]);
            pay(o);
            call("POST", "/api/orders/" + o.s("id") + "/status", fx.rest.token, Json.map("status", "READY"));
            Thread.sleep(1500);
            check(offers(fx.riders.get(0)).isEmpty(), "40km away must not be offered");
        });
        test("unaccepted offer expires after the TTL and moves to the next rider", () -> {
            Fx fx = fixture(6, 2, 2);
            R o = placeOrder(fx);
            double[] pk = pickup(o);
            Actor near = fx.riders.get(0), far = fx.riders.get(1);
            ping(near, pk[0] + dLat(0.2), pk[1]); ping(far, pk[0] + dLat(1.5), pk[1]);
            pay(o);
            call("POST", "/api/orders/" + o.s("id") + "/status", fx.rest.token, Json.map("status", "READY"));
            check(waitFor(() -> !offers(near).isEmpty(), 3000), "near rider offered first");
            String nearOffer = (String) offers(near).get(0).get("offer_id");
            // keep both riders alive while we wait out the 2s test TTL
            check(waitFor(() -> { ping(far, pk[0] + dLat(1.5), pk[1]); ping(near, pk[0] + dLat(0.2), pk[1]); return !offers(far).isEmpty(); }, 6000), "far rider offered after expiry");
            R late = accept(near, nearOffer);
            check(late.status == 409, "late accept must fail: " + late.status + " " + late.json);
            check(accept(far, (String) offers(far).get(0).get("offer_id")).status == 200, "next rider can accept");
            check(far.id.equals(call("GET", "/api/orders/" + o.s("id"), fx.cust.token, null).s("rider_id")), "order belongs to the second rider");
        });
        test("riders silent for 60s (3s in tests) go offline and stop receiving offers; a ping revives them", () -> {
            Fx fx = fixture(7, 1, 2);
            Actor rider = fx.riders.get(0);
            R o = placeOrder(fx);
            double[] pk = pickup(o);
            ping(rider, pk[0] + dLat(0.5), pk[1]);
            check(waitFor(() -> Boolean.FALSE.equals(call("GET", "/api/riders/" + rider.id, rider.token, null).m().get("online")), 8000), "rider marked offline");
            pay(o);
            call("POST", "/api/orders/" + o.s("id") + "/status", fx.rest.token, Json.map("status", "READY"));
            Thread.sleep(1200);
            check(offers(rider).isEmpty(), "offline rider must not be offered");
            ping(rider, pk[0] + dLat(0.5), pk[1]);
            check(waitFor(() -> !offers(rider).isEmpty(), 4000), "revived rider receives the waiting order");
        });
        test("decline moves the order on immediately", () -> {
            Fx fx = fixture(8, 2, 2);
            R o = placeOrder(fx);
            double[] pk = pickup(o);
            ping(fx.riders.get(0), pk[0] + dLat(0.2), pk[1]); ping(fx.riders.get(1), pk[0] + dLat(1.0), pk[1]);
            pay(o);
            call("POST", "/api/orders/" + o.s("id") + "/status", fx.rest.token, Json.map("status", "READY"));
            check(waitFor(() -> !offers(fx.riders.get(0)).isEmpty(), 3000), "first offered");
            String off = (String) offers(fx.riders.get(0)).get(0).get("offer_id");
            check(call("POST", "/api/riders/" + fx.riders.get(0).id + "/offers/" + off + "/decline", fx.riders.get(0).token, null).status == 200, "decline");
            check(waitFor(() -> !offers(fx.riders.get(1)).isEmpty(), 3000), "second offered right away");
        });
    }

    // ================================================================== G1 races
    static void dispatchRaces() {
        System.out.println("[M4/G1] dispatch races");
        test("30 riders race for ONE order: exactly one winner, everyone else rejected", () -> {
            Fx fx = fixture(9, 30, 2);
            String orderId = readyOrder(fx);
            check(waitFor(() -> fx.riders.stream().anyMatch(r -> !offers(r).isEmpty()), 4000), "someone offered");
            Actor offered = fx.riders.stream().filter(r -> !offers(r).isEmpty()).findFirst().get();
            String offerId = (String) offers(offered).get(0).get("offer_id");
            check(fx.riders.stream().filter(r -> !offers(r).isEmpty()).count() == 1, "only ONE rider holds an offer for the order");
            Map<String, Integer> codes = new ConcurrentHashMap<>();
            try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> fs = new ArrayList<>();
                for (Actor r : fx.riders) for (int k = 0; k < 3; k++) fs.add(ex.submit(() -> {
                    R res = accept(r, offerId);                       // everyone tries the same offer id; only the owner may succeed
                    codes.merge(r.id.equals(offered.id) ? "owner:" + res.status : "other:" + res.status, 1, Integer::sum);
                }));
                for (Future<?> f : fs) f.get();
            }
            check(codes.keySet().stream().filter(k -> k.startsWith("other")).allMatch(k -> k.equals("other:404")), "others rejected " + codes);
            check(codes.keySet().stream().filter(k -> k.startsWith("owner")).allMatch(k -> k.equals("owner:200")), "owner idempotent " + codes);
            check(offered.id.equals(call("GET", "/api/orders/" + orderId, fx.cust.token, null).s("rider_id")), "single assignee");
        });
        test("rider capacity 2 with 8 READY orders: never more than 2 assigned, even when accepting in parallel", () -> {
            Fx fx = fixture(10, 1, 2);
            Actor rider = fx.riders.get(0);
            List<String> ids = new ArrayList<>();
            try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<String>> fs = new ArrayList<>();
                for (int i = 0; i < 8; i++) fs.add(ex.submit(() -> readyOrder(fx)));
                for (Future<String> f : fs) ids.add(f.get());
            }
            Thread.sleep(1500);
            List<Map<String, Object>> offs = offers(rider);
            check(offs.size() <= 2, "offers reserve capacity: got " + offs.size());
            AtomicInteger ok = new AtomicInteger();
            try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> fs = new ArrayList<>();
                for (Map<String, Object> o : offs) for (int k = 0; k < 5; k++) fs.add(ex.submit(() -> { if (accept(rider, (String) o.get("offer_id")).status == 200) ok.incrementAndGet(); }));
                for (Future<?> f : fs) f.get();
            }
            long assigned = ids.stream().filter(id -> rider.id.equals(call("GET", "/api/orders/" + id, fx.cust.token, null).m().get("rider_id"))).count();
            check(assigned <= 2, "assigned to rider: " + assigned);
            Map<String, Object> view = call("GET", "/api/riders/" + rider.id, rider.token, null).m();
            check(((Number) view.get("load")).intValue() <= 2, "load " + view.get("load"));
            // finishing an order frees capacity, and the waiting orders flow to the rider
            String first = ids.stream().filter(id -> rider.id.equals(call("GET", "/api/orders/" + id, fx.cust.token, null).m().get("rider_id"))).findFirst().get();
            call("POST", "/api/orders/" + first + "/status", rider.token, Json.map("status", "PICKED_UP"));
            call("POST", "/api/orders/" + first + "/status", rider.token, Json.map("status", "DELIVERED"));
            check(waitFor(() -> { ping(rider, 10 + 2.5 * 10, 80); return !offers(rider).isEmpty(); }, 6000), "freed slot is re-offered");
        });
        test("cancelling an order with a live offer releases the rider's reserved slot", () -> {
            Fx fx = fixture(11, 1, 1);
            Actor rider = fx.riders.get(0);
            String a = readyOrder(fx);
            check(waitFor(() -> !offers(rider).isEmpty(), 3000), "offered");
            check(call("POST", "/api/orders/" + a + "/status", fx.rest.token, Json.map("status", "CANCELLED")).status == 200, "restaurant cancels");
            String b = readyOrder(fx);
            check(waitFor(() -> offers(rider).stream().anyMatch(o -> b.equals(o.get("order_id"))), 6000), "slot freed for the next order");
        });
        test("MASS: 40 riders (cap 2) x 120 orders, parallel accept+deliver: zero double assignment, capacity never exceeded", () -> {
            Fx fx = fixture(12, 40, 2);
            ConcurrentHashMap<String, Set<String>> winners = new ConcurrentHashMap<>();
            ConcurrentHashMap<String, AtomicInteger> load = new ConcurrentHashMap<>();
            AtomicInteger maxLoad = new AtomicInteger(), delivered = new AtomicInteger();
            Flag stop = new Flag();
            double lat = 10 + 2.5 * 12, lng = 70 + 12;
            List<Thread> threads = new ArrayList<>();
            for (Actor r : fx.riders) {
                Thread t = Thread.ofVirtual().start(() -> {
                    long lastPing = 0;
                    while (!stop.v) {
                        try {
                            if (System.currentTimeMillis() - lastPing > 1000) { ping(r, lat, lng); lastPing = System.currentTimeMillis(); }
                            List<String> held = new ArrayList<>();
                            for (Map<String, Object> o : offers(r)) {          // accept EVERYTHING offered first (forces load up to capacity)...
                                R a = accept(r, (String) o.get("offer_id"));
                                if (a.status == 200 && Boolean.TRUE.equals(a.m().get("newly_assigned"))) {
                                    String oid = (String) o.get("order_id");
                                    winners.computeIfAbsent(oid, k -> ConcurrentHashMap.newKeySet()).add(r.id);
                                    int now = load.computeIfAbsent(r.id, k -> new AtomicInteger()).incrementAndGet();
                                    maxLoad.accumulateAndGet(now, Math::max);
                                    held.add(oid);
                                }
                            }
                            if (!held.isEmpty()) Thread.sleep(150);            // ...carry them for a moment...
                            for (String oid : held) {                           // ...then deliver
                                check(call("POST", "/api/orders/" + oid + "/status", r.token, Json.map("status", "PICKED_UP")).status == 200, "pickup");
                                check(call("POST", "/api/orders/" + oid + "/status", r.token, Json.map("status", "DELIVERED")).status == 200, "deliver");
                                load.get(r.id).decrementAndGet();
                                delivered.incrementAndGet();
                            }
                            Thread.sleep(40);
                        } catch (InterruptedException e) { return; } catch (Throwable e) { System.out.println("    rider thread: " + e); }
                    }
                });
                threads.add(t);
            }
            List<String> ids = new ArrayList<>();
            try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<String>> fs = new ArrayList<>();
                for (int i = 0; i < 120; i++) fs.add(ex.submit(() -> readyOrder(fx)));
                for (Future<String> f : fs) ids.add(f.get());
            }
            boolean all = waitFor(() -> delivered.get() >= 120, 90_000);
            stop.v = true;
            for (Thread t : threads) t.join(3000);
            check(all, "delivered " + delivered.get() + "/120");
            check(winners.size() == 120, "orders with a winner: " + winners.size());
            check(winners.values().stream().allMatch(s -> s.size() == 1), "an order was won by more than one rider!");
            check(maxLoad.get() <= 2 && maxLoad.get() >= 2, "max simultaneous load per rider (must reach, never exceed, 2): " + maxLoad.get());
            System.out.println("      (max simultaneous load observed: " + maxLoad.get() + ", delivered " + delivered.get() + ")");
        });
    }
    static final class Flag { volatile boolean v; }

    // ================================================================== M5
    @SuppressWarnings("unchecked")
    static void tracking() {
        System.out.println("[M5] live tracking (SSE)");
        test("SSE streams snapshot, rider location + updating ETA, and status changes; auth enforced", () -> {
            Fx fx = fixture(13, 1, 2);
            Actor rider = fx.riders.get(0);
            R o = placeOrder(fx);
            String id = o.s("id");
            double[] pk = pickup(o);
            double pLat = pk[0], pLng = pk[1];
            check(httpStatus(base + "/api/orders/" + id + "/track", null) == 401, "track needs auth");
            Fx other = fixture(13, 0, 2);
            check(httpStatus(base + "/api/orders/" + id + "/track", other.cust.token) == 403, "other customer blocked");

            List<Map<String, Object>> events = new CopyOnWriteArrayList<>();
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/api/orders/" + id + "/track")).header("Authorization", "Bearer " + fx.cust.token).build();
            CompletableFuture<?> sse = http.sendAsync(req, HttpResponse.BodyHandlers.ofLines()).thenAccept(resp -> {
                check(resp.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"), "content type");
                resp.body().forEach(line -> { if (line.startsWith("data:")) events.add((Map<String, Object>) Json.parse(line.substring(5).trim())); });
            });
            check(waitFor(() -> !events.isEmpty(), 3000), "snapshot frame");
            check("snapshot".equals(events.get(0).get("type")) && "PLACED".equals(events.get(0).get("status")), "snapshot content " + events.get(0));
            check(events.get(0).get("eta_seconds") instanceof Number, "snapshot has ETA");

            ping(rider, pLat + dLat(3), pLng);
            pay(o);
            call("POST", "/api/orders/" + id + "/status", fx.rest.token, Json.map("status", "READY"));
            check(waitFor(() -> !offers(rider).isEmpty(), 3000), "offer");
            accept(rider, (String) offers(rider).get(0).get("offer_id"));
            check(waitFor(() -> events.stream().anyMatch(e -> "rider_assigned".equals(e.get("type"))), 3000), "rider_assigned event");

            // rider rides toward the restaurant: ETA must shrink as distance shrinks
            double[] etas = new double[3]; int n = 0;
            for (double km : new double[]{3, 1.5, 0.3}) {
                final int before = events.size();
                ping(rider, pLat + dLat(km), pLng);
                check(waitFor(() -> events.size() > before, 3000), "location event at " + km + "km");
                Map<String, Object> e = events.get(events.size() - 1);
                check("location".equals(e.get("type")) && e.get("location") != null, "location payload " + e);
                etas[n++] = ((Number) e.get("eta_seconds")).doubleValue();
                Thread.sleep(1100);
            }
            check(etas[0] > etas[1] && etas[1] > etas[2], "ETA must decrease as rider approaches: " + Arrays.toString(etas));
            check(etas[0] > 0 && etas[0] < 3 * 3600, "ETA sensible: " + etas[0]);

            call("POST", "/api/orders/" + id + "/status", rider.token, Json.map("status", "PICKED_UP"));
            check(waitFor(() -> events.stream().anyMatch(e -> "PICKED_UP".equals(e.get("status")) && "status".equals(e.get("type"))), 3000), "status event PICKED_UP");
            call("POST", "/api/orders/" + id + "/status", rider.token, Json.map("status", "DELIVERED"));
            check(waitFor(() -> events.stream().anyMatch(e -> "DELIVERED".equals(e.get("status"))), 3000), "status event DELIVERED");
            check(waitFor(sse::isDone, 3000), "stream closes after a terminal state");
        });
    }

    static int httpStatus(String url, String token) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url));
            if (token != null) b.header("Authorization", "Bearer " + token);
            return http.send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    // ================================================================== M7
    @SuppressWarnings("unchecked")
    static void support() {
        System.out.println("[M7] AI support");
        Fx fx = fixture(14, 1, 2);
        test("'where is my order?' is grounded in the real status and shows its tool calls", () -> {
            R o = placeOrder(fx);
            R a = call("POST", "/api/support/ask", fx.cust.token, Json.map("question", "Where is my order?", "order_id", o.s("id")));
            check(a.status == 200, "ask " + a.status);
            String ans = a.s("answer");
            check(ans.contains("PLACED") && ans.toLowerCase().contains("payment"), "answer must reflect PLACED/unpaid: " + ans);
            check(!ans.contains("DELIVERED") && !ans.contains("PICKED_UP"), "must not invent progress: " + ans);
            check(((List<?>) a.m().get("tool_calls")).size() >= 1, "tool calls present");
            pay(o);
            String ans2 = call("POST", "/api/support/ask", fx.cust.token, Json.map("question", "where is my order")).s("answer");
            check(ans2.contains("ACCEPTED"), "defaults to the latest order and sees ACCEPTED: " + ans2);
        });
        test("unknown or someone else's order id: says it cannot find it, invents nothing", () -> {
            String ans = call("POST", "/api/support/ask", fx.cust.token, Json.map("question", "Where is my order?", "order_id", "ord_00000000000000000000")).s("answer");
            check(ans.toLowerCase().contains("couldn't find") && !ans.matches("(?s).*(PLACED|ACCEPTED|READY|PICKED_UP|DELIVERED).*"), ans);
            Fx other = fixture(14, 0, 2);
            R mine = placeOrder(fx);
            String ans2 = call("POST", "/api/support/ask", other.cust.token, Json.map("question", "where is it", "order_id", mine.s("id"))).s("answer");
            check(ans2.toLowerCase().contains("couldn't find"), "cross-customer: " + ans2);
        });
        test("'why is it late?' explains a real blocker (no rider available) and ops can classify it", () -> {
            Fx f2 = fixture(15, 0, 2);          // no riders at all in this region
            String id = readyOrder(f2);
            // backdate the READY timestamp so the stage SLA is exceeded (white-box: avoids a real 60s wait)
            var o = app.store.orders.get(id);
            o.readyAt = System.currentTimeMillis() - 120_000;
            R a = call("POST", "/api/support/ask", f2.cust.token, Json.map("question", "Why is my order late?", "order_id", id));
            String ans = a.s("answer");
            check(ans.contains("READY") && ans.toLowerCase().contains("no rider is available"), ans);
            check("NO_RIDER_AVAILABLE".equals(((Map<?, ?>) a.m().get("delay_analysis")).get("primary_reason")), "classification " + a.m().get("delay_analysis"));
            R adm = call("POST", "/api/auth/login", null, Json.map("email", "admin@tomato.local", "password", "admin-pass-123"));
            check(adm.status == 200, "admin login " + adm.status);
            String at = adm.s("token");
            R noAdmin = call("POST", "/api/eval/actors", null, Json.map("customers", 1, "admins", 1));
            check(noAdmin.status == 200 && !noAdmin.m().containsKey("admins"), "eval hook must not mint admin tokens: " + noAdmin.json);
            R rep = call("GET", "/api/admin/delay-reasons", at, null);
            check(rep.status == 200 && ((Map<?, ?>) rep.m().get("reason_counts")).containsKey("NO_RIDER_AVAILABLE"), "ops report " + rep.json);
            check(call("GET", "/api/admin/metrics", at, null).status == 200, "admin metrics");
        });
    }


    // ================================================================== M7 (LLM mode, against a local stub that speaks Gemini's wire format)
    @SuppressWarnings("unchecked")
    static void geminiMode() {
        System.out.println("[M7] Gemini mode (stubbed Google endpoint)");
        test("Gemini function-calling loop: model calls tools, answer is used; ungrounded text is rejected", () -> {
            java.util.concurrent.atomic.AtomicReference<String> fakeAnswer = new java.util.concurrent.atomic.AtomicReference<>();
            List<String> seenPaths = new CopyOnWriteArrayList<>(), seenKeys = new CopyOnWriteArrayList<>();
            com.sun.net.httpserver.HttpServer stub = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(0), 0);
            stub.createContext("/", ex -> {
                Map<String, Object> req = (Map<String, Object>) Json.parse(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                seenPaths.add(ex.getRequestURI().getPath());
                seenKeys.add(String.valueOf(ex.getRequestHeaders().getFirst("x-goog-api-key")));
                List<Object> contents = (List<Object>) req.get("contents");
                Map<String, Object> last = (Map<String, Object>) contents.get(contents.size() - 1);
                boolean hasToolResult = ((List<Object>) last.get("parts")).stream().anyMatch(p -> ((Map<String, Object>) p).containsKey("functionResponse"));
                Object body;
                if (!hasToolResult) {
                    String userText = String.valueOf(((Map<String, Object>) ((List<Object>) last.get("parts")).get(0)).get("text"));
                    String id = userText.replaceAll("(?s).*order_id: (\\S+)\\).*", "$1");
                    body = Json.map("candidates", List.of(Json.map("content", Json.map("role", "model", "parts",
                            List.of(Json.map("functionCall", Json.map("name", "get_order_status", "args", Json.map("order_id", id))))))));
                } else {
                    body = Json.map("candidates", List.of(Json.map("content", Json.map("role", "model", "parts", List.of(Json.map("text", fakeAnswer.get()))))));
                }
                byte[] out = Json.stringify(body).getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out); ex.close();
            });
            stub.start();
            Config c = Config.fromEnv();
            c.port = 0; c.evalHooks = true; c.rateLimitEnabled = false;
            c.llmProvider = "gemini"; c.llmApiKey = "test-key"; c.llmModel = "gemini-3.6-flash"; c.llmBaseUrl = "http://localhost:" + stub.getAddress().getPort();
            App llmApp = new App(c);
            int port = llmApp.start();
            String saved = base;
            try {
                base = "http://localhost:" + port;
                Fx fx = fixture(20, 0, 2);
                R o = placeOrder(fx);
                fakeAnswer.set("Your order is PLACED and waiting for payment.");
                R good = call("POST", "/api/support/ask", fx.cust.token, Json.map("question", "Where is my order?", "order_id", o.s("id")));
                check("llm".equals(good.s("mode")) && good.s("answer").contains("waiting for payment"), "llm answer used: " + good.json);
                check(((List<?>) good.m().get("tool_calls")).size() >= 1, "tool call executed on behalf of the model");
                check(seenPaths.get(0).equals("/v1beta/models/gemini-3.6-flash:generateContent"), "path " + seenPaths);
                check(seenKeys.get(0).equals("test-key"), "api key sent in x-goog-api-key header");
                fakeAnswer.set("Great news, your order was DELIVERED an hour ago!");   // hallucinated status
                R bad = call("POST", "/api/support/ask", fx.cust.token, Json.map("question", "Where is my order?", "order_id", o.s("id")));
                check("rules".equals(bad.s("mode")) && !bad.s("answer").contains("DELIVERED") && bad.s("answer").contains("PLACED"), "hallucination rejected, fell back: " + bad.json);
            } finally { base = saved; llmApp.stop(); stub.stop(0); }
        });
    }

    // ================================================================== bonus: surge + batching
    @SuppressWarnings("unchecked")
    static Map<String, Object> dispatchMetrics(String admin) {
        return (Map<String, Object>) call("GET", "/api/admin/metrics", admin, null).m().get("dispatch");
    }

    /** Cancel every READY order that has no rider so earlier tests cannot influence the global surge ratio. */
    @SuppressWarnings("unchecked")
    static void drainWaiting(String admin) {
        R r = call("GET", "/api/orders?status=READY&limit=200", admin, null);
        for (Object o : (List<Object>) r.m().get("orders")) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (m.get("rider_id") == null) call("POST", "/api/orders/" + m.get("id") + "/status", admin, Json.map("status", "CANCELLED"));
        }
        check(waitFor(() -> ((Number) dispatchMetrics(admin).get("orders_waiting_for_rider")).intValue() == 0, 4000), "waiting queue drained");
        // the surge ratio is recomputed on the dispatch tick, so wait until it has seen the empty queue
        check(waitFor(() -> Boolean.FALSE.equals(dispatchMetrics(admin).get("surge_active")), 4000), "surge flag cleared");
    }

    @SuppressWarnings("unchecked")
    static void surgeAndBatching() {
        System.out.println("[bonus] surge-aware assignment and batching");
        R login = call("POST", "/api/auth/login", null, Json.map("email", "admin@tomato.local", "password", "admin-pass-123"));
        String admin = login.s("token");
        drainWaiting(admin);
        test("no surge: a rider 5.8 km away (base radius 5 km) is NOT offered", () -> {
            Fx fx = fixture(20, 1, 2);
            Actor rider = fx.riders.get(0);
            R o = placeOrder(fx);
            double[] pk = pickup(o);
            ping(rider, pk[0] + dLat(5.8), pk[1]);
            pay(o);
            call("POST", "/api/orders/" + o.s("id") + "/status", fx.rest.token, Json.map("status", "READY"));
            Thread.sleep(1800);
            ping(rider, pk[0] + dLat(5.8), pk[1]);
            check(Boolean.FALSE.equals(dispatchMetrics(admin).get("surge_active")), "surge must be off: " + dispatchMetrics(admin));
            check(offers(rider).isEmpty(), "outside radius, no surge -> no offer");
            call("POST", "/api/orders/" + o.s("id") + "/status", admin, Json.map("status", "CANCELLED"));
        });
        test("surge: waiting orders > free rider slots -> surge_active, radius widens, the 5.8 km rider IS offered", () -> {
            Fx empty = fixture(21, 0, 2);               // 60 orders in a region with no riders at all
            try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<String>> fs = new ArrayList<>();
                for (int i = 0; i < 60; i++) fs.add(ex.submit(() -> readyOrder(empty)));
                for (Future<String> f : fs) f.get();
            }
            check(waitFor(() -> Boolean.TRUE.equals(dispatchMetrics(admin).get("surge_active")), 4000), "surge_active: " + dispatchMetrics(admin));
            Fx fx = fixture(22, 1, 2);
            Actor rider = fx.riders.get(0);
            R o = placeOrder(fx);
            double[] pk = pickup(o);
            pay(o);
            call("POST", "/api/orders/" + o.s("id") + "/status", fx.rest.token, Json.map("status", "READY"));
            check(waitFor(() -> { ping(rider, pk[0] + dLat(5.8), pk[1]); return !offers(rider).isEmpty(); }, 5000), "widened radius reaches the 5.8 km rider");
        });
        test("batching: under surge a second order goes to the rider already collecting a nearby one (even though another rider is nearer)", () -> {
            check(Boolean.TRUE.equals(dispatchMetrics(admin).get("surge_active")), "precondition: surge active");
            Fx fx = fixture(23, 2, 2);
            Actor a = fx.riders.get(0), b = fx.riders.get(1);
            R o1 = placeOrder(fx);
            double[] pk = pickup(o1);
            ping(a, pk[0] + dLat(0.2), pk[1]); ping(b, pk[0] + dLat(0.4), pk[1]);
            pay(o1);
            call("POST", "/api/orders/" + o1.s("id") + "/status", fx.rest.token, Json.map("status", "READY"));
            check(waitFor(() -> !offers(a).isEmpty(), 4000), "order 1 offered to the nearest rider A");
            check(accept(a, (String) offers(a).get(0).get("offer_id")).status == 200, "A accepts order 1");

            // now B is NEARER than A, but A is already collecting an order from the same restaurant for the same area
            R o2 = placeOrder(fx);
            pay(o2);
            ping(a, pk[0] + dLat(0.5), pk[1]); ping(b, pk[0] + dLat(0.3), pk[1]);
            call("POST", "/api/orders/" + o2.s("id") + "/status", fx.rest.token, Json.map("status", "READY"));
            check(waitFor(() -> { ping(a, pk[0] + dLat(0.5), pk[1]); ping(b, pk[0] + dLat(0.3), pk[1]); return !offers(a).isEmpty() || !offers(b).isEmpty(); }, 5000), "order 2 offered to someone");
            check(offers(b).isEmpty(), "nearer rider B must NOT get it under surge+batching");
            Map<String, Object> offer = offers(a).get(0);
            check(o2.s("id").equals(offer.get("order_id")) && o1.s("id").equals(offer.get("batched_with")), "offer is flagged as batched with order 1: " + offer);
            check(accept(a, (String) offer.get("offer_id")).status == 200, "A accepts order 2");
            check(o1.s("id").equals(call("GET", "/api/orders/" + o2.s("id"), fx.cust.token, null).s("batched_with")), "order 2 reports batched_with");

            R route = call("GET", "/api/riders/" + a.id + "/route", a.token, null);
            List<Map<String, Object>> stops = (List<Map<String, Object>>) route.m().get("stops");
            check(stops.size() == 4, "one route, 2 pickups + 2 drop-offs: " + stops);
            for (String oid : new String[]{o1.s("id"), o2.s("id")}) {
                int pi = -1, di = -1;
                for (int i = 0; i < stops.size(); i++) if (oid.equals(stops.get(i).get("order_id"))) { if ("pickup".equals(stops.get(i).get("type"))) pi = i; else di = i; }
                check(pi >= 0 && di > pi, "pickup precedes drop-off for " + oid);
            }
            drainWaiting(admin);
        });
    }

    // ================================================================== real production timings
    static void realTimings() {
        System.out.println("[M3/M4] production timings (30 s offer TTL, 60 s offline); this one takes ~70 s");
        test("REAL TIMINGS: offer moves on at 30 s, a silent rider goes offline at 60 s", () -> {
            Config c = Config.fromEnv();
            c.port = 0; c.evalHooks = true; c.rateLimitEnabled = false; c.webhookSecret = SECRET;
            check(c.offerTtlSec == 30 && c.riderOfflineAfterSec == 60, "defaults must be 30/60 (unset OFFER_TTL_SECONDS/RIDER_OFFLINE_AFTER_SECONDS)");
            App real = new App(c);
            String saved = base;
            base = "http://localhost:" + real.start();
            try {
                Fx fx = fixture(30, 2, 2);
                Actor near = fx.riders.get(0), far = fx.riders.get(1);
                R o = placeOrder(fx);
                double[] pk = pickup(o);
                ping(near, pk[0] + dLat(0.2), pk[1]);
                ping(far, pk[0] + dLat(1.5), pk[1]);
                pay(o);
                long t0 = System.currentTimeMillis();
                call("POST", "/api/orders/" + o.s("id") + "/status", fx.rest.token, Json.map("status", "READY"));
                check(waitFor(() -> !offers(near).isEmpty(), 3000), "nearest rider offered immediately");
                String nearOffer = (String) offers(near).get(0).get("offer_id");
                boolean farOfferedEarly = false, farOffered = false;
                long tFar = -1;
                // `near` stays silent from here on; `far` keeps pinging like a live rider (every 5 s)
                while (System.currentTimeMillis() - t0 < 36_000 && !farOffered) {
                    ping(far, pk[0] + dLat(1.5), pk[1]);
                    long el = System.currentTimeMillis() - t0;
                    if (!offers(far).isEmpty()) { farOffered = true; tFar = el; if (el < 28_000) farOfferedEarly = true; }
                    else Thread.sleep(1000);
                }
                check(farOffered, "second rider never got the offer");
                check(!farOfferedEarly, "second rider was offered too early (" + tFar + " ms) - TTL must be 30 s");
                check(tFar <= 33_000, "second rider offered late: " + tFar + " ms");
                System.out.println("      (offer moved to the next rider after " + tFar + " ms)");
                check(accept(near, nearOffer).status == 409, "first rider's late accept is rejected");
                check(accept(far, (String) offers(far).get(0).get("offer_id")).status == 200, "second rider accepts");
                // silence from `near` since its seeding: must be offline by ~60 s
                while (System.currentTimeMillis() - t0 < 58_000) { ping(far, pk[0] + dLat(1.5), pk[1]); Thread.sleep(2000); }
                check(Boolean.TRUE.equals(call("GET", "/api/riders/" + near.id, near.token, null).m().get("online")), "still online before 60 s of silence");
                while (System.currentTimeMillis() - t0 < 68_000) { ping(far, pk[0] + dLat(1.5), pk[1]); Thread.sleep(2000); }
                check(Boolean.FALSE.equals(call("GET", "/api/riders/" + near.id, near.token, null).m().get("online")), "offline after ~60 s of silence");
                check(Boolean.TRUE.equals(call("GET", "/api/riders/" + far.id, far.token, null).m().get("online")), "the pinging rider stays online");
            } finally {
                base = saved;
                real.stop();
            }
        });
    }

    // ================================================================== bonus: rate limiting
    static void rateLimiting() {
        System.out.println("[bonus] rate limiting");
        test("burst beyond the bucket returns 429 + Retry-After", () -> {
            Config c = Config.fromEnv();
            c.port = 0; c.evalHooks = true; c.rlDefaultBurst = 5; c.rlDefaultRps = 0.1; c.rateLimitEnabled = true;
            App rl = new App(c);
            int port = rl.start();
            try {
                HttpClient h = HttpClient.newHttpClient();
                int limited = 0; String retry = null;
                HttpResponse<String> r0 = h.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/eval/actors"))
                        .POST(HttpRequest.BodyPublishers.ofString("{\"customers\":1}")).build(), HttpResponse.BodyHandlers.ofString());
                String tok = (String) ((Map<?, ?>) ((List<?>) ((Map<?, ?>) Json.parse(r0.body())).get("customers")).get(0)).get("token");
                for (int i = 0; i < 20; i++) {
                    HttpResponse<String> r = h.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/orders")).header("Authorization", "Bearer " + tok).build(), HttpResponse.BodyHandlers.ofString());
                    if (r.statusCode() == 429) { limited++; retry = r.headers().firstValue("Retry-After").orElse(null); }
                }
                check(limited >= 10 && retry != null, "limited=" + limited + " retry=" + retry);
            } finally { rl.stop(); }
        });
    }
}
