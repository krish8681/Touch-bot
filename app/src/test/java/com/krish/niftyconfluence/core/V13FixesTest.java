package com.krish.niftyconfluence.core;

import org.junit.Test;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** One or more tests for each of the 11 bugs fixed in v1.3. */
public class V13FixesTest {

    /** Same market as the VWAP pullback test: ends with an open call. */
    private static Sim openCall() {
        Sim s = new Sim();
        s.seedHistory(26000);
        s.stocks(40, 10);
        s.engine.setVixPrevClose(13);
        s.engine.onVix(13.2);
        s.engine.setFiiBias(1);
        s.now = Sim.at(9, 15);
        s.chain(26050);
        s.engine.setState(BotState.READY, "test");
        s.engine.startTrading();
        double px = 26100;
        for (int i = 0; i < 25; i++) { px += 4; s.minute(px, 1200, true, 10_000); }
        for (int i = 0; i < 6; i++) { px -= 9; s.minute(px, 600, false, 2_000); }
        s.minute(px + 14, 4000, true, 30_000);
        s.idle(3);
        assertNotNull("expected an entry:\n" + s.dump(), s.engine.position());
        return s;
    }

    private static void moveOptions(Sim s, double move) {
        for (OptionQuote q : s.engine.quotes()) {
            double sign = q.right == OptionQuote.Right.CE ? 1 : -1;
            double p = Math.max(1, q.mid() + sign * move);
            s.engine.onOptionTick(q.securityId, p, p - 0.25, p + 0.25, s.now);
        }
    }

    // ------------------------------------------------------------------ 1. stops when futures go quiet

    @Test public void fix1_futuresStopComingButTheOptionPriceStillExits() {
        Sim s = openCall();
        Position p = s.engine.position();
        assertTrue(p.backupLossPerUnit > 0);
        s.optionsLive = false;
        // no futures ticks from here; option keeps ticking and falls step by step
        double perUnit = p.backupLossPerUnit;
        for (int i = 0; i < 120 && s.engine.position() != null; i++) {
            s.now += 1000;
            moveOptions(s, -perUnit / 40);
            s.engine.onTimer(s.now);
        }
        assertNull("should exit on the option price:\n" + s.dump(), s.engine.position());
        assertTrue(s.trades.get(0).exitReason, s.trades.get(0).exitReason.startsWith("PRICE_STOP"));
        boolean alerted = false;
        for (String a : s.alerts) if (a.startsWith("Futures prices stopped coming")) alerted = true;
        assertTrue(String.join("\n", s.alerts), alerted);
    }

    @Test public void fix1_noPricesAtAllRaisesABlindAlert() {
        Sim s = openCall();
        s.optionsLive = false;
        for (int i = 0; i < 90; i++) { s.now += 1000; s.engine.onTimer(s.now); }   // nothing ticks at all
        assertNotNull(s.engine.position());
        boolean blind = false;
        for (String a : s.alerts) if (a.startsWith("No futures or option prices")) blind = true;
        assertTrue(String.join("\n", s.alerts), blind);
        assertTrue(s.engine.position().stale);
    }

    // ------------------------------------------------------------------ 2. exit price capped, manual alert

    private static final class StubHost implements OrderRunner.Host {
        long now = Sim.at(10, 0);
        final List<String> alerts = new ArrayList<>();
        OrderRunner.Job done;
        BotState state = BotState.TRADING;
        public long now() { return now; }
        public double spot() { return 26000; }
        public BotState state() { return state; }
        public void setState(BotState s, String why) { state = s; }
        public void pause(String why) {}
        public void log(String level, String message) {}
        public void alert(String message) { alerts.add(message); }
        public void finished(OrderRunner.Job j) { done = j; }
    }

    /** Takes orders but never fills them; cancels at once. */
    private static final class NeverFills implements Broker {
        final List<OrderRequest> sent = new ArrayList<>();
        final Map<String, OrderUpdate> st = new LinkedHashMap<>();
        public OrderUpdate submit(OrderRequest r) {
            sent.add(r);
            OrderUpdate u = new OrderUpdate("ID" + sent.size(), Status.PENDING, 0, 0, "");
            st.put(r.correlationId, u);
            return u;
        }
        public OrderUpdate status(String cid) { return st.get(cid); }
        public void cancel(String orderId) {
            for (Map.Entry<String, OrderUpdate> e : st.entrySet())
                if (e.getValue().orderId.equals(orderId)) e.setValue(new OrderUpdate(orderId, Status.CANCELLED, 0, 0, "cancelled"));
        }
        public boolean isLive() { return true; }
    }

