package com.tomato.api;

import com.tomato.App;
import com.tomato.auth.AuthService;
import com.tomato.auth.Role;
import com.tomato.domain.Account;
import com.tomato.geo.Geo;
import com.tomato.http.ApiException;
import com.tomato.http.Body;
import com.tomato.http.Res;
import com.tomato.http.Router;
import com.tomato.util.Json;

import java.util.List;

public final class AuthRoutes {
    private AuthRoutes() {}

    public static void register(Router r, App app) {
        r.post("/api/auth/register", null, req -> {
            Body b = req.json();
            Role role = Role.parse(b.string("role", true, 20));
            if (role == null || role == Role.ADMIN) throw ApiException.invalid("role", "must be one of customer, restaurant, rider");
            String name = b.string("name", true, 100);
            String email = b.string("email", true, 200);
            AuthService.requireEmail(email);
            String pw = b.string("password", true, 200);
            if (pw.length() < 8) throw ApiException.invalid("password", "must be at least 8 characters");
            double lat = Double.NaN, lng = Double.NaN;
            Body loc = b.obj("location", role == Role.RESTAURANT);
            if (loc != null) {
                lat = loc.number("lat", true, -90, 90);
                lng = loc.number("lng", true, -180, 180);
            }
            int cap = b.integer("capacity", false, 1, 10, app.cfg.defaultRiderCapacity);
            Account a = app.auth.register(role, name, email, pw, lat, lng, cap);
            return Res.created(app.auth.accountView(a, app.auth.token(a, AuthService.LOGIN_TTL_SECONDS), AuthService.LOGIN_TTL_SECONDS));
        }).tag("Auth").summary("Register a customer, restaurant or rider")
          .body(Json.map("role", "customer", "name", "Asha", "email", "asha@example.com", "password", "s3cretpass!",
                  "location", Json.map("lat", 12.9716, "lng", 77.5946)));

        r.post("/api/auth/login", null, req -> {
            Body b = req.json();
            Account a = app.auth.login(b.string("email", true, 200), b.string("password", true, 200));
            return Res.ok(app.auth.accountView(a, app.auth.token(a, AuthService.LOGIN_TTL_SECONDS), AuthService.LOGIN_TTL_SECONDS));
        }).tag("Auth").summary("Log in and receive a JWT").body(Json.map("email", "asha@example.com", "password", "s3cretpass!"));

        r.get("/api/auth/me", Role.any(), req ->
                Res.ok(app.auth.accountView(app.store.accounts.get(req.principal.id()), null, 0))
        ).tag("Auth").summary("Who am I");
    }
}
