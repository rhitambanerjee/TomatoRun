package com.tomato.order;

import com.tomato.Config;
import com.tomato.auth.Principal;
import com.tomato.auth.Role;
import com.tomato.dispatch.DispatchService;
import com.tomato.domain.*;
import com.tomato.geo.Geo;
import com.tomato.http.ApiException;
import com.tomato.http.Body;
import com.tomato.store.Store;
import com.tomato.tracking.Eta;
import com.tomato.tracking.TrackingHub;
import com.tomato.util.Ids;
import com.tomato.util.Json;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

public final class OrderService {
    public record PaymentResult(Order order, boolean duplicate) {}

    private static final String[] DELIVERY_KEYS = {"delivery_location", "deliveryLocation", "dropoff", "delivery",
            "customer_location", "customerLocation", "location", "delivery_address", "address"};

    private final Store store;
    private final Config cfg;
    private final DispatchService dispatch;
    private final TrackingHub hub;
    private final Eta eta;

    public OrderService(Store store, Config cfg, DispatchService dispatch, TrackingHub hub, Eta eta) {
        this.store = store; this.cfg = cfg; this.dispatch = dispatch; this.hub = hub; this.eta = eta;
    }

    // ================================================================= create
    public Order create(Principal p, Body b) {
        String rk = b.firstKey("restaurant_id", "restaurantId", "restaurant");
        if (rk == null) throw ApiException.invalid("restaurant_id", "is required");
        String restaurantId = b.string(rk, true, 100);
        Account rest = store.accounts.get(restaurantId);
        if (rest == null || rest.role != Role.RESTAURANT) throw ApiException.notFound("RESTAURANT_NOT_FOUND", "No restaurant " + restaurantId);
        if (!rest.hasLocation()) throw ApiException.conflict("RESTAURANT_LOCATION_MISSING", "Restaurant has no location configured");
        Account cust = store.accounts.get(p.id());

        // explicit total (optional)
        BigDecimal explicit = null;
        String tk = b.firstKey("total", "total_amount", "amount");
        if (tk != null) {
            explicit = Body.money(b.raw(tk), tk);
            if (explicit.signum() < 0 || explicit.compareTo(BigDecimal.valueOf(1_000_000)) > 0) throw ApiException.invalid(tk, "must be between 0 and 1000000");
        }

        // items (optional; validated when present)
        List<Object> raw = b.list("items", false);
        if (raw != null && (raw.isEmpty() || raw.size() > 50)) throw ApiException.invalid("items", "must contain between 1 and 50 items");
        List<Order.Item> items = new ArrayList<>();
        boolean allPriced = raw != null;
        BigDecimal computed = BigDecimal.ZERO;
        BigDecimal dflt = BigDecimal.valueOf(cfg.defaultItemPrice).setScale(2);
        if (raw != null) {
            int n = 0;
            for (Object o : raw) {
                n++;
                String name = "Item " + n; int qty = 1; BigDecimal price = null;
                if (o instanceof String s && !s.isBlank()) {
                    name = s.trim();
                } else if (o instanceof Map<?, ?> mm) {
                    Body ib = new Body(mm);
                    String nk = ib.firstKey("name", "item", "title", "item_id", "menu_item_id", "id");
                    if (nk != null) name = String.valueOf(ib.raw(nk)).trim();
                    String qk = ib.firstKey("quantity", "qty", "count");
                    if (qk != null) qty = ib.integer(qk, true, 1, 99, 1);
                    String pk = ib.firstKey("price", "unit_price", "unitPrice");
                    if (pk != null) {
                        price = Body.money(ib.raw(pk), "items[" + (n - 1) + "]." + pk);
                        if (price.signum() < 0 || price.compareTo(BigDecimal.valueOf(100_000)) > 0)
                            throw ApiException.invalid("items[" + (n - 1) + "]." + pk, "must be between 0 and 100000");
                    }
                } else {
                    throw ApiException.invalid("items[" + (n - 1) + "]", "must be an object or a string");
                }
                if (name.isEmpty() || name.length() > 120) throw ApiException.invalid("items[" + (n - 1) + "].name", "must be 1-120 characters");
                if (price == null) allPriced = false;
                items.add(new Order.Item(name, qty, price));
            }
            for (Order.Item it : items) computed = computed.add((it.price() == null ? dflt : it.price()).multiply(BigDecimal.valueOf(it.quantity())));
        }
        BigDecimal total;
        if (raw != null && allPriced) total = computed;                 // server-side pricing wins when prices are given
        else if (explicit != null) total = explicit;
        else if (raw != null) total = computed;                          // unpriced items: flat default price
        else { total = dflt; }
        if (raw == null) items.add(new Order.Item("Order", 1, explicit != null ? explicit : dflt));
        if (total.compareTo(BigDecimal.valueOf(1_000_000)) > 0) throw ApiException.invalid("items", "order total too large");
        total = total.setScale(2, java.math.RoundingMode.HALF_UP);

        double[] drop = deliveryLocation(b, cust);
        long now = System.currentTimeMillis();
        long promised = now + eta.estimateAtCreation(rest.lat, rest.lng, drop[0], drop[1]) * 1000L;
        String notes = b.string("notes", false, 500);
        Order o = new Order(Ids.newId("ord"), p.id(), restaurantId, List.copyOf(items), total,
                rest.lat, rest.lng, drop[0], drop[1], now, promised, notes);
        store.orders.put(o.id, o);
        store.indexOrder(o);
        return o;
    }

