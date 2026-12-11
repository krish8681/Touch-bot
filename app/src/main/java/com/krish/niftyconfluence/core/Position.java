package com.krish.niftyconfluence.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The open trade: its option legs (from actual fills) and its exit plan, which is set on the
 * NIFTY futures price (Step 7). {@code qty} is units still open (lots × lot size).
 */
public final class Position {
    public TradeType type;
    public final List<Leg> legs = new ArrayList<>();
    public int qty, startQty;
    public String expiry = "";
    public long entryMillis;
    public double netPremium;            // per unit, − = debit paid
    public double entryCharges;
    public boolean live;

    // ---- exit plan (futures prices)
    public String setup = "";            // "A" VWAP pullback, "B" breakout
    public int score;
    public double entryFut, stopFut, riskPts, target1Fut, bestFut;
    public boolean target1Done, timeChecked;
    public double bookedNet;             // ₹ already booked by the half exit (after charges)
    public double backupLossPerUnit;     // ₹ per unit planned loss at the stop; used when futures prices stop

    // runtime, not saved
    public double openPnl;               // ₹ if closed now (longs at bid, shorts at ask), open part only
    public long lastMarkMillis;
    public boolean stale;

    public boolean bull() { return type.bullish; }
    public int dir() { return type.bullish ? 1 : -1; }

    /** How far the futures moved for the trade, in R (risk units). */
    public double rNow(double fut) { return riskPts <= 0 ? 0 : (fut - entryFut) * dir() / riskPts; }

    public Leg boughtLeg() {
        for (Leg l : legs) if (l.buy) return l;
        return legs.isEmpty() ? null : legs.get(0);
    }

    public String summary() {
        StringBuilder b = new StringBuilder(type.title).append(" [");
        for (int i = 0; i < legs.size(); i++) { if (i > 0) b.append(", "); b.append(legs.get(i).label()); }
        return b.append("] ").append(expiry).toString();
    }

    /** ₹ P&L of the open part if closed now; NaN if any leg has no quote newer than {@code maxAge} ms. */
    public double markToMarket(Map<String, OptionQuote> quotes, long now, long maxAge) {
        double pnl = 0;
        for (Leg l : legs) {
            OptionQuote q = quotes.get(l.securityId);
            if (q == null || q.updatedMillis <= 0 || now - q.updatedMillis > maxAge) return Double.NaN;
            double px = l.buy ? q.bid : q.ask;
            if (px <= 0) return Double.NaN;
            pnl += (l.buy ? px - l.price : l.price - px) * l.ratio * qty;
        }
        return pnl;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type.name());
        List<Object> ls = new ArrayList<>();
        for (Leg l : legs) ls.add(l.toMap());
        m.put("legs", ls);
        m.put("qty", (double) qty);
        m.put("startQty", (double) startQty);
        m.put("expiry", expiry);
        m.put("entryMillis", (double) entryMillis);
        m.put("netPremium", netPremium);
        m.put("entryCharges", entryCharges);
        m.put("live", live);
        m.put("setup", setup);
        m.put("score", (double) score);
        m.put("entryFut", entryFut);
        m.put("stopFut", stopFut);
        m.put("riskPts", riskPts);
        m.put("target1Fut", target1Fut);
        m.put("bestFut", bestFut);
        m.put("target1Done", target1Done);
        m.put("timeChecked", timeChecked);
        m.put("bookedNet", bookedNet);
        m.put("backupLossPerUnit", backupLossPerUnit);
        return m;
    }

    public static Position fromMap(Map<String, Object> m) {
        Position p = new Position();
        p.type = TradeType.valueOf(Json.str(m, "type", "LONG_CALL"));
        for (Object o : Json.arr(m.get("legs"))) p.legs.add(Leg.fromMap(Json.obj(o)));
        p.qty = (int) Json.num(m, "qty", 0);
        p.startQty = (int) Json.num(m, "startQty", p.qty);
        p.expiry = Json.str(m, "expiry", "");
        p.entryMillis = (long) Json.num(m, "entryMillis", 0);
        p.netPremium = Json.num(m, "netPremium", 0);
        p.entryCharges = Json.num(m, "entryCharges", 0);
        p.live = Boolean.TRUE.equals(m.get("live"));
        p.setup = Json.str(m, "setup", "");
        p.score = (int) Json.num(m, "score", 0);
        p.entryFut = Json.num(m, "entryFut", 0);
        p.stopFut = Json.num(m, "stopFut", 0);
        p.riskPts = Json.num(m, "riskPts", 0);
        p.target1Fut = Json.num(m, "target1Fut", 0);
        p.bestFut = Json.num(m, "bestFut", p.entryFut);
        p.target1Done = Boolean.TRUE.equals(m.get("target1Done"));
        p.timeChecked = Boolean.TRUE.equals(m.get("timeChecked"));
        p.bookedNet = Json.num(m, "bookedNet", 0);
        p.backupLossPerUnit = Json.num(m, "backupLossPerUnit", 0);
        return p;
    }
}
