package com.tomato.auth;

public record Principal(String id, Role role) {
    public boolean is(Role r) { return role == r; }
    public boolean isAdmin() { return role == Role.ADMIN; }
}
