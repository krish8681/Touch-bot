package com.krish.niftyconfluence.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The trading brain of the NIFTY Flow Confluence strategy. Single-threaded: every public method
 * must be called from the same engine thread.
 *
 * Once a minute (each closed 1-minute NIFTY futures bar) it reads the 12 indicators, finds the
 * regime, looks for Setup A (VWAP pullback) or Setup B (breakout), scores the trade 0–10 and,
 * at 5 or more, buys an option or a debit spread sized to the max loss. Every second it manages
 * the open trade on the futures price: stop, half at 1.5R, trail, time stop, hard exit.
 * If futures prices stop coming while a trade is open, it alerts and manages the trade on the
 * option price instead (planned loss, 40% premium stop) until they come back.
 */
public final class Engine implements FlowTracker.Sink, OrderRunner.Host {

    public enum ExitReason { STOP, BREAKEVEN_STOP, TARGET1_HALF, TRAIL, VWAP_CROSS, FLOW_TURN, OI_FLIP,
        TIME_STOP, END_OF_DAY, PREMIUM_STOP, PRICE_STOP, EMERGENCY, UNWIND }

    public interface Listener {
        void onLog(String level, String message);
        void onDecision(Signals.Reading r);
        void onStateChanged(BotState s, String why);
        void onPositionChanged(Position p);      // null when flat
        void onPositionSaved(String json);       // "" when flat
        void onTradeClosed(TradeRecord t);
        void onStatsChanged(DayStats d);
        void onAlert(String message);
        void onMinuteRow(String date, String csvLine);
    }

    public static final String CSV_HEADER = "time,fut,vwap,atr5,atr_pct,rel_vol,cum_delta,delta5,delta_high,delta_low,"
            + "obi,oi_state,pcr,pcr_chg15,tick_speed,stocks_up,stocks_known,vix,vix_chg,fii,regime,trig_a,trig_b,"
            + "score_ce,score_pe,spread_mode,position,action";

    // ------------------------------------------------------------------ parts

    private final Config cfg;
    private final Charges charges;
    private final Broker broker;
    private final Listener out;
    private final FlowTracker flow;
    private final Breadth breadth = new Breadth();
    private final PcrTracker pcr = new PcrTracker(500);
    private final StrategyBuilder builder;
    private final Sizer sizer;
    private final OrderRunner orders;
    private final Map<String, OptionQuote> quotes = new LinkedHashMap<>();

    // ------------------------------------------------------------------ state

    private BotState state = BotState.OFF;
    private DayStats day = new DayStats();
    private Position position;
    private Signals.Reading last;
    private String tradeExpiry = "", futId = "";
    private double spot, vix = Double.NaN, vixPrevClose = Double.NaN, availableFunds, lastAtr = Double.NaN;
    private int fii;
    private long lastSpotMillis, nowMillis, lastStaleWarn, futStaleSince;
    private boolean blindAlerted;
    private boolean emergencyRequested;
    private final Set<String> acknowledgedIds = new HashSet<>();
    private final Set<String> lastStrangerIds = new HashSet<>();

    // entry waiting for fills
    private String pendSetup = "", pendContext = "", pendScoreText = "";
    private int pendScore;
    private double pendStopPts;
    private String entryContext = "", entryScoreText = "";

    public Engine(Config cfg, Charges charges, Broker broker, Listener out) {
        this.cfg = cfg;
        this.charges = charges;
        this.broker = broker;
        this.out = out;
        this.flow = new FlowTracker(cfg, this);
        this.builder = new StrategyBuilder(cfg);
        this.sizer = new Sizer(cfg, charges);
        this.orders = new OrderRunner(cfg, broker, quotes, this);
        this.availableFunds = cfg.capital;
    }

    // ------------------------------------------------------------------ read-only views

    public BotState state() { return state; }
    public Position position() { return position; }
    public DayStats day() { return day; }
    public Signals.Reading lastReading() { return last; }
    public double spot() { return spot; }
    public long lastSpotMillis() { return lastSpotMillis; }
    public Collection<OptionQuote> quotes() { return quotes.values(); }
    public OptionQuote quote(String id) { return quotes.get(id); }
    public boolean busy() { return orders.busy(); }
    public String jobText() { return orders.text(); }
    public String tradeExpiry() { return tradeExpiry; }
    public Config config() { return cfg; }
    public FlowTracker flow() { return flow; }
    public Breadth breadth() { return breadth; }
    public String futId() { return futId; }
    public double vix() { return vix; }
    public double vixPrevClose() { return vixPrevClose; }
    public int fiiBias() { return fii; }
    public double pcrNow() { return PcrTracker.compute(quotes.values(), tradeExpiry, spot, 500); }

