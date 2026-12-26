package com.tomato.http;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Typed, validating accessor over a parsed JSON object. */
public final class Body {
    private final Map<String, Object> m;

    @SuppressWarnings("unchecked")
    public Body(Object parsed) {
        if (!(parsed instanceof Map)) throw ApiException.badRequest("INVALID_BODY", "Request body must be a JSON object");
        this.m = (Map<String, Object>) parsed;
    }

    public static Body empty() { return new Body(Collections.emptyMap()); }

    public Map<String, Object> map() { return m; }
    public boolean has(String k) { return m.containsKey(k) && m.get(k) != null; }
    public Object raw(String k) { return m.get(k); }

    /** First present key among aliases (accepts snake_case and camelCase spellings). */
    public String firstKey(String... keys) {
        for (String k : keys) if (has(k)) return k;
        return null;
    }

    public String string(String k, boolean required, int maxLen) {
        Object v = m.get(k);
        if (v == null) {
            if (required) throw ApiException.invalid(k, "is required");
            return null;
        }
        if (!(v instanceof String s)) throw ApiException.invalid(k, "must be a string");
        s = s.trim();
        if (required && s.isEmpty()) throw ApiException.invalid(k, "must not be empty");
        if (s.length() > maxLen) throw ApiException.invalid(k, "must be at most " + maxLen + " characters");
        return s;
    }

    public double number(String k, boolean required, double min, double max) {
        Object v = m.get(k);
        if (v == null) {
            if (required) throw ApiException.invalid(k, "is required");
            return Double.NaN;
        }
        if (!(v instanceof Number n)) throw ApiException.invalid(k, "must be a number");
        double d = n.doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d) || d < min || d > max)
            throw ApiException.invalid(k, "must be between " + min + " and " + max);
        return d;
    }

    public int integer(String k, boolean required, int min, int max, int dflt) {
        Object v = m.get(k);
        if (v == null) {
            if (required) throw ApiException.invalid(k, "is required");
            return dflt;
        }
        if (!(v instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue()))
            throw ApiException.invalid(k, "must be an integer");
        long l = n.longValue();
        if (l < min || l > max) throw ApiException.invalid(k, "must be between " + min + " and " + max);
        return (int) l;
    }

    public Body obj(String k, boolean required) {
        Object v = m.get(k);
        if (v == null) {
            if (required) throw ApiException.invalid(k, "is required");
            return null;
        }
        if (!(v instanceof Map)) throw ApiException.invalid(k, "must be an object");
        return new Body(v);
    }

    @SuppressWarnings("unchecked")
    public List<Object> list(String k, boolean required) {
        Object v = m.get(k);
        if (v == null) {
            if (required) throw ApiException.invalid(k, "is required");
            return null;
        }
        if (!(v instanceof List)) throw ApiException.invalid(k, "must be an array");
        return new ArrayList<>((List<Object>) v);
    }

    public static BigDecimal money(Object v, String field) {
        if (!(v instanceof Number n)) throw ApiException.invalid(field, "must be a number");
        BigDecimal b = (n instanceof Long || n instanceof Integer) ? BigDecimal.valueOf(n.longValue()) : BigDecimal.valueOf(n.doubleValue());
        return b.setScale(2, java.math.RoundingMode.HALF_UP);
    }
}
