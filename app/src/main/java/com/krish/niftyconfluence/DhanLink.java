package com.krish.niftyconfluence;

import com.krish.niftyconfluence.core.BotState;
import com.krish.niftyconfluence.core.Broker;
import com.krish.niftyconfluence.core.BrokerPosition;
import com.krish.niftyconfluence.core.Candle;
import com.krish.niftyconfluence.core.Config;
import com.krish.niftyconfluence.core.Engine;
import com.krish.niftyconfluence.core.FeedParser;
import com.krish.niftyconfluence.core.Json;
import com.krish.niftyconfluence.core.MarketClock;
import com.krish.niftyconfluence.core.OptionQuote;
import com.krish.niftyconfluence.core.Position;
import com.krish.niftyconfluence.core.ScripIndex;
import com.krish.niftyconfluence.core.TokenRules;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.OkHttpClient;

/**
 * Everything that talks to Dhan: instrument ids, warm-up history (futures bars, VIX, stock
 * closes), the live feed (futures, options, index, 50 stocks), option chains, account checks
 * and token renewal. Runs on its own "io" thread; every change to the engine is posted to the
 * engine thread through {@link Host#onEngine}.
 */
final class DhanLink {

    interface Host {
        void onEngine(EngineTask task);
        void info(String msg);
        void warn(String msg);
        void alert(String msg);
        void fail(String msg);
    }

    interface EngineTask { void run(Engine e); }

    /** Lets the engine be built before Dhan is connected; live orders go through once it is. */
    static final class LiveRef implements Broker {
        volatile DhanLiveBroker target;
        public OrderUpdate submit(OrderRequest r) throws IOException { return need().submit(r); }
        public OrderUpdate status(String id) throws IOException { return need().status(id); }
        public void cancel(String id) throws IOException { need().cancel(id); }
        public boolean isLive() { return true; }
        private DhanLiveBroker need() throws IOException {
            if (target == null) throw new IOException("not connected to Dhan yet");
            return target;
        }
    }

    private final OkHttpClient http;
    private final Config cfg;
    private final boolean live;
    private final Host host;
    private final LiveRef liveRef = new LiveRef();
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private volatile Settings settings;
    private volatile boolean running = true;
    private volatile int gen;

    private DhanApi api;
    private DhanFeed feed;

    // read by the screen / self-test
    volatile double funds = -1;
    volatile boolean feedConnected;
    volatile String feedNote = "not connected";
    volatile String lastError = "";
    volatile boolean tokenExpired;
    volatile long lastVixTick, lastFutTick, feedSince;
    volatile String vixId, futId = "", futSymbol = "", futExpiry = "";
    volatile int dhanLot, stocksMapped, stocksWanted, prevCloseFetched = -1;
    volatile String instrumentNote = "not loaded";

    private volatile Set<String> needed = new LinkedHashSet<>();
    private volatile Set<String> wanted = new LinkedHashSet<>();
    private volatile String job = "";
    private volatile String chosenExpiry = "";
    private volatile Set<String> stockIds = new LinkedHashSet<>();
    private List<String> expiryList = new ArrayList<>();
    private String connectDay = "";

    private long lastReconcile, lastChain, lastExpiryList, lastExpiryPick, lastTokenWarn, renewFailed;
    private int chainTurn;
    private boolean prevCloseDone;

    DhanLink(OkHttpClient http, Settings settings, Config cfg, boolean live, Host host) {
        this.http = http;
        this.settings = settings;
        this.cfg = cfg;
        this.live = live;
        this.vixId = settings.vixId();
        this.host = host;
    }

    Broker liveBroker() { return liveRef; }

    void start() { io.execute(this::connect); }

    void stop() {
        running = false;
        gen++;
        if (feed != null) feed.stop();
        io.shutdownNow();
    }

    /** Called on the engine thread every second. */
    void mirror(Engine e) {
        needed = new LinkedHashSet<>(e.neededExpiries());
        job = e.jobText();
    }

    /** Drop the Dhan connection and connect again (new token, settings or a new day). The open position stays managed. */
    void reconnect(Settings fresh, String why) {
        gen++;
        if (feed != null) feed.stop();
        feedConnected = false;
        feedNote = "reconnecting";
        settings = fresh;
        String err = lastError;
        boolean expired = tokenExpired;
        host.onEngine(e -> {
            if (e.state() == BotState.ERROR && (expired || err.contains("token") || err.contains("Dhan")))
                e.setState(BotState.STARTING, "reconnecting: " + why);
        });
        host.info("Reconnecting to Dhan (" + why + ")");
        lastError = "";
        io.execute(this::connect);
    }

