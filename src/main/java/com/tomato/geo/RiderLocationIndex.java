package com.tomato.geo;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory uniform-grid spatial index (~1.1 km cells). A ping is O(1): one map put and, only when the rider
 * crosses a cell border, a set move. A nearest query scans just the cells overlapping the search radius.
 * Same idea as Redis GEO / geohash buckets, without a network hop. Offline riders are removed from the index.
 */
public final class RiderLocationIndex {
    private static final double CELL_DEG = 0.01;
    private final ConcurrentHashMap<Long, Set<String>> cells = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> riderCell = new ConcurrentHashMap<>();

    private static long key(long row, long col) { return row * 100_000L + col; }
    private static long row(double lat) { return (long) Math.floor((lat + 90.0) / CELL_DEG); }
    private static long col(double lng) { return (long) Math.floor((lng + 180.0) / CELL_DEG); }

    public void update(String riderId, double lat, double lng) {
        long c = key(row(lat), col(lng));
        Long old = riderCell.put(riderId, c);
        if (old != null && old == c) return;
        if (old != null) {
            Set<String> s = cells.get(old);
            if (s != null) s.remove(riderId);
        }
        cells.computeIfAbsent(c, k -> ConcurrentHashMap.newKeySet()).add(riderId);
    }

    public void remove(String riderId) {
        Long old = riderCell.remove(riderId);
        if (old != null) {
            Set<String> s = cells.get(old);
            if (s != null) s.remove(riderId);
        }
    }

    /** Rider ids in cells overlapping the radius (caller re-checks the exact distance). */
    public List<String> nearby(double lat, double lng, double radiusKm) {
        double dLat = radiusKm / 111.0;
        double dLng = radiusKm / (111.0 * Math.max(0.05, Math.cos(Math.toRadians(lat))));
        long r0 = row(lat - dLat), r1 = row(lat + dLat), c0 = col(lng - dLng), c1 = col(lng + dLng);
        List<String> out = new ArrayList<>();
        for (long r = r0; r <= r1; r++) {
            for (long c = c0; c <= c1; c++) {
                Set<String> s = cells.get(key(r, c));
                if (s != null) out.addAll(s);
            }
        }
        return out;
    }

    public int size() { return riderCell.size(); }
}
