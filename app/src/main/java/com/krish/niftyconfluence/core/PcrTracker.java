package com.krish.niftyconfluence.core;

import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;

/** Put-call ratio (put OI ÷ call OI near NIFTY) and how it moved over the last 15 minutes. */
public final class PcrTracker {
    private final TreeMap<Long, Double> history = new TreeMap<>();   // minute → PCR
    private final double band;

    public PcrTracker(double bandPoints) { this.band = bandPoints; }

    public static double compute(Collection<OptionQuote> quotes, String expiry, double spot, double band) {
        if (spot <= 0 || expiry == null || expiry.isEmpty()) return 0;
        double put = 0, call = 0;
        for (OptionQuote q : quotes) {
            if (!expiry.equals(q.expiry) || q.oi <= 0 || Math.abs(q.strike - spot) > band) continue;
            if (q.right == OptionQuote.Right.PE) put += q.oi; else call += q.oi;
        }
        return call <= 0 ? 0 : put / call;
    }

    /** Record the current PCR once per minute. */
    public double sample(long now, Collection<OptionQuote> quotes, String expiry, double spot) {
        double p = compute(quotes, expiry, spot, band);
        if (p <= 0) return p;
        long minute = now - Math.floorMod(now, 60_000L);
        history.put(minute, p);
        while (history.size() > 400) history.pollFirstEntry();
        return p;
    }

    public double latest() { return history.isEmpty() ? 0 : history.lastEntry().getValue(); }

    /** PCR now minus PCR about 15 minutes ago (NaN with less than 10 minutes of data). */
    public double change15(long now) {
        if (history.isEmpty()) return Double.NaN;
        Map.Entry<Long, Double> last = history.lastEntry();
        Map.Entry<Long, Double> then = history.floorEntry(last.getKey() - 15 * 60_000L);
        if (then == null) {
            then = history.firstEntry();
            if (last.getKey() - then.getKey() < 10 * 60_000L) return Double.NaN;
        }
        return last.getValue() - then.getValue();
    }

    public void clear() { history.clear(); }
}
