package com.krish.niftyconfluence.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The strategy's rules as plain functions: regime (Step 3), triggers (Step 4), the
 * confirmation score (Step 5) and what to buy (Step 6). The engine fills a {@link Reading}
 * once a minute and asks these functions what to do.
 */
public final class Signals {
    private Signals() {}

    public enum Regime { UP, DOWN, SIDEWAYS, UNKNOWN }

    /** All 12 indicators and what the rules made of them, at one moment. */
    public static final class Reading {
        public long time;
        // A. volume
        public double fut = Double.NaN, vwap = Double.NaN, relVol = Double.NaN;
        // B. volatility
        public double atr = Double.NaN, atrPct = Double.NaN, vix = Double.NaN, vixChg = Double.NaN;
        // C. liquidity
        public double optSpread = Double.NaN, optPremium = Double.NaN, obi = Double.NaN;
        // D. order flow
        public double cumDelta = Double.NaN, delta5 = Double.NaN, tickSpeed = Double.NaN;
        public boolean deltaHigh, deltaLow;
        // E. derivatives
        public FlowTracker.OiState oi = FlowTracker.OiState.UNKNOWN;
        public double pcr = Double.NaN, pcrChg = Double.NaN;
        // F. participation
        public double upShare = Double.NaN;
        public int up, down, known, total;
        public int fii;                       // +1 FII net long, −1 net short, 0 neutral / not set

        // decisions
        public Regime regime = Regime.UNKNOWN;
        public String regimeWhy = "";
        public boolean trigA, trigB;
        public String trigWhy = "";
        public Card ce = new Card(), pe = new Card();
        public boolean spreadMode;
        public String modeWhy = "";
        public String action = "";
    }

    /** A confirmation score with its parts (for the screen and the log). */
    public static final class Card {
        public int score;
        public final List<String> parts = new ArrayList<>();

        void add(int pts, String what) {
            score += pts;
            parts.add((pts > 0 ? "+" + pts + " " : "·  ") + what);
        }

        public String text() { return String.join("\n", parts); }
    }

    // ------------------------------------------------------------------ Step 3

    public static Regime regime(Reading r, Config cfg) {
        if (Double.isNaN(r.fut) || Double.isNaN(r.vwap)) { r.regimeWhy = "no futures price / VWAP yet"; return Regime.UNKNOWN; }
        if (Double.isNaN(r.upShare)) { r.regimeWhy = "breadth not ready (" + r.known + "/" + r.total + " stocks priced)"; return Regime.UNKNOWN; }
        boolean above = r.fut > r.vwap, below = r.fut < r.vwap;
        String side = String.format(Locale.US, "fut %.1f %s VWAP %.1f, %d/%d stocks up", r.fut,
                above ? ">" : below ? "<" : "=", r.vwap, r.up, r.known);
        if (above && r.upShare >= cfg.breadthUpPct) { r.regimeWhy = side; return Regime.UP; }
        if (below && r.upShare <= cfg.breadthDownPct) { r.regimeWhy = side; return Regime.DOWN; }
        r.regimeWhy = side + " — VWAP and breadth do not agree";
        return Regime.SIDEWAYS;
    }

    // ------------------------------------------------------------------ Step 5