    public Set<String> neededExpiries() {
        Set<String> s = new LinkedHashSet<>();
        if (!tradeExpiry.isEmpty()) s.add(tradeExpiry);
        if (position != null && !position.expiry.isEmpty()) s.add(position.expiry);
        return s;
    }

    /** Option contracts to stream live: near the money for trading plus every leg we hold or are placing. */
    public Set<String> wantedContracts(double band) {
        Set<String> ids = new LinkedHashSet<>();
        for (OptionQuote q : quotes.values())
            if (q.expiry.equals(tradeExpiry) && spot > 0 && Math.abs(q.strike - spot) <= band) ids.add(q.securityId);
        if (position != null) for (Leg l : position.legs) ids.add(l.securityId);
        if (orders.job() != null) for (OrderRunner.LegOrder o : orders.job().orders) ids.add(o.leg.securityId);
        return ids;
    }

    // ------------------------------------------------------------------ control

    @Override public void setState(BotState s, String why) {
        if (s == state) return;
        state = s;
        out.onStateChanged(s, why);
        log("INFO", "State → " + s + (why == null || why.isEmpty() ? "" : " (" + why + ")"));
    }

    public boolean startTrading() {
        if (state == BotState.READY || state == BotState.PAUSED) { setState(BotState.TRADING, "started by you"); return true; }
        log("WARN", "Cannot start trading while " + state);
        return false;
    }

    @Override public void pause(String why) { if (state == BotState.TRADING) setState(BotState.PAUSED, why); }

    public void acknowledgeRecovery() {
        acknowledgedIds.addAll(lastStrangerIds);
        if (state == BotState.RECOVERY || state == BotState.ERROR) setState(BotState.READY, "you confirmed the account is OK");
    }

    public void restoreDay(DayStats saved) { if (saved != null) day = saved; }
    public void setAvailableFunds(double f) { availableFunds = f; }
    public void setFiiBias(int bias) { fii = Integer.signum(bias); }

    public void setTradeExpiry(String e) {
        if (e != null && !e.equals(tradeExpiry)) {
            tradeExpiry = e;
            log("INFO", "Trading expiry " + e);
        }
    }

    /** Bring back a position saved before the app stopped. */
    public void restorePosition(Position p) {
        if (p == null || p.legs.isEmpty() || p.qty <= 0) return;
        position = p;
        log("INFO", "Restored open position: " + p.summary() + " qty " + p.qty);
        out.onPositionChanged(position);
    }

    public void emergencyExit(long now) {
        nowMillis = now;
        pause("emergency exit");
        if (position != null) {
            emergencyRequested = true;
            if (!orders.busy()) startExit(ExitReason.EMERGENCY, position.qty, false);
        } else if (orders.entering()) {
            emergencyRequested = true;
            log("INFO", "Emergency: entry in progress will be unwound");
            orders.abortEntry("emergency exit");
        } else {
            log("INFO", "Emergency exit: nothing open");
        }
    }

    // ------------------------------------------------------------------ data in

    public void setFutId(String id) { futId = id == null ? "" : id; }

    public void seedFutures(List<Candle> fiveMin, List<Candle> oneMinToday, long now) {
        flow.seed(fiveMin, oneMinToday, now);
        log("INFO", String.format(Locale.US, "Futures history: %d five-min bars, %d one-min bars today. ATR %.1f",
                fiveMin.size(), oneMinToday.size(), flow.atr()));
        int d = flow.relVolDays();
        if (d >= cfg.minRelVolDays) log("INFO", "Normal volume uses " + d + " days when this futures contract was the main one");
        else log("WARN", "Only " + d + " day(s) since this futures contract became the main one — the relative volume check"
                + " is off until there are " + cfg.minRelVolDays);
    }

    public void onFutTick(double ltp, double atp, long volume, long totBuy, long totSell, double oi,
                          double bid, double ask, long now) {
        nowMillis = now;
        flow.onTick(ltp, atp, volume, totBuy, totSell, oi, bid, ask, now);
    }

    public void setStocks(Map<String, String> idToSymbol) {
        breadth.setStocks(idToSymbol);
        log("INFO", "Breadth list: " + idToSymbol.size() + " NIFTY 50 stocks");
    }

