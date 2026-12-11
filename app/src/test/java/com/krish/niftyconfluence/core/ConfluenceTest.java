package com.krish.niftyconfluence.core;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ConfluenceTest {

    // ------------------------------------------------------------------ Step 3 and Step 5 rules

    private static Signals.Reading reading() {
        Signals.Reading r = new Signals.Reading();
        r.fut = 26100; r.vwap = 26080; r.upShare = 0.8; r.up = 40; r.known = 50; r.total = 50;
        return r;
    }

    @Test public void regimeNeedsVwapAndBreadthToAgree() {
        Config c = new Config();
        Signals.Reading r = reading();
        assertEquals(Signals.Regime.UP, Signals.regime(r, c));
        r.upShare = 0.5;
        assertEquals(Signals.Regime.SIDEWAYS, Signals.regime(r, c));
        r.fut = 26000; r.upShare = 0.3;
        assertEquals(Signals.Regime.DOWN, Signals.regime(r, c));
        r.upShare = Double.NaN;
        assertEquals(Signals.Regime.UNKNOWN, Signals.regime(r, c));
    }

    @Test public void scoreAddsAllEightChecks() {
        Config c = new Config();
        Signals.Reading r = reading();
        r.relVol = 2; r.delta5 = 5000; r.deltaHigh = true; r.obi = 1.5; r.oi = FlowTracker.OiState.LONG_BUILDUP;
        r.pcrChg = 0.05; r.tickSpeed = 2; r.upShare = 0.8; r.fii = 1;
        assertEquals(10, Signals.score(r, true, c).score);
        assertEquals(2, Signals.score(r, false, c).score);   // volume and tick speed count both ways
        r.deltaHigh = false; r.oi = FlowTracker.OiState.SHORT_COVERING; r.fii = 0;
        assertEquals(7, Signals.score(r, true, c).score);
    }

    @Test public void putScoreMirrorsCallScore() {
        Config c = new Config();
        Signals.Reading r = reading();
        r.relVol = 2; r.delta5 = -5000; r.deltaLow = true; r.obi = 0.6; r.oi = FlowTracker.OiState.SHORT_BUILDUP;
        r.pcrChg = -0.05; r.tickSpeed = 2; r.upShare = 0.2; r.fii = -1;
        assertEquals(10, Signals.score(r, false, c).score);
    }

    @Test public void sizeFactorFollowsScore() {
        Config c = new Config();
        assertEquals(1.0, Signals.sizeFactor(6, c), 1e-9);
        assertEquals(0.5, Signals.sizeFactor(5, c), 1e-9);
        assertEquals(0.0, Signals.sizeFactor(4, c), 1e-9);
    }

    @Test public void vixPicksSpreadMode() {
        Config c = new Config();
        Signals.Reading r = reading();
        r.vix = 14; r.vixChg = 0.02;
        assertFalse(Signals.spreadMode(r, c));
        r.vix = 19;
        assertTrue(Signals.spreadMode(r, c));
        r.vix = 14; r.vixChg = 0.09;
        assertTrue(Signals.spreadMode(r, c));
    }

    // ------------------------------------------------------------------ Step 6 and Step 8

    private static List<OptionQuote> chain(double spot) {
        List<OptionQuote> out = new ArrayList<>();
        for (double k = spot - 300; k <= spot + 300; k += 50) {
            OptionQuote ce = new OptionQuote("C" + (int) k, OptionQuote.Right.CE, k, "E");
            ce.delta = Math.max(0.05, Math.min(0.95, 0.5 - (k - spot) / 600));
            ce.bid = 100; ce.ask = 100.5;
            OptionQuote pe = new OptionQuote("P" + (int) k, OptionQuote.Right.PE, k, "E");
            pe.delta = ce.delta - 1;
            pe.bid = 100; pe.ask = 100.5;
            out.add(ce);
            out.add(pe);
        }
        return out;
    }

    @Test public void picksStrikeNearestDelta055() {
        Config c = new Config();
        StrategyBuilder.Plan p = new StrategyBuilder(c).build(TradeType.LONG_CALL, 26000, "E", chain(26000));
        assertTrue(p.rejected, p.ok());
        assertEquals(25950, p.legs.get(0).strike, 0.01);    // 1 ITM call has delta 0.583 vs ATM 0.5
        StrategyBuilder.Plan s = new StrategyBuilder(c).build(TradeType.BEAR_PUT_SPREAD, 26000, "E", chain(26000));
        assertTrue(s.rejected, s.ok());
        assertEquals(2, s.legs.size());
        assertEquals(25900, s.legs.get(1).strike, 0.01);     // sold put 2 strikes OTM from ATM
        assertFalse(s.legs.get(1).buy);
    }

    @Test public void wideSpreadIsRejected() {
        Config c = new Config();
        List<OptionQuote> ch = chain(26000);
        for (OptionQuote q : ch) { q.bid = 100; q.ask = 102; }
        StrategyBuilder.Plan p = new StrategyBuilder(c).build(TradeType.LONG_CALL, 26000, "E", ch);
        assertFalse(p.ok());
        assertTrue(p.rejected.contains("bid-ask"));
    }

    @Test public void sizerUsesStopTimesDelta() {
        Config c = new Config();
        c.riskPerTrade = 10_000;
        StrategyBuilder.Plan p = new StrategyBuilder(c).build(TradeType.LONG_CALL, 26000, "E", chain(26000));
        Sizer.Result full = new Sizer(c, new Charges()).size(p, 20, 10_000, 1.0, 1e7);
        // 20 pts × 0.583 × 1.2 ≈ 14 + 0.5 bid-ask per unit → ≈ ₹943 per lot + charges → 9 lots
        assertTrue(full.ok());
        assertEquals(9, full.lots);
        assertTrue(full.lossAtStopRs + full.chargesRs <= 10_000);
        Sizer.Result half = new Sizer(c, new Charges()).size(p, 40, 10_000, 0.5, 1e7);
        assertTrue(half.lots >= 1 && half.lots <= 3);
        Sizer.Result none = new Sizer(c, new Charges()).size(p, 400, 1_000, 1.0, 1e7);
        assertFalse(none.ok());
    }

    // ------------------------------------------------------------------ the tape

    @Test public void deltaCountsBuyersAndSellers() {
        Config c = new Config();
        FlowTracker f = new FlowTracker(c, b -> {});
        long t = Sim.at(10, 0);
        f.onTick(100, 0, 1000, 1, 1, 0, 99.5, 100, t);       // first tick: no volume change yet
        f.onTick(100.5, 0, 1500, 1, 1, 0, 100, 100.5, t + 1000);   // at ask → +500
        f.onTick(100, 0, 1700, 1, 1, 0, 99.5, 100, t + 2000);      // at prev bid (100) → −200
        assertEquals(300, f.cumDelta(), 1e-9);
    }

    @Test public void oiStateReadsPriceAndOi() {
        Sim s = new Sim();
        s.seedHistory(26000);
        s.now = Sim.at(9, 15);
        for (int i = 0; i < 16; i++) s.minute(26100 + i * 3, 3000, true, 20_000);
        assertEquals(FlowTracker.OiState.LONG_BUILDUP, s.engine.flow().oiState());
        for (int i = 0; i < 16; i++) s.minute(26145 - i * 3, 3000, false, -20_000);
        assertEquals(FlowTracker.OiState.LONG_UNWINDING, s.engine.flow().oiState());
    }

    @Test public void instrumentListFindsFuturesStocksAndVix() throws Exception {
        String csv = "SEM_EXM_EXCH_ID,SEM_SEGMENT,SEM_SMST_SECURITY_ID,SEM_INSTRUMENT_NAME,SEM_EXPIRY_CODE,SEM_TRADING_SYMBOL,SEM_LOT_UNITS,"
                + "SEM_CUSTOM_SYMBOL,SEM_EXPIRY_DATE,SEM_STRIKE_PRICE,SEM_OPTION_TYPE,SEM_TICK_SIZE,SEM_EXPIRY_FLAG,SEM_EXCH_INSTRUMENT_TYPE,SEM_SERIES,SM_SYMBOL_NAME\n"
                + "NSE,D,111,FUTIDX,0,NIFTY-Dec2026-FUT,65.0,NIFTY DEC FUT,2026-12-29 14:30:00,-0.01,XX,10,M,FUTIDX,NA,NIFTY\n"
                + "NSE,D,112,FUTIDX,0,NIFTY-Jan2027-FUT,65.0,NIFTY JAN FUT,2027-01-26 14:30:00,-0.01,XX,10,M,FUTIDX,NA,NIFTY\n"
                + "NSE,D,113,FUTIDX,0,BANKNIFTY-Dec2026-FUT,30.0,BANKNIFTY DEC FUT,2026-12-29 14:30:00,-0.01,XX,10,M,FUTIDX,NA,BANKNIFTY\n"
                + "NSE,E,2885,EQUITY,,RELIANCE,1.0,Reliance,,,,5,NA,ES,EQ,RELIANCE INDUSTRIES LTD\n"
                + "NSE,E,2031,EQUITY,,M&M,1.0,M&M,,,,5,NA,ES,EQ,\"MAHINDRA & MAHINDRA, LTD\"\n"
                + "NSE,E,9999,EQUITY,,RELIANCE,1.0,Reliance,,,,5,NA,ES,BE,RELIANCE BE\n"
                + "NSE,I,21,INDEX,,INDIA VIX,1.0,India VIX,,,,5,NA,INDEX,NA,INDIA VIX\n";
        java.util.Set<String> want = new java.util.HashSet<>(java.util.Arrays.asList("RELIANCE", "M&M", "TCS"));
        ScripIndex.Result r = ScripIndex.scan(new java.io.BufferedReader(new java.io.StringReader(csv)), want,
                java.time.LocalDate.of(2026, 12, 10));
        assertEquals("111", r.futId);
        assertEquals(65, r.futLot);
        assertEquals("2026-12-29", r.futExpiry);
        assertEquals(2, r.stocks.size());
        assertEquals("M&M", r.stocks.get("2031"));
        assertEquals("21", r.vixId);
        // on the December expiry day the January contract is used
        ScripIndex.Result r2 = ScripIndex.scan(new java.io.BufferedReader(new java.io.StringReader(csv)), want,
                java.time.LocalDate.of(2026, 12, 29));
        assertEquals("112", r2.futId);
        ScripIndex.Result back = ScripIndex.Result.fromMap(Json.obj(Json.parse(Json.write(r.toMap()))));
        assertEquals(r.stocks, back.stocks);
    }

    @Test public void expiryDayContractOnlyBefore1pm() {
        java.util.List<String> ex = java.util.Arrays.asList("2026-12-15", "2026-12-22");
        long morning = java.time.LocalDate.of(2026, 12, 15).atTime(10, 0).atZone(MarketClock.IST).toInstant().toEpochMilli();
        long afternoon = java.time.LocalDate.of(2026, 12, 15).atTime(13, 5).atZone(MarketClock.IST).toInstant().toEpochMilli();
        assertEquals("2026-12-15", MarketClock.chooseTradeExpiry(ex, morning, true, 13 * 60));
        assertEquals("2026-12-22", MarketClock.chooseTradeExpiry(ex, afternoon, true, 13 * 60));
        assertEquals("2026-12-22", MarketClock.chooseTradeExpiry(ex, morning, false, 13 * 60));
    }

    @Test public void feedParserReadsFullAndPrevClosePackets() {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(162 + 16).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put(0, (byte) 8); b.putShort(1, (short) 162); b.put(3, (byte) 2); b.putInt(4, 111);
        b.putFloat(8, 26150.5f); b.putShort(12, (short) 75); b.putInt(14, 1000); b.putFloat(18, 26120.25f);
        b.putInt(22, 1_234_000); b.putInt(26, 400_000); b.putInt(30, 600_000); b.putInt(34, 12_000_000);
        b.putFloat(62 + 12, 26150f); b.putFloat(62 + 16, 26151f);
        b.put(162, (byte) 6); b.putShort(163, (short) 16); b.put(165, (byte) 1); b.putInt(166, 2885); b.putFloat(170, 1234.5f);
        final FeedParser.Full[] got = new FeedParser.Full[1];
        final double[] pc = new double[1];
        FeedParser.parse(b.array(), new FeedParser.Handler() {
            public void onPrice(int s, String id, double ltp, double bid, double ask, double oi) {}
            public void onDisconnect(int r) {}
            public void onParseError(String m) { throw new AssertionError(m); }
            public void onFull(int s, String id, FeedParser.Full f) { got[0] = f; }
            public void onPrevClose(int s, String id, double p) { pc[0] = p; }
        });
        assertNotNull(got[0]);
        assertEquals(26120.25, got[0].atp, 1e-6);
        assertEquals(1_234_000, got[0].volume);
        assertEquals(600_000, got[0].totalBuyQty);
        assertEquals(400_000, got[0].totalSellQty);
        assertEquals(12_000_000, got[0].oi, 1e-6);
        assertEquals(26151, got[0].ask, 1e-6);
        assertEquals(1234.5, pc[0], 1e-6);
    }

    // ------------------------------------------------------------------ full flow

    /** Trend up, pull back to VWAP, turn up with volume → enters a call; 1.5R books half; breakeven stop closes. */
    @Test public void vwapPullbackEntersAndManagesTheTrade() {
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
        assertEquals(BotState.TRADING, s.engine.state());

        double px = 26100;
        for (int i = 0; i < 25; i++) { px += 4; s.minute(px, 1200, true, 10_000); }   // 09:15–09:39 up trend
        for (int i = 0; i < 6; i++) { px -= 9; s.minute(px, 600, false, 2_000); }    // pull back toward VWAP
        assertNull("no trade before the trigger:\n" + s.dump(), s.engine.position());
        s.minute(px + 14, 4000, true, 30_000);                                         // turn up with volume
        s.idle(3);
        Position p = s.engine.position();
        assertNotNull("expected an entry:\n" + s.dump(), p);
        assertEquals(TradeType.LONG_CALL, p.type);
        assertTrue(p.setup.contains("A"));
        assertTrue(p.score >= 5);
        assertTrue(p.stopFut < p.entryFut && p.target1Fut > p.entryFut);
        int startQty = p.qty;

        // run to target 1 → half booked, stop at breakeven
        double target = p.target1Fut;
        double cur = s.fut;
        while (cur < target + 2) { cur += 6; s.minute(cur, 2500, true, 10_000); }
        s.idle(3);
        p = s.engine.position();
        assertNotNull("position should still be open after the half exit:\n" + s.dump(), p);
        assertTrue(p.target1Done);
        assertTrue("half closed", p.qty < startQty);
        assertEquals(p.entryFut, p.stopFut, 1e-9);

        // fall back through breakeven → rest closes
        while (s.engine.position() != null && cur > p.entryFut - 20) { cur -= 8; s.minute(cur, 2000, false, -5_000); s.idle(2); }
        assertNull("trade should be closed:\n" + s.dump(), s.engine.position());
        assertEquals(1, s.trades.size());
        TradeRecord t = s.trades.get(0);
        assertTrue(t.exitReason, t.exitReason.contains("half booked"));
        assertEquals(1, s.engine.day().entries);
    }

    @Test public void noEntryWhenSideways() {
        Sim s = new Sim();
        s.seedHistory(26000);
        s.stocks(25, 25);                     // breadth 50% → sideways
        s.engine.onVix(13);
        s.now = Sim.at(9, 15);
        s.chain(26050);
        s.engine.setState(BotState.READY, "test");
        s.engine.startTrading();
        double px = 26100;
        for (int i = 0; i < 40; i++) { px += (i % 7 < 5) ? 10 : -22; s.minute(px, 1500, true, 5_000); }
        assertNull(s.engine.position());
        assertTrue(s.lastReading().action, s.lastReading().action.contains("sideways"));
    }

    @Test public void timeStopClosesASlowTrade() {
        Sim s = new Sim();
        s.seedHistory(26000);
        s.stocks(40, 10);
        s.engine.onVix(13);
        s.engine.setVixPrevClose(13);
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
        Position p = s.engine.position();
        assertNotNull("expected an entry:\n" + s.dump(), p);
        double flat = s.fut;
        for (int i = 0; i < 12 && s.engine.position() != null; i++) { s.minute(flat + (i % 2), 800, true, 0); }
        assertNull("time stop should close it:\n" + s.dump(), s.engine.position());
        assertTrue(s.trades.get(0).exitReason.startsWith("TIME_STOP") || s.trades.get(0).exitReason.startsWith("FLOW_TURN"));
    }
}
