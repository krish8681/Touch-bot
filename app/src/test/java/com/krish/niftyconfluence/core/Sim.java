package com.krish.niftyconfluence.core;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Test helper: a paper engine with a fake market (futures tape, 50 stocks, option chain). */
final class Sim implements Engine.Listener {
    static final LocalDate DAY = LocalDate.of(2026, 12, 8);   // a Tuesday, not a holiday
    static final String EXPIRY = "2026-12-15";

    final Config cfg = new Config();
    final Engine engine;
    final List<String> logs = new ArrayList<>();
    final List<String> alerts = new ArrayList<>();
    final List<Signals.Reading> readings = new ArrayList<>();
    final List<TradeRecord> trades = new ArrayList<>();
    long now;
    double fut, oi = 10_000_000;
    long vol;
    double buyQty = 300_000, sellQty = 200_000;

    Sim() {
        engine = new Engine(cfg, new Charges(), new PaperBroker(id -> engineQuote(id), 0.0, 10_000, () -> now), this);
        now = at(9, 0);
    }

    private OptionQuote engineQuote(String id) { return engine.quote(id); }

    static long at(int h, int m) { return DAY.atTime(LocalTime.of(h, m)).atZone(MarketClock.IST).toInstant().toEpochMilli(); }

    /** 20 days of 5-min history: ~20 points range, 5000 volume per bar. */
    void seedHistory(double base) {
        List<Candle> five = new ArrayList<>();
        LocalDate d = DAY.minusDays(45);
        double px = base;
        int days = 0;
        while (days < 20 && d.isBefore(DAY.minusDays(1))) {
            d = d.plusDays(1);
            if (!MarketClock.tradingDay(d) || !d.isBefore(DAY)) continue;
            days++;
            for (int s = 0; s < 75; s++) {
                long t = d.atTime(9, 15).plusMinutes(5L * s).atZone(MarketClock.IST).toInstant().toEpochMilli();
                double o = px, c = px + ((s % 2 == 0) ? 6 : -6);
                Candle k = new Candle(t, o, Math.max(o, c) + 7, Math.min(o, c) - 7, c);
                k.volume = 5000;
                five.add(k);
                px = c;
            }
        }
        engine.seedFutures(five, new ArrayList<>(), now);
    }

    void stocks(int up, int down) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < up + down; i++) m.put("S" + i, "STOCK" + i);
        engine.setStocks(m);
        for (int i = 0; i < up + down; i++) {
            engine.onStockPrevClose("S" + i, 100);
            engine.onStockLtp("S" + i, i < up ? 101 : 99);
        }
    }

    void chain(double spotPx) {
        engine.setTradeExpiry(EXPIRY);
        engine.onSpot(spotPx, now);
        double atm = Math.round(spotPx / 50) * 50;
        int id = 1000;
        for (double k = atm - 500; k <= atm + 500; k += 50) {
            double dc = Math.max(0.05, Math.min(0.95, 0.5 - (k - spotPx) / 600));
            double ce = Math.max(5, 150 - (k - spotPx) * 0.5), pe = Math.max(5, 150 + (k - spotPx) * 0.5);
            engine.upsertContract("C" + (int) k, OptionQuote.Right.CE, k, EXPIRY, dc, 12, 100_000, ce, ce - 0.25, ce + 0.25, now);
            engine.upsertContract("P" + (int) k, OptionQuote.Right.PE, k, EXPIRY, dc - 1, 12, 120_000, pe, pe - 0.25, pe + 0.25, now);
            id++;
        }
    }

    /** Move option prices with the futures (delta 0.5) so P&L follows the market. */
    void reprice(double move) {
        for (OptionQuote q : engine.quotes()) {
            double sign = q.right == OptionQuote.Right.CE ? 1 : -1;
            double p = Math.max(1, q.mid() + sign * 0.5 * move);
            engine.onOptionTick(q.securityId, p, p - 0.25, p + 0.25, now);
        }
    }

    /** One minute of futures tape ending at {@code close}, with {@code volume} spread over 6 ticks. */
    void minute(double close, long volume, boolean buyerAggressive, double oiChange) {
        double start = fut == 0 ? close : fut;
        long t0 = now - Math.floorMod(now, 60_000L);
        for (int i = 1; i <= 6; i++) {
            now = t0 + i * 9_000L;
            double px = start + (close - start) * i / 6.0;
            double before = fut;
            fut = px;
            vol += volume / 6;
            oi += oiChange / 6;
            double bid = buyerAggressive ? px - 0.5 : px, ask = buyerAggressive ? px : px + 0.5;
            if (before > 0) reprice(px - before);
            engine.onFutTick(px, 0, vol, (long) buyQty, (long) sellQty, oi, bid, ask, now);
            engine.onSpot(px - 50, now);
            engine.onTimer(now);
        }
        now = t0 + 60_000L + 2_000L;
        engine.onTimer(now);
    }

    void idle(int seconds) {
        for (int i = 0; i < seconds; i++) { now += 1000; if (optionsLive) reprice(0); engine.onTimer(now); }
    }

    /** Like the live feed: option prices keep ticking every second during idle(). */
    boolean optionsLive = true;

    Signals.Reading lastReading() { return readings.isEmpty() ? null : readings.get(readings.size() - 1); }

    String dump() {
        StringBuilder b = new StringBuilder();
        for (Signals.Reading r : readings) b.append(Engine.hhmm(MarketClock.minuteOfDay(r.time))).append(" ")
                .append(r.regime).append(" ce=").append(r.ce.score).append(" pe=").append(r.pe.score).append(" ").append(r.action).append("\n");
        for (String l : logs) b.append(l).append("\n");
        return b.toString();
    }

    // Engine.Listener
    @Override public void onLog(String level, String message) { logs.add(level + " " + message); }
    @Override public void onDecision(Signals.Reading r) { readings.add(r); }
    @Override public void onStateChanged(BotState s, String why) {}
    @Override public void onPositionChanged(Position p) {}
    @Override public void onPositionSaved(String json) {}
    @Override public void onTradeClosed(TradeRecord t) { trades.add(t); }
    @Override public void onStatsChanged(DayStats d) {}
    @Override public void onAlert(String message) { alerts.add(message); }
    @Override public void onMinuteRow(String date, String csvLine) {}
}
