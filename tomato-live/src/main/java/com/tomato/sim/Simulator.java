package com.tomato.sim;

import com.tomato.geo.Geo;
import com.tomato.payment.PaymentService;
import com.tomato.util.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Load/behaviour simulator: N orders arrive over a window while M riders move around, ping, accept offers, pick up and
 * deliver. Verifies the invariants from the client side (no order won by two riders, no rider above capacity) and
 * reports dispatch latency. Needs the target to run with EVAL_HOOKS_ENABLED=true.
 *
 *   java -cp out com.tomato.sim.Simulator --base http://localhost:8080 --orders 200 --riders 100 --duration 60
 */
public final class Simulator {
    record Actor(String id, String token) {}

    static String base = "http://localhost:8080", secret = "whsec_aiopen_r2_test";
    static int nOrders = 200, nRiders = 100, nRest = 10, nCust = 50, capacity = 2;
    static long durationS = 60, pingMs = 1000;
    static double speedKmh = 300; // accelerated so a demo finishes quickly
    static double lat0 = 12.9716, lng0 = 77.5946;
    static final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).executor(Executors.newVirtualThreadPerTaskExecutor()).build();

    static final ConcurrentHashMap<String, Set<String>> winners = new ConcurrentHashMap<>();
    static final ConcurrentHashMap<String, Long> readyAt = new ConcurrentHashMap<>();
    static final List<Long> assignLatencyMs = Collections.synchronizedList(new ArrayList<>());
    static final AtomicInteger delivered = new AtomicInteger(), conflicts = new AtomicInteger(), created = new AtomicInteger(), maxLoad = new AtomicInteger();
    static final AtomicLong sseEvents = new AtomicLong();
    static volatile boolean stop;

    public static void main(String[] a) throws Exception {
        for (int i = 0; i + 1 < a.length; i += 2) {
            String v = a[i + 1];
            switch (a[i]) {
                case "--base" -> base = v;
                case "--orders" -> nOrders = Integer.parseInt(v);
                case "--riders" -> nRiders = Integer.parseInt(v);
                case "--restaurants" -> nRest = Integer.parseInt(v);
                case "--customers" -> nCust = Integer.parseInt(v);
                case "--capacity" -> capacity = Integer.parseInt(v);
                case "--duration" -> durationS = Long.parseLong(v);
                case "--ping-ms" -> pingMs = Long.parseLong(v);
                case "--speed-kmh" -> speedKmh = Double.parseDouble(v);
                case "--secret" -> secret = v;
                default -> throw new IllegalArgumentException("unknown option " + a[i]);
            }
        }
        System.out.printf("Simulating %d orders / %d riders (cap %d) over %ds against %s%n", nOrders, nRiders, capacity, durationS, base);
        Map<String, Object> actors = (Map<String, Object>) call("POST", "/api/eval/actors", null,
                Json.map("riders", nRiders, "restaurants", nRest, "customers", nCust, "near", Json.map("lat", lat0, "lng", lng0), "rider_capacity", capacity)).json();
        List<Actor> riders = actors("riders", actors), rests = actors("restaurants", actors), custs = actors("customers", actors);

        long t0 = System.currentTimeMillis();
        List<Thread> riderThreads = new ArrayList<>();
        for (Actor r : riders) riderThreads.add(Thread.ofVirtual().start(() -> rider(r)));

        ScheduledExecutorService sched = Executors.newScheduledThreadPool(8);
        ExecutorService work = Executors.newVirtualThreadPerTaskExecutor();
        Random rnd = new Random(42);
        for (int i = 0; i < nOrders; i++) {
            long at = (long) (i * (durationS * 1000.0 / nOrders));
            Actor cust = custs.get(rnd.nextInt(custs.size())), rest = rests.get(rnd.nextInt(rests.size()));
            int idx = i;
            sched.schedule(() -> work.submit(() -> order(idx, cust, rest, idx < 5)), at, TimeUnit.MILLISECONDS);
        }

        long deadline = t0 + (durationS + 180) * 1000;
        while (delivered.get() < nOrders && System.currentTimeMillis() < deadline) {
            Thread.sleep(2000);
            System.out.printf("  t=%3ds created=%d delivered=%d conflicts(409)=%d%n", (System.currentTimeMillis() - t0) / 1000, created.get(), delivered.get(), conflicts.get());
        }
        stop = true;
        for (Thread t : riderThreads) t.join(3000);
        sched.shutdownNow();

        long doubles = winners.values().stream().filter(s -> s.size() > 1).count();
        List<Long> lat = new ArrayList<>(assignLatencyMs);
        Collections.sort(lat);
        Map<String, Object> metrics = null;
        System.out.println("\n================ RESULT ================");
        System.out.printf("orders created        : %d / %d%n", created.get(), nOrders);
        System.out.printf("orders delivered      : %d%n", delivered.get());
        System.out.printf("DOUBLE ASSIGNMENTS    : %d  (must be 0)%n", doubles);
        System.out.printf("max rider load seen   : %d  (capacity %d)%n", maxLoad.get(), capacity);
        System.out.printf("rejected accepts (409): %d  (expired / lost races, expected under contention)%n", conflicts.get());
        if (!lat.isEmpty())
            System.out.printf("READY -> assigned     : p50=%dms p95=%dms max=%dms (includes rider poll interval)%n", lat.get(lat.size() / 2), lat.get((int) (lat.size() * 0.95)), lat.get(lat.size() - 1));
        System.out.printf("SSE events (5 tracked): %d%n", sseEvents.get());
        boolean ok = doubles == 0 && maxLoad.get() <= capacity && delivered.get() == nOrders;
        System.out.println(ok ? "PASS" : "FAIL");
        System.exit(ok ? 0 : 1);
    }

    // ---------------------------------------------------------------- order lifecycle (customer + restaurant)
    static void order(int idx, Actor cust, Actor rest, boolean trackLive) {
        try {
            Random rnd = ThreadLocalRandom.current();
            Resp r = call("POST", "/api/orders", cust.token, Json.map("restaurant_id", rest.id,
                    "items", List.of(Json.map("name", "Meal " + idx, "quantity", 1 + rnd.nextInt(3), "price", 80 + rnd.nextInt(200)))), "Idempotency-Key", "sim-" + idx + "-" + System.nanoTime());
            if (r.status != 201) { System.out.println("create failed " + r.status + " " + r.body); return; }
            created.incrementAndGet();
            @SuppressWarnings("unchecked") Map<String, Object> o = (Map<String, Object>) r.json();
            String id = (String) o.get("id");
            if (trackLive) Thread.ofVirtual().start(() -> track(id, cust.token));
            byte[] raw = Json.stringify(Json.map("id", "sim-evt-" + id, "type", "payment.succeeded", "data", Json.map("order_id", id, "amount", o.get("total")))).getBytes(StandardCharsets.UTF_8);
            long t = System.currentTimeMillis() / 1000;
            call("POST", "/api/payments/webhook", null, raw, "X-Signature", "t=" + t + ",v1=" + PaymentService.sign(secret, String.valueOf(t), raw));
            Thread.sleep(1000 + rnd.nextInt(2500)); // kitchen prep
            readyAt.put(id, System.currentTimeMillis());
            call("POST", "/api/orders/" + id + "/status", rest.token, Json.map("status", "READY"));
        } catch (Exception e) { System.out.println("order error " + e); }
    }

    static void track(String id, String token) {
        try {
            HttpResponse<java.util.stream.Stream<String>> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/orders/" + id + "/track"))
                    .header("Authorization", "Bearer " + token).build(), HttpResponse.BodyHandlers.ofLines());
            r.body().forEach(l -> { if (l.startsWith("data:")) sseEvents.incrementAndGet(); });
        } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- rider agent
    static final class Task { String orderId; double pLat, pLng, dLat, dLng; boolean pickedUp; }

    @SuppressWarnings("unchecked")
    static void rider(Actor r) {
        Random rnd = ThreadLocalRandom.current();
        double lat = lat0 + (rnd.nextDouble() - 0.5) * 0.04, lng = lng0 + (rnd.nextDouble() - 0.5) * 0.04;
        List<Task> tasks = new ArrayList<>();
        long last = System.currentTimeMillis();
        while (!stop) {
            try {
                long now = System.currentTimeMillis();
                double stepKm = speedKmh / 3600.0 * ((now - last) / 1000.0);
                last = now;
                // current target = nearest outstanding stop
                double[] tgt = null; Task tt = null; double best = Double.MAX_VALUE;
                for (Task t : tasks) {
                    double tl = t.pickedUp ? t.dLat : t.pLat, tg = t.pickedUp ? t.dLng : t.pLng;
                    double d = Geo.km(lat, lng, tl, tg);
                    if (d < best) { best = d; tgt = new double[]{tl, tg}; tt = t; }
                }
                if (tgt != null) {
                    if (best <= Math.max(stepKm, 0.03)) {
                        lat = tgt[0]; lng = tgt[1];
                        String status = tt.pickedUp ? "DELIVERED" : "PICKED_UP";
                        Resp s = call("POST", "/api/orders/" + tt.orderId + "/status", r.token, Json.map("status", status));
                        if (s.status == 200) { if (tt.pickedUp) { tasks.remove(tt); delivered.incrementAndGet(); } else tt.pickedUp = true; }
                    } else {
                        double f = stepKm / best;
                        lat += (tgt[0] - lat) * f; lng += (tgt[1] - lng) * f;
                    }
                }
                call("POST", "/api/riders/" + r.id + "/location", r.token, Json.map("lat", lat, "lng", lng));
                Resp of = call("GET", "/api/riders/" + r.id + "/offers", r.token, null);
                if (of.status == 200) for (Object x : (List<Object>) ((Map<String, Object>) of.json()).get("offers")) {
                    Map<String, Object> o = (Map<String, Object>) x;
                    Resp acc = call("POST", "/api/riders/" + r.id + "/offers/" + o.get("offer_id") + "/accept", r.token, null);
                    if (acc.status == 200 && Boolean.TRUE.equals(((Map<String, Object>) acc.json()).get("newly_assigned"))) {
                        String oid = (String) o.get("order_id");
                        winners.computeIfAbsent(oid, k -> ConcurrentHashMap.newKeySet()).add(r.id);
                        Long ra = readyAt.get(oid);
                        if (ra != null) assignLatencyMs.add(System.currentTimeMillis() - ra);
                        Task t = new Task(); t.orderId = oid;
                        Map<String, Object> p = (Map<String, Object>) o.get("pickup"), d = (Map<String, Object>) o.get("dropoff");
                        t.pLat = ((Number) p.get("lat")).doubleValue(); t.pLng = ((Number) p.get("lng")).doubleValue();
                        t.dLat = ((Number) d.get("lat")).doubleValue(); t.dLng = ((Number) d.get("lng")).doubleValue();
                        tasks.add(t);
                        int load = tasks.size();
                        maxLoad.accumulateAndGet(load, Math::max);
                    } else if (acc.status == 409) conflicts.incrementAndGet();
                }
                Thread.sleep(pingMs);
            } catch (InterruptedException e) { return; } catch (Exception e) { System.out.println("rider " + r.id + " error " + e); }
        }
    }

    // ---------------------------------------------------------------- tiny http helpers
    record Resp(int status, String body) {
        Object json() { try { return Json.parse(body); } catch (Exception e) { return null; } }
    }

    static Resp call(String method, String path, String token, Object body, String... hdr) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30));
            if (token != null) b.header("Authorization", "Bearer " + token);
            for (int i = 0; i + 1 < hdr.length; i += 2) b.header(hdr[i], hdr[i + 1]);
            byte[] data = body == null ? null : (body instanceof byte[] bb ? bb : Json.stringify(body).getBytes(StandardCharsets.UTF_8));
            if (data != null) b.header("Content-Type", "application/json");
            b.method(method, data == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(data));
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Resp(r.statusCode(), r.body());
        } catch (Exception e) {
            return new Resp(-1, String.valueOf(e));
        }
    }

    @SuppressWarnings("unchecked")
    static List<Actor> actors(String key, Map<String, Object> m) {
        List<Actor> out = new ArrayList<>();
        for (Object o : (List<Object>) m.get(key)) { Map<String, Object> x = (Map<String, Object>) o; out.add(new Actor((String) x.get("id"), (String) x.get("token"))); }
        return out;
    }
}