    @Test public void fix2_limitPadIsCapped() {
        Config c = new Config();
        assertEquals(1.0, OrderRunner.limitPad(c, 0), 1e-9);
        assertEquals(3.0, OrderRunner.limitPad(c, 2), 1e-9);
        assertEquals(5.0, OrderRunner.limitPad(c, 50), 1e-9);
        assertEquals(5.0, OrderRunner.limitPad(c, 999_999), 1e-9);
    }

    @Test public void fix2_exitThatNeverFillsStaysNearThePriceAndAsksForManualClose() {
        Config c = new Config();
        StubHost h = new StubHost();
        Map<String, OptionQuote> quotes = new LinkedHashMap<>();
        OptionQuote q = new OptionQuote("C1", OptionQuote.Right.CE, 26000, "E");
        q.bid = 100; q.ask = 100.5;
        quotes.put("C1", q);
        NeverFills b = new NeverFills();
        OrderRunner r = new OrderRunner(c, b, quotes, h);
        Position p = new Position();
        p.type = TradeType.LONG_CALL;
        p.qty = 65;
        p.legs.add(new Leg("C1", OptionQuote.Right.CE, 26000, "E", true, 1, 100));
        r.exit(p, Engine.ExitReason.STOP, 65, false);
        for (int i = 0; i < 600; i++) { h.now += 1000; q.updatedMillis = h.now; r.step(h.now); }
        assertTrue(b.sent.size() > 20);
        for (Broker.OrderRequest o : b.sent) assertTrue("limit " + o.limitPrice, o.limitPrice >= 100 - 5 - 1e-9);
        boolean manual = false;
        for (String a : h.alerts) if (a.contains("close it yourself in the Dhan app")) manual = true;
        assertTrue(String.join("\n", h.alerts), manual);
    }

    @Test public void fix2_exitWithOnlyOldPricesWaitsAndAlerts() {
        Config c = new Config();
        StubHost h = new StubHost();
        Map<String, OptionQuote> quotes = new LinkedHashMap<>();
        OptionQuote q = new OptionQuote("C1", OptionQuote.Right.CE, 26000, "E");
        q.bid = 100; q.ask = 100.5; q.updatedMillis = h.now - 120_000;   // two minutes old
        quotes.put("C1", q);
        NeverFills b = new NeverFills();
        OrderRunner r = new OrderRunner(c, b, quotes, h);
        Position p = new Position();
        p.type = TradeType.LONG_CALL;
        p.qty = 65;
        p.legs.add(new Leg("C1", OptionQuote.Right.CE, 26000, "E", true, 1, 100));
        r.exit(p, Engine.ExitReason.STOP, 65, false);
        for (int i = 0; i < 30; i++) { h.now += 1000; r.step(h.now); }
        assertEquals("no order at an old price", 0, b.sent.size());
        assertTrue(String.join("\n", h.alerts), h.alerts.size() == 1 && h.alerts.get(0).startsWith("Cannot place the exit"));
    }

    // ------------------------------------------------------------------ 3. relative volume after rollover

    private static List<Candle> days(LocalDate from, int n, double vol, double gapPerDay) {
        List<Candle> out = new ArrayList<>();
        LocalDate d = from;
        int got = 0;
        double px = 26000;
        while (got < n) {
            if (MarketClock.tradingDay(d)) {
                got++;
                px += gapPerDay;
                for (int s = 0; s < 75; s++) {
                    long t = d.atTime(LocalTime.of(9, 15)).plusMinutes(5L * s).atZone(MarketClock.IST).toInstant().toEpochMilli();
                    double o = px, c = px + ((s % 2 == 0) ? 6 : -6);
                    Candle k = new Candle(t, o, Math.max(o, c) + 7, Math.min(o, c) - 7, c);
                    k.volume = vol;
                    out.add(k);
                    px = c;
                }
            }
            d = d.plusDays(1);
        }
        return out;
    }

    @Test public void fix3_volumeBeforeTheRolloverIsLeftOut() {
        List<Candle> h = days(LocalDate.of(2026, 11, 2), 12, 500, 0);     // next-month days: little volume
        h.addAll(days(LocalDate.of(2026, 11, 25), 8, 5000, 0));          // main contract after expiry
        List<String> all = new ArrayList<>();
        for (Candle c : h) { String d = MarketClock.date(c.startMillis).toString(); if (!all.contains(d)) all.add(d); }
        List<String> used = FlowTracker.mainContractDays(h, all);
        assertEquals(8, used.size());
        assertTrue(used.get(0).compareTo("2026-11-25") >= 0);

        Config cfg = new Config();
        FlowTracker f = new FlowTracker(cfg, b -> {});
        f.seed(h, new ArrayList<>(), Sim.at(9, 0));
        assertEquals(8, f.relVolDays());
    }

