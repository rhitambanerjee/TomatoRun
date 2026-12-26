package com.tomato.util;

import java.security.SecureRandom;
import java.util.HexFormat;

public final class Ids {
    private static final SecureRandom RND = new SecureRandom();
    private Ids() {}

    public static String newId(String prefix) {
        byte[] b = new byte[10];
        RND.nextBytes(b);
        return prefix + "_" + HexFormat.of().formatHex(b);
    }

    public static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        RND.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }
}
