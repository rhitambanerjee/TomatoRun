package com.tomato.dispatch;

import com.tomato.Config;
import com.tomato.domain.*;
import com.tomato.geo.Geo;
import com.tomato.geo.RiderLocationIndex;
import com.tomato.http.ApiException;
import com.tomato.store.Store;
import com.tomato.tracking.TrackingHub;
import com.tomato.util.Ids;
import com.tomato.util.Log;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Asynchronous dispatch. HTTP handlers only enqueue an order id; worker threads do the matching.
 *
 * CONCURRENCY MODEL (the heart of "never two riders per order / never over capacity"):
 *  - Every state change of an order, offer or rider slot happens under order.lock then rider.lock (one global lock
 *    order, so no deadlocks). There is no check-then-act outside a lock.
 *  - An OFFER RESERVES one capacity slot on the rider (assigned + pending <= capacity), so a rider is never offered
 *    more work than it could accept; accept() re-checks anyway.
 *  - An order has at most ONE active offer (order.activeOfferId) and accept only succeeds for that offer, so two
 *    riders cannot both win the same order even if they race.
 *  - Offers expire after the TTL (30s) via a timer; expiry/decline releases the reservation and re-queues the order
 *    for the next-nearest rider that has not yet been offered it.
 */
public final class DispatchService {
    public record Accepted(Offer offer, Order order, boolean newlyAssigned) {}
    private enum Result { OFFERED, SKIP_RIDER, ORDER_INELIGIBLE }
    private record Cand(Rider rider, double distKm, double score, String batchWith) {}

    private final Store store;
    private final Config cfg;
    private final RiderLocationIndex index;
    private final TrackingHub hub;