    private double[] deliveryLocation(Body b, Account cust) {
        for (String k : DELIVERY_KEYS) {
            if (b.raw(k) instanceof Map) {
                double[] ll = latLng(b.obj(k, true), k);
                if (ll != null) return ll;
            }
        }
        double[] top = latLng(b, null);
        if (top != null) return top;
        if (cust != null && cust.hasLocation()) return new double[]{cust.lat, cust.lng};
        throw ApiException.invalid("delivery_location", "is required (object with lat and lng)");
    }

    private double[] latLng(Body o, String prefix) {
        String lk = o.firstKey("lat", "latitude"), gk = o.firstKey("lng", "lon", "long", "longitude");
        if (lk == null && gk == null) return null;
        String pf = prefix == null ? "" : prefix + ".";
        if (lk == null) throw ApiException.invalid(pf + "lat", "is required");
        if (gk == null) throw ApiException.invalid(pf + "lng", "is required");
        Object lv = o.raw(lk), gv = o.raw(gk);
        if (!(lv instanceof Number ln) || !Geo.validLat(ln.doubleValue())) throw ApiException.invalid(pf + lk, "must be a latitude between -90 and 90");
        if (!(gv instanceof Number gn) || !Geo.validLng(gn.doubleValue())) throw ApiException.invalid(pf + gk, "must be a longitude between -180 and 180");
        return new double[]{ln.doubleValue(), gn.doubleValue()};
    }

    // ================================================================= read
    public Order get(String id) {
        Order o = store.orders.get(id);
        if (o == null) throw ApiException.notFound("ORDER_NOT_FOUND", "No order " + id);
        return o;
    }

    public boolean canView(Principal p, Order o) {
        switch (p.role()) {
            case ADMIN: return true;
            case CUSTOMER: return o.customerId.equals(p.id());
            case RESTAURANT: return o.restaurantId.equals(p.id());
            case RIDER: {
                if (p.id().equals(o.riderId)) return true;
                String off = o.activeOfferId;
                Offer f = off == null ? null : store.offers.get(off);
                return f != null && f.riderId.equals(p.id());
            }
            default: return false;
        }
    }

    public Order getFor(Principal p, String id) {
        Order o = get(id);
        if (!canView(p, o)) throw ApiException.forbidden("You do not have access to order " + id);
        return o;
    }