    public void onStockPrevClose(String id, double pc) { breadth.onPrevClose(id, pc); }
    public void seedStockPrevClose(String id, double pc) { breadth.seedPrevClose(id, pc); }
    public void onStockLtp(String id, double ltp) { breadth.onLtp(id, ltp); }

    public void onVix(double v) { if (v > 0) vix = v; }
    public void setVixPrevClose(double v) { if (v > 0) vixPrevClose = v; }

    public void onSpot(double price, long now) {
        nowMillis = now;
        if (price <= 0) return;
        spot = price;
        lastSpotMillis = now;
    }

    public OptionQuote upsertContract(String securityId, OptionQuote.Right right, double strike, String expiry,
                                      double delta, double iv, double oi, double ltp, double bid, double ask, long now) {
        OptionQuote q = quotes.get(securityId);
        if (q == null) { q = new OptionQuote(securityId, right, strike, expiry); quotes.put(securityId, q); }
        q.delta = delta; q.iv = iv; q.oi = oi;
        if (now - q.updatedMillis > 2_000) { q.ltp = ltp; q.bid = bid; q.ask = ask; q.updatedMillis = now; }
        return q;
    }

    public void onOptionTick(String securityId, double ltp, double bid, double ask, long now) {
        nowMillis = now;
        OptionQuote q = quotes.get(securityId);
        if (q == null) return;
        if (ltp > 0) q.ltp = ltp;
        if (bid > 0) q.bid = bid;
        if (ask > 0) q.ask = ask;
        q.updatedMillis = now;
    }

    public void onDepth(String securityId, double[] bidPx, int[] bidQty, double[] askPx, int[] askQty, long now) {
        OptionQuote q = quotes.get(securityId);
        if (q != null) q.setDepth(bidPx, bidQty, askPx, askQty, now);
    }

    /** Compare with the real Dhan account (live mode blocks entries on surprises). */
    public void reconcile(List<BrokerPosition> brokerPositions) {
        Set<String> ours = new HashSet<>();
        if (position != null) for (Leg l : position.legs) ours.add(l.securityId);
        if (orders.job() != null) for (OrderRunner.LegOrder o : orders.job().orders) ours.add(o.leg.securityId);
        List<String> strangers = new ArrayList<>();
        lastStrangerIds.clear();
        for (BrokerPosition b : brokerPositions) {
            if (b.netQty == 0) continue;
            if ((broker.isLive() && ours.contains(b.securityId)) || acknowledgedIds.contains(b.securityId)) continue;
            strangers.add(b.symbol + " qty " + b.netQty);
            lastStrangerIds.add(b.securityId);
        }
        if (broker.isLive() && position != null && !orders.busy() && state != BotState.RECOVERY) {
            for (Leg l : position.legs) {
                boolean found = false;
                for (BrokerPosition b : brokerPositions) if (b.securityId.equals(l.securityId) && b.netQty != 0) found = true;
                if (!found) {
                    setState(BotState.RECOVERY, "position mismatch");
                    out.onAlert("Bot holds " + l.label() + " but Dhan shows no such position. Check Dhan now.");
                    break;
                }
            }
        }
        if (strangers.isEmpty()) return;
        if (!broker.isLive()) {
            if (acknowledgedIds.addAll(lastStrangerIds))
                log("INFO", "Your Dhan account has F&O positions the paper bot ignores: " + String.join(", ", strangers));
            return;
        }
        if (state != BotState.RECOVERY) {
            pause("account check");
            setState(BotState.RECOVERY, "unexpected position");
            out.onAlert("Open F&O position at Dhan that the bot did not open: " + String.join(", ", strangers)
                    + ". New entries blocked until you check it.");
        }
    }

    // ------------------------------------------------------------------ clock

    /** Call about once a second. */
    public void onTimer(long now) {
        nowMillis = now;
        rollDayIfNeeded(now);
        flow.onTimer(now);
        orders.step(now);
        if (!orders.busy() && emergencyRequested) {
            if (position != null) startExit(ExitReason.EMERGENCY, position.qty, false);
            else emergencyRequested = false;
        }
        if (position != null) manageTick(now);
    }

    // ------------------------------------------------------------------ once a minute

