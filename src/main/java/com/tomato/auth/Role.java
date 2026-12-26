package com.tomato.auth;

import java.util.EnumSet;
import java.util.Set;

public enum Role {
    CUSTOMER, RESTAURANT, RIDER, ADMIN;

    public String claim() { return name().toLowerCase(); }

    public static Role parse(String s) {
        if (s == null) return null;
        try { return Role.valueOf(s.trim().toUpperCase()); } catch (IllegalArgumentException e) { return null; }
    }

    public static Set<Role> of(Role first, Role... rest) { return EnumSet.of(first, rest); }
    public static Set<Role> any() { return EnumSet.allOf(Role.class); }
}