    public Map<String, Object> view(Order o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", o.id);
        m.put("status", o.status);
        m.put("total", o.total);
        m.put("currency", "INR");
        m.put("payment_status", o.paymentStatus);
        if (o.refundStatus != null) m.put("refund_status", o.refundStatus);
        m.put("customer_id", o.customerId);
        m.put("restaurant_id", o.restaurantId);
        m.put("rider_id", o.riderId);
        if (o.batchedWith != null) m.put("batched_with", o.batchedWith);
        List<Map<String, Object>> its = new ArrayList<>();
        for (Order.Item it : o.items) its.add(Json.map("name", it.name(), "quantity", it.quantity(), "price", it.price()));
        m.put("items", its);
        m.put("pickup", Json.map("lat", o.pickupLat, "lng", o.pickupLng));
        m.put("dropoff", Json.map("lat", o.dropLat, "lng", o.dropLng));
        Eta.Result e = eta.compute(o);
        m.put("eta_seconds", e.known() ? e.seconds() : null);
        if (e.known()) m.put("eta_at", Instant.ofEpochMilli(System.currentTimeMillis() + e.seconds() * 1000));
        m.put("promised_at", Instant.ofEpochMilli(o.promisedAt));
        m.put("created_at", Instant.ofEpochMilli(o.createdAt));
        m.put("updated_at", Instant.ofEpochMilli(o.updatedAt));
        if (o.cancelReason != null) m.put("cancel_reason", o.cancelReason);
        if (o.riderId != null) {
            Rider r = store.riders.get(o.riderId);
            if (r != null) {
                Map<String, Object> rm = new LinkedHashMap<>();
                rm.put("id", r.id);
                rm.put("online", r.online);
                if (r.hasLocation()) {
                    rm.put("lat", r.lat);
                    rm.put("lng", r.lng);
                    rm.put("last_seen_at", Instant.ofEpochMilli(r.lastSeenMs));
                }
                m.put("rider", rm);
            }
        }
        List<Map<String, Object>> hist = new ArrayList<>();
        for (Order.StatusChange c : o.history) hist.add(Json.map("status", c.status(), "at", Instant.ofEpochMilli(c.at()), "by", c.by()));
        m.put("status_history", hist);
        return m;
    }

    public List<Map<String, Object>> list(Principal p, OrderStatus filter, int limit) {
        List<Order> src = new ArrayList<>();
        switch (p.role()) {
            case CUSTOMER -> collect(store.ordersByCustomer.get(p.id()), src);
            case RESTAURANT -> collect(store.ordersByRestaurant.get(p.id()), src);
            case RIDER -> {
                Rider r = store.riders.get(p.id());
                if (r != null) for (String id : r.active) { Order o = store.orders.get(id); if (o != null) src.add(o); }
            }
            default -> { src.addAll(store.orders.values()); src.sort(Comparator.comparingLong((Order o) -> o.createdAt).reversed()); }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Order o : src) {
            if (filter != null && o.status != filter) continue;
            out.add(view(o));
            if (out.size() >= limit) break;
        }
        return out;
    }

    private void collect(Deque<String> ids, List<Order> out) {
        if (ids == null) return;
        for (String id : ids) { Order o = store.orders.get(id); if (o != null) out.add(o); }
    }

    // ================================================================= state machine
    public Order transition(Principal p, String orderId, OrderStatus target, String reason) {
        Order o = getFor(p, orderId);
        if (target == OrderStatus.PLACED) throw illegal(o.status, target);
        authorize(p, o, target);

        o.lock.lock();
        try {
            if (o.status == target) return o; // idempotent repeat of the same transition
            if (!o.status.canGo(target)) throw illegal(o.status, target);
            if (target == OrderStatus.ACCEPTED && o.paymentStatus != PaymentStatus.PAID)
                throw ApiException.conflict("PAYMENT_REQUIRED", "Order cannot be accepted until payment has succeeded");
            if (target == OrderStatus.PICKED_UP && o.riderId == null)
                throw ApiException.conflict("NO_RIDER_ASSIGNED", "Order cannot be picked up before a rider has accepted it");
            if (target == OrderStatus.CANCELLED) {
                if (p.is(Role.CUSTOMER) && o.status == OrderStatus.READY)
                    throw ApiException.conflict("CANCELLATION_NOT_ALLOWED", "Customers can cancel only before the restaurant marks the order ready");
                o.cancelReason = reason;
                o.cancelledBy = p.role().claim() + ":" + p.id();
            }
            moveLocked(o, target, p.role().claim() + ":" + p.id());
        } finally {
            o.lock.unlock();
        }
        if (target == OrderStatus.READY) dispatch.onOrderReady(o); // async: only enqueues
        hub.publish(o, "status");
        return o;
    }