    @Override public void onMinuteClosed(FlowTracker.Bar b) {
        pcr.sample(nowMillis, quotes.values(), tradeExpiry, spot);
        Signals.Reading r = read(b);
        last = r;
        if (position != null) r.action = manageMinute(r, b);
        else r.action = tryEnter(r, b);
        out.onDecision(r);
        out.onMinuteRow(MarketClock.date(b.start).toString(), csv(r, b));
    }

    /** Fill all 12 indicators and the rule results for this minute. */
    Signals.Reading read(FlowTracker.Bar b) {
        Signals.Reading r = new Signals.Reading();
        r.time = b.start;
        r.fut = b.close;
        r.vwap = b.vwap;
        r.relVol = flow.relVol();
        r.atr = flow.atr();
        lastAtr = r.atr;
        r.atrPct = flow.atrPercentile();
        r.vix = vix;
        r.vixChg = vix > 0 && vixPrevClose > 0 ? vix / vixPrevClose - 1 : Double.NaN;
        r.obi = b.obi;
        r.cumDelta = b.cumDelta;
        r.delta5 = flow.delta5();
        r.deltaHigh = flow.deltaAtExtreme(true);
        r.deltaLow = flow.deltaAtExtreme(false);
        r.tickSpeed = flow.tickSpeed();
        r.oi = flow.oiState();
        double p = pcr.latest();
        r.pcr = p > 0 ? p : Double.NaN;
        r.pcrChg = pcr.change15(nowMillis);
        r.upShare = breadth.upShare();
        r.up = breadth.up();
        r.down = breadth.down();
        r.known = breadth.known();
        r.total = breadth.total();
        r.fii = fii;

        r.regime = Signals.regime(r, cfg);
        boolean bull = r.regime != Signals.Regime.DOWN;
        OptionQuote atmQ = atm(bull);
        if (atmQ != null && atmQ.fresh(nowMillis, cfg.quoteMaxAgeMillis)) { r.optSpread = atmQ.spread(); r.optPremium = atmQ.mid(); }
        triggers(r, b);
        r.ce = Signals.score(r, true, cfg);
        r.pe = Signals.score(r, false, cfg);
        r.spreadMode = Signals.spreadMode(r, cfg);
        return r;
    }

    /** Step 4: Setup A (VWAP pullback) and Setup B (breakout) in the regime's direction. */
    private void triggers(Signals.Reading r, FlowTracker.Bar b) {
        if (r.regime != Signals.Regime.UP && r.regime != Signals.Regime.DOWN) { r.trigWhy = "no trend"; return; }
        boolean up = r.regime == Signals.Regime.UP;
        List<FlowTracker.Bar> bars = flow.bars();
        if (bars.size() < 2 || Double.isNaN(r.atr)) { r.trigWhy = "not enough bars"; return; }
        FlowTracker.Bar prev = bars.get(bars.size() - 2);
        boolean touched = flow.touchedVwap(up, cfg.pullbackLookback, cfg.pullbackAtr * r.atr);
        boolean turn = up ? b.close > prev.high : b.close < prev.low;
        boolean side = up ? b.close > r.vwap : b.close < r.vwap;
        r.trigA = touched && turn && side;
        double ext = flow.priorExtreme(up);
        boolean broke = !Double.isNaN(ext) && (up ? b.close > ext : b.close < ext);
        boolean fast = !Double.isNaN(r.tickSpeed) && r.tickSpeed >= cfg.breakoutTickSpeed;
        r.trigB = broke && fast;
        List<String> w = new ArrayList<>();
        w.add("A: " + (r.trigA ? "YES" : (touched ? "near VWAP" : "no pullback") + (turn ? ", turned" : ", no turn")));
        w.add("B: " + (r.trigB ? "YES" : broke ? "broke day " + (up ? "high" : "low") + " but slow" : "no break"));
        r.trigWhy = String.join("; ", w);
    }

