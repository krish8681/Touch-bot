package com.krish.niftyconfluence;

import com.krish.niftyconfluence.core.Config;
import com.krish.niftyconfluence.core.DayStats;
import com.krish.niftyconfluence.core.Engine;
import com.krish.niftyconfluence.core.FlowTracker;
import com.krish.niftyconfluence.core.Leg;
import com.krish.niftyconfluence.core.MarketClock;
import com.krish.niftyconfluence.core.OptionQuote;
import com.krish.niftyconfluence.core.Position;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Builds the screen's {@link BotHub.Snapshot}: state, market, indicators, position, warnings, self-test. */
final class StatusBuilder {
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm").withZone(MarketClock.IST);

    private StatusBuilder() {}

    static BotHub.Snapshot build(Engine engine, Config cfg, Settings settings, DhanLink link, boolean live, long startedMillis) {
        BotHub.Snapshot s = new BotHub.Snapshot();
        long now = System.currentTimeMillis();
        if (engine != null) fromEngine(s, engine, cfg, now);
        s.live = live;
        s.startedMillis = startedMillis;
        if (link != null) {
            s.feedConnected = link.feedConnected;
            s.feedNote = link.feedNote;
            s.dhanFunds = link.funds;
            s.lastError = link.lastError;
            s.instruments = link.instrumentNote;
        }
        if (settings != null) {
            s.fii = settings.fiiBiasToday();
            s.fiiSet = settings.fiiSetToday();
            long made = settings.tokenMadeMillis();
            s.tokenAgeHours = made == 0 ? -1 : (now - made) / 3_600_000.0;
            s.autoRenew = settings.autoRenewToken();
        }
        warnings(s, link, cfg, now);
        if (engine != null && link != null && settings != null) selfTest(s, engine, cfg, settings, link, now, startedMillis);
        return s;
    }

    private static void fromEngine(BotHub.Snapshot s, Engine engine, Config cfg, long now) {
        s.state = engine.state();
        s.spot = engine.spot();
        s.spotMillis = engine.lastSpotMillis();
        s.fut = engine.flow().ltp();
        s.futMillis = engine.flow().lastTickMillis();
        s.vix = engine.vix();
        s.day = DayStats.fromMap(engine.day().toMap());
        s.job = engine.jobText();
        s.expiry = engine.tradeExpiry();
        s.reading = engine.lastReading();
        Position p = engine.position();
        if (p != null) s.position = view(p, engine, cfg);
        int fresh = 0;
        for (OptionQuote q : engine.quotes()) if (now - q.updatedMillis < 15_000) fresh++;
        s.contracts = fresh;
    }

    private static BotHub.PositionView view(Position p, Engine engine, Config cfg) {
        BotHub.PositionView v = new BotHub.PositionView();
        v.title = p.type.title;
        v.setup = p.setup;
        v.score = p.score;
        v.expiry = p.expiry;
        v.qty = p.qty;
        v.startQty = p.startQty;
        v.lots = p.qty / Math.max(1, cfg.lotSize);
        v.debit = -p.netPremium;
        v.openPnl = p.openPnl;
        v.bookedNet = p.bookedNet;
        v.entryFut = p.entryFut;
        v.stopFut = p.stopFut;
        v.target1Fut = p.target1Fut;
        v.bestFut = p.bestFut;
        v.futNow = engine.flow().ltp();
        v.rNow = p.rNow(v.futNow);
        v.target1Done = p.target1Done;
        v.entryMillis = p.entryMillis;
        v.stale = p.stale;
        for (Leg l : p.legs) {
            BotHub.LegView lv = new BotHub.LegView();
            lv.label = l.label();
            lv.buy = l.buy;
            lv.entry = l.price;
            OptionQuote q = engine.quote(l.securityId);
            lv.now = q == null ? 0 : (l.buy ? q.bid : q.ask);
            v.legs.add(lv);
        }
        return v;
    }

