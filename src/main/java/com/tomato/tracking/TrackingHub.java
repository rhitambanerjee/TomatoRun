package com.tomato.tracking;

import com.tomato.domain.Order;
import com.tomato.domain.OrderStatus;
import com.tomato.domain.Rider;
import com.tomato.store.Store;
import com.tomato.util.Json;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Realtime gateway core. Each SSE connection owns a small bounded queue drained by its own virtual thread, so a
 * slow client can never block a rider ping or an order transition (oldest frames are dropped instead).
 */
public final class TrackingHub {
    public static final String END = "\u0000END";

    public static final class Subscriber {
        public final String orderId;
        public final ArrayBlockingQueue<String> queue = new ArrayBlockingQueue<>(128);
        Subscriber(String orderId) { this.orderId = orderId; }
    }

    private final Store store;
    private final Eta eta;
    private final ConcurrentHashMap<String, Set<Subscriber>> subs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> seq = new ConcurrentHashMap<>();

    public TrackingHub(Store store, Eta eta) { this.store = store; this.eta = eta; }

    public Subscriber subscribe(String orderId) {
        Subscriber s = new Subscriber(orderId);
        subs.computeIfAbsent(orderId, k -> ConcurrentHashMap.newKeySet()).add(s);
        return s;
    }

    public void unsubscribe(Subscriber s) {
        subs.computeIfPresent(s.orderId, (k, set) -> {
            set.remove(s);
            if (set.isEmpty()) { seq.remove(k); return null; }
            return set;
        });
    }

    public int subscriberCount() { return subs.values().stream().mapToInt(Set::size).sum(); }

    /** Fan out an event. Does nothing (and builds nothing) when nobody is watching this order. */
    public void publish(Order o, String type) {
        Set<Subscriber> set = subs.get(o.id);
        if (set == null || set.isEmpty()) return;
        String frame = frame(o, type);
        boolean end = o.status.terminal();
        for (Subscriber s : set) {
            push(s, frame);
            if (end) push(s, END);
        }
    }

    public String snapshotFrame(Order o) { return frame(o, "snapshot"); }

    private static void push(Subscriber s, String frame) {
        if (!s.queue.offer(frame)) {
            s.queue.poll();      // drop oldest, keep newest
            s.queue.offer(frame);
        }
    }

    private String frame(Order o, String type) {
        long id = seq.computeIfAbsent(o.id, k -> new AtomicLong()).incrementAndGet();
        return "id: " + id + "\ndata: " + Json.stringify(payload(o, type)) + "\n\n";
    }

    public Map<String, Object> payload(Order o, String type) {
        Eta.Result e = eta.compute(o);
        Rider r = o.riderId == null ? null : store.riders.get(o.riderId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("order_id", o.id);
        m.put("status", o.status);
        m.put("payment_status", o.paymentStatus);
        m.put("phase", e.phase());
        if (e.known()) {
            m.put("eta_seconds", e.seconds());
            m.put("eta_minutes", Math.max(0, Math.round(e.seconds() / 60.0)));
            m.put("eta_at", Instant.ofEpochMilli(System.currentTimeMillis() + e.seconds() * 1000));
        } else {
            m.put("eta_seconds", null);
        }
        if (e.riderDistanceKm() != null) m.put("rider_distance_km", Math.round(e.riderDistanceKm() * 100) / 100.0);
        if (r != null) {
            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("id", r.id);
            rm.put("online", r.online);
            if (r.hasLocation()) {
                rm.put("lat", r.lat);
                rm.put("lng", r.lng);
                rm.put("last_seen_at", Instant.ofEpochMilli(r.lastSeenMs));
                rm.put("speed_kmh", Math.round(r.speedKmh * 10) / 10.0);
                m.put("location", Json.map("lat", r.lat, "lng", r.lng));
                m.put("lat", r.lat);
                m.put("lng", r.lng);
            }
            m.put("rider", rm);
        } else {
            m.put("rider", null);
        }
        m.put("dropoff", Json.map("lat", o.dropLat, "lng", o.dropLng));
        m.put("timestamp", Instant.now());
        return m;
    }
}
