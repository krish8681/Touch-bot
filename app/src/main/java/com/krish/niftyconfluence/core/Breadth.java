package com.krish.niftyconfluence.core;

import java.util.LinkedHashMap;
import java.util.Map;

/** Market breadth: how many NIFTY 50 stocks trade above yesterday's close. */
public final class Breadth {
    private final Map<String, String> symbols = new LinkedHashMap<>();   // securityId → symbol
    private final Map<String, double[]> px = new LinkedHashMap<>();      // securityId → {prevClose, ltp}

    public void setStocks(Map<String, String> idToSymbol) {
        symbols.clear();
        symbols.putAll(idToSymbol);
        px.keySet().retainAll(symbols.keySet());
        for (String id : symbols.keySet()) if (!px.containsKey(id)) px.put(id, new double[2]);
    }

    public boolean has(String id) { return symbols.containsKey(id); }
    public Map<String, String> stocks() { return symbols; }

    public void onPrevClose(String id, double prevClose) {
        double[] p = px.get(id);
        if (p != null && prevClose > 0) p[0] = prevClose;
    }

    /** Seed previous close only if the feed has not given one yet. */
    public void seedPrevClose(String id, double prevClose) {
        double[] p = px.get(id);
        if (p != null && p[0] <= 0 && prevClose > 0) p[0] = prevClose;
    }

    public void onLtp(String id, double ltp) {
        double[] p = px.get(id);
        if (p != null && ltp > 0) p[1] = ltp;
    }

    public int total() { return symbols.size(); }

    public boolean hasPrevClose(String id) {
        double[] p = px.get(id);
        return p != null && p[0] > 0;
    }

    /** Stocks with both a previous close and a live price. */
    public int known() {
        int n = 0;
        for (double[] p : px.values()) if (p[0] > 0 && p[1] > 0) n++;
        return n;
    }

    public int up() {
        int n = 0;
        for (double[] p : px.values()) if (p[0] > 0 && p[1] > p[0]) n++;
        return n;
    }

    public int down() {
        int n = 0;
        for (double[] p : px.values()) if (p[0] > 0 && p[1] > 0 && p[1] < p[0]) n++;
        return n;
    }

    /** Share of known stocks that are up (0–1). NaN until at least 60% of the list is priced. */
    public double upShare() {
        int k = known();
        if (k == 0 || k < 0.6 * Math.max(1, total())) return Double.NaN;
        return (double) up() / k;
    }
}
