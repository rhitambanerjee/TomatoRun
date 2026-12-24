package com.tomato.geo;

public final class Geo {
    private static final double R = 6371.0088;
    private Geo() {}

    public static double km(double lat1, double lng1, double lat2, double lng2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1, dl = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * R * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    public static boolean validLat(double v) { return v >= -90 && v <= 90; }
    public static boolean validLng(double v) { return v >= -180 && v <= 180; }
}