    // ------------------------------------------------------------------ connect

    private void connect() {
        String id = settings.clientId(), token = settings.token();
        if (id.isEmpty() || token.isEmpty()) { failWith("Add your Dhan client ID and access token in Settings"); return; }
        if (settings.tokenMadeMillis() == 0) settings.saveToken(token, System.currentTimeMillis());
        double ageH = (System.currentTimeMillis() - settings.tokenMadeMillis()) / 3_600_000.0;
        if (ageH >= 24) host.warn(String.format(Locale.US, "Dhan token is %.0f hours old — it has probably expired. Paste a new one if connecting fails.", ageH));
        useToken(id, token, false);
        tokenExpired = false;
        connectDay = LocalDate.now(MarketClock.IST).toString();
        prevCloseDone = false;
        prevCloseFetched = -1;
        try {
            DhanApi.Funds f = api.funds();
            funds = f.available;
            host.info("Connected to Dhan. Available funds ₹" + BotService.money(f.available)
                    + (live ? "" : " (paper mode uses your capital setting)"));
            List<BrokerPosition> pos = api.foPositions();
            lastReconcile = System.currentTimeMillis();
            host.onEngine(e -> e.reconcile(pos));
            instruments();
            refreshExpiries();
            loadHistory();
            refreshChains(true);
            LocalDate today = LocalDate.now(MarketClock.IST);
            if (!MarketClock.tradingDay(today)) host.info("Market is closed today (weekend or NSE holiday). The bot will wait.");
            if (MarketClock.holidayListOutdated(today)) host.warn("NSE holiday list has no dates for " + today.getYear() + ". Add them in Settings.");
        } catch (DhanApi.DhanException e) {
            failWith(e.code == 401 || e.code == 403 ? "Dhan rejected the token (expired or wrong). Paste a fresh token in Settings." : e.getMessage());
            return;
        } catch (Exception e) {
            failWith("Could not reach Dhan: " + e.getMessage());
            return;
        }
        startFeed(id, token);
        host.onEngine(e -> { if (e.state() == BotState.STARTING) e.setState(BotState.READY, "connected; tap Start trading"); });
        maybeRenewToken(System.currentTimeMillis());   // each start (and each new day): renew if 6 h or older
        loop(gen);
    }

    private void useToken(String id, String token, boolean restartFeed) {
        api = new DhanApi(http, id, token);
        if (live) liveRef.target = new DhanLiveBroker(api, false);
        if (restartFeed) {
            if (feed != null) feed.stop();
            startFeed(id, token);
        }
    }

    private void startFeed(String id, String token) {
        feed = new DhanFeed(http, id, token, feedCallback, vixId);
        feed.setEquities(stockIds);
        feed.setFull(fullSet());
        feed.start();
    }

    private Set<String> fullSet() {
        Set<String> s = new LinkedHashSet<>(wanted);
        if (!futId.isEmpty()) s.add(futId);
        return s;
    }