    /** Returns a one-line description of what happened this minute. */
    private String tryEnter(Signals.Reading r, FlowTracker.Bar b) {
        if (state != BotState.TRADING) return "watching (bot is " + state + ")";
        if (orders.busy()) return "order in progress";
        String block = limits(nowMillis);
        if (block != null) return "no entry: " + block;
        if (nowMillis - flow.lastTickMillis() > 10_000) return "no entry: futures prices are old";
        if (Double.isNaN(r.atr)) return "no entry: ATR not ready";
        if (!Double.isNaN(r.atrPct) && r.atrPct < cfg.atrDeadPercentile)
            return String.format(Locale.US, "no entry: market too quiet (ATR %.1f is in the lowest %.0f%%)", r.atr, cfg.atrDeadPercentile);
        if (r.regime == Signals.Regime.UNKNOWN) return "no entry: regime unknown — " + r.regimeWhy;
        if (r.regime == Signals.Regime.SIDEWAYS) return "no entry: sideways — " + r.regimeWhy;
        boolean bull = r.regime == Signals.Regime.UP;
        if (!r.trigA && !r.trigB) return "waiting for a trigger (" + r.trigWhy + ")";
        Signals.Card card = bull ? r.ce : r.pe;
        double factor = Signals.sizeFactor(card.score, cfg);
        String setup = r.trigA && r.trigB ? "A+B" : r.trigA ? "A" : "B";
        if (factor <= 0) return String.format(Locale.US, "skip: setup %s %s, score %d/10 (needs %d)", setup, bull ? "CE" : "PE",
                card.score, cfg.halfScore);
        if (tradeExpiry.isEmpty()) return "no entry: no expiry chosen";

        TradeType type = TradeType.of(bull, r.spreadMode);
        StrategyBuilder.Plan plan = builder.build(type, spot, tradeExpiry, quotes.values(), nowMillis);
        if (!plan.ok()) return "no entry: " + type.title + " — " + plan.rejected;

        double stopPts = stopDistance(r, bull, r.trigA);
        double remainingDaily = cfg.dailyLossLimit + Math.min(0, day.realizedPnl);
        Sizer.Result size = sizer.size(plan, stopPts, Math.min(cfg.riskPerTrade, remainingDaily), factor, availableFunds);
        if (!size.ok()) return "no entry: " + type.title + " — " + size.why;

        pendSetup = setup;
        pendScore = card.score;
        pendStopPts = stopPts;
        pendContext = String.format(Locale.US, "%s · setup %s · score %d/10%s", r.regime, setup, card.score, factor < 1 ? " (half size)" : "");
        pendScoreText = r.modeWhy;
        String msg = String.format(Locale.US, "ENTER %s, %d lot(s), qty %d, expiry %s. Stop %.0f pts on futures, loss at stop about ₹%,.0f. %s. %s",
                plan.summary(), size.lots, size.qty, tradeExpiry, stopPts, size.lossAtStopRs, pendContext,
                plan.notes.isEmpty() ? "" : plan.notes.get(plan.notes.size() - 1));
        log("INFO", msg);
        orders.enter(plan, size, pendContext, pendScoreText);
        return msg;
    }

    /** Step 7 stop: 1 × ATR, or just beyond VWAP for Setup A when that is closer (never under 0.5 × ATR). */
    double stopDistance(Signals.Reading r, boolean bull, boolean setupA) {
        double d = cfg.stopAtr * r.atr;
        if (setupA && !Double.isNaN(r.vwap)) {
            double vwapStop = bull ? r.vwap - 0.1 * r.atr : r.vwap + 0.1 * r.atr;
            double dv = Math.abs(r.fut - vwapStop);
            if (dv < d) d = dv;
        }
        return Math.max(d, cfg.minStopAtr * r.atr);
    }

    /** Null if entries are allowed now (time, limits, cool-down), else the reason. */
    String limits(long now) {
        if (!MarketClock.tradingDay(MarketClock.date(now))) return "market closed today";
        int m = MarketClock.minuteOfDay(now);
        if (m < cfg.entryStart || m >= cfg.entryEnd) return "outside entry hours " + hhmm(cfg.entryStart) + "–" + hhmm(cfg.entryEnd);
        if (MarketClock.eventDay(MarketClock.date(now)) && m < cfg.eventNoEntryUntil)
            return "RBI policy / Budget day — no new entries before " + hhmm(cfg.eventNoEntryUntil);
        if (day.entries >= cfg.maxTradesPerDay) return "max " + cfg.maxTradesPerDay + " trades today reached";
        if (day.consecutiveLosses >= cfg.maxConsecutiveLosses) return day.consecutiveLosses + " losses in a row — done for today";
        if (day.realizedPnl <= -cfg.dailyLossLimit) return "daily loss limit reached";
        if (day.lastExitMillis > 0 && now - day.lastExitMillis < cfg.cooldownMinutes * 60_000) return "cool-down after the last exit";
        return null;
    }

