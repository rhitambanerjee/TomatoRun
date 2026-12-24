package com.tomato.support;

import com.tomato.Config;
import com.tomato.domain.*;
import com.tomato.store.Store;
import com.tomato.tracking.Eta;
import com.tomato.util.Json;

import java.util.*;

/**
 * Deterministic delay classifier used both by support answers and by the ops report. It looks at how long each
 * stage actually took (from real timestamps) against a per-stage SLA and ranks the overruns.
 */
public final class DelayAnalyzer {
    public static final long PAYMENT_SLA = 120, DISPATCH_SLA = 60, PICKUP_SLA = 600;

    public record Reason(String code, long overrunSeconds, String detail) {}
    public record Analysis(String orderId, OrderStatus status, boolean late, long lateBySeconds, String primary,
                           List<Reason> reasons, Map<String, Object> stageSeconds, String waitingOn) {
        public Map<String, Object> toMap() {
            List<Map<String, Object>> rs = new ArrayList<>();
            for (Reason r : reasons) rs.add(Json.map("code", r.code(), "overrun_seconds", r.overrunSeconds(), "detail", r.detail()));
            return Json.map("order_id", orderId, "status", status, "late", late, "late_by_seconds", lateBySeconds,
                    "primary_reason", primary, "reasons", rs, "stage_seconds", stageSeconds, "waiting_on", waitingOn);
        }
    }

    private final Store store;
    private final Config cfg;
    private final Eta eta;

    public DelayAnalyzer(Store store, Config cfg, Eta eta) { this.store = store; this.cfg = cfg; this.eta = eta; }

    public Analysis analyze(Order o) {
        long now = System.currentTimeMillis();
        Map<String, Object> stages = new LinkedHashMap<>();
        List<Reason> reasons = new ArrayList<>();

        long payment = o.paidAt > 0 ? (o.paidAt - o.createdAt) : (o.status == OrderStatus.PLACED ? now - o.createdAt : 0);
        long prep = o.acceptedAt > 0 ? ((o.readyAt > 0 ? o.readyAt : (o.status == OrderStatus.ACCEPTED ? now : o.acceptedAt)) - o.acceptedAt) : 0;
        long dispatch = o.readyAt > 0 ? ((o.assignedAt > 0 ? o.assignedAt : (o.status == OrderStatus.READY ? now : o.readyAt)) - o.readyAt) : 0;
        long pickup = o.assignedAt > 0 ? ((o.pickedUpAt > 0 ? o.pickedUpAt : (o.status == OrderStatus.READY ? now : o.assignedAt)) - o.assignedAt) : 0;
        long transit = o.pickedUpAt > 0 ? ((o.deliveredAt > 0 ? o.deliveredAt : (o.status == OrderStatus.PICKED_UP ? now : o.pickedUpAt)) - o.pickedUpAt) : 0;
        stages.put("payment", payment / 1000);
        stages.put("restaurant_prep", prep / 1000);
        stages.put("finding_rider", dispatch / 1000);
        stages.put("rider_to_restaurant", pickup / 1000);
        stages.put("in_transit", transit / 1000);

        boolean cancelled = o.status == OrderStatus.CANCELLED;
        if (!cancelled) {
            long over = payment / 1000 - PAYMENT_SLA;
            if (o.paymentStatus != PaymentStatus.PAID && over > 0)
                reasons.add(new Reason("PAYMENT_PENDING", over, "payment not confirmed after " + payment / 1000 + "s"));
            over = prep / 1000 - cfg.defaultPrepSeconds;
            if (over > 0) reasons.add(new Reason("RESTAURANT_PREP_DELAY", over, "restaurant took " + prep / 1000 + "s to prepare the order"));
            over = dispatch / 1000 - DISPATCH_SLA;
            if (over > 0) {
                int lost = o.offersExpired.get() + o.offersDeclined.get();
                if (lost > 0) reasons.add(new Reason("RIDER_NOT_RESPONDING", over, lost + " rider offer(s) expired or were declined before one was accepted"));
                else reasons.add(new Reason("NO_RIDER_AVAILABLE", over, "no free rider nearby for " + dispatch / 1000 + "s"));
            }
            over = pickup / 1000 - PICKUP_SLA;
            if (over > 0) reasons.add(new Reason("RIDER_SLOW_TO_PICKUP", over, "rider took " + pickup / 1000 + "s to reach the restaurant"));
            double expectedTransit = eta.legSeconds(o.pickupLat, o.pickupLng, o.dropLat, o.dropLng, cfg.defaultSpeedKmh) * 1.5 + 300;
            over = (long) (transit / 1000 - expectedTransit);
            if (over > 0) reasons.add(new Reason("LONG_DELIVERY_TIME", over, "delivery leg took " + transit / 1000 + "s"));
            Rider r = o.riderId == null ? null : store.riders.get(o.riderId);
            if (r != null && !o.status.terminal() && !r.online)
                reasons.add(new Reason("RIDER_OFFLINE", (now - r.lastSeenMs) / 1000, "assigned rider has not sent a location ping for " + (now - r.lastSeenMs) / 1000 + "s"));
        }
        reasons.sort(Comparator.comparingLong(Reason::overrunSeconds).reversed());

        long end = o.deliveredAt > 0 ? o.deliveredAt : now;
        boolean overdue = !cancelled && end > o.promisedAt;
        long lateBy = overdue ? (end - o.promisedAt) / 1000 : 0;
        boolean late = overdue || !reasons.isEmpty();
        String waitingOn = switch (o.status) {
            case PLACED -> o.paymentStatus == PaymentStatus.PAID ? "restaurant confirmation" : "payment confirmation";
            case ACCEPTED -> "restaurant preparation";
            case READY -> o.riderId == null ? "a rider to accept the order" : "the rider to reach the restaurant";
            case PICKED_UP -> "delivery to the customer";
            case DELIVERED -> "nothing (delivered)";
            case CANCELLED -> "nothing (cancelled)";
        };
        String primary = reasons.isEmpty() ? (overdue ? "OVER_PROMISED_TIME" : "NONE") : reasons.get(0).code();
        return new Analysis(o.id, o.status, late, lateBy, primary, reasons, stages, waitingOn);
    }
}
