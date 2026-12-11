package com.krish.niftyconfluence.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the NIFTY futures tape. From each live tick it keeps:
 * VWAP, cumulative delta (buy volume − sell volume), order book imbalance, open interest and
 * 1-minute bars. From history it keeps 5-minute bars (ATR and its 20-day range) and the normal
 * volume for each 5-minute slot of the day (relative volume).
 *
 * Kite/Dhan do not say if a trade was a buy or a sell, so each volume change is classed:
 * price at or above the previous ask = buy, at or below the previous bid = sell, otherwise
 * the tick rule (up = buy, down = sell, same = same as last time).
 *
 * Single-threaded: call from the engine thread only.
 */
public final class FlowTracker {

    public enum OiState { LONG_BUILDUP, SHORT_BUILDUP, SHORT_COVERING, LONG_UNWINDING, NEUTRAL, UNKNOWN }

    /** A closed 1-minute futures bar with the flow numbers at its close. */
    public static final class Bar {
        public final long start;
        public double open, high, low, close, volume;
        public double cumDelta = Double.NaN;   // NaN = bar came from history (no tick data)
        public double oi, vwap = Double.NaN, obi = Double.NaN;

        Bar(long start, double price) {
            this.start = start;
            open = high = low = close = price;
        }
    }

    public interface Sink { void onMinuteClosed(Bar b); }

    private static final int SLOTS = 80;            // 5-min slots from 09:15 (75 to 15:30, room to 15:45)
    private static final long OBI_WINDOW = 30_000;

    private final Config cfg;
    private final Sink sink;

    // ---- today
    private String day = "";
    private final List<Bar> bars = new ArrayList<>();
    private Bar cur;
    private double ltp, atp, bid, ask, oi, lastLtp, cumDelta, sumPv, sumV;
    private int lastDir;
    private long lastVol = -1, lastTickMillis;
    private final Deque<double[]> obiSamples = new ArrayDeque<>();   // {time, ratio}

    // ---- history
    private final List<Candle> histFive = new ArrayList<>();         // before today, oldest first
    private final double[] slotAvgVol = new double[SLOTS];
    private int relVolDays;                                          // history days used for normal volume
    private final List<Double> atrHistory = new ArrayList<>();       // rolling ATR values, last 20 days

    public FlowTracker(Config cfg, Sink sink) {
        this.cfg = cfg;
        this.sink = sink;
    }

    // ================================================================== input

    /**
     * Load history: 5-minute bars of the last ~20 trading days (today's bars are ignored here)
     * and today's 1-minute bars so far (for day high/low and VWAP if the app starts late).
     */
    public void seed(List<Candle> fiveMin, List<Candle> oneMinToday, long now) {
        String today = MarketClock.date(now).toString();
        histFive.clear();
        for (Candle c : fiveMin) if (!MarketClock.date(c.startMillis).toString().equals(today)) histFive.add(c);
        Collections.sort(histFive, (a, b) -> Long.compare(a.startMillis, b.startMillis));
        buildBaselines();
        if (!today.equals(day)) newDay(today);
        if (bars.isEmpty()) {
            List<Candle> sorted = new ArrayList<>(oneMinToday);
            Collections.sort(sorted, (a, b) -> Long.compare(a.startMillis, b.startMillis));
            for (Candle c : sorted) {
                if (!MarketClock.date(c.startMillis).toString().equals(today)) continue;
                if (c.startMillis + 60_000 > now) continue;            // still forming
                Bar b = new Bar(c.startMillis, c.open);
                b.high = c.high; b.low = c.low; b.close = c.close; b.volume = c.volume; b.oi = c.oi;
                double typical = (c.high + c.low + c.close) / 3;
                sumPv += typical * c.volume;
                sumV += c.volume;
                b.vwap = sumV > 0 ? sumPv / sumV : c.close;
                bars.add(b);
                if (c.oi > 0) oi = c.oi;
            }
        }
    }