    private final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Long> waiting = new ConcurrentHashMap<>(); // READY, no rider, no live offer
    private final ScheduledExecutorService timer = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "dispatch-timer"); t.setDaemon(true); return t;
    });
    private final List<Thread> workers = new ArrayList<>();
    private volatile boolean running;

    private volatile double surgeRatio;
    private volatile int onlineRiders, freeSlots;
    private final long[] latencies = new long[512];
    private final AtomicInteger latCount = new AtomicInteger();
    private final AtomicLong offersCreated = new AtomicLong(), offersExpired = new AtomicLong(), offersAccepted = new AtomicLong();
    private final AtomicLong lastWake = new AtomicLong();

    public DispatchService(Store store, Config cfg, RiderLocationIndex index, TrackingHub hub) {
        this.store = store; this.cfg = cfg; this.index = index; this.hub = hub;
    }

    // ------------------------------------------------------------------ lifecycle
    public void start() {
        running = true;
        for (int i = 0; i < cfg.dispatchWorkers; i++) {
            Thread t = new Thread(this::workerLoop, "dispatch-worker-" + i);
            t.setDaemon(true);
            t.start();
            workers.add(t);
        }
        timer.scheduleWithFixedDelay(this::tick, cfg.dispatchTickMs, cfg.dispatchTickMs, TimeUnit.MILLISECONDS);
    }

    public void stop() {
        running = false;
        timer.shutdownNow();
        workers.forEach(Thread::interrupt);
    }

    private void workerLoop() {
        while (running) {
            try {
                String id = queue.poll(500, TimeUnit.MILLISECONDS);
                if (id == null) continue;
                queued.remove(id);
                process(id);
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                Log.error("dispatch worker error", t);
            }
        }
    }

    private void tick() {
        try {
            int online = 0, free = 0;
            for (Rider r : store.riders.values()) {
                if (r.online) { online++; free += Math.max(0, r.capacity - r.load); }
            }
            onlineRiders = online; freeSlots = free;
            surgeRatio = waiting.size() / (double) Math.max(1, free);
            waiting.entrySet().stream().sorted(Map.Entry.comparingByValue()).limit(5000).forEach(e -> enqueue(e.getKey()));
        } catch (Throwable t) {
            Log.error("dispatch tick failed", t);
        }
    }

    // ------------------------------------------------------------------ triggers (never block)
    public void onOrderReady(Order o) {
        waiting.put(o.id, o.readyAt == 0 ? System.currentTimeMillis() : o.readyAt);
        enqueue(o.id);
    }

    public void enqueue(String orderId) {
        if (queued.add(orderId)) queue.offer(orderId);
    }

    private void requeue(Order o) {
        if (o.status == OrderStatus.READY && o.riderId == null) {
            waiting.put(o.id, o.readyAt == 0 ? System.currentTimeMillis() : o.readyAt);
            enqueue(o.id);
        }
    }

    /** Capacity just freed: nudge waiting orders now instead of waiting for the next tick (throttled). */
    private void wake() {
        long now = System.currentTimeMillis();
        long last = lastWake.get();
        if (now - last < 200 || !lastWake.compareAndSet(last, now)) return;
        waiting.entrySet().stream().sorted(Map.Entry.comparingByValue()).limit(200).forEach(e -> enqueue(e.getKey()));
    }

    // ------------------------------------------------------------------ matching
    void process(String orderId) {
        Order o = store.orders.get(orderId);
        if (o == null || o.status != OrderStatus.READY || o.riderId != null) { waiting.remove(orderId); return; }
        if (o.activeOfferId != null) return; // live offer outstanding; its expiry re-queues the order
        for (int pass = 0; pass < 2; pass++) {
            List<Cand> cands = candidates(o, false);
            for (Cand c : cands) {
                Result r = tryOffer(o, c);
                if (r == Result.OFFERED || r == Result.ORDER_INELIGIBLE) return;
            }
            // Everyone nearby was already offered this order: start a new round rather than starving it.
            if (cands.isEmpty() && !o.excluded.isEmpty() && !candidates(o, true).isEmpty()) { o.excluded.clear(); continue; }
            break;
        }
    }

    private double radiusFor(long waitedMs) {
        double r = cfg.dispatchRadiusKm;
        if (waitedMs > 30_000) r *= 1.0 + Math.min(1.0, (waitedMs - 30_000) / 60_000.0);
        if (surgeRatio >= 1.0) r *= 1.25;
        return Math.min(r, cfg.dispatchMaxRadiusKm);
    }

    private List<Cand> candidates(Order o, boolean ignoreExcluded) {
        long waited = Math.max(0, System.currentTimeMillis() - o.readyAt);
        double radius = radiusFor(waited);
        boolean surge = surgeRatio >= 1.0;
        List<Cand> out = new ArrayList<>();
        for (String rid : index.nearby(o.pickupLat, o.pickupLng, radius)) {
            Rider r = store.riders.get(rid);
            if (r == null || !r.online || !r.hasLocation() || r.load >= r.capacity) continue;
            if (!ignoreExcluded && o.excluded.contains(rid)) continue;
            double d = Geo.km(r.lat, r.lng, o.pickupLat, o.pickupLng);
            if (d > radius) continue;
            // Batching (bonus): when demand outstrips supply, prefer a rider already collecting a nearby order
            // (pickups <= 1 km apart, drop-offs <= 4 km apart) so one trip serves two customers.
            String batch = batchPartner(r, o);
            out.add(new Cand(r, d, (surge && batch != null) ? d * 0.5 : d, batch));
        }
        out.sort(Comparator.comparingDouble(Cand::score).thenComparingInt(c -> c.rider().load).thenComparing(c -> c.rider().id));
        return out.size() > 12 ? out.subList(0, 12) : out;
    }

    private String batchPartner(Rider r, Order o) {
        for (String id : r.active) {
            Order p = store.orders.get(id);
            if (p != null && p.status == OrderStatus.READY
                    && Geo.km(p.pickupLat, p.pickupLng, o.pickupLat, o.pickupLng) <= 1.0
                    && Geo.km(p.dropLat, p.dropLng, o.dropLat, o.dropLng) <= 4.0) return p.id;
        }
        return null;
    }

    private Result tryOffer(Order o, Cand c) {
        Offer created;
        o.lock.lock();
        try {
            if (o.status != OrderStatus.READY || o.riderId != null || o.activeOfferId != null) return Result.ORDER_INELIGIBLE;
            Rider r = c.rider();
            r.lock.lock();
            try {
                if (!r.online || r.assigned.size() + r.pending.size() >= r.capacity) return Result.SKIP_RIDER;
                long now = System.currentTimeMillis();
                created = new Offer(Ids.newId("off"), o.id, r.id, now, now + cfg.offerTtlSec * 1000L, c.distKm(), c.batchWith());
                store.offers.put(created.id, created);
                r.pending.add(created.id);
                r.refresh();
                o.activeOfferId = created.id;
                o.excluded.add(r.id);
                o.offersCreated.incrementAndGet();
                if (o.firstOfferAt == 0) { o.firstOfferAt = now; recordLatency(now - o.readyAt); }
            } finally {
                r.lock.unlock();
            }
        } finally {
            o.lock.unlock();
        }
        waiting.remove(o.id);
        offersCreated.incrementAndGet();
        final String offerId = created.id;
        timer.schedule(() -> expire(offerId, "TTL"), cfg.offerTtlSec, TimeUnit.SECONDS);
        return Result.OFFERED;
    }

    // ------------------------------------------------------------------ offer lifecycle
    /** Caller holds o.lock. Releases the rider's reserved slot and clears the order's active offer. */
    private void resolveOffer(Offer f, Order o, Offer.State state, String reason) {
        f.state = state; f.reason = reason; f.resolvedAt = System.currentTimeMillis();
        Rider r = store.riders.get(f.riderId);
        if (r != null) {
            r.lock.lock();
            try { r.pending.remove(f.id); r.refresh(); } finally { r.lock.unlock(); }
        }
        if (f.id.equals(o.activeOfferId)) o.activeOfferId = null;
    }

    public void expire(String offerId, String reason) {
        Offer f = store.offers.get(offerId);
        if (f == null || f.state != Offer.State.PENDING) return;
        Order o = store.orders.get(f.orderId);
        if (o == null) return;
        o.lock.lock();
        try {
            if (f.state != Offer.State.PENDING) return;
            resolveOffer(f, o, Offer.State.EXPIRED, reason);
            o.offersExpired.incrementAndGet();
            offersExpired.incrementAndGet();
        } finally {
            o.lock.unlock();
        }
        requeue(o);
        wake();
    }

    public Offer decline(String riderId, String offerId) {
        Offer f = store.offers.get(offerId);
        if (f == null || !f.riderId.equals(riderId)) throw ApiException.notFound("OFFER_NOT_FOUND", "No such offer for this rider");
        Order o = store.orders.get(f.orderId);
        o.lock.lock();
        try {
            if (f.state == Offer.State.DECLINED) return f;
            if (f.state != Offer.State.PENDING) throw ApiException.conflict("OFFER_" + f.state, "Offer is no longer pending (" + f.state + ")");
            resolveOffer(f, o, Offer.State.DECLINED, "RIDER_DECLINED");
            o.offersDeclined.incrementAndGet();
        } finally {
            o.lock.unlock();
        }
        requeue(o);
        return f;
    }

    public Accepted accept(String riderId, String offerId) {
        Offer f = store.offers.get(offerId);
        if (f == null || !f.riderId.equals(riderId)) throw ApiException.notFound("OFFER_NOT_FOUND", "No such offer for this rider");
        Order o = store.orders.get(f.orderId);
        Rider r = store.riders.get(riderId);
        if (o == null || r == null) throw ApiException.notFound("OFFER_NOT_FOUND", "No such offer for this rider");

        boolean expiredNow = false, newly = false;
        ApiException failure = null;
        o.lock.lock();
        try {
            if (f.state == Offer.State.ACCEPTED) {
                return new Accepted(f, o, false); // idempotent retry by the same rider
            } else if (f.state != Offer.State.PENDING) {
                failure = ApiException.conflict("OFFER_" + f.state, "Offer is no longer available (" + f.state + ")");
            } else if (System.currentTimeMillis() >= f.expiresAt) {
                resolveOffer(f, o, Offer.State.EXPIRED, "TTL");
                o.offersExpired.incrementAndGet();
                offersExpired.incrementAndGet();
                expiredNow = true;
                failure = ApiException.conflict("OFFER_EXPIRED", "Offer expired after " + cfg.offerTtlSec + "s and was passed to the next rider");
            } else if (o.status != OrderStatus.READY || o.riderId != null || !f.id.equals(o.activeOfferId)) {
                failure = ApiException.conflict("ORDER_NOT_AVAILABLE", "Order is no longer available for assignment");
            } else {
                r.lock.lock();
                try {
                    if (r.assigned.size() >= r.capacity) {
                        failure = ApiException.conflict("RIDER_AT_CAPACITY", "Rider is already carrying " + r.capacity + " order(s)");
                    } else {
                        r.pending.remove(f.id);
                        r.assigned.add(o.id);
                        r.refresh();
                        long now = System.currentTimeMillis();
                        f.state = Offer.State.ACCEPTED; f.resolvedAt = now;
                        o.riderId = riderId; o.activeOfferId = null; o.assignedAt = now; o.updatedAt = now;
                        if (f.batchWith != null) o.batchedWith = f.batchWith;
                        newly = true;
                    }
                } finally {
                    r.lock.unlock();
                }
            }
        } finally {
            o.lock.unlock();
        }
        if (expiredNow) { requeue(o); wake(); }
        if (failure != null) throw failure;
        if (newly) { offersAccepted.incrementAndGet(); hub.publish(o, "rider_assigned"); }
        return new Accepted(f, o, newly);
    }

    /** Called by OrderService with o.lock HELD when an order is cancelled or delivered. */
    public void onOrderTerminal(Order o) {
        waiting.remove(o.id);
        String oid = o.activeOfferId;
        if (oid != null) {
            Offer f = store.offers.get(oid);
            if (f != null && f.state == Offer.State.PENDING) resolveOffer(f, o, Offer.State.CANCELLED, "ORDER_" + o.status);
            o.activeOfferId = null;
        }
        String rid = o.riderId;
        if (rid != null) {
            Rider r = store.riders.get(rid);
            if (r != null) {
                r.lock.lock();
                try { r.assigned.remove(o.id); r.refresh(); } finally { r.lock.unlock(); }
            }
        }
        wake();
    }

    /** Rider went silent: their unanswered offers move on immediately. */
    public void onRiderOffline(Rider r) {
        List<String> ids;
        r.lock.lock();
        try { ids = new ArrayList<>(r.pending); } finally { r.lock.unlock(); }
        for (String id : ids) expire(id, "RIDER_OFFLINE");
    }

    // ------------------------------------------------------------------ metrics / maintenance
    private void recordLatency(long ms) { latencies[Math.floorMod(latCount.getAndIncrement(), latencies.length)] = ms; }

    public Map<String, Object> metrics() {
        int n = Math.min(latCount.get(), latencies.length);
        long[] copy = Arrays.copyOf(latencies, n);
        Arrays.sort(copy);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("orders_waiting_for_rider", waiting.size());
        m.put("queue_depth", queue.size());
        m.put("riders_online", onlineRiders);
        m.put("free_rider_slots", freeSlots);
        m.put("surge_ratio", Math.round(surgeRatio * 100) / 100.0);
        m.put("surge_active", surgeRatio >= 1.0);
        m.put("offers_created", offersCreated.get());
        m.put("offers_expired", offersExpired.get());
        m.put("offers_accepted", offersAccepted.get());
        m.put("ready_to_first_offer_ms", n == 0 ? null : Json2.map("samples", n, "p50", copy[n / 2], "p95", copy[Math.min(n - 1, (int) (n * 0.95))], "max", copy[n - 1]));
        return m;
    }

    public void sweepOffers(long retentionMs) {
        long cutoff = System.currentTimeMillis() - retentionMs;
        store.offers.values().removeIf(f -> f.state != Offer.State.PENDING && f.resolvedAt > 0 && f.resolvedAt < cutoff);
    }

    public int waitingCount() { return waiting.size(); }

    // tiny alias to keep metrics() readable
    private static final class Json2 {
        static Map<String, Object> map(Object... kv) { return com.tomato.util.Json.map(kv); }
    }
}
