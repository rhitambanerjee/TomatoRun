package com.tomato.rider;

import com.tomato.Config;
import com.tomato.dispatch.DispatchService;
import com.tomato.domain.*;
import com.tomato.geo.Geo;
import com.tomato.geo.RiderLocationIndex;
import com.tomato.http.ApiException;
import com.tomato.http.Body;
import com.tomato.store.Store;
import com.tomato.tracking.TrackingHub;
import com.tomato.util.Json;

import java.time.Instant;
import java.util.*;

public final class RiderService {
    private final Store store;
    private final Config cfg;
    private final RiderLocationIndex index;
    private final DispatchService dispatch;
    private final TrackingHub hub;

    public RiderService(Store store, Config cfg, RiderLocationIndex index, DispatchService dispatch, TrackingHub hub) {
        this.store = store; this.cfg = cfg; this.index = index; this.dispatch = dispatch; this.hub = hub;
    }

    public Rider get(String id) {
        Rider r = store.riders.get(id);
        if (r == null) throw ApiException.notFound("RIDER_NOT_FOUND", "No rider " + id);
        return r;
    }

    /** Hot path: validate, O(1) in-memory update, spatial index move, fan out to watchers of the rider's orders. */
    public Map<String, Object> ping(String riderId, Body b) {
        Rider r = get(riderId);
        Body src = b.has("location") && b.raw("location") instanceof Map ? b.obj("location", false) : b;
        String latKey = src.firstKey("lat", "latitude"), lngKey = src.firstKey("lng", "lon", "long", "longitude");
        if (latKey == null) throw ApiException.invalid("lat", "is required");
        if (lngKey == null) throw ApiException.invalid("lng", "is required");
        double lat = src.number(latKey, true, -90, 90), lng = src.number(lngKey, true, -180, 180);
        applyLocation(r, lat, lng);
        for (String oid : r.active) {
            Order o = store.orders.get(oid);
            if (o != null && (o.status == OrderStatus.READY || o.status == OrderStatus.PICKED_UP)) hub.publish(o, "location");
        }
        return Json.map("rider_id", r.id, "online", true, "received_at", Instant.ofEpochMilli(r.lastSeenMs));
    }

    private void applyLocation(Rider r, double lat, double lng) {
        long now = System.currentTimeMillis();
        double d = r.hasLocation() ? Geo.km(r.lat, r.lng, lat, lng) : 0;
        r.recordPing(lat, lng, now, d);
        index.update(r.id, lat, lng);
    }

    /** Eval/seed helper: place a rider and mark it online right away. */
    public void seed(Rider r, double lat, double lng) { applyLocation(r, lat, lng); }

    /** Riders silent for riderOfflineAfterSec are taken out of matching and their open offers move on. */
    public void sweepOffline() {
        long cutoff = System.currentTimeMillis() - cfg.riderOfflineAfterSec * 1000L;
        for (Rider r : store.riders.values()) {
            if (r.online && r.lastSeenMs < cutoff) {
                r.online = false;
                index.remove(r.id);
                if (r.lastSeenMs >= cutoff) { // a ping raced the sweep: undo
                    r.online = true;
                    if (r.hasLocation()) index.update(r.id, r.lat, r.lng);
                    continue;
                }
                dispatch.onRiderOffline(r);
            }
        }
    }

    public List<Map<String, Object>> pendingOffers(String riderId) {
        Rider r = get(riderId);
        List<String> ids;
        r.lock.lock();
        try { ids = new ArrayList<>(r.pending); } finally { r.lock.unlock(); }
        long now = System.currentTimeMillis();
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : ids) {
            Offer f = store.offers.get(id);
            if (f == null || f.state != Offer.State.PENDING || f.expiresAt <= now) continue;
            Order o = store.orders.get(f.orderId);
            if (o == null) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("offer_id", f.id);
            m.put("order_id", f.orderId);
            m.put("expires_at", Instant.ofEpochMilli(f.expiresAt));
            m.put("expires_in_seconds", Math.max(0, (f.expiresAt - now) / 1000));
            m.put("distance_km", Math.round(f.distanceKm * 100) / 100.0);
            m.put("restaurant_id", o.restaurantId);
            m.put("pickup", Json.map("lat", o.pickupLat, "lng", o.pickupLng));
            m.put("dropoff", Json.map("lat", o.dropLat, "lng", o.dropLng));
            if (f.batchWith != null) m.put("batched_with", f.batchWith);
            out.add(m);
        }
        out.sort(Comparator.comparing(m -> String.valueOf(m.get("expires_at"))));
        return out;
    }

    public Map<String, Object> view(Rider r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id);
        m.put("capacity", r.capacity);
        m.put("online", r.online);
        m.put("load", r.load);
        if (r.hasLocation()) {
            m.put("location", Json.map("lat", r.lat, "lng", r.lng));
            m.put("last_seen_at", Instant.ofEpochMilli(r.lastSeenMs));
        }
        m.put("speed_kmh", Math.round(r.speedKmh * 10) / 10.0);
        m.put("active_orders", Arrays.asList(r.active));
        return m;
    }

    /** Bonus: a single route for batched orders (nearest-neighbour, every pickup before its drop-off). */
    public Map<String, Object> route(Rider r) {
        List<Order> orders = new ArrayList<>();
        for (String id : r.active) {
            Order o = store.orders.get(id);
            if (o != null && (o.status == OrderStatus.READY || o.status == OrderStatus.PICKED_UP)) orders.add(o);
        }
        double cLat = r.hasLocation() ? r.lat : (orders.isEmpty() ? 0 : orders.get(0).pickupLat);
        double cLng = r.hasLocation() ? r.lng : (orders.isEmpty() ? 0 : orders.get(0).pickupLng);
        Set<String> carried = new HashSet<>(), pickDone = new HashSet<>(), dropDone = new HashSet<>();
        int totalStops = 0;
        for (Order o : orders) {
            if (o.status == OrderStatus.PICKED_UP) { carried.add(o.id); totalStops += 1; } else totalStops += 2;
        }
        List<Map<String, Object>> stops = new ArrayList<>();
        double total = 0;
        for (int i = 0; i < totalStops; i++) {
            Order best = null; boolean bestPickup = false; double bestD = Double.MAX_VALUE;
            for (Order o : orders) {
                if (!carried.contains(o.id) && !pickDone.contains(o.id)) {
                    double d = Geo.km(cLat, cLng, o.pickupLat, o.pickupLng);
                    if (d < bestD) { bestD = d; best = o; bestPickup = true; }
                } else if (carried.contains(o.id) && !dropDone.contains(o.id)) {
                    double d = Geo.km(cLat, cLng, o.dropLat, o.dropLng);
                    if (d < bestD) { bestD = d; best = o; bestPickup = false; }
                }
            }
            if (best == null) break;
            if (bestPickup) { pickDone.add(best.id); carried.add(best.id); cLat = best.pickupLat; cLng = best.pickupLng; }
            else { dropDone.add(best.id); cLat = best.dropLat; cLng = best.dropLng; }
            total += bestD;
            stops.add(Json.map("seq", stops.size() + 1, "type", bestPickup ? "pickup" : "dropoff", "order_id", best.id,
                    "lat", cLat, "lng", cLng, "leg_km", Math.round(bestD * 100) / 100.0));
        }
        return Json.map("rider_id", r.id, "stops", stops, "total_km", Math.round(total * 100) / 100.0);
    }
}