    /** One live futures tick (Dhan full packet). {@code cumVolume} is the day's total volume. */
    public void onTick(double price, double avgPrice, long cumVolume, long totBuyQty, long totSellQty,
                       double openInterest, double bestBid, double bestAsk, long now) {
        if (price <= 0) return;
        String today = MarketClock.date(now).toString();
        if (!today.equals(day)) newDay(today);
        lastTickMillis = now;
        long dv = lastVol < 0 || cumVolume < lastVol ? 0 : cumVolume - lastVol;
        if (cumVolume > 0) lastVol = cumVolume;

        int dir;
        if (ask > 0 && price >= ask) dir = 1;
        else if (bid > 0 && price <= bid) dir = -1;
        else if (lastLtp > 0 && price > lastLtp) dir = 1;
        else if (lastLtp > 0 && price < lastLtp) dir = -1;
        else dir = lastDir;
        if (dv > 0 && dir != 0) cumDelta += dir * dv;
        if (dir != 0) lastDir = dir;

        ltp = price;
        lastLtp = price;
        if (avgPrice > 0) atp = avgPrice;
        if (openInterest > 0) oi = openInterest;
        if (bestBid > 0) bid = bestBid;
        if (bestAsk > 0) ask = bestAsk;
        if (totBuyQty > 0 && totSellQty > 0) {
            obiSamples.addLast(new double[]{now, (double) totBuyQty / totSellQty});
            while (!obiSamples.isEmpty() && now - obiSamples.peekFirst()[0] > OBI_WINDOW) obiSamples.removeFirst();
        }
        if (!MarketClock.sessionOpen(now)) return;      // pre-open ticks do not make bars
        if (dv > 0) { sumPv += price * dv; sumV += dv; }

        long minute = now - Math.floorMod(now, 60_000L);
        if (cur != null && minute > cur.start) closeBar(now);
        if (cur == null) cur = new Bar(minute, price);
        cur.high = Math.max(cur.high, price);
        cur.low = Math.min(cur.low, price);
        cur.close = price;
        cur.volume += dv;
    }

    /** Close the running minute bar once its minute is over (call about once a second). */
    public void onTimer(long now) {
        if (cur != null && now >= cur.start + 60_000 + 1_500) closeBar(now);
    }

    private void closeBar(long now) {
        Bar b = cur;
        cur = null;
        b.cumDelta = cumDelta;
        b.oi = oi;
        b.vwap = vwap();
        b.obi = obi();
        bars.add(b);
        while (bars.size() > 500) bars.remove(0);
        sink.onMinuteClosed(b);
    }

    private void newDay(String today) {
        day = today;
        bars.clear();
        cur = null;
        cumDelta = 0;
        sumPv = sumV = 0;
        atp = 0;
        lastVol = -1;
        lastDir = 0;
        obiSamples.clear();
    }

    // ================================================================== history maths

    private void buildBaselines() {
        // keep the last 20 trading days
        List<String> days = new ArrayList<>();
        for (Candle c : histFive) {
            String d = MarketClock.date(c.startMillis).toString();
            if (days.isEmpty() || !days.get(days.size() - 1).equals(d)) days.add(d);
        }
        List<String> keep = days.subList(Math.max(0, days.size() - 20), days.size());
        List<String> volDays = mainContractDays(histFive, keep);
        relVolDays = volDays.size();
        double[] sum = new double[SLOTS];
        int[] n = new int[SLOTS];
        for (Candle c : histFive) {
            if (relVolDays < cfg.minRelVolDays) break;
            if (!volDays.contains(MarketClock.date(c.startMillis).toString())) continue;
            int s = slot(c.startMillis);
            if (s < 0 || s >= SLOTS || c.volume <= 0) continue;
            sum[s] += c.volume;
            n[s]++;
        }
        for (int i = 0; i < SLOTS; i++) slotAvgVol[i] = n[i] == 0 ? 0 : sum[i] / n[i];

        atrHistory.clear();
        int p = 14;
        if (histFive.size() > p + 1) {
            double a = 0;
            for (int k = 1; k <= p; k++) a += Indicators.trueRange(histFive, k);
            a /= p;
            for (int k = p + 1; k < histFive.size(); k++) {
                a = (a * (p - 1) + Indicators.trueRange(histFive, k)) / p;
                if (keep.contains(MarketClock.date(histFive.get(k).startMillis).toString())) atrHistory.add(a);
            }
        }
    }

