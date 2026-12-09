package com.krish.niftyconfluence;

import com.krish.niftyconfluence.core.BotState;
import com.krish.niftyconfluence.core.DayStats;
import com.krish.niftyconfluence.core.MarketClock;
import com.krish.niftyconfluence.core.Signals;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Read-only snapshot the screen shows. The engine thread writes; the UI reads once a second.
 * The screen never talks to the engine directly — it sends commands to {@link BotService}.
 */
public final class BotHub {
    private BotHub() {}

    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm").withZone(MarketClock.IST);

    public static final class LegView {
        public String label;
        public boolean buy;
        public double entry, now;
    }

    public static final class PositionView {
        public String title, setup, expiry;
        public int qty, startQty, lots, score;
        public double debit, openPnl, bookedNet, entryFut, stopFut, target1Fut, bestFut, futNow, rNow;
        public boolean target1Done, stale;
        public long entryMillis;
        public final List<LegView> legs = new ArrayList<>();
    }

    public static final class Snapshot {
        public BotState state = BotState.OFF;
        public boolean live;
        public double spot, fut, vix = Double.NaN;
        public long spotMillis, futMillis;
        public boolean feedConnected;
        public String feedNote = "";
        public double dhanFunds = -1;
        public String expiry = "", instruments = "";
        public int contracts, fii;
        public boolean fiiSet;
        public Signals.Reading reading;
        public DayStats day = new DayStats();
        public PositionView position;
        public String job = "", lastError = "";
        public long startedMillis;
        public double tokenAgeHours = -1;
        public boolean autoRenew;
        public final List<String> warnings = new ArrayList<>();
        public final List<String> checks = new ArrayList<>();
    }

    private static Snapshot snap = new Snapshot();
    private static final Deque<String> logs = new ArrayDeque<>();
    private static final Deque<String> decisions = new ArrayDeque<>();

    public static synchronized Snapshot get() { return snap; }
    public static synchronized void set(Snapshot s) { snap = s; }

    public static synchronized void log(String line) {
        logs.addFirst(line);
        while (logs.size() > 500) logs.removeLast();
    }

    public static synchronized List<String> logs() { return new ArrayList<>(logs); }

    public static synchronized void decision(String line) {
        decisions.addFirst(line);
        while (decisions.size() > 400) decisions.removeLast();
    }

    public static synchronized List<String> decisions() { return new ArrayList<>(decisions); }

    /** One line block per minute for the Signals tab. */
    public static String describe(Signals.Reading r) {
        StringBuilder b = new StringBuilder(HM.format(Instant.ofEpochMilli(r.time))).append("  ");
        b.append(r.regime).append("  CE ").append(r.ce.score).append("/10  PE ").append(r.pe.score).append("/10");
        if (r.trigA || r.trigB) b.append("  trigger ").append(r.trigA ? "A" : "").append(r.trigB ? "B" : "");
        b.append("\n  ").append(r.action);
        return b.toString();
    }
}