    public static Card score(Reading r, boolean bull, Config cfg) {
        Card c = new Card();
        // 1 relative volume
        c.add(!Double.isNaN(r.relVol) && r.relVol >= cfg.relVolHigh ? 1 : 0, "Rel volume " + f2(r.relVol) + "x");
        // 2 cumulative delta
        boolean slope = !Double.isNaN(r.delta5) && (bull ? r.delta5 > 0 : r.delta5 < 0);
        boolean extreme = bull ? r.deltaHigh : r.deltaLow;
        c.add(slope && extreme ? 2 : slope ? 1 : 0, "Cum delta 5m " + signed(r.delta5) + (extreme ? (bull ? ", new high" : ", new low") : ""));
        // 3 order book imbalance
        boolean obi = !Double.isNaN(r.obi) && (bull ? r.obi >= cfg.obiStrong : r.obi > 0 && r.obi <= 1 / cfg.obiStrong);
        c.add(obi ? 1 : 0, "Book buy/sell " + f2(r.obi));
        // 4 OI + price
        int oiPts = 0;
        if (bull) oiPts = r.oi == FlowTracker.OiState.LONG_BUILDUP ? 2 : r.oi == FlowTracker.OiState.SHORT_COVERING ? 1 : 0;
        else oiPts = r.oi == FlowTracker.OiState.SHORT_BUILDUP ? 2 : r.oi == FlowTracker.OiState.LONG_UNWINDING ? 1 : 0;
        c.add(oiPts, "OI " + words(r.oi));
        // 5 PCR trend
        boolean pcr = !Double.isNaN(r.pcrChg) && (bull ? r.pcrChg >= cfg.pcrMinChange : r.pcrChg <= -cfg.pcrMinChange);
        c.add(pcr ? 1 : 0, "PCR " + f2(r.pcr) + " (15m " + signed2(r.pcrChg) + ")");
        // 6 tick speed
        c.add(!Double.isNaN(r.tickSpeed) && r.tickSpeed >= cfg.breakoutTickSpeed ? 1 : 0, "Tick speed " + f2(r.tickSpeed) + "x");
        // 7 breadth
        boolean br = !Double.isNaN(r.upShare) && (bull ? r.upShare >= cfg.breadthStrongUpPct : r.upShare <= cfg.breadthStrongDownPct);
        c.add(br ? 1 : 0, "Breadth " + r.up + "/" + r.known + " up");
        // 8 FII bias
        c.add(r.fii == (bull ? 1 : -1) ? 1 : 0, "FII " + (r.fii > 0 ? "long" : r.fii < 0 ? "short" : "not set"));
        return c;
    }

    // ------------------------------------------------------------------ Step 6

    /** True → debit spread (options are costly), false → buy a single option. */
    public static boolean spreadMode(Reading r, Config cfg) {
        if (Double.isNaN(r.vix)) { r.modeWhy = "VIX unknown → single option"; return false; }
        if (r.vix > cfg.vixSpreadLevel) { r.modeWhy = String.format(Locale.US, "VIX %.1f > %.0f → debit spread", r.vix, cfg.vixSpreadLevel); return true; }
        if (!Double.isNaN(r.vixChg) && r.vixChg > cfg.vixJumpPct) {
            r.modeWhy = String.format(Locale.US, "VIX up %.1f%% today → debit spread", r.vixChg * 100);
            return true;
        }
        r.modeWhy = String.format(Locale.US, "VIX %.1f → buy single option", r.vix);
        return false;
    }

    /** Lots for a score: full at ≥ fullScore, half at halfScore, none below. */
    public static double sizeFactor(int score, Config cfg) {
        if (score >= cfg.fullScore) return 1.0;
        if (score >= cfg.halfScore) return 0.5;
        return 0;
    }

    // ------------------------------------------------------------------ words

    public static String words(FlowTracker.OiState s) {
        switch (s) {
            case LONG_BUILDUP: return "long buildup";
            case SHORT_BUILDUP: return "short buildup";
            case SHORT_COVERING: return "short covering";
            case LONG_UNWINDING: return "long unwinding";
            case NEUTRAL: return "no clear change";
            default: return "not known yet";
        }
    }

    static String f2(double v) { return Double.isNaN(v) ? "-" : String.format(Locale.US, "%.2f", v); }
    static String signed(double v) { return Double.isNaN(v) ? "-" : String.format(Locale.US, "%+,.0f", v); }
    static String signed2(double v) { return Double.isNaN(v) ? "-" : String.format(Locale.US, "%+.2f", v); }
}
