package com.tomato.store;

import com.tomato.auth.Role;
import com.tomato.domain.*;
import com.tomato.util.Json;
import com.tomato.util.Log;
import com.tomato.order.Idempotency;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Atomic, dependency-free checkpointing for the single-node deployment. */
public final class Persistence {
    private final Path file;
    private final Store store;
    private final Idempotency idempotency;
    private final ScheduledExecutorService writer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "state-persistence"); t.setDaemon(true); return t;
    });
    private final Object ioLock = new Object();

    public Persistence(String filename, Store store, Idempotency idempotency) {
        this.file = Path.of(filename).toAbsolutePath().normalize();
        this.store = store;
        this.idempotency = idempotency;
    }

    public void start() { writer.scheduleWithFixedDelay(() -> { try { save(); } catch (Throwable t) { Log.error("state checkpoint failed", t); } }, 1, 1, TimeUnit.SECONDS); }
    public void stop() {
        writer.shutdownNow();
        try { save(); } catch (IOException e) { Log.error("final state checkpoint failed", e); }
    }

    public void load() {
        synchronized (ioLock) {
            if (!Files.exists(file)) return;
            try {
                Object rootObj = Json.parse(Files.readString(file, StandardCharsets.UTF_8));
                Map<String, Object> root = map(rootObj);
                if (num(root, "version", 0) != 1) throw new IOException("unsupported state file version");
                for (Object x : list(root, "accounts")) loadAccount(map(x));
                for (Object x : list(root, "riders")) loadRider(map(x));
                for (Object x : list(root, "orders")) loadOrder(map(x));
                rebuildIndexes();
                idempotency.restore(list(root, "idempotency"));
                Log.info("loaded durable state: " + store.accounts.size() + " accounts, " + store.orders.size() + " orders");
            } catch (Exception e) {
                throw new IllegalStateException("Cannot load durable state from " + file + ": " + e.getMessage(), e);
            }
        }
    }

    public void save() throws IOException {
        synchronized (ioLock) {
            Map<String, Object> root = Json.map("version", 1, "saved_at", System.currentTimeMillis(),
                    "accounts", store.accounts.values().stream().map(Persistence::account).toList(),
                    "riders", store.riders.values().stream().map(Persistence::rider).toList(),
                    "orders", store.orders.values().stream().map(Persistence::order).toList(),
                    "idempotency", idempotency.snapshot());
            byte[] bytes = Json.stringify(root).getBytes(StandardCharsets.UTF_8);
            Path parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException e) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
        }
    }

    private void loadAccount(Map<String, Object> m) {
        String id = str(m, "id", null);
        Role role = Role.valueOf(str(m, "role", ""));
        Account a = new Account(id, role, str(m, "name", ""), str(m, "email", null), str(m, "password_hash", null), num(m, "created_at", System.currentTimeMillis()));
        a.lat = decimal(m, "lat", Double.NaN); a.lng = decimal(m, "lng", Double.NaN);
        store.accounts.put(id, a);
        if (a.email != null) store.emailIndex.put(a.email.toLowerCase(Locale.ROOT), id);
    }

    private void loadRider(Map<String, Object> m) {
        String id = str(m, "id", null);
        Rider r = new Rider(id, (int) num(m, "capacity", 1), decimal(m, "speed_kmh", 20));
        r.lat = decimal(m, "lat", Double.NaN); r.lng = decimal(m, "lng", Double.NaN);
        r.lastSeenMs = num(m, "last_seen_ms", 0);
        r.online = false; // A process restart breaks the 60-second heartbeat lease.
        store.riders.put(id, r);
    }

    private void loadOrder(Map<String, Object> m) {
        List<Order.Item> items = new ArrayList<>();
        for (Object x : list(m, "items")) {
            Map<String, Object> i = map(x);
            Object price = i.get("price");
            items.add(new Order.Item(str(i, "name", ""), (int) num(i, "quantity", 1), price == null ? null : money(price)));
        }
        Order o = new Order(str(m, "id", null), str(m, "customer_id", null), str(m, "restaurant_id", null), items,
                money(m.get("total")), decimal(m, "pickup_lat", 0), decimal(m, "pickup_lng", 0),
                decimal(m, "drop_lat", 0), decimal(m, "drop_lng", 0), num(m, "created_at", 0), num(m, "promised_at", 0), str(m, "notes", null));
        o.status = OrderStatus.valueOf(str(m, "status", "PLACED"));
        o.paymentStatus = PaymentStatus.valueOf(str(m, "payment_status", "PENDING"));
        o.paymentId = str(m, "payment_id", null); o.refundStatus = str(m, "refund_status", null);
        o.cancelReason = str(m, "cancel_reason", null); o.cancelledBy = str(m, "cancelled_by", null);
        o.riderId = str(m, "rider_id", null); o.batchedWith = str(m, "batched_with", null);
        // An offer cannot remain live across a restart. READY orders are re-dispatched by App.start().
        o.activeOfferId = null;
        o.updatedAt = num(m, "updated_at", o.createdAt); o.paidAt = num(m, "paid_at", 0);
        o.acceptedAt = num(m, "accepted_at", 0); o.readyAt = num(m, "ready_at", 0);
        o.assignedAt = num(m, "assigned_at", 0); o.pickedUpAt = num(m, "picked_up_at", 0);
        o.deliveredAt = num(m, "delivered_at", 0); o.cancelledAt = num(m, "cancelled_at", 0); o.firstOfferAt = num(m, "first_offer_at", 0);
        o.history.clear();
        for (Object x : list(m, "history")) {
            Map<String, Object> h = map(x);
            o.history.add(new Order.StatusChange(OrderStatus.valueOf(str(h, "status", "PLACED")), num(h, "at", 0), str(h, "by", "system")));
        }
        if (o.history.isEmpty()) o.history.add(new Order.StatusChange(o.status, o.updatedAt, "system:restore"));
        for (Object x : list(m, "excluded")) if (x instanceof String s) o.excluded.add(s);
        o.offersCreated.set((int) num(m, "offers_created", 0));
        o.offersExpired.set((int) num(m, "offers_expired", 0));
        o.offersDeclined.set((int) num(m, "offers_declined", 0));
        store.orders.put(o.id, o);
    }

    private void rebuildIndexes() {
        store.ordersByCustomer.clear(); store.ordersByRestaurant.clear();
        for (Order o : store.orders.values()) {
            store.indexOrder(o);
            if (o.riderId != null && (o.status == OrderStatus.READY || o.status == OrderStatus.PICKED_UP)) {
                Rider r = store.riders.get(o.riderId);
                if (r != null) { r.assigned.add(o.id); r.refresh(); }
            }
        }
    }

    private static Map<String, Object> account(Account a) {
        return Json.map("id", a.id, "role", a.role, "name", a.name, "email", a.email, "password_hash", a.passwordHash,
                "lat", a.lat, "lng", a.lng, "created_at", a.createdAt);
    }
    private static Map<String, Object> rider(Rider r) {
        return Json.map("id", r.id, "capacity", r.capacity, "lat", r.lat, "lng", r.lng,
                "last_seen_ms", r.lastSeenMs, "speed_kmh", r.speedKmh);
    }
    private static Map<String, Object> order(Order o) {
        o.lock.lock();
        try {
            List<Map<String, Object>> items = o.items.stream().map(i -> Json.map("name", i.name(), "quantity", i.quantity(), "price", i.price())).toList();
            List<Map<String, Object>> history = o.history.stream().map(h -> Json.map("status", h.status(), "at", h.at(), "by", h.by())).toList();
            return Json.map("id", o.id, "customer_id", o.customerId, "restaurant_id", o.restaurantId, "items", items,
                    "total", o.total, "pickup_lat", o.pickupLat, "pickup_lng", o.pickupLng, "drop_lat", o.dropLat, "drop_lng", o.dropLng,
                    "created_at", o.createdAt, "promised_at", o.promisedAt, "notes", o.notes, "status", o.status,
                    "payment_status", o.paymentStatus, "payment_id", o.paymentId, "refund_status", o.refundStatus,
                    "cancel_reason", o.cancelReason, "cancelled_by", o.cancelledBy, "rider_id", o.riderId, "batched_with", o.batchedWith,
                    "updated_at", o.updatedAt, "paid_at", o.paidAt, "accepted_at", o.acceptedAt, "ready_at", o.readyAt,
                    "assigned_at", o.assignedAt, "picked_up_at", o.pickedUpAt, "delivered_at", o.deliveredAt,
                    "cancelled_at", o.cancelledAt, "first_offer_at", o.firstOfferAt, "history", history,
                    "excluded", new ArrayList<>(o.excluded), "offers_created", o.offersCreated.get(),
                    "offers_expired", o.offersExpired.get(), "offers_declined", o.offersDeclined.get());
        } finally { o.lock.unlock(); }
    }

    @SuppressWarnings("unchecked") private static Map<String, Object> map(Object o) {
        if (!(o instanceof Map<?, ?> m)) throw new IllegalArgumentException("expected object");
        return (Map<String, Object>) m;
    }
    @SuppressWarnings("unchecked") private static List<Object> list(Map<String, Object> m, String k) {
        Object o = m.get(k); return o instanceof List<?> l ? (List<Object>) l : List.of();
    }
    private static String str(Map<String, Object> m, String k, String d) { Object o = m.get(k); return o == null ? d : String.valueOf(o); }
    private static long num(Map<String, Object> m, String k, long d) { Object o = m.get(k); return o instanceof Number n ? n.longValue() : d; }
    private static double decimal(Map<String, Object> m, String k, double d) { Object o = m.get(k); return o instanceof Number n ? n.doubleValue() : d; }
    private static BigDecimal money(Object o) { return o instanceof BigDecimal b ? b : new BigDecimal(String.valueOf(o)); }
}