    private OptionQuote atm(boolean call) {
        if (spot <= 0) return null;
        double k = Math.round(spot / cfg.strikeStep) * cfg.strikeStep;
        for (OptionQuote q : quotes.values())
            if (q.expiry.equals(tradeExpiry) && Math.abs(q.strike - k) < 0.01 && q.right == (call ? OptionQuote.Right.CE : OptionQuote.Right.PE)) return q;
        return null;
    }

    // ------------------------------------------------------------------ the open trade

    /** Every second: stop, half at 1.5R, trail, premium safety, time stop, hard exit. */
    private void manageTick(long now) {
        Position p = position;
        double mtm = p.markToMarket(quotes, now, cfg.quoteMaxAgeMillis);
        if (!Double.isNaN(mtm)) { p.openPnl = mtm; p.lastMarkMillis = now; p.stale = false; }
        else if (now - p.lastMarkMillis > 30_000) {
            p.stale = true;
            if (now - lastStaleWarn > 60_000) { lastStaleWarn = now; log("WARN", "No complete option prices for " + p.type.title); }
        }
        if (orders.busy()) return;
        if (!MarketClock.date(p.entryMillis).equals(MarketClock.date(now))) { startExit(ExitReason.END_OF_DAY, p.qty, false); return; }
        if (MarketClock.minuteOfDay(now) >= cfg.squareOff) { startExit(ExitReason.END_OF_DAY, p.qty, false); return; }
        double fut = flow.ltp();
        boolean futFresh = fut > 0 && now - flow.lastTickMillis() <= cfg.futStaleMillis;
        boolean bull = p.bull();
        if (futFresh) {
            if (futStaleSince > 0) {
                log("INFO", "Futures prices are back after " + (now - futStaleSince) / 1000 + " s — normal stops again");
                futStaleSince = 0;
            }
            p.bestFut = bull ? Math.max(p.bestFut, fut) : Math.min(p.bestFut, fut);
            if (bull ? fut <= p.stopFut : fut >= p.stopFut) {
                startExit(p.target1Done ? ExitReason.BREAKEVEN_STOP : ExitReason.STOP, p.qty, false);
                return;
            }
        }
        // The premium stop works on option prices, so it runs even when futures prices stop.
        if (!Double.isNaN(mtm) && p.netPremium < 0 && mtm <= -cfg.premiumStopPct * -p.netPremium * p.qty) {
            startExit(ExitReason.PREMIUM_STOP, p.qty, false);
            return;
        }
        if (!futFresh) { manageWithoutFutures(p, mtm, now); return; }
        if (!p.target1Done && (bull ? fut >= p.target1Fut : fut <= p.target1Fut)) {
            int lots = p.qty / Math.max(1, cfg.lotSize);
            if (lots >= 2) {
                startExit(ExitReason.TARGET1_HALF, (lots / 2) * cfg.lotSize, true);
            } else {
                p.target1Done = true;
                p.stopFut = p.entryFut;
                log("INFO", String.format(Locale.US, "Target 1 (1.5R) reached with 1 lot — stop moved to breakeven %.1f, trailing the rest", p.entryFut));
                out.onPositionSaved(Json.write(p.toMap()));
            }
            return;
        }
        if (p.target1Done && !Double.isNaN(lastAtr)) {
            double trail = cfg.trailAtr * lastAtr;
            if (bull ? fut <= p.bestFut - trail : fut >= p.bestFut + trail) { startExit(ExitReason.TRAIL, p.qty, false); return; }
        }
        if (!p.timeChecked && now - p.entryMillis >= cfg.timeStopMinutes * 60_000L) {
            p.timeChecked = true;
            out.onPositionSaved(Json.write(p.toMap()));
            if (!p.target1Done && p.rNow(fut) < cfg.timeStopR) {
                log("INFO", String.format(Locale.US, "Time stop: %.2fR after %d minutes (needs %.1fR)", p.rNow(fut), cfg.timeStopMinutes, cfg.timeStopR));
                startExit(ExitReason.TIME_STOP, p.qty, false);
            }
        }
    }

