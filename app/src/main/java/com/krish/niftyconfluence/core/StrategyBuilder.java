package com.krish.niftyconfluence.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Step 6: turns "buy a call / put" or "debit spread" into real contracts.
 *  Single option  ATM or 1 strike in-the-money, whichever delta is nearer 0.55
 *  Debit spread   buy that option, sell the one 2 strikes out-of-the-money from ATM
 * Also runs the Step 2 spread filter on the bought option (≤ ₹1 and ≤ 1% of premium).
 * Planning prices are what we would pay: ask for buys, bid for sells.
 */
public final class StrategyBuilder {
    public static final class Plan {
        public TradeType type;
        public final List<Leg> legs = new ArrayList<>();
        public Payoff payoff;
        public String expiry = "";
        public double netDelta;            // |Δ bought| − |Δ sold|, per unit
        public double debit;               // premium paid per unit
        public double boughtPrice;         // ask of the bought option
        public double spreadCost;          // Σ bid-ask of the legs per unit: lost by buying at ask and selling at bid
        public final List<String> notes = new ArrayList<>();
        public String rejected;            // non-null = do not trade, with the reason

        public boolean ok() { return rejected == null && payoff != null; }

        public String summary() {
            StringBuilder b = new StringBuilder(type == null ? "?" : type.title).append(" [");
            for (int i = 0; i < legs.size(); i++) { if (i > 0) b.append(", "); b.append(legs.get(i).label()); }
            return b.append("]").toString();
        }
    }

    private final Config cfg;

    public StrategyBuilder(Config cfg) { this.cfg = cfg; }

    /** Same as the 5-argument build, without the price age check (tests). */
    Plan build(TradeType type, double spot, String expiry, Collection<OptionQuote> chain) {
        return build(type, spot, expiry, chain, Long.MIN_VALUE);
    }

    /** @param now current time; quotes older than {@link Config#quoteMaxAgeMillis} are not traded. MIN_VALUE = no check. */
    public Plan build(TradeType type, double spot, String expiry, Collection<OptionQuote> chain, long now) {
        Plan p = new Plan();
        p.type = type;
        p.expiry = expiry;
        if (spot <= 0) return reject(p, "no NIFTY price");
        OptionQuote.Right right = type.bullish ? OptionQuote.Right.CE : OptionQuote.Right.PE;
        List<OptionQuote> side = new ArrayList<>();
        for (OptionQuote q : chain) if (expiry.equals(q.expiry) && q.right == right) side.add(q);
        if (side.isEmpty()) return reject(p, "option chain not loaded for " + expiry);
        double step = cfg.strikeStep;
        double atm = Math.round(spot / step) * step;
        double itm = type.bullish ? atm - step : atm + step;

        OptionQuote buy = pickByDelta(side, atm, itm);
        if (buy == null) return reject(p, "ATM strike " + Ui0(atm) + " not in the option chain");
        if (old(buy, now)) return reject(p, "price of " + buy.label() + " is old (no update for "
                + ageSec(buy, now) + " s)");
        String why = spreadProblem(buy, cfg.maxSpreadRs, cfg.maxSpreadPct);
        if (why != null) return reject(p, "bought option " + buy.label() + ": " + why);
        p.legs.add(Leg.of(buy, true, 1, buy.ask));
        p.boughtPrice = buy.ask;
        p.spreadCost = buy.ask - buy.bid;
        double dBuy = Math.abs(buy.delta) > 0 ? Math.abs(buy.delta) : 0.5;
        double dSell = 0;

        if (type == TradeType.BULL_CALL_SPREAD || type == TradeType.BEAR_PUT_SPREAD) {
            double sellStrike = type.bullish ? atm + cfg.spreadStrikesOtm * step : atm - cfg.spreadStrikesOtm * step;
            OptionQuote sell = at(side, sellStrike);
            if (sell == null) return reject(p, "strike " + Ui0(sellStrike) + " not in the option chain");
            if (!sell.hasBook()) return reject(p, "no live bid/ask for " + sell.label());
            if (old(sell, now)) return reject(p, "price of " + sell.label() + " is old (no update for " + ageSec(sell, now) + " s)");
            if (sell.spread() > cfg.maxSoldSpreadRs && sell.spread() > 0.02 * sell.mid())
                return reject(p, String.format(Locale.US, "sold option %s bid-ask too wide (%.2f)", sell.label(), sell.spread()));
            p.legs.add(Leg.of(sell, false, 1, sell.bid));
            p.spreadCost += sell.ask - sell.bid;
            dSell = Math.abs(sell.delta) > 0 ? Math.abs(sell.delta) : 0.3;
        }
        if (Math.abs(buy.delta) <= 0) p.notes.add("no delta from Dhan — sizing assumes 0.5");

        p.payoff = Payoff.of(p.legs);
        p.debit = -p.payoff.netPremium;
        if (p.debit <= 0) return reject(p, "prices look wrong (no debit)");
        if (!(p.payoff.maxProfit > 0)) return reject(p, "no possible profit at these prices");
        p.netDelta = Math.max(0.05, dBuy - dSell);
        p.notes.add(String.format(Locale.US, "debit %.2f, delta %.2f per unit", p.debit, p.netDelta));
        return p;
    }

    /** Null if the option's bid-ask is fine, else why not. */
    public static String spreadProblem(OptionQuote q, double maxRs, double maxPct) {
        if (q == null || !q.hasBook()) return "no live bid/ask";
        double sp = q.spread(), mid = q.mid();
        if (sp > maxRs || sp > maxPct * mid)
            return String.format(Locale.US, "bid-ask %.2f on %.2f (needs ≤ ₹%.2f and ≤ %.1f%%)", sp, mid, maxRs, maxPct * 100);
        return null;
    }

    /** ATM or 1-ITM, whichever has |delta| nearer the target; ATM if deltas are missing. */
    OptionQuote pickByDelta(List<OptionQuote> side, double atm, double itm) {
        OptionQuote a = at(side, atm), i = at(side, itm);
        if (a == null) return i;
        if (i == null || Math.abs(a.delta) <= 0 || Math.abs(i.delta) <= 0 || !i.hasBook()) return a;
        double ga = Math.abs(Math.abs(a.delta) - cfg.targetDelta), gi = Math.abs(Math.abs(i.delta) - cfg.targetDelta);
        return gi < ga ? i : a;
    }

    static OptionQuote at(List<OptionQuote> side, double strike) {
        for (OptionQuote q : side) if (Math.abs(q.strike - strike) < 0.01) return q;
        return null;
    }

    private static Plan reject(Plan p, String why) { p.rejected = why; return p; }

    private boolean old(OptionQuote q, long now) {
        return now != Long.MIN_VALUE && !q.fresh(now, cfg.quoteMaxAgeMillis);
    }

    private static long ageSec(OptionQuote q, long now) { return q.updatedMillis <= 0 ? -1 : (now - q.updatedMillis) / 1000; }

    private static String Ui0(double v) { return String.format(Locale.US, "%.0f", v); }
}
