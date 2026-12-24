package com.tomato.api;

import com.tomato.App;
import com.tomato.auth.Principal;
import com.tomato.auth.Role;
import com.tomato.dispatch.DispatchService;
import com.tomato.domain.Offer;
import com.tomato.http.ApiException;
import com.tomato.http.Res;
import com.tomato.http.Router;
import com.tomato.util.Json;

import java.util.Map;
import java.util.Set;

public final class RiderRoutes {
    private RiderRoutes() {}

    private static final Set<Role> RIDER_OR_ADMIN = Role.of(Role.RIDER, Role.ADMIN);

    private static void self(Principal p, String riderId) {
        if (p.is(Role.RIDER) && !p.id().equals(riderId)) throw ApiException.forbidden("Riders can only act on their own account");
    }

    public static void register(Router r, App app) {
        r.post("/api/riders/:id/location", RIDER_OR_ADMIN, req -> {
            self(req.principal, req.param("id"));
            return Res.ok(app.riders.ping(req.param("id"), req.json()));
        }).tag("Riders").summary("Location ping (send every ~5s; silent for 60s => offline)")
          .body(Json.map("lat", 12.9716, "lng", 77.5946));

        r.get("/api/riders/:id/offers", RIDER_OR_ADMIN, req -> {
            self(req.principal, req.param("id"));
            return Res.ok(Json.map("offers", app.riders.pendingOffers(req.param("id"))));
        }).tag("Riders").summary("My pending dispatch offers");

        r.post("/api/riders/:id/offers/:offerId/accept", RIDER_OR_ADMIN, req -> {
            self(req.principal, req.param("id"));
            DispatchService.Accepted a = app.dispatch.accept(req.param("id"), req.param("offerId"));
            return Res.ok(Json.map("offer_id", a.offer().id, "order_id", a.order().id, "rider_id", a.offer().riderId,
                    "status", "ACCEPTED", "newly_assigned", a.newlyAssigned(), "order", app.orders.view(a.order())));
        }).tag("Riders").summary("Accept an offer (atomic: one winner per order, capacity enforced)")
          .desc("200 on success (repeating the accept is idempotent). 409 if the offer expired (30s), was reassigned, or the rider is at capacity. "
                  + "404 if the offer does not belong to this rider.");

        r.post("/api/riders/:id/offers/:offerId/decline", RIDER_OR_ADMIN, req -> {
            self(req.principal, req.param("id"));
            Offer f = app.dispatch.decline(req.param("id"), req.param("offerId"));
            return Res.ok(Json.map("offer_id", f.id, "order_id", f.orderId, "status", f.state));
        }).tag("Riders").summary("Decline an offer (it moves to the next rider immediately)");

        r.get("/api/riders/:id", RIDER_OR_ADMIN, req -> {
            self(req.principal, req.param("id"));
            return Res.ok(app.riders.view(app.riders.get(req.param("id"))));
        }).tag("Riders").summary("Rider state (online, location, load, active orders)");

        r.get("/api/riders/:id/route", RIDER_OR_ADMIN, req -> {
            self(req.principal, req.param("id"));
            return Res.ok(app.riders.route(app.riders.get(req.param("id"))));
        }).tag("Riders").summary("Planned stop order for batched orders (pickups before their drop-offs)");
    }
}