    /**
     * Futures prices stopped coming while holding: the futures stop cannot be checked. Alert once
     * and exit on the option price — at the planned loss (before target 1) or at breakeven (after
     * it). If option prices are missing too for a minute, alert that the bot is blind.
     */
    private void manageWithoutFutures(Position p, double mtm, long now) {
        if (futStaleSince == 0) {
            futStaleSince = now;
            blindAlerted = false;
            out.onAlert("Futures prices stopped coming while holding " + p.type.title
                    + ". Until they come back, the bot exits on the option price: at the planned loss"
                    + (p.backupLossPerUnit > 0 ? String.format(Locale.US, " (about ₹%,.0f)", p.backupLossPerUnit * p.qty) : "")
                    + " or the 40% option stop.");
        }
        if (!Double.isNaN(mtm)) {
            boolean hit = p.target1Done ? mtm <= 0 : p.backupLossPerUnit > 0 && mtm <= -p.backupLossPerUnit * p.qty;
            if (hit) {
                log("INFO", String.format(Locale.US, "Futures prices old for %d s; open P&L ₹%,.0f reached the %s",
                        (now - futStaleSince) / 1000, mtm, p.target1Done ? "breakeven stop" : "planned loss"));
                startExit(ExitReason.PRICE_STOP, p.qty, false);
            }
        } else if (!blindAlerted && now - futStaleSince >= 60_000 && now - p.lastMarkMillis >= 60_000) {
            blindAlerted = true;
            out.onAlert("No futures or option prices for a minute while holding " + p.type.title
                    + ". The bot cannot see the market. Check Dhan and close it yourself if needed.");
        }
    }

    /** Once a minute while holding: VWAP close-back (after target 1) and flow-turn exits. */
    private String manageMinute(Signals.Reading r, FlowTracker.Bar b) {
        Position p = position;
        String hold = String.format(Locale.US, "holding %s (%.2fR, stop %.1f)", p.type.title, p.rNow(b.close), p.stopFut);
        if (orders.busy()) return hold + " — orders working";
        boolean bull = p.bull();
        if (p.target1Done && cfg.vwapTrail && !Double.isNaN(b.vwap) && (bull ? b.close < b.vwap : b.close > b.vwap)) {
            startExit(ExitReason.VWAP_CROSS, p.qty, false);
            return "exit: 1-min bar closed back across VWAP";
        }
        if (nowMillis - p.entryMillis >= cfg.flowExitMinMinutes * 60_000L) {
            if (flow.deltaTurning(bull, cfg.flowTurnBars) && flow.priceStalled(bull, cfg.flowTurnBars)) {
                startExit(ExitReason.FLOW_TURN, p.qty, false);
                return "exit: cumulative delta turned against the trade for " + cfg.flowTurnBars + " min while price stalled";
            }
            if (bull ? r.oi == FlowTracker.OiState.LONG_UNWINDING : r.oi == FlowTracker.OiState.SHORT_COVERING) {
                startExit(ExitReason.OI_FLIP, p.qty, false);
                return "exit: OI flipped to " + Signals.words(r.oi);
            }
        }
        return hold;
    }

    private void startExit(ExitReason why, int qtyUnits, boolean partial) {
        if (position == null || orders.busy() || qtyUnits <= 0) return;
        log("INFO", String.format(Locale.US, "EXIT %s %s — %s (open P&L ₹%,.0f)", partial ? "half of" : "", position.type.title, why, position.openPnl));
        orders.exit(position, why, Math.min(qtyUnits, position.qty), partial);
    }

    /** All legs of a job filled. */
    @Override public void finished(OrderRunner.Job j) {
        switch (j.kind) {
            case ENTRY: opened(j); break;
            case EXIT: if (j.partial) halfClosed(j); else closed(j); break;
            case UNWIND: unwound(j); break;
        }
    }

    private void opened(OrderRunner.Job j) {
        Position p = Ledger.open(j, sizer, broker.isLive(), nowMillis);
        double fut = flow.ltp();
        p.setup = pendSetup;
        p.score = pendScore;
        p.entryFut = fut;
        p.riskPts = pendStopPts;
        p.stopFut = fut - p.dir() * pendStopPts;
        p.target1Fut = fut + p.dir() * cfg.target1R * pendStopPts;
        p.bestFut = fut;
        if (j.size != null && j.size.qty > 0) p.backupLossPerUnit = j.size.lossAtStopRs / j.size.qty;
        position = p;
        entryContext = pendContext;
        entryScoreText = pendScoreText;
        day.entries++;
        out.onStatsChanged(day);
        out.onPositionChanged(p);
        out.onPositionSaved(Json.write(p.toMap()));
        out.onAlert(String.format(Locale.US, "Opened %s qty %d, debit %.2f. Futures entry %.1f, stop %.1f, target 1 %.1f (%s)",
                p.summary(), p.qty, -p.netPremium, p.entryFut, p.stopFut, p.target1Fut, entryContext));
    }

