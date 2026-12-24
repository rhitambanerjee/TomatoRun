package com.tomato.http;

import java.util.LinkedHashMap;
import java.util.Map;

public final class Res {
    public final int status;
    public final Object body;
    public final String contentType;
    public final StreamBody stream;
    public final Map<String, String> headers = new LinkedHashMap<>();

    private Res(int status, Object body, String contentType, StreamBody stream) {
        this.status = status; this.body = body; this.contentType = contentType; this.stream = stream;
    }

    public static Res json(int status, Object body) { return new Res(status, body, "application/json; charset=utf-8", null); }
    public static Res ok(Object body) { return json(200, body); }
    public static Res created(Object body) { return json(201, body); }
    public static Res accepted(Object body) { return json(202, body); }
    public static Res html(String html) { return new Res(200, html, "text/html; charset=utf-8", null); }
    public static Res stream(StreamBody s) { return new Res(200, null, "text/event-stream; charset=utf-8", s); }
    public Res header(String k, String v) { headers.put(k, v); return this; }
}
