package com.tomato.tracking;

import com.tomato.Config;
import com.tomato.domain.Order;
import com.tomato.domain.Rider;
import com.tomato.geo.Geo;
import com.tomato.store.Store;

/**
 * ETA = remaining travel legs at the rider's smoothed live speed (EWMA of ping-to-ping speed, clamped 10..40 km/h),
 * with straight-line distance inflated by a road factor. Before a rider is assigned it falls back to
 * prep/dispatch allowances plus the restaurant->customer leg.
 */
public final class Eta {
    public record Result(long seconds, String phase, Double riderDistanceKm) {
        public boolean known() { return seconds >= 0; }
    }

    private static final int HANDOVER_SECONDS = 60;
    private static final int DISPATCH_ALLOWANCE_SECONDS = 300;
    private final Store store;
    private final Config cfg;

    public Eta(Store store, Config cfg) { this.store = store; this.cfg = cfg; }

    public double legSeconds(double lat1, double lng1, double lat2, double lng2, double speedKmh) {
        return Geo.km(lat1, lng1, lat2, lng2) * cfg.roadFactor / speedKmh * 3600.0;
    }

    public long estimateAtCreation(double pLat, double pLng, double dLat, double dLng) {
        return Math.round(cfg.defaultPrepSeconds + DISPATCH_ALLOWANCE_SECONDS + legSeconds(pLat, pLng, dLat, dLng, cfg.defaultSpeedKmh));
    }

    public Result compute(Order o) {
        Rider r = o.riderId == null ? null : store.riders.get(o.riderId);
        boolean live = r != null && r.hasLocation();
        double speed = r == null ? cfg.defaultSpeedKmh : Math.max(10, Math.min(40, r.speedKmh));
        double leg = legSeconds(o.pickupLat, o.pickupLng, o.dropLat, o.dropLng, speed);
        long now = System.currentTimeMillis();
        switch (o.status) {
            case DELIVERED: return new Result(0, "delivered", null);
            case CANCELLED: return new Result(-1, "cancelled", null);
            case PICKED_UP: {
                if (live) {
                    double km = Geo.km(r.lat, r.lng, o.dropLat, o.dropLng);
                    return new Result(Math.round(km * cfg.roadFactor / speed * 3600.0), "out_for_delivery", km);
                }
                return new Result(Math.round(leg), "out_for_delivery", null);
            }
            case READY: {
                if (live) {
                    double km = Geo.km(r.lat, r.lng, o.pickupLat, o.pickupLng);
                    return new Result(Math.round(km * cfg.roadFactor / speed * 3600.0 + HANDOVER_SECONDS + leg), "rider_heading_to_restaurant", km);
                }
                if (r != null) return new Result(Math.round(HANDOVER_SECONDS + leg), "rider_heading_to_restaurant", null);
                return new Result(Math.round(DISPATCH_ALLOWANCE_SECONDS + leg), "finding_rider", null);
            }
            case ACCEPTED: {
                long since = o.acceptedAt == 0 ? 0 : (now - o.acceptedAt) / 1000;
                long prepLeft = Math.max(60, cfg.defaultPrepSeconds - since);
                return new Result(Math.round(prepLeft + DISPATCH_ALLOWANCE_SECONDS + leg), "preparing", null);
            }
            default:
                return new Result(Math.round(cfg.defaultPrepSeconds + DISPATCH_ALLOWANCE_SECONDS + leg),
                        o.paymentStatus == com.tomato.domain.PaymentStatus.PAID ? "awaiting_restaurant" : "awaiting_payment", null);
        }
    }
}