    private static void warnings(BotHub.Snapshot s, DhanLink link, Config cfg, long now) {
        LocalDate today = LocalDate.now(MarketClock.IST);
        if (!MarketClock.tradingDay(today)) s.warnings.add("Market closed today (weekend or NSE holiday)");
        if (MarketClock.holidayListOutdated(today)) s.warnings.add("No NSE holidays known for " + today.getYear() + " — add them in Settings");
        if (!s.fiiSet) s.warnings.add("FII bias not set yet — reading NSE's report (counts as neutral until then; see the line under the FII buttons)");
        if (s.tokenAgeHours >= 20) s.warnings.add(String.format(Locale.US, "Dhan token is %.0f h old (expires at 24 h)%s",
                s.tokenAgeHours, s.autoRenew && s.tokenAgeHours < 24 ? " — auto-renew will try" : " — paste a new one"));
        if (link != null && link.tokenExpired) s.warnings.add("Dhan token expired — paste a new one in Settings and tap Save");
        if (link != null && link.dhanLot > 0 && cfg != null && link.dhanLot != cfg.lotSize)
            s.warnings.add("Lot size: Dhan says " + link.dhanLot + ", Settings has " + cfg.lotSize);
    }

    /** Self-test lines for Home: ✓ ok, ✗ problem, … not known yet, – not needed now. */
    private static void selfTest(BotHub.Snapshot s, Engine engine, Config cfg, Settings settings, DhanLink link, long now, long started) {
        boolean open = MarketClock.sessionOpen(now);
        boolean waited = now - started > 90_000;
        String closed = open ? "" : " (market closed)";
        s.checks.add((link.funds >= 0 ? "✓" : link.lastError.isEmpty() ? "…" : "✗") + " Dhan login");
        s.checks.add((!link.futId.isEmpty() ? "✓ NIFTY futures " + link.futSymbol : waited ? "✗ NIFTY futures not found" : "… NIFTY futures"));
        FlowTracker f = engine.flow();
        double atr = f.atr();
        s.checks.add((f.hasHistory() ? "✓" : waited ? "✗" : "…") + " Futures history"
                + (Double.isNaN(atr) ? "" : String.format(Locale.US, " (ATR %.1f)", atr)));
        boolean futLive = link.lastFutTick > 0 && now - link.lastFutTick < 30_000;
        s.checks.add((futLive ? "✓" : !open ? "–" : waited ? "✗" : "…") + " Live futures ticks (" + f.liveBars() + " live bars)" + closed);
        int known = engine.breadth().known(), total = engine.breadth().total();
        s.checks.add((link.stocksMapped >= 45 ? "✓" : link.stocksMapped > 0 ? "…" : waited ? "✗" : "…") + " Breadth stocks found "
                + link.stocksMapped + "/" + link.stocksWanted);
        s.checks.add((known >= 0.6 * Math.max(1, total) && total > 0 ? "✓" : !open ? "–" : waited ? "✗" : "…") + " Stock prices for breadth "
                + known + "/" + total + closed);
        String vixLive = link.lastVixTick > 0 && now - link.lastVixTick < 120_000 ? "✓" : !open ? "–" : waited ? "✗" : "…";
        s.checks.add(vixLive + " Live India VIX (ID " + link.vixId + ")" + closed);
        s.checks.add((engine.vixPrevClose() > 0 ? "✓" : waited ? "✗" : "…") + " VIX previous close"
                + (engine.vixPrevClose() > 0 ? String.format(Locale.US, " %.2f", engine.vixPrevClose()) : ""));
        int priced = 0;
        for (OptionQuote q : engine.quotes()) if (now - q.updatedMillis < 30_000) priced++;
        s.checks.add((priced > 0 ? "✓" : waited ? "✗" : "…") + " Option prices (" + priced + " live)");
        double pcr = engine.pcrNow();
        s.checks.add(pcr > 0 ? String.format(Locale.US, "✓ Open interest (PCR %.2f)", pcr) : "… Open interest not seen yet");
        s.checks.add((settings.lotSizeConfirmed() ? "✓" : "✗") + " Lot size " + cfg.lotSize + " confirmed in Settings"
                + (link.dhanLot > 0 ? " (Dhan: " + link.dhanLot + ")" : ""));
        long renewed = settings.lastRenewMillis();
        s.checks.add(renewed > 0 ? "✓ Token auto-renew worked (" + HM.format(Instant.ofEpochMilli(renewed)) + ")"
                : settings.autoRenewToken() ? "… Token auto-renew not tried yet (runs from 6 h, at each start)" : "– Token auto-renew is off");
    }
}
