package com.tomato.util;

import java.time.Instant;

public final class Log {
    private Log() {}
    public static void info(String msg) { System.out.println(Instant.now() + " INFO  " + msg); }
    public static void warn(String msg) { System.out.println(Instant.now() + " WARN  " + msg); }
    public static void error(String msg, Throwable t) {
        System.err.println(Instant.now() + " ERROR " + msg + (t == null ? "" : " :: " + t));
        if (t != null) t.printStackTrace();
    }
}