    /** Futures contract, NIFTY 50 stock ids and the VIX id: from the cache, else Dhan's instrument list. */
    private void instruments() {
        LocalDate today = LocalDate.now(MarketClock.IST);
        Set<String> symbols = settings.nifty50Set();
        stocksWanted = symbols.size();
        ScripIndex.Result r = null;
        String cache = settings.scripCache();
        if (!cache.isEmpty()) {
            try {
                ScripIndex.Result c = ScripIndex.Result.fromMap(Json.obj(Json.parse(cache)));
                LocalDate made = LocalDate.parse(settings.scripCacheDate());
                boolean fresh = !c.futExpiry.isEmpty() && LocalDate.parse(c.futExpiry).isAfter(today)
                        && MarketClock.daysBetween(made, today) <= 7 && settings.nifty50().equals(settings.scripCacheList());
                if (fresh) r = c;
            } catch (RuntimeException ignored) { }
        }
        if (r == null) {
            host.info("Downloading Dhan's instrument list (once a week, about 20–40 MB)…");
            try {
                r = ScripMaster.fetch(http, symbols, today);
                settings.saveScripCache(Json.write(r.toMap()), today.toString(), settings.nifty50());
                host.info("Instrument list read: " + r.rows + " rows");
            } catch (Exception e) {
                host.warn("Could not read Dhan's instrument list: " + e.getMessage());
                if (!cache.isEmpty()) {
                    try { r = ScripIndex.Result.fromMap(Json.obj(Json.parse(cache))); host.warn("Using the older saved instrument ids"); }
                    catch (RuntimeException ignored) { }
                }
            }
        }
        if (r == null) r = new ScripIndex.Result();
        String override = settings.futIdOverride();
        futId = override.isEmpty() ? r.futId : override;
        futSymbol = override.isEmpty() ? r.futSymbol : "manual id " + override;
        futExpiry = r.futExpiry;
        dhanLot = r.futLot;
        if (!r.vixId.isEmpty() && !r.vixId.equals(vixId)) { vixId = r.vixId; settings.saveVixId(r.vixId); }
        stockIds = new LinkedHashSet<>(r.stocks.keySet());
        stocksMapped = r.stocks.size();
        Map<String, String> stocks = new LinkedHashMap<>(r.stocks);
        String fid = futId;
        host.onEngine(e -> { e.setFutId(fid); e.setStocks(stocks); });
        instrumentNote = (futId.isEmpty() ? "no futures id" : futSymbol) + ", " + stocksMapped + "/" + stocksWanted + " stocks";
        if (futId.isEmpty()) host.alert("NIFTY futures contract not found. Type its Dhan security id in Settings → Instruments.");
        else host.info("NIFTY futures " + futSymbol + " (id " + futId + ", expiry " + futExpiry + ")");
        if (stocksMapped < stocksWanted) {
            List<String> missing = new ArrayList<>(symbols);
            missing.removeAll(r.stocks.values());
            host.warn("Breadth: found " + stocksMapped + " of " + stocksWanted + " stocks. Not found: " + String.join(", ", missing)
                    + ". Fix the list in Settings if NSE changed NIFTY 50.");
        }
        if (dhanLot > 0 && dhanLot != cfg.lotSize)
            host.alert("Dhan says the NIFTY lot size is " + dhanLot + " but Settings has " + cfg.lotSize + ". Fix it in Settings before trading.");
    }

    /** Futures 5-min bars (≈ 20 trading days), today's 1-min bars, and India VIX's previous close. */
    private void loadHistory() {
        LocalDate today = LocalDate.now(MarketClock.IST);
        if (!futId.isEmpty()) {
            try {
                List<Candle> five = api.futuresBars(futId, 5, today.minusDays(35), today);
                List<Candle> one = MarketClock.tradingDay(today) ? api.futuresBars(futId, 1, today, today) : new ArrayList<>();
                long now = System.currentTimeMillis();
                host.onEngine(e -> e.seedFutures(five, one, now));
            } catch (DhanApi.DhanException e) {
                if (e.code == 401 || e.code == 403) throw new RuntimeException("Dhan rejected the token", e);
                host.warn("Could not load futures history (" + e.getMessage() + "). ATR and relative volume need it.");
            } catch (Exception ex) {
                host.warn("Could not load futures history (" + ex.getMessage() + "). ATR and relative volume need it.");
            }
        }
        try {
            TreeMap<LocalDate, Double> vix = api.dailySeries(vixId, "IDX_I", "INDEX", today.minusDays(15), today.plusDays(1));
            double prev = DhanApi.closeBefore(vix, today);
            if (prev > 0) host.onEngine(e -> e.setVixPrevClose(prev));
        } catch (Exception ex) {
            host.warn("Could not load India VIX history (id " + vixId + "): " + ex.getMessage());
        }
    }

    private void refreshExpiries() throws IOException {
        expiryList = api.expiries();
        lastExpiryList = System.currentTimeMillis();
        pickExpiry(lastExpiryList);
    }

    /** Today's expiring contract before 13:00 (if allowed), else the next expiry. */
    private void pickExpiry(long now) {
        lastExpiryPick = now;
        String e = MarketClock.chooseTradeExpiry(expiryList, now, cfg.allowExpiryDay, cfg.expiryDayCutoff);
        if (e.isEmpty()) { host.warn("No suitable NIFTY expiry found"); return; }
        if (!e.equals(chosenExpiry)) {
            chosenExpiry = e;
            host.onEngine(en -> en.setTradeExpiry(e));
        }
    }

    // ------------------------------------------------------------------ the io loop