    /**
     * The futures history is for the current contract only. Before the last monthly expiry this
     * contract was the next-month one and traded far less, so those days would make "normal
     * volume" too low and relative volume too high. Keep only the latest run of days where the
     * day's volume is at least half of the recent level (this contract as the main one).
     */
    static List<String> mainContractDays(List<Candle> hist, List<String> days) {
        Map<String, Double> total = new LinkedHashMap<>();
        for (Candle c : hist) {
            String d = MarketClock.date(c.startMillis).toString();
            if (days.contains(d)) total.put(d, total.getOrDefault(d, 0.0) + Math.max(0, c.volume));
        }
        List<String> ordered = new ArrayList<>(total.keySet());
        Collections.sort(ordered);
        if (ordered.isEmpty()) return ordered;
        double ref = 0;
        for (int i = Math.max(0, ordered.size() - 3); i < ordered.size(); i++) ref = Math.max(ref, total.get(ordered.get(i)));
        if (ref <= 0) return new ArrayList<>();
        int start = ordered.size();
        while (start > 0 && total.get(ordered.get(start - 1)) >= 0.5 * ref) start--;
        return new ArrayList<>(ordered.subList(start, ordered.size()));
    }

    /** History days used for normal volume (fewer than {@link Config#minRelVolDays} = relative volume off). */
    public int relVolDays() { return relVolDays; }

    /** 5-minute slot of the day (0 = 09:15–09:20). */
    static int slot(long millis) {
        int m = MarketClock.minuteOfDay(millis) - (9 * 60 + 15);
        return m < 0 ? -1 : m / 5;
    }

    /** History 5-min bars + today's complete 5-min bars built from closed 1-min bars. */
    public List<Candle> fiveMinBars() {
        List<Candle> out = new ArrayList<>(histFive.subList(Math.max(0, histFive.size() - 300), histFive.size()));
        Map<Long, Candle> today = new LinkedHashMap<>();
        Map<Long, Integer> count = new LinkedHashMap<>();
        for (Bar b : bars) {
            int s = slot(b.start);
            if (s < 0) continue;
            long key = b.start - Math.floorMod(MarketClock.minuteOfDay(b.start) - (9 * 60 + 15), 5) * 60_000L;
            Candle c = today.get(key);
            if (c == null) { c = new Candle(key, b.open, b.high, b.low, b.close); today.put(key, c); count.put(key, 0); }
            else { c.high = Math.max(c.high, b.high); c.low = Math.min(c.low, b.low); c.close = b.close; }
            c.volume += b.volume;
            count.put(key, count.get(key) + 1);
        }
        for (Map.Entry<Long, Candle> e : today.entrySet()) if (count.get(e.getKey()) >= 5) out.add(e.getValue());
        return out;
    }

    // ================================================================== readings

    public double ltp() { return ltp; }
    public long lastTickMillis() { return lastTickMillis; }
    public List<Bar> bars() { return bars; }
    public Bar last() { return bars.isEmpty() ? null : bars.get(bars.size() - 1); }
    public int liveBars() { int n = 0; for (Bar b : bars) if (!Double.isNaN(b.cumDelta)) n++; return n; }
    public boolean hasHistory() { return histFive.size() > 30; }
    public double cumDelta() { return cumDelta; }
    public double oi() { return oi; }

    /** Day VWAP: Dhan's average traded price, else our own from ticks/bars. */
    public double vwap() {
        if (atp > 0) return atp;
        return sumV > 0 ? sumPv / sumV : Double.NaN;
    }

    /** Average buy-qty ÷ sell-qty of the whole order book over the last 30 seconds. */
    public double obi() {
        if (obiSamples.isEmpty()) return Double.NaN;
        double s = 0;
        for (double[] x : obiSamples) s += x[1];
        return s / obiSamples.size();
    }

    /** ATR(14) of 5-minute bars. */
    public double atr() { return Indicators.atr(fiveMinBars(), 14); }

    /** Where today's ATR sits among the last 20 days' ATR values (0–100). NaN if unknown. */
    public double atrPercentile() {
        double a = atr();
        if (Double.isNaN(a) || atrHistory.size() < 50) return Double.NaN;
        int below = 0;
        for (double v : atrHistory) if (v < a) below++;
        return 100.0 * below / atrHistory.size();
    }

    /** Volume of the last 5 one-minute bars ÷ the normal volume for that 5-min slot. */
    public double relVol() {
        if (bars.size() < 5) return Double.NaN;
        Bar last = last();
        int s = slot(last.start);
        if (s < 0 || s >= SLOTS || slotAvgVol[s] <= 0) return Double.NaN;
        double v = 0;
        for (int i = bars.size() - 5; i < bars.size(); i++) v += bars.get(i).volume;
        return v / slotAvgVol[s];
    }