    private void halfClosed(OrderRunner.Job j) {
        Position p = position;
        if (p == null) return;
        double[] m = Ledger.exitMoney(j, charges);
        double net = m[0] - m[1];
        p.bookedNet += net;
        p.qty -= j.exitQty;
        p.target1Done = true;
        p.stopFut = p.entryFut;
        day.realizedPnl += net;
        out.onStatsChanged(day);
        out.onPositionChanged(p);
        out.onPositionSaved(Json.write(p.toMap()));
        out.onAlert(String.format(Locale.US, "Booked half at 1.5R: ₹%,.0f. Stop moved to breakeven %.1f, trailing %d qty", net, p.stopFut, p.qty));
    }

    private void closed(OrderRunner.Job j) {
        Position p = position;
        if (p == null) return;
        TradeRecord t = Ledger.close(p, j, charges, cfg, entryContext, entryScoreText, nowMillis);
        Ledger.record(day, t.net, p.bookedNet, nowMillis);
        position = null;
        emergencyRequested = false;
        futStaleSince = 0;
        out.onTradeClosed(t);
        out.onStatsChanged(day);
        out.onPositionChanged(null);
        out.onPositionSaved("");
        out.onAlert(String.format(Locale.US, "Closed %s — %s. Net ₹%,.0f after charges (day ₹%,.0f)",
                p.type.title, t.exitReason, t.net, day.realizedPnl));
        if (day.realizedPnl <= -cfg.dailyLossLimit) out.onAlert("Daily loss limit reached. No more entries today.");
        else if (day.consecutiveLosses >= cfg.maxConsecutiveLosses) out.onAlert(day.consecutiveLosses + " losses in a row — no more entries today.");
    }

    private void unwound(OrderRunner.Job j) {
        double pnl = Ledger.unwindCost(j, charges);
        day.realizedPnl += pnl;
        day.lastExitMillis = nowMillis;
        out.onStatsChanged(day);
        out.onAlert(String.format(Locale.US, "Half-built entry closed. Cost ₹%,.0f.", pnl));
    }

    // ------------------------------------------------------------------ helpers

    private void rollDayIfNeeded(long now) {
        String today = MarketClock.date(now).toString();
        if (today.equals(day.date)) return;
        if (!day.date.isEmpty()) {
            day = Ledger.nextDay(day, today, MarketClock.date(now));
            pcr.clear();
            log("INFO", "New trading day " + today);
        } else {
            day.date = today;
        }
        out.onStatsChanged(day);
    }

    String csv(Signals.Reading r, FlowTracker.Bar b) {
        String pos = position == null ? "" : position.type.name() + " " + String.format(Locale.US, "%.2fR", position.rNow(b.close));
        return String.join(",",
                hhmm(MarketClock.minuteOfDay(r.time)), n1(r.fut), n1(r.vwap), n1(r.atr), n0(r.atrPct), n2(r.relVol),
                n0(r.cumDelta), n0(r.delta5), String.valueOf(r.deltaHigh), String.valueOf(r.deltaLow), n2(r.obi),
                r.oi.name(), n2(r.pcr), n2(r.pcrChg), n2(r.tickSpeed), String.valueOf(r.up), String.valueOf(r.known),
                n2(r.vix), n2(Double.isNaN(r.vixChg) ? Double.NaN : r.vixChg * 100), String.valueOf(r.fii), r.regime.name(),
                String.valueOf(r.trigA), String.valueOf(r.trigB), String.valueOf(r.ce.score), String.valueOf(r.pe.score),
                String.valueOf(r.spreadMode), pos, "\"" + r.action.replace("\"", "'") + "\"");
    }

    private static String n0(double v) { return Double.isNaN(v) ? "" : String.format(Locale.US, "%.0f", v); }
    private static String n1(double v) { return Double.isNaN(v) ? "" : String.format(Locale.US, "%.1f", v); }
    private static String n2(double v) { return Double.isNaN(v) ? "" : String.format(Locale.US, "%.2f", v); }
    static String hhmm(int m) { return String.format(Locale.US, "%02d:%02d", m / 60, m % 60); }

    // OrderRunner.Host
    @Override public long now() { return nowMillis; }
    @Override public void log(String level, String msg) { out.onLog(level, msg); }
    @Override public void alert(String message) { out.onAlert(message); }
}
