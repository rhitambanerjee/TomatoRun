package com.tomato.auth;

import com.tomato.http.ApiException;
import com.tomato.util.Json;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;

/** HS256 JWT. Rejects any other algorithm (including "none"), expired tokens and foreign issuers. */
public final class Jwt {
    private static final String ISSUER = "tomato-live";
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();
    private final byte[] key;

    public Jwt(String secret) { this.key = secret.getBytes(StandardCharsets.UTF_8); }

    public String sign(String subject, Role role, long ttlSeconds) {
        long now = System.currentTimeMillis() / 1000;
        String header = B64.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = B64.encodeToString(Json.stringify(Json.map(
                "sub", subject, "role", role.claim(), "iss", ISSUER, "iat", now, "exp", now + ttlSeconds))
                .getBytes(StandardCharsets.UTF_8));
        String signingInput = header + "." + payload;
        return signingInput + "." + B64.encodeToString(hmac(signingInput.getBytes(StandardCharsets.UTF_8)));
    }

    public Principal verify(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) throw ApiException.unauthorized("Malformed token");
            Object h = Json.parse(new String(B64D.decode(parts[0]), StandardCharsets.UTF_8));
            if (!(h instanceof Map<?, ?> hm) || !"HS256".equals(hm.get("alg")))
                throw ApiException.unauthorized("Unsupported token algorithm");
            byte[] expected = hmac((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
            byte[] given = B64D.decode(parts[2]);
            if (!MessageDigest.isEqual(expected, given)) throw ApiException.unauthorized("Invalid token signature");
            Object p = Json.parse(new String(B64D.decode(parts[1]), StandardCharsets.UTF_8));
            if (!(p instanceof Map<?, ?> pm)) throw ApiException.unauthorized("Malformed token");
            if (!ISSUER.equals(pm.get("iss"))) throw ApiException.unauthorized("Invalid token issuer");
            Object exp = pm.get("exp");
            if (!(exp instanceof Number en) || en.longValue() < System.currentTimeMillis() / 1000)
                throw ApiException.unauthorized("Token expired");
            Role role = Role.parse(String.valueOf(pm.get("role")));
            Object sub = pm.get("sub");
            if (role == null || !(sub instanceof String ss) || ss.isEmpty()) throw ApiException.unauthorized("Malformed token");
            return new Principal(ss, role);
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            throw ApiException.unauthorized("Malformed token");
        }
    }

    private byte[] hmac(byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
