package com.tomato.auth;

import com.tomato.Config;
import com.tomato.domain.Account;
import com.tomato.domain.Rider;
import com.tomato.http.ApiException;
import com.tomato.store.Store;
import com.tomato.util.Ids;
import com.tomato.util.Log;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

public final class AuthService {
    public static final long LOGIN_TTL_SECONDS = 12 * 3600L;
    public static final long EVAL_TTL_SECONDS = 7 * 24 * 3600L;
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    private final Store store;
    private final Config cfg;
    private final Jwt jwt;

    public AuthService(Store store, Config cfg) {
        this.store = store; this.cfg = cfg; this.jwt = new Jwt(cfg.jwtSecret);
    }

    public Principal authenticate(String token) {
        Principal p = jwt.verify(token);
        if (!store.accounts.containsKey(p.id())) throw ApiException.unauthorized("Account no longer exists");
        return p;
    }

    public String token(Account a, long ttlSeconds) { return jwt.sign(a.id, a.role, ttlSeconds); }

    public Account register(Role role, String name, String email, String password, double lat, double lng, int capacity) {
        if (role == Role.ADMIN) throw ApiException.forbidden("Admin accounts cannot be self-registered");
        String key = email.toLowerCase();
        Account a = new Account(Ids.newId(prefix(role)), role, name, key, Passwords.hash(password));
        if (store.emailIndex.putIfAbsent(key, a.id) != null)
            throw new ApiException(409, "EMAIL_TAKEN", "An account with this email already exists");
        a.lat = lat; a.lng = lng;
        store.accounts.put(a.id, a);
        if (role == Role.RIDER) store.riders.put(a.id, new Rider(a.id, capacity, cfg.defaultSpeedKmh));
        return a;
    }

    /** Test/eval actors: no credentials, JWT only. */
    public Account createActor(Role role, String name, double lat, double lng, int capacity) {
        Account a = new Account(Ids.newId(prefix(role)), role, name, null, null);
        a.lat = lat; a.lng = lng;
        store.accounts.put(a.id, a);
        if (role == Role.RIDER) store.riders.put(a.id, new Rider(a.id, capacity, cfg.defaultSpeedKmh));
        return a;
    }

    public Account login(String email, String password) {
        String id = store.emailIndex.get(email.toLowerCase());
        Account a = id == null ? null : store.accounts.get(id);
        // same error for unknown email and wrong password: no account enumeration
        if (a == null || a.passwordHash == null || !Passwords.verify(password, a.passwordHash))
            throw ApiException.unauthorized("Invalid email or password");
        return a;
    }

    public void seedAdmin() {
        String key = cfg.adminEmail.toLowerCase();
        String existingId = store.emailIndex.get(key);
        if (existingId != null) {
            Account existing = store.accounts.get(existingId);
            if (existing != null && existing.role == Role.ADMIN) {
                Log.info("admin account loaded: " + cfg.adminEmail);
                return;
            }
        }
        String pw = cfg.adminPassword;
        boolean generated = false;
        if (pw == null) { pw = Ids.randomHex(8); generated = true; }
        Account a = new Account(Ids.newId("adm"), Role.ADMIN, "Admin", key, Passwords.hash(pw));
        store.emailIndex.put(key, a.id);
        store.accounts.put(a.id, a);
        Log.info("admin account ready: " + cfg.adminEmail + (generated ? " (generated password: " + pw + ")" : ""));
    }

    public static void requireEmail(String email) {
        if (!EMAIL.matcher(email).matches()) throw ApiException.invalid("email", "must be a valid email address");
    }

    public Map<String, Object> accountView(Account a, String token, long ttl) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.id);
        m.put("role", a.role.claim());
        m.put("name", a.name);
        if (a.email != null) m.put("email", a.email);
        if (a.hasLocation()) m.put("location", com.tomato.util.Json.map("lat", a.lat, "lng", a.lng));
        Rider r = store.riders.get(a.id);
        if (r != null) m.put("capacity", r.capacity);
        if (token != null) { m.put("token", token); m.put("expires_in", ttl); }
        return m;
    }

    private static String prefix(Role r) {
        return switch (r) { case CUSTOMER -> "cus"; case RESTAURANT -> "res"; case RIDER -> "rdr"; case ADMIN -> "adm"; };
    }
}