    @Test public void fix3_tooFewDaysAfterRolloverTurnsRelativeVolumeOff() {
        List<Candle> h = days(LocalDate.of(2026, 11, 2), 15, 500, 0);
        h.addAll(days(LocalDate.of(2026, 12, 3), 2, 5000, 0));
        Config cfg = new Config();
        FlowTracker f = new FlowTracker(cfg, b -> {});
        long t0 = Sim.at(9, 15);
        f.seed(h, new ArrayList<>(), t0);
        assertEquals(2, f.relVolDays());
        for (int m = 0; m < 8; m++) {
            for (int i = 0; i < 3; i++) f.onTick(26000 + i, 0, 1000L * (m * 3 + i + 1), 1, 1, 0, 0, 0, t0 + m * 60_000L + i * 15_000L);
            f.onTimer(t0 + (m + 1) * 60_000L + 2_000);
        }
        assertTrue(Double.isNaN(f.relVol()));
    }

    // ------------------------------------------------------------------ 4. overnight gap and ATR

    @Test public void fix4_overnightGapDoesNotInflateAtr() {
        List<Candle> flat = days(LocalDate.of(2026, 11, 2), 3, 5000, 0);
        List<Candle> gappy = days(LocalDate.of(2026, 11, 2), 3, 5000, 300);   // 300-point gap every morning
        // Use the bars right after the 2nd day's open: 14 bars, first one is the gap bar
        List<Candle> a = flat.subList(70, 90), b = gappy.subList(70, 90);
        assertEquals(Indicators.atr(a, 14), Indicators.atr(b, 14), 1e-9);
        double withinDay = Indicators.atr(flat.subList(0, 20), 14);
        assertTrue(Indicators.atr(b, 14) < withinDay * 1.5);
    }

    // ------------------------------------------------------------------ 5. old option prices

    @Test public void fix5_oldOptionPricesAreNotUsed() {
        long now = Sim.at(10, 0);
        Config c = new Config();
        List<OptionQuote> chain = new ArrayList<>();
        for (double k = 25700; k <= 26300; k += 50) {
            OptionQuote ce = new OptionQuote("C" + (int) k, OptionQuote.Right.CE, k, "E");
            ce.delta = 0.5; ce.bid = 100; ce.ask = 100.5; ce.updatedMillis = now - 60_000;   // a minute old
            chain.add(ce);
        }
        StrategyBuilder.Plan plan = new StrategyBuilder(c).build(TradeType.LONG_CALL, 26000, "E", chain, now);
        assertFalse(plan.ok());
        assertTrue(plan.rejected, plan.rejected.contains("old"));
        for (OptionQuote q : chain) q.updatedMillis = now - 2_000;
        assertTrue(new StrategyBuilder(c).build(TradeType.LONG_CALL, 26000, "E", chain, now).ok());

        OptionQuote q = chain.get(6);
        q.updatedMillis = now - 60_000;
        Position p = new Position();
        p.type = TradeType.LONG_CALL;
        p.qty = 65;
        p.legs.add(new Leg(q.securityId, q.right, q.strike, "E", true, 1, 100));
        Map<String, OptionQuote> m = new LinkedHashMap<>();
        m.put(q.securityId, q);
        assertTrue(Double.isNaN(p.markToMarket(m, now, c.quoteMaxAgeMillis)));
        q.updatedMillis = now - 1_000;
        assertFalse(Double.isNaN(p.markToMarket(m, now, c.quoteMaxAgeMillis)));
    }

    @Test public void fix5_paperOrdersNeverFillAtOldPrices() {
        long[] clock = {Sim.at(10, 0)};
        OptionQuote q = new OptionQuote("C1", OptionQuote.Right.CE, 26000, "E");
        q.bid = 100; q.ask = 100.5; q.updatedMillis = clock[0] - 120_000;
        PaperBroker b = new PaperBroker(id -> q, 0.5, 10_000, () -> clock[0]);
        Broker.OrderUpdate u = b.submit(new Broker.OrderRequest("X1", "C1", "C1", true, 65, 102));
        assertFalse(u.isFinal());
        q.updatedMillis = clock[0];
        assertEquals(Broker.Status.TRADED, b.status("X1").status);
    }

    // ------------------------------------------------------------------ 6. sizing counts the bid-ask

