package com.tomato.domain;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/** Mutations of status/rider/offer fields happen ONLY while holding `lock` (lock order: order -> rider). */
public final class Order {
    public record Item(String name, int quantity, BigDecimal price) {}
    public record StatusChange(OrderStatus status, long at, String by) {}

    public final String id, customerId, restaurantId;
    public final List<Item> items;
    public final BigDecimal total;
    public final double pickupLat, pickupLng, dropLat, dropLng;
    public final long createdAt;
    public final long promisedAt;
    public final String notes;
    public final ReentrantLock lock = new ReentrantLock();

    public volatile OrderStatus status = OrderStatus.PLACED;
    public volatile PaymentStatus paymentStatus = PaymentStatus.PENDING;
    public volatile String paymentId, refundStatus, cancelReason, cancelledBy;
    public volatile String riderId, activeOfferId, batchedWith;
    public volatile long updatedAt, paidAt, acceptedAt, readyAt, assignedAt, pickedUpAt, deliveredAt, cancelledAt, firstOfferAt;

    public final Set<String> excluded = ConcurrentHashMap.newKeySet();  // riders already offered this order
    public final AtomicInteger offersCreated = new AtomicInteger(), offersExpired = new AtomicInteger(), offersDeclined = new AtomicInteger();
    public final List<StatusChange> history = new CopyOnWriteArrayList<>();

    public Order(String id, String customerId, String restaurantId, List<Item> items, BigDecimal total,
                 double pickupLat, double pickupLng, double dropLat, double dropLng, long createdAt, long promisedAt, String notes) {
        this.id = id; this.customerId = customerId; this.restaurantId = restaurantId; this.items = items; this.total = total;
        this.pickupLat = pickupLat; this.pickupLng = pickupLng; this.dropLat = dropLat; this.dropLng = dropLng;
        this.createdAt = createdAt; this.promisedAt = promisedAt; this.notes = notes;
        this.updatedAt = createdAt;
        this.history.add(new StatusChange(OrderStatus.PLACED, createdAt, "customer:" + customerId));
    }
}
