package com.tomato.domain;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Rider runtime state. LOCK ORDER (system-wide, prevents deadlock): order.lock -> rider.lock.
 * `assigned` and `pending` are guarded by `lock`; `load` and `active` are published snapshots for lock-free reads.
 */
public final class Rider {
    public final String id;
    public final int capacity;
    public final ReentrantLock lock = new ReentrantLock();

    public volatile double lat = Double.NaN, lng = Double.NaN;
    public volatile long lastSeenMs;
    public volatile boolean online;
    public volatile double speedKmh;
    public final AtomicLong pings = new AtomicLong();

    // guarded by lock
    public final Set<String> assigned = new LinkedHashSet<>();   // accepted, not yet delivered/cancelled
    public final Set<String> pending = new LinkedHashSet<>();    // outstanding offers (they RESERVE capacity)
    private double prevLat = Double.NaN, prevLng = Double.NaN;
    private long prevMs;

    public volatile int load;                    // assigned + pending
    public volatile String[] active = new String[0]; // assigned order ids snapshot

    public Rider(String id, int capacity, double defaultSpeed) {
        this.id = id; this.capacity = capacity; this.speedKmh = defaultSpeed;
    }

    public boolean hasLocation() { return !Double.isNaN(lat); }

    /** Call with lock held. */
    public void refresh() {
        load = assigned.size() + pending.size();
        active = assigned.toArray(new String[0]);
    }

    /** Records a ping and updates the smoothed speed estimate. Takes the rider lock briefly. */
    public void recordPing(double newLat, double newLng, long nowMs, double distKmFromPrev) {
        lock.lock();
        try {
            if (!Double.isNaN(prevLat) && nowMs - prevMs >= 1000) {
                double v = distKmFromPrev / ((nowMs - prevMs) / 3_600_000.0);
                if (v >= 4 && v <= 70) speedKmh = 0.7 * speedKmh + 0.3 * v;
            }
            prevLat = newLat; prevLng = newLng; prevMs = nowMs;
            lat = newLat; lng = newLng; lastSeenMs = nowMs; online = true;
        } finally {
            lock.unlock();
        }
        pings.incrementAndGet();
    }

    public double prevLat() { return prevLat; }
    public double prevLng() { return prevLng; }
}
