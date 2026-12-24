package com.tomato;

import com.tomato.util.Ids;

/** All tunables, overridable via environment variables. Fields are public so tests can shrink timeouts. */
public final class Config {
    public int port = envInt("PORT", 8080);
    public String jwtSecret = env("JWT_SECRET", null);
    public boolean evalHooks = envBool(false, "EVAL_HOOKS_ENABLED", "EVAL_ENABLED", "ENABLE_EVAL_HOOKS");
    public String webhookSecret = env("WEBHOOK_SECRET", "whsec_aiopen_r2_test");
    public int webhookToleranceSec = envInt("WEBHOOK_TOLERANCE_SECONDS", 300);

    public int offerTtlSec = envInt("OFFER_TTL_SECONDS", 30);
    public int riderOfflineAfterSec = envInt("RIDER_OFFLINE_AFTER_SECONDS", 60);
    public double dispatchRadiusKm = envDouble("DISPATCH_RADIUS_KM", 5.0);
    public double dispatchMaxRadiusKm = envDouble("DISPATCH_MAX_RADIUS_KM", 12.0);
    public int dispatchTickMs = envInt("DISPATCH_TICK_MS", 1000);
    public int dispatchWorkers = envInt("DISPATCH_WORKERS", 4);
    public int defaultRiderCapacity = envInt("DEFAULT_RIDER_CAPACITY", 2);

    public double defaultSpeedKmh = envDouble("DEFAULT_SPEED_KMH", 20);
    public double roadFactor = envDouble("ROAD_FACTOR", 1.3);
    public int defaultPrepSeconds = envInt("DEFAULT_PREP_SECONDS", 900);
    public int defaultItemPrice = envInt("DEFAULT_ITEM_PRICE", 100);

    public String adminEmail = env("ADMIN_EMAIL", "admin@tomato.local");
    public String adminPassword = env("ADMIN_PASSWORD", null);

    public String paymentWebhookUrl = env("PAYMENT_WEBHOOK_URL", null);
    public int mockPaymentDelayMs = envInt("MOCK_PAYMENT_DELAY_MS", 1500);

    public boolean rateLimitEnabled = envBool(true, "RATE_LIMIT_ENABLED");
    public double rlDefaultRps = envDouble("RL_DEFAULT_RPS", 50), rlDefaultBurst = envDouble("RL_DEFAULT_BURST", 150);
    public double rlOrderRps = envDouble("RL_ORDER_RPS", 20), rlOrderBurst = envDouble("RL_ORDER_BURST", 60);
    public double rlPingRps = envDouble("RL_PING_RPS", 20), rlPingBurst = envDouble("RL_PING_BURST", 40);
    public double rlAuthRps = envDouble("RL_AUTH_RPS", 0.2), rlAuthBurst = envDouble("RL_AUTH_BURST", 10);

    public String llmApiKey = env("ANTHROPIC_API_KEY", null);
    public String llmModel = env("LLM_MODEL", "claude-sonnet-5-5");

    public int retentionHours = envInt("RETENTION_HOURS", 48);
    /** Snapshot file must live on a persistent volume when running in an ephemeral container. */
    public String dataFile = env("DATA_FILE", "data/tomato-live.json");

    public static Config fromEnv() {
        Config c = new Config();
        if (c.jwtSecret == null || c.jwtSecret.isBlank()) c.jwtSecret = Ids.randomHex(32);
        return c;
    }

    // ---------------------------------------------------------------- helpers
    static String env(String k, String d) {
        String v = System.getenv(k);
        return (v == null || v.isBlank()) ? d : v.trim();
    }
    static int envInt(String k, int d) {
        try { return Integer.parseInt(env(k, String.valueOf(d))); } catch (NumberFormatException e) { return d; }
    }
    static double envDouble(String k, double d) {
        try { return Double.parseDouble(env(k, String.valueOf(d))); } catch (NumberFormatException e) { return d; }
    }
    static boolean envBool(boolean d, String... keys) {
        for (String k : keys) {
            String v = env(k, null);
            if (v != null) return v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("yes");
        }
        return d;
    }
}