    @Test public void fix6_sizingCountsTheBidAskPaid() {
        Config c = new Config();
        List<OptionQuote> tight = new ArrayList<>(), wide = new ArrayList<>();
        for (double k = 25700; k <= 26300; k += 50) {
            OptionQuote t = new OptionQuote("C" + (int) k, OptionQuote.Right.CE, k, "E");
            t.delta = 0.55; t.bid = 100; t.ask = 100.05;
            tight.add(t);
            OptionQuote w = new OptionQuote("C" + (int) k, OptionQuote.Right.CE, k, "E");
            w.delta = 0.55; w.bid = 100; w.ask = 101;
            wide.add(w);
        }
        StrategyBuilder.Plan pt = new StrategyBuilder(c).build(TradeType.LONG_CALL, 26000, "E", tight);
        StrategyBuilder.Plan pw = new StrategyBuilder(c).build(TradeType.LONG_CALL, 26000, "E", wide);
        assertTrue(pw.rejected, pw.ok());
        assertEquals(1.0, pw.spreadCost, 1e-9);
        Sizer.Result rt = new Sizer(c, new Charges()).size(pt, 8, 10_000, 1, 1e7);
        Sizer.Result rw = new Sizer(c, new Charges()).size(pw, 8, 10_000, 1, 1e7);
        assertTrue(rw.lossAtStopRs / rw.qty > rt.lossAtStopRs / rt.qty + 0.9);
        // loss at the stop now includes the bid-ask: 8 × 0.55 × 1.2 + 1 per unit
        assertEquals((8 * 0.55 * 1.2 + 1) * rw.qty, rw.lossAtStopRs, 1e-6);
        assertTrue(rw.lossAtStopRs + rw.chargesRs <= 10_000);
    }

    // ------------------------------------------------------------------ 7. token renewal

    @Test public void fix7_tokenRenewsFromSixHoursAtAnyStart() {
        long none = Long.MAX_VALUE;
        assertEquals(TokenRules.Action.NONE, TokenRules.decide(3, true, false, none));
        assertEquals(TokenRules.Action.RENEW, TokenRules.decide(7, true, false, none));     // e.g. next morning's start
        assertEquals(TokenRules.Action.RENEW, TokenRules.decide(19, true, false, none));    // v1.2 waited for 20 h
        assertEquals(TokenRules.Action.NONE, TokenRules.decide(10, true, true, none));      // order working: wait
        assertEquals(TokenRules.Action.NONE, TokenRules.decide(10, true, false, 60_000));   // failed a minute ago
        assertEquals(TokenRules.Action.WARN, TokenRules.decide(21, false, false, none));    // auto-renew off
        assertEquals(TokenRules.Action.WARN, TokenRules.decide(25, true, false, none));     // too late to renew
    }

    // ------------------------------------------------------------------ 8. restart alert

    @Test public void fix8_restartByAndroidIsReported() {
        assertNull(RestartNote.message(false, true, "TRADING", false));     // normal start after Stop bot
        String a = RestartNote.message(true, false, "TRADING", true);
        assertNotNull(a);
        assertTrue(a, a.contains("restarted") && a.contains("restored") && a.contains("Start trading"));
        String b = RestartNote.message(false, false, "READY", false);    // killed earlier, user started it again
        assertNotNull(b);
        assertFalse(b.contains("Start trading"));
    }

    // ------------------------------------------------------------------ 9. live orders off the engine thread

    /** Runs queued jobs only when asked, so we can see the engine never waits. */
    private static final class ManualExecutor implements java.util.concurrent.Executor {
        final Deque<Runnable> q = new ArrayDeque<>();
        public void execute(Runnable r) { q.add(r); }
        void runAll() { while (!q.isEmpty()) q.poll().run(); }
    }

    /** A broker that would take 8 seconds per call on the engine thread. */
    private static final class SlowBroker implements Broker {
        int calls;
        boolean throwOnSubmit;
        Status answer = Status.TRADED;
        public OrderUpdate submit(OrderRequest r) throws IOException {
            calls++;
            if (throwOnSubmit) throw new IOException("timeout");
            return new OrderUpdate("D1", Status.PENDING, 0, 0, "");
        }
        public OrderUpdate status(String cid) {
            calls++;
            return answer == Status.NOT_FOUND ? new OrderUpdate("", Status.NOT_FOUND, 0, 0, "")
                    : new OrderUpdate("D1", answer, 65, 100, "");
        }
        public void cancel(String id) { calls++; }
        public boolean isLive() { return true; }
    }

