package com.krish.niftyconfluence.core;

import java.util.Locale;

/**
 * Step 8: lots = max loss per trade ÷ (stop points × option delta × lot size), with a safety
 * margin, the bid-ask paid (buy at ask, sell back at bid) and charges. The loss per unit can
 * never be more than the premium paid.
 * Half size at a score of 5. Also capped by max lots, the NSE freeze limit and money.
 */
public final class Sizer {
    public static final class Result {
        public int lots, qty;
        public double lossAtStopRs, premiumRs, chargesRs;
        public String why = "";

        public boolean ok() { return lots > 0; }
    }

    private final Config cfg;
    private final Charges charges;

    public Sizer(Config cfg, Charges charges) {
        this.cfg = cfg;
        this.charges = charges;
    }

    public double chargesFor(StrategyBuilder.Plan p, int qty) {
        double c = 0;
        for (Leg l : p.legs) c += charges.roundTrip(l.price, l.price, qty * l.ratio);
        return c;
    }

    /** @param factor 1 = full size, 0.5 = half size */
    public Result size(StrategyBuilder.Plan p, double stopPts, double riskBudget, double factor, double availableFunds) {
        Result r = new Result();
        if (stopPts <= 0) { r.why = "stop distance is zero"; return r; }
        double perUnit = Math.min(stopPts * p.netDelta * cfg.sizingSafety + Math.max(0, p.spreadCost), p.debit);
        double perLot = perUnit * cfg.lotSize + chargesFor(p, cfg.lotSize);
        if (perLot <= 0) { r.why = "loss per lot is zero"; return r; }
        int full = (int) Math.floor(riskBudget / perLot);
        if (full < 1) {
            r.why = String.format(Locale.US, "one lot risks about ₹%,.0f at the stop, above the ₹%,.0f budget", perLot, riskBudget);
            return r;
        }
        int lots = Math.max(1, (int) Math.floor(full * factor));
        lots = Math.min(lots, Math.min(cfg.maxLots, cfg.maxLotsByFreeze()));
        double perLotPremium = p.debit * cfg.lotSize;
        while (lots > 0 && perLotPremium * lots > availableFunds) lots--;
        if (lots < 1) { r.why = "not enough funds for one lot"; return r; }
        r.lots = lots;
        r.qty = lots * cfg.lotSize;
        r.lossAtStopRs = perUnit * r.qty;
        r.premiumRs = perLotPremium * lots;
        r.chargesRs = chargesFor(p, r.qty);
        return r;
    }
}
