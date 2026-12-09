package com.krish.niftyconfluence.core;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;

/**
 * Money bookkeeping: the open {@link Position} from entry fills, the money from a half exit,
 * the {@link TradeRecord} at the final exit (after charges), the cost of an undone entry, and
 * rolling {@link DayStats} into a new day. Pure functions — the engine applies the results.
 */
final class Ledger {
    private Ledger() {}

    static Position open(OrderRunner.Job j, Sizer sizer, boolean live, long now) {
        Position p = new Position();
        p.type = j.plan.type;
        p.qty = j.size.qty;
        p.startQty = j.size.qty;
        p.expiry = j.plan.expiry;
        p.entryMillis = now;
        p.live = live;
        for (OrderRunner.LegOrder o : j.orders) {
            Leg l = o.leg;
            p.legs.add(new Leg(l.securityId, l.right, l.strike, l.expiry, l.buy, l.ratio, o.avgFill()));
        }
        p.netPremium = Payoff.of(p.legs).netPremium;
        p.entryCharges = sizer.chargesFor(j.plan, p.qty) / 2;
        return p;
    }

    /** ₹ net (after charges) of an exit job: the half exit or the final exit. */
    static double[] exitMoney(OrderRunner.Job j, Charges charges) {
        double gross = 0, chargesRs = 0;
        for (OrderRunner.LegOrder o : j.orders) {
            double px = o.avgFill();
            Leg l = o.leg;
            gross += (l.buy ? px - l.price : l.price - px) * o.doneQty;
            chargesRs += charges.roundTrip(l.buy ? l.price : px, l.buy ? px : l.price, o.doneQty);
        }
        return new double[]{gross, chargesRs};
    }

    static TradeRecord close(Position p, OrderRunner.Job j, Charges charges, Config cfg,
                             String contextText, String scoreText, long now) {
        double[] m = exitMoney(j, charges);
        double exitNet = 0;
        for (OrderRunner.LegOrder o : j.orders) exitNet += (o.leg.buy ? o.avgFill() : -o.avgFill()) * o.leg.ratio;
        TradeRecord t = new TradeRecord();
        t.strategy = p.type.title + " · setup " + p.setup;
        t.legs = p.summary();
        t.regime = contextText;
        t.iv = scoreText;
        t.mode = p.live ? "LIVE" : "PAPER";
        t.holding = "INTRADAY";
        t.qty = p.startQty;
        t.lots = p.startQty / Math.max(1, cfg.lotSize);
        t.entryNet = p.netPremium;
        t.exitNet = exitNet;
        t.gross = m[0] + p.bookedNet;              // booked half is already net of its charges
        t.charges = m[1];
        t.net = m[0] - m[1] + p.bookedNet;
        t.maxLossRs = 0;
        t.entryMillis = p.entryMillis;
        t.exitMillis = now;
        t.exitReason = j.reason == null ? "" : j.reason.name() + (p.target1Done ? " (half booked at 1.5R)" : "");
        return t;
    }

    /** Net cost (negative) of closing a half-built entry, after charges. */
    static double unwindCost(OrderRunner.Job j, Charges charges) {
        double[] m = exitMoney(j, charges);
        return m[0] - m[1];
    }

    /** Book a finished trade into today's stats. {@code bookedEarlier} was added at the half exit. */
    static void record(DayStats day, double totalNet, double bookedEarlier, long now) {
        day.realizedPnl += totalNet - bookedEarlier;
        if (totalNet >= 0) { day.wins++; day.consecutiveLosses = 0; } else { day.losses++; day.consecutiveLosses++; }
        day.lastExitMillis = now;
    }

    /** A fresh DayStats for {@code today}, carrying week and month totals. */
    static DayStats nextDay(DayStats prevDay, String today, LocalDate cur) {
        LocalDate prev = LocalDate.parse(prevDay.date);
        DayStats next = new DayStats();
        next.date = today;
        boolean sameWeek = prev.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                .equals(cur.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)));
        boolean sameMonth = prev.getYear() == cur.getYear() && prev.getMonth() == cur.getMonth();
        next.weekPnlBefore = sameWeek ? prevDay.weekPnlBefore + prevDay.realizedPnl : 0;
        next.monthPnlBefore = sameMonth ? prevDay.monthPnlBefore + prevDay.realizedPnl : 0;
        return next;
    }
}
