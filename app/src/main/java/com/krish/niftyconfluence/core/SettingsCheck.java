package com.krish.niftyconfluence.core;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Checks every number on the Settings screen before anything is saved. v1.2 saved box by box,
 * so one bad box left the boxes above it saved and the rest not. Now it is all or nothing.
 */
public final class SettingsCheck {
    /** key → {min, max} */
    public static final Map<String, double[]> LIMITS = new LinkedHashMap<>();
    static {
        LIMITS.put("capital", new double[]{10_000, 1e8});
        LIMITS.put("risk_per_trade", new double[]{500, 200_000});
        LIMITS.put("daily_loss", new double[]{500, 1e6});
        LIMITS.put("max_trades", new double[]{1, 20});
        LIMITS.put("max_consec_losses", new double[]{1, 10});
        LIMITS.put("full_score", new double[]{1, 10});
        LIMITS.put("half_score", new double[]{1, 10});
        LIMITS.put("vix_spread", new double[]{5, 80});
        LIMITS.put("time_stop_min", new double[]{2, 120});
        LIMITS.put("lot_size", new double[]{1, 5000});
        LIMITS.put("max_lots", new double[]{1, 100});
    }

    private static final Map<String, String> NAMES = new LinkedHashMap<>();
    static {
        NAMES.put("capital", "Capital");
        NAMES.put("risk_per_trade", "Max loss per trade");
        NAMES.put("daily_loss", "Daily loss limit");
        NAMES.put("max_trades", "Max trades per day");
        NAMES.put("max_consec_losses", "Losses in a row");
        NAMES.put("full_score", "Score for full size");
        NAMES.put("half_score", "Score for half size");
        NAMES.put("vix_spread", "VIX level for a debit spread");
        NAMES.put("time_stop_min", "Time stop minutes");
        NAMES.put("lot_size", "Lot size");
        NAMES.put("max_lots", "Max lots per trade");
    }

    private SettingsCheck() {}

    /**
     * Parse and check all boxes. Returns the numbers to save, or throws IllegalArgumentException
     * with a plain message naming the first bad box. Nothing is saved by this method.
     */
    public static Map<String, Double> numbers(Map<String, String> raw) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (Map.Entry<String, double[]> e : LIMITS.entrySet()) {
            String key = e.getKey();
            String name = NAMES.get(key);
            String s = raw.get(key);
            s = s == null ? "" : s.trim().replace(",", "");
            double v;
            try { v = Double.parseDouble(s); } catch (NumberFormatException ex) {
                throw new IllegalArgumentException(name + ": not a number (" + (s.isEmpty() ? "empty" : s) + "). Nothing was saved.");
            }
            double min = e.getValue()[0], max = e.getValue()[1];
            if (Double.isNaN(v) || v < min || v > max)
                throw new IllegalArgumentException(name + " must be between " + num(min) + " and " + num(max) + ". Nothing was saved.");
            out.put(key, v);
        }
        if (out.get("half_score") > out.get("full_score"))
            throw new IllegalArgumentException("Score for half size must not be above the score for full size. Nothing was saved.");
        return out;
    }

    private static String num(double v) {
        return v == Math.rint(v) ? String.format(Locale.US, "%,.0f", v) : String.valueOf(v);
    }
}