    @Test public void fix9_orderCallsRunInTheBackground() throws Exception {
        long[] now = {1_000_000};
        ManualExecutor ex = new ManualExecutor();
        SlowBroker slow = new SlowBroker();
        AsyncBroker b = new AsyncBroker(slow, ex, () -> now[0]);
        Broker.OrderUpdate u = b.submit(new Broker.OrderRequest("X1", "C1", "C1", true, 65, 101));
        assertEquals("engine thread made no network call", 0, slow.calls);
        assertEquals(Broker.Status.PENDING, u.status);
        ex.runAll();
        assertEquals(1, slow.calls);
        now[0] += 1_000;
        assertEquals(Broker.Status.PENDING, b.status("X1").status);   // answers at once from what it knows
        assertEquals(1, slow.calls);
        ex.runAll();                                                  // background check
        assertEquals(Broker.Status.TRADED, b.status("X1").status);
        b.cancel("D1");
        assertEquals(2, slow.calls);
        ex.runAll();
        assertEquals(3, slow.calls);
        assertTrue(b.isLive());
    }

    @Test public void fix9_unknownOutcomeWaits30sBeforeNotFound() throws Exception {
        long[] now = {1_000_000};
        ManualExecutor ex = new ManualExecutor();
        SlowBroker slow = new SlowBroker();
        slow.throwOnSubmit = true;
        slow.answer = Broker.Status.NOT_FOUND;
        AsyncBroker b = new AsyncBroker(slow, ex, () -> now[0]);
        b.submit(new Broker.OrderRequest("X1", "C1", "C1", true, 65, 101));
        ex.runAll();
        for (int i = 0; i < 20; i++) { now[0] += 1_000; b.status("X1"); ex.runAll(); }
        assertEquals(Broker.Status.PENDING, b.status("X1").status);
        for (int i = 0; i < 15; i++) { now[0] += 1_000; b.status("X1"); ex.runAll(); }
        assertEquals(Broker.Status.NOT_FOUND, b.status("X1").status);
    }

    @Test public void fix9_paperModeStillReportsAsPaper() {
        PaperBroker paper = new PaperBroker(id -> null, 0, 10_000, () -> 0L);
        assertFalse(new AsyncBroker(paper, new ManualExecutor(), () -> 0L).isLive());
    }

    // ------------------------------------------------------------------ 10. RBI / Budget days

    @Test public void fix10_noEntriesBefore1230OnRbiAndBudgetDays() {
        Sim s = new Sim();
        LocalDate rbi = LocalDate.of(2026, 12, 4);
        long ten = rbi.atTime(10, 0).atZone(MarketClock.IST).toInstant().toEpochMilli();
        long one = rbi.atTime(13, 0).atZone(MarketClock.IST).toInstant().toEpochMilli();
        String why = s.engine.limits(ten);
        assertNotNull(why);
        assertTrue(why, why.contains("RBI policy / Budget day"));
        assertNull(s.engine.limits(one));
        long budget = LocalDate.of(2027, 2, 1).atTime(11, 0).atZone(MarketClock.IST).toInstant().toEpochMilli();
        assertTrue(s.engine.limits(budget).contains("Budget"));
        long normal = Sim.at(10, 0);
        assertNull(s.engine.limits(normal));
    }

    // ------------------------------------------------------------------ 11. settings all or nothing

    private static Map<String, String> goodSettings() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("capital", "300000"); m.put("risk_per_trade", "10,000"); m.put("daily_loss", "20000");
        m.put("max_trades", "4"); m.put("max_consec_losses", "2"); m.put("full_score", "6"); m.put("half_score", "5");
        m.put("vix_spread", "18"); m.put("time_stop_min", "10"); m.put("lot_size", "65"); m.put("max_lots", "10");
        return m;
    }

    @Test public void fix11_settingsAreCheckedBeforeAnythingIsSaved() {
        Map<String, Double> ok = SettingsCheck.numbers(goodSettings());
        assertEquals(11, ok.size());
        assertEquals(10_000, ok.get("risk_per_trade"), 1e-9);

        Map<String, String> bad = goodSettings();
        bad.put("max_lots", "abc");                       // last box bad
        try { SettingsCheck.numbers(bad); fail(); } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Max lots") && e.getMessage().contains("Nothing was saved"));
        }
        Map<String, String> order = goodSettings();
        order.put("half_score", "7");
        try { SettingsCheck.numbers(order); fail(); } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("half size"));
        }
        Map<String, String> range = goodSettings();
        range.put("lot_size", "0");
        try { SettingsCheck.numbers(range); fail(); } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("Lot size"));
        }
    }
}