    private void authorize(Principal p, Order o, OrderStatus target) {
        boolean ok;
        switch (target) {
            case ACCEPTED, READY -> ok = p.isAdmin() || (p.is(Role.RESTAURANT) && o.restaurantId.equals(p.id()));
            case PICKED_UP, DELIVERED -> ok = p.isAdmin() || (p.is(Role.RIDER) && p.id().equals(o.riderId));
            case CANCELLED -> ok = p.isAdmin() || (p.is(Role.RESTAURANT) && o.restaurantId.equals(p.id()))
                    || (p.is(Role.CUSTOMER) && o.customerId.equals(p.id()));
            default -> ok = false;
        }
        if (!ok) throw ApiException.forbidden("Role '" + p.role().claim() + "' may not set status " + target + " on this order");
    }

    private ApiException illegal(OrderStatus from, OrderStatus to) {
        ApiException e = ApiException.conflict("ILLEGAL_TRANSITION", "Cannot move order from " + from + " to " + to);
        e.detailMap(Json.map("from", from, "to", to, "allowed", from.next()));
        return e;
    }

    /** Caller holds o.lock. */
    private void moveLocked(Order o, OrderStatus target, String by) {
        long now = System.currentTimeMillis();
        o.status = target;
        o.updatedAt = now;
        o.history.add(new Order.StatusChange(target, now, by));
        switch (target) {
            case ACCEPTED -> o.acceptedAt = now;
            case READY -> o.readyAt = now;
            case PICKED_UP -> o.pickedUpAt = now;
            case DELIVERED -> o.deliveredAt = now;
            case CANCELLED -> {
                o.cancelledAt = now;
                if (o.paymentStatus == PaymentStatus.PAID) o.refundStatus = "REFUND_PENDING";
            }
            default -> { }
        }
        if (target.terminal()) dispatch.onOrderTerminal(o); // releases offer + rider slot (order.lock -> rider.lock)
    }

    // ================================================================= payments
    public Order beginPayment(Principal p, String orderId) {
        Order o = getFor(p, orderId);
        o.lock.lock();
        try {
            if (o.paymentStatus == PaymentStatus.PAID) throw ApiException.conflict("ALREADY_PAID", "Order is already paid");
            if (o.status != OrderStatus.PLACED) throw ApiException.conflict("PAYMENT_NOT_ALLOWED", "Order is " + o.status + "; payment is no longer possible");
            o.paymentStatus = PaymentStatus.PROCESSING;
        } finally {
            o.lock.unlock();
        }
        return o;
    }

    /** payment.succeeded: idempotent per order; amount must cover the total; auto-accepts a PLACED order. */
    public PaymentResult applyPayment(String orderId, BigDecimal amount, String paymentId) {
        Order o = get(orderId);
        if (amount.compareTo(o.total) < 0)
            throw new ApiException(422, "AMOUNT_MISMATCH", "Paid amount " + amount.toPlainString() + " is less than order total " + o.total.toPlainString());
        boolean dup = false;
        o.lock.lock();
        try {
            if (o.paymentStatus == PaymentStatus.PAID) {
                dup = true;
            } else {
                long now = System.currentTimeMillis();
                o.paymentStatus = PaymentStatus.PAID;
                o.paymentId = paymentId;
                o.paidAt = now;
                o.updatedAt = now;
                if (o.status == OrderStatus.PLACED) moveLocked(o, OrderStatus.ACCEPTED, "system:payment");
                else if (o.status == OrderStatus.CANCELLED) o.refundStatus = "REFUND_PENDING";
            }
        } finally {
            o.lock.unlock();
        }
        if (!dup) hub.publish(o, "status");
        return new PaymentResult(o, dup);
    }

    public Order applyPaymentFailure(String orderId) {
        Order o = get(orderId);
        o.lock.lock();
        try {
            if (o.paymentStatus != PaymentStatus.PAID) { o.paymentStatus = PaymentStatus.FAILED; o.updatedAt = System.currentTimeMillis(); }
        } finally {
            o.lock.unlock();
        }
        hub.publish(o, "status");
        return o;
    }

    // ================================================================= retention
    public void sweep(long retentionMs) {
        long cutoff = System.currentTimeMillis() - retentionMs;
        for (Order o : store.orders.values()) {
            if (o.status.terminal() && o.updatedAt < cutoff) {
                store.orders.remove(o.id);
                Deque<String> c = store.ordersByCustomer.get(o.customerId);
                if (c != null) c.remove(o.id);
                Deque<String> r = store.ordersByRestaurant.get(o.restaurantId);
                if (r != null) r.remove(o.id);
            }
        }
    }
}
