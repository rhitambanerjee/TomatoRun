package com.tomato.domain;

import com.tomato.auth.Role;

/** Customer, restaurant, rider or admin identity. Restaurants and customers carry a saved location. */
public final class Account {
    public final String id, email, passwordHash;
    public final Role role;
    public volatile String name;
    public volatile double lat = Double.NaN, lng = Double.NaN;
    public final long createdAt;

    public Account(String id, Role role, String name, String email, String passwordHash) {
        this(id, role, name, email, passwordHash, System.currentTimeMillis());
    }

    public Account(String id, Role role, String name, String email, String passwordHash, long createdAt) {
        this.id = id; this.role = role; this.name = name; this.email = email; this.passwordHash = passwordHash;
        this.createdAt = createdAt;
    }

    public boolean hasLocation() { return !Double.isNaN(lat) && !Double.isNaN(lng); }
}
