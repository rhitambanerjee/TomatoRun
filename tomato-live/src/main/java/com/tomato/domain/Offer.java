package com.tomato.domain;

public final class Offer {
    public enum State { PENDING, ACCEPTED, EXPIRED, DECLINED, CANCELLED }

    public final String id, orderId, riderId;
    public final long createdAt, expiresAt;
    public final double distanceKm;
    public final String batchWith;
    public volatile State state = State.PENDING;
    public volatile String reason;
    public volatile long resolvedAt;

    public Offer(String id, String orderId, String riderId, long createdAt, long expiresAt, double distanceKm, String batchWith) {
        this.id = id; this.orderId = orderId; this.riderId = riderId;
        this.createdAt = createdAt; this.expiresAt = expiresAt; this.distanceKm = distanceKm; this.batchWith = batchWith;
    }
}