    private void loop(int myGen) {
        io.execute(() -> {
            while (running && myGen == gen && !Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(1_000);
                    long now = System.currentTimeMillis();
                    boolean open = MarketClock.sessionOpen(now);
                    if (!LocalDate.now(MarketClock.IST).toString().equals(connectDay)) { reconnect(settings, "new day"); return; }
                    if (now - lastExpiryList > 30 * 60_000L) refreshExpiries();
                    else if (now - lastExpiryPick > 30_000L) pickExpiry(now);
                    if (now - lastChain > (open ? 12_000 : 120_000)) refreshChains(false);
                    if (!prevCloseDone && feedConnected && now - feedSince > 45_000) fillPrevCloses();
                    if (live && now - lastReconcile > 60_000) {
                        lastReconcile = now;
                        List<BrokerPosition> pos = api.foPositions();
                        host.onEngine(e -> e.reconcile(pos));
                        funds = api.funds().available;
                    }
                    maybeRenewToken(now);
                } catch (InterruptedException e) {
                    return;
                } catch (DhanApi.DhanException e) {
                    if (e.code == 401 || e.code == 403) { tokenDied(); return; }
                    host.warn("Dhan: " + e.getMessage());
                } catch (Exception e) {
                    host.warn("Refresh failed: " + e.getMessage());
                }
            }
        });
    }

    /** Stocks whose previous close did not come on the feed: read it from Dhan's daily history. */
    private void fillPrevCloses() {
        prevCloseDone = true;
        host.onEngine(e -> {
            List<String> missing = new ArrayList<>();
            for (String sid : e.breadth().stocks().keySet()) if (!e.breadth().hasPrevClose(sid)) missing.add(sid);
            if (missing.isEmpty()) { prevCloseFetched = 0; return; }
            host.info("Previous close missing on the feed for " + missing.size() + " stocks — reading Dhan's daily history");
            io.execute(() -> fetchCloses(missing));
        });
    }

    private void fetchCloses(List<String> ids) {
        LocalDate today = LocalDate.now(MarketClock.IST);
        int got = 0;
        for (String sid : ids) {
            if (!running) return;
            try {
                TreeMap<LocalDate, Double> s = api.dailySeries(sid, "NSE_EQ", "EQUITY", today.minusDays(10), today.plusDays(1));
                double pc = DhanApi.closeBefore(s, today);
                if (pc > 0) { got++; host.onEngine(e -> e.seedStockPrevClose(sid, pc)); }
                Thread.sleep(250);
            } catch (InterruptedException e) {
                return;
            } catch (Exception ignored) { }
        }
        prevCloseFetched = got;
    }

    private void tokenDied() {
        tokenExpired = true;
        lastError = "Dhan token expired";
        host.onEngine(e -> {
            e.pause("token expired");
            e.setState(BotState.ERROR, "Dhan token expired — paste a new one in Settings and tap Save");
            Position p = e.position();
            host.alert("Dhan token expired" + (p != null ? " while holding " + p.type.title
                    + ". The bot cannot see prices or exit until you paste a new token in Settings and tap Save." : ". Paste a new one in Settings."));
        });
    }

    /** Refresh one needed expiry per call (round robin), or all of them when {@code all}. */
    private void refreshChains(boolean all) throws Exception {
        lastChain = System.currentTimeMillis();
        Set<String> needSet = new LinkedHashSet<>(needed);
        if (!chosenExpiry.isEmpty()) needSet.add(chosenExpiry);
        List<String> need = new ArrayList<>(needSet);
        if (need.isEmpty()) return;
        List<String> todo = new ArrayList<>();
        if (all) todo.addAll(need);
        else todo.add(need.get(chainTurn++ % need.size()));
        for (String exp : todo) {
            DhanApi.Chain c = api.optionChain(exp);
            long now = System.currentTimeMillis();
            host.onEngine(e -> {
                for (DhanApi.ChainRow r : c.rows)
                    e.upsertContract(r.securityId, r.call ? OptionQuote.Right.CE : OptionQuote.Right.PE, r.strike,
                            c.expiry, r.delta, r.iv, r.oi, r.ltp, r.bid, r.ask, now);
                if (e.spot() <= 0 && c.spot > 0) e.onSpot(c.spot, now);
                wanted = e.wantedContracts(600);
                if (feed != null) feed.setFull(fullSet());
            });
        }
    }

    /**
     * Dhan tokens last 24 hours. From 6 hours old (see {@link TokenRules}) the bot swaps it for
     * a fresh one (Dhan's RenewToken; works for tokens made on Dhan Web) when no order is
     * working — at each start-up and while it runs. So opening the bot once a day keeps the
     * token alive; it no longer has to be running overnight.
     */
    private void maybeRenewToken(long now) {
        long made = settings.tokenMadeMillis();
        if (made == 0) return;
        double ageH = (now - made) / 3_600_000.0;
        TokenRules.Action act = TokenRules.decide(ageH, settings.autoRenewToken(), !job.isEmpty(),
                renewFailed == 0 ? Long.MAX_VALUE : now - renewFailed);
        if (act == TokenRules.Action.NONE) return;
        if (act == TokenRules.Action.RENEW) {
            DhanApi.Renewed r;
            String hoursLeft = String.format(Locale.US, "%.0f", Math.max(0, 24 - ageH));
            try {
                r = api.renewToken();
            } catch (IOException e) {
                renewFailed = now;
                String msg = "Could not renew the Dhan token (" + e.getMessage() + "). It expires in about " + hoursLeft
                        + " hours. The bot tries again in 30 minutes; paste a new token in Settings if it keeps failing.";
                if (ageH >= TokenRules.WARN_AFTER_HOURS) host.alert(msg); else host.warn(msg);
                return;
            }
            if (r.accessToken.length() < 20) {
                renewFailed = now;
                String msg = "Dhan's token renewal answered without a token. It expires in about " + hoursLeft + " hours.";
                if (ageH >= TokenRules.WARN_AFTER_HOURS) host.alert(msg + " Paste a new token in Settings."); else host.warn(msg);
                return;
            }
            settings.saveToken(r.accessToken, now);
            settings.markRenewed(now);
            useToken(settings.clientId(), r.accessToken, true);
            host.info("Dhan token renewed for 24 hours" + (r.expiryTime.isEmpty() ? "" : " (expires " + r.expiryTime + ")"));
            return;
        }
        if (now - lastTokenWarn > 60 * 60_000L) {
            lastTokenWarn = now;
            host.alert(String.format(Locale.US, "Dhan token is %.0f hours old and expires at 24 hours. Paste a new one in Settings.", ageH));
        }
    }

    private void failWith(String msg) {
        lastError = msg;
        host.fail(msg);
    }

    // ------------------------------------------------------------------ live feed

    private final DhanFeed.Callback feedCallback = new DhanFeed.Callback() {
        @Override public void onConnected() {
            feedConnected = true;
            feedSince = System.currentTimeMillis();
            feedNote = "live";
            host.info("Live feed connected");
        }

        @Override public void onClosed(String why) {
            feedConnected = false;
            feedNote = why;
            host.warn("Live feed lost: " + why + " — reconnecting");
        }

        @Override public void onPrice(int segment, String securityId, double ltp, double bid, double ask, double oi) {
            long now = System.currentTimeMillis();
            if (segment == FeedParser.SEG_IDX_I) {
                if (ltp <= 0) return;
                if (DhanApi.NIFTY_ID.equals(securityId)) host.onEngine(e -> e.onSpot(ltp, now));
                else if (securityId.equals(vixId)) { lastVixTick = now; host.onEngine(e -> e.onVix(ltp)); }
            } else if (segment == FeedParser.SEG_NSE_FNO) {
                if (securityId.equals(futId)) return;        // handled in onFull
                host.onEngine(e -> e.onOptionTick(securityId, ltp, bid, ask, now));
            } else if (segment == FeedParser.SEG_NSE_EQ) {
                host.onEngine(e -> e.onStockLtp(securityId, ltp));
            }
        }

        @Override public void onFull(int segment, String securityId, FeedParser.Full f) {
            if (segment != FeedParser.SEG_NSE_FNO || !securityId.equals(futId)) return;
            long now = System.currentTimeMillis();
            lastFutTick = now;
            host.onEngine(e -> e.onFutTick(f.ltp, f.atp, f.volume, f.totalBuyQty, f.totalSellQty, f.oi, f.bid, f.ask, now));
        }

        @Override public void onPrevClose(int segment, String securityId, double prevClose) {
            if (prevClose <= 0) return;
            if (segment == FeedParser.SEG_NSE_EQ) host.onEngine(e -> e.onStockPrevClose(securityId, prevClose));
            else if (segment == FeedParser.SEG_IDX_I && securityId.equals(vixId)) host.onEngine(e -> e.setVixPrevClose(prevClose));
        }

        @Override public void onDepth(int segment, String securityId, double[] bidPx, int[] bidQty, double[] askPx, int[] askQty) {
            if (segment != FeedParser.SEG_NSE_FNO || securityId.equals(futId)) return;
            long now = System.currentTimeMillis();
            host.onEngine(e -> e.onDepth(securityId, bidPx, bidQty, askPx, askQty, now));
        }

        @Override public void onDisconnect(int reasonCode) {
            host.warn("Dhan feed disconnect code " + reasonCode + " (805 = too many connections; 806/807/808 = token/plan/auth problem)");
        }

        @Override public void onParseError(String message) { host.warn("Feed: " + message); }
    };
}
