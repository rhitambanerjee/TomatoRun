package com.tomato;

import com.tomato.util.Ids;

/** All tunables, overridable via environment variables. Fields are public so tests can shrink timeouts. */
public final class Config {
    public int port = envInt("PORT", 8080);
    public String jwtSecret = env("JWT_SECRET", null);
    public boolean evalHooks = envBool(false, "EVAL_HOOKS_ENABLED", "EVAL_ENABLED", "ENABLE_EVAL_HOOKS");
    public String webhookSecret = env("WEBHOOK_SECRET", null);
    public boolean webhookSecretGenerated;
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

    /** LLM support mode. Provider is "gemini" (GEMINI_API_KEY / GOOGLE_API_KEY) or "anthropic" (ANTHROPIC_API_KEY); null = rules only. */
    public String llmProvider = null;
    public String llmApiKey = null;
    public String llmModel = null;
    public String llmBaseUrl = env("LLM_BASE_URL", null);

    public int retentionHours = envInt("RETENTION_HOURS", 48);

    public static Config fromEnv() {
        Config c = new Config();
        if (c.jwtSecret == null || c.jwtSecret.isBlank()) c.jwtSecret = Ids.randomHex(32);
        if (c.webhookSecret == null) { c.webhookSecret = "whsec_" + Ids.randomHex(24); c.webhookSecretGenerated = true; } // never a published default
        String gem = env("GEMINI_API_KEY", env("GOOGLE_API_KEY", null)), ant = env("ANTHROPIC_API_KEY", null);
        String want = env("LLM_PROVIDER", null);
        if (gem != null && (want == null || want.equalsIgnoreCase("gemini"))) {
            c.llmProvider = "gemini"; c.llmApiKey = gem; c.llmModel = env("LLM_MODEL", "gemini-3.6-flash");
        } else if (ant != null && (want == null || want.equalsIgnoreCase("anthropic"))) {
            c.llmProvider = "anthropic"; c.llmApiKey = ant; c.llmModel = env("LLM_MODEL", "claude-sonnet-5-5");
        }
        return c;
    }

    // ---------------------------------------------------------------- helpers
    /** Optional `.env` in the working directory (KEY=VALUE per line). Real environment variables always win. */
    private static final java.util.Map<String, String> DOTENV = loadDotenv();

    private static java.util.Map<String, String> loadDotenv() {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        java.nio.file.Path f = java.nio.file.Path.of(".env");
        if (!java.nio.file.Files.isRegularFile(f)) return m;
        try {
            for (String line : java.nio.file.Files.readAllLines(f)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.startsWith("export ")) line = line.substring(7).trim();
                int i = line.indexOf('=');
                if (i <= 0) continue;
                String k = line.substring(0, i).trim(), v = line.substring(i + 1).trim();
                if (v.length() >= 2 && (v.startsWith("\"") && v.endsWith("\"") || v.startsWith("'") && v.endsWith("'"))) v = v.substring(1, v.length() - 1);
                if (!v.isEmpty()) m.put(k, v);
            }
        } catch (java.io.IOException e) {
            System.err.println("could not read .env: " + e);
        }
        return m;
    }

    static String env(String k, String d) {
        String v = System.getenv(k);
        if (v == null || v.isBlank()) v = DOTENV.get(k);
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
