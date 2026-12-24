package com.tomato.http;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Every failure surfaces as this exception and is rendered in ONE error format (see Server). */
public class ApiException extends RuntimeException {
    public final int status;
    public final String code;
    public final List<Map<String, Object>> details = new ArrayList<>();
    public final Map<String, String> headers = new LinkedHashMap<>();

    public ApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public ApiException detail(String field, String message) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("field", field);
        d.put("message", message);
        details.add(d);
        return this;
    }

    public ApiException detailMap(Map<String, Object> d) { details.add(d); return this; }

    public static ApiException invalid(String field, String message) {
        return new ApiException(400, "VALIDATION_ERROR", "Invalid request: " + field + " " + message).detail(field, message);
    }
    public static ApiException badRequest(String code, String message) { return new ApiException(400, code, message); }
    public static ApiException unauthorized(String message) { return new ApiException(401, "UNAUTHORIZED", message); }
    public static ApiException forbidden(String message) { return new ApiException(403, "FORBIDDEN", message); }
    public static ApiException notFound(String code, String message) { return new ApiException(404, code, message); }
    public static ApiException conflict(String code, String message) { return new ApiException(409, code, message); }
}
