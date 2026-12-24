package com.tomato.domain;

import java.util.EnumSet;
import java.util.Set;

public enum OrderStatus {
    PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED;

    /** The ONLY legal moves. Anything else is rejected with 409 ILLEGAL_TRANSITION. */
    public Set<OrderStatus> next() {
        switch (this) {
            case PLACED: return EnumSet.of(ACCEPTED, CANCELLED);
            case ACCEPTED: return EnumSet.of(READY, CANCELLED);
            case READY: return EnumSet.of(PICKED_UP, CANCELLED);
            case PICKED_UP: return EnumSet.of(DELIVERED);
            default: return EnumSet.noneOf(OrderStatus.class);
        }
    }

    public boolean canGo(OrderStatus to) { return next().contains(to); }
    public boolean terminal() { return this == DELIVERED || this == CANCELLED; }

    public static OrderStatus parse(String s) {
        if (s == null) return null;
        try { return valueOf(s.trim().toUpperCase().replace(' ', '_').replace('-', '_')); }
        catch (IllegalArgumentException e) { return null; }
    }
}