    /** Volume of the last 1-min bar ÷ the average of the 5 bars before it ("tick speed"). */
    public double tickSpeed() {
        if (bars.size() < 6) return Double.NaN;
        double prev = 0;
        for (int i = bars.size() - 6; i < bars.size() - 1; i++) prev += bars.get(i).volume;
        prev /= 5;
        return prev <= 0 ? Double.NaN : last().volume / prev;
    }

    /** Change of cumulative delta over the last 5 bars (NaN without 6 live bars). */
    public double delta5() {
        if (bars.size() < 6) return Double.NaN;
        double a = bars.get(bars.size() - 6).cumDelta, b = last().cumDelta;
        return Double.isNaN(a) || Double.isNaN(b) ? Double.NaN : b - a;
    }

    /** Cumulative delta at its highest (up) or lowest (down) of the last 15 live bars. */
    public boolean deltaAtExtreme(boolean up) {
        Bar l = last();
        if (l == null || Double.isNaN(l.cumDelta)) return false;
        int n = 0;
        for (int i = bars.size() - 2; i >= 0 && n < 15; i--) {
            double d = bars.get(i).cumDelta;
            if (Double.isNaN(d)) break;
            n++;
            if (up ? d > l.cumDelta : d < l.cumDelta) return false;
        }
        return n >= 5;
    }

    /** Price at a new high (up) or low (down) of the last 15 bars, together with delta. */
    public boolean priceAtExtreme(boolean up) {
        Bar l = last();
        if (l == null || bars.size() < 6) return false;
        for (int i = bars.size() - 2; i >= Math.max(0, bars.size() - 16); i--) {
            Bar b = bars.get(i);
            if (up ? b.high > l.high : b.low < l.low) return false;
        }
        return true;
    }

    /** Cumulative delta moved against {@code up} on each of the last {@code n} bars. */
    public boolean deltaTurning(boolean up, int n) {
        if (bars.size() < n + 1) return false;
        for (int i = bars.size() - n; i < bars.size(); i++) {
            double a = bars.get(i - 1).cumDelta, b = bars.get(i).cumDelta;
            if (Double.isNaN(a) || Double.isNaN(b)) return false;
            if (up ? b >= a : b <= a) return false;
        }
        return true;
    }

    /** No bar of the last {@code n} closed beyond the high (up) / low (down) of the bar before them. */
    public boolean priceStalled(boolean up, int n) {
        if (bars.size() < n + 1) return false;
        Bar ref = bars.get(bars.size() - n - 1);
        for (int i = bars.size() - n; i < bars.size(); i++) {
            Bar b = bars.get(i);
            if (up ? b.close > ref.high : b.close < ref.low) return false;
        }
        return true;
    }

    /** Futures OI change vs price change over the last 15 minutes (at least 5). */
    public OiState oiState() {
        if (bars.size() < 6) return OiState.UNKNOWN;
        Bar now = last();
        Bar then = bars.get(Math.max(0, bars.size() - 16));
        if (now.oi <= 0 || then.oi <= 0) return OiState.UNKNOWN;
        double dOi = now.oi - then.oi, dPx = now.close - then.close;
        if (Math.abs(dOi) < cfg.oiMinChangePct * then.oi || Math.abs(dPx) < 2) return OiState.NEUTRAL;
        if (dPx > 0) return dOi > 0 ? OiState.LONG_BUILDUP : OiState.SHORT_COVERING;
        return dOi > 0 ? OiState.SHORT_BUILDUP : OiState.LONG_UNWINDING;
    }

    /** Highest high (up) / lowest low (down) of today's bars before the last one. NaN if none. */
    public double priorExtreme(boolean up) {
        double x = Double.NaN;
        for (int i = 0; i < bars.size() - 1; i++) {
            Bar b = bars.get(i);
            if (Double.isNaN(x)) x = up ? b.high : b.low;
            else x = up ? Math.max(x, b.high) : Math.min(x, b.low);
        }
        return x;
    }

    /** Setup A pullback: in the last {@code lookback} bars price came within {@code band} of VWAP. */
    public boolean touchedVwap(boolean up, int lookback, double band) {
        for (int i = Math.max(0, bars.size() - lookback); i < bars.size(); i++) {
            Bar b = bars.get(i);
            if (Double.isNaN(b.vwap)) continue;
            if (up ? b.low <= b.vwap + band : b.high >= b.vwap - band) return true;
        }
        return false;
    }
}
