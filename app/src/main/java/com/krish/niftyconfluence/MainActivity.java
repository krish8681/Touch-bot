package com.krish.niftyconfluence;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.krish.niftyconfluence.core.BotState;
import com.krish.niftyconfluence.core.Config;
import com.krish.niftyconfluence.core.DayStats;
import com.krish.niftyconfluence.core.FlowTracker;
import com.krish.niftyconfluence.core.MarketClock;
import com.krish.niftyconfluence.core.Signals;
import com.krish.niftyconfluence.core.TradeRecord;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

import static com.krish.niftyconfluence.Ui.AMBER;
import static com.krish.niftyconfluence.Ui.BG;
import static com.krish.niftyconfluence.Ui.BLUE;
import static com.krish.niftyconfluence.Ui.DIM;
import static com.krish.niftyconfluence.Ui.GREEN;
import static com.krish.niftyconfluence.Ui.PANEL;
import static com.krish.niftyconfluence.Ui.RED;
import static com.krish.niftyconfluence.Ui.TEXT;
import static com.krish.niftyconfluence.Ui.add;
import static com.krish.niftyconfluence.Ui.pnl;

/**
 * Dark terminal-style screen with five tabs: Home · Signals · Trades · Log · Settings.
 * Reads {@link BotHub} once a second; sends commands to {@link BotService}.
 */
public final class MainActivity extends Activity {
    private static final String[] TABS = {"Home", "Signals", "Trades", "Log", "Settings"};
    private static final int TAB_HOME = 0, TAB_SIGNALS = 1, TAB_TRADES = 2, TAB_LOG = 3, TAB_SETTINGS = 4;
    private static final DateTimeFormatter DHM = DateTimeFormatter.ofPattern("dd MMM HH:mm").withZone(MarketClock.IST);
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm").withZone(MarketClock.IST);

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Ui ui;
    private Settings settings;
    private LinearLayout tabBar;
    private ScrollView scroll;
    private int tab;
    private TextView title, homeText, listText;
    private Button btnBot, btnTrade, btnAck, btnFiiLong, btnFiiFlat, btnFiiShort, btnFiiAuto;
    private TextView fiiInfo;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ui = new Ui(this);
        settings = new Settings(this);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        title = ui.text("", 15, AMBER, true);
        title.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(6));
        root.addView(title);

        scroll = new ScrollView(this);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackgroundColor(PANEL);
        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            TextView t = ui.text(TABS[i], 12, DIM, true);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, ui.dp(14), 0, ui.dp(14));
            t.setOnClickListener(v -> show(idx));
            tabBar.addView(t, Ui.weight());
        }
        root.addView(tabBar);
        setContentView(root);
        keepInsideSafeArea(root);

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        Reminder.schedule(this);
        show(TAB_HOME);
    }

    /**
     * Android 15 (targetSdk 35) draws the app under the status bar and the phone's
     * back/home/recents buttons. Pad the whole screen by the size of those bars (and the
     * keyboard, when it is open) so the title and the bottom tabs stay clear and tappable.
     * Works for both gesture navigation and 3-button navigation.
     */
    private void keepInsideSafeArea(View root) {
        if (Build.VERSION.SDK_INT < 30) return; // older Android already keeps the app inside the bars
        getWindow().setDecorFitsSystemWindows(false);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            return WindowInsets.CONSUMED;
        });
        root.requestApplyInsets();
    }

    @Override protected void onResume() { super.onResume(); handler.post(refresher); FiiAuto.maybeFetch(this); }
    @Override protected void onPause() { super.onPause(); handler.removeCallbacks(refresher); }

    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            refresh();
            handler.postDelayed(this, 1_000);
        }
    };

    private void show(int idx) {
        tab = idx;
        for (int i = 0; i < tabBar.getChildCount(); i++)
            ((TextView) tabBar.getChildAt(i)).setTextColor(i == idx ? GREEN : DIM);
        scroll.removeAllViews();
        homeText = listText = null;
        switch (idx) {
            case TAB_HOME: scroll.addView(buildHome()); break;
            case TAB_SETTINGS: scroll.addView(new SettingsScreen(this, ui, settings, () -> show(TAB_SETTINGS)).build()); break;
            case TAB_SIGNALS: {
                LinearLayout col = ui.column();
                col.addView(ui.button("Share today's minute log (CSV)", BLUE, v -> shareMinuteLog()));
                listText = ui.text("", 13, TEXT, false);
                listText.setPadding(ui.dp(4), ui.dp(8), ui.dp(4), ui.dp(24));
                listText.setTextIsSelectable(true);
                col.addView(listText);
                scroll.addView(col);
                break;
            }
            default:
                listText = ui.text("", 13, TEXT, false);
                listText.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(24));
                listText.setTextIsSelectable(true);
                scroll.addView(listText);
        }
        refresh();
    }

    private void refresh() {
        BotHub.Snapshot s = BotHub.get();
        boolean live = s.state == BotState.OFF ? settings.live() : s.live;
        title.setText(getString(R.string.app_name) + "  ·  " + (live ? "LIVE" : "PAPER"));
        title.setTextColor(live ? RED : AMBER);
        if (homeText != null) refreshHome(s);
        else if (listText != null) refreshList();
    }

    // ------------------------------------------------------------------ Home

    private LinearLayout buildHome() {
        LinearLayout col = ui.column();
        LinearLayout row1 = ui.row();
        btnBot = ui.button("Start bot", BLUE, v -> {
            if (BotHub.get().state == BotState.OFF) BotService.send(this, BotService.ACTION_START);
            else ui.confirm("Stop the bot?", BotHub.get().position != null
                    ? "A position is open. It is saved, but nobody watches it while the bot is stopped." : "Live data and the engine will stop.",
                    () -> BotService.send(this, BotService.ACTION_STOP));
        });
        btnTrade = ui.button("Start trading", GREEN, v ->
                BotService.send(this, BotHub.get().state == BotState.TRADING ? BotService.ACTION_PAUSE : BotService.ACTION_TRADE));
        row1.addView(btnBot, Ui.weight());
        row1.addView(btnTrade, Ui.weight());
        col.addView(row1);
        col.addView(ui.button("EMERGENCY EXIT — close the trade now", RED, v ->
                ui.confirm("Emergency exit?", "Close the open trade now (sold leg first) and stop new entries.",
                        () -> BotService.send(this, BotService.ACTION_EMERGENCY))));
        btnAck = ui.button("I checked my Dhan account — continue", AMBER, v -> BotService.send(this, BotService.ACTION_ACK));
        col.addView(btnAck);

        col.addView(ui.text("FII index futures today (Step 1 bias). Set by itself from NSE's report; a tap overrides it for today:", 12, DIM, false));
        LinearLayout fii = ui.row();
        btnFiiLong = ui.button("Net long", GREEN, v -> setFii(1));
        btnFiiFlat = ui.button("Neutral", DIM, v -> setFii(0));
        btnFiiShort = ui.button("Net short", RED, v -> setFii(-1));
        fii.addView(btnFiiLong, Ui.weight());
        fii.addView(btnFiiFlat, Ui.weight());
        fii.addView(btnFiiShort, Ui.weight());
        col.addView(fii);
        fiiInfo = ui.text("", 12, DIM, false);
        fiiInfo.setPadding(ui.dp(4), ui.dp(2), ui.dp(4), ui.dp(2));
        col.addView(fiiInfo);
        btnFiiAuto = ui.button("Use NSE data again (undo my tap)", BLUE, v -> useNseFii());
        col.addView(btnFiiAuto);

        homeText = ui.text("", 14, TEXT, false);
        homeText.setPadding(ui.dp(4), ui.dp(12), ui.dp(4), ui.dp(24));
        col.addView(homeText);
        return col;
    }

    private void setFii(int bias) {
        settings.saveFiiBias(bias);
        String text = "FII bias set by your tap: " + (bias > 0 ? "net long" : bias < 0 ? "net short" : "neutral");
        BotHub.log(java.time.ZonedDateTime.now(MarketClock.IST).format(DateTimeFormatter.ofPattern("HH:mm:ss")) + " " + text);
        new Journal(this).event(java.time.LocalDate.now(MarketClock.IST).toString(), "FII", text);
        if (BotHub.get().state != BotState.OFF) BotService.send(this, BotService.ACTION_FII);
        Toast.makeText(this, "FII bias for today: " + (bias > 0 ? "net long" : bias < 0 ? "net short" : "neutral"), Toast.LENGTH_SHORT).show();
    }

    private void useNseFii() {
        settings.clearFiiToday();
        Toast.makeText(this, "Reading NSE's FII report…", Toast.LENGTH_SHORT).show();
        FiiAuto.fetchNow(this, () -> handler.post(() -> {
            if (BotHub.get().state != BotState.OFF) BotService.send(this, BotService.ACTION_FII);
            String src = settings.fiiSourceToday();
            Toast.makeText(this, src.equals("auto") ? "FII bias set from NSE" : "Could not read NSE's report — neutral for now",
                    Toast.LENGTH_LONG).show();
        }));
    }

    /** One line under the FII buttons: where today's bias came from. */
    private void refreshFiiInfo() {
        String src = settings.fiiSourceToday();
        int fii = settings.fiiBiasToday();
        String note = settings.fiiNoteToday();
        String word = fii > 0 ? "NET LONG" : fii < 0 ? "NET SHORT" : "NEUTRAL";
        if (src.equals("manual")) {
            fiiInfo.setText("Today: " + word + " — set by your tap." + (note.isEmpty() ? "" : "\nNSE data: " + note));
            fiiInfo.setTextColor(TEXT);
        } else if (src.equals("auto")) {
            fiiInfo.setText("Today: " + word + " — " + note);
            fiiInfo.setTextColor(fii > 0 ? GREEN : fii < 0 ? RED : TEXT);
        } else {
            fiiInfo.setText("Today: NEUTRAL (not set yet). " + (note.isEmpty() ? "Reading NSE's report…" : note));
            fiiInfo.setTextColor(AMBER);
        }
        btnFiiAuto.setVisibility(src.equals("auto") ? View.GONE : View.VISIBLE);
        btnFiiAuto.setText(src.equals("manual") ? "Use NSE data again (undo my tap)" : "Try NSE data now");
    }

    private void refreshHome(BotHub.Snapshot s) {
        btnBot.setText(s.state == BotState.OFF ? "Start bot" : "Stop bot");
        btnTrade.setText(s.state == BotState.TRADING ? "Pause entries" : "Start trading");
        btnTrade.setEnabled(s.state == BotState.READY || s.state == BotState.PAUSED || s.state == BotState.TRADING);
        btnTrade.setAlpha(btnTrade.isEnabled() ? 1f : 0.35f);
        btnAck.setVisibility(s.state == BotState.RECOVERY || s.state == BotState.ERROR ? View.VISIBLE : View.GONE);
        int fii = settings.fiiBiasToday();
        boolean set = settings.fiiSetToday();
        btnFiiLong.setAlpha(set && fii > 0 ? 1f : 0.4f);
        btnFiiFlat.setAlpha(set && fii == 0 ? 1f : 0.4f);
        btnFiiShort.setAlpha(set && fii < 0 ? 1f : 0.4f);
        refreshFiiInfo();

        long now = System.currentTimeMillis();
        SpannableStringBuilder t = new SpannableStringBuilder();
        status(t, s);
        market(t, s, now);
        indicators(t, s.reading);
        decision(t, s.reading);
        position(t, s, now);
        today(t, s);
        if (s.state != BotState.OFF && !s.checks.isEmpty()) {
            add(t, "\nSELF-TEST\n", DIM);
            for (String ck : s.checks) add(t, ck + "\n", ck.startsWith("✓") ? GREEN : ck.startsWith("✗") ? RED : DIM);
        }
        homeText.setText(t);
    }

    private static void status(SpannableStringBuilder t, BotHub.Snapshot s) {
        add(t, "STATUS  ", DIM);
        add(t, s.state + "\n", stateColor(s.state));
        add(t, explain(s.state, s.live) + "\n", DIM);
        if (!s.lastError.isEmpty() && s.state == BotState.ERROR) add(t, s.lastError + "\n", RED);
        if (s.state != BotState.OFF) for (String w : s.warnings) add(t, "⚠ " + w + "\n", w.contains("expired") || w.contains("Lot size") ? RED : AMBER);
    }

    private static void market(SpannableStringBuilder t, BotHub.Snapshot s, long now) {
        add(t, "\nMARKET\n", DIM);
        long age = s.spotMillis == 0 ? -1 : (now - s.spotMillis) / 1000;
        add(t, String.format(Locale.US, "NIFTY    %.2f", s.spot), TEXT);
        add(t, age < 0 ? "  (no price yet)\n" : "  (" + age + "s ago)\n", age >= 0 && age <= 5 ? GREEN : AMBER);
        long fage = s.futMillis == 0 ? -1 : (now - s.futMillis) / 1000;
        add(t, String.format(Locale.US, "Futures  %.2f", s.fut), TEXT);
        add(t, fage < 0 ? "  (no ticks yet)\n" : "  (" + fage + "s ago)\n", fage >= 0 && fage <= 5 ? GREEN : AMBER);
        add(t, "Feed     ", DIM);
        add(t, (s.feedConnected ? "live" : s.feedNote) + "\n", s.feedConnected ? GREEN : AMBER);
        add(t, "Expiry " + (s.expiry.isEmpty() ? "-" : s.expiry) + "   contracts live " + s.contracts + "\n", DIM);
        if (!s.instruments.isEmpty()) add(t, "Instruments: " + s.instruments + "\n", DIM);
        if (s.dhanFunds >= 0) add(t, "Dhan funds ₹" + BotService.money(s.dhanFunds) + "\n", DIM);
        if (s.state != BotState.OFF && s.tokenAgeHours >= 0) add(t, String.format(Locale.US, "Token age %.1f h%s\n", s.tokenAgeHours,
                s.autoRenew ? " (auto-renews after 20 h)" : " (expires at 24 h)"), s.tokenAgeHours >= 20 ? AMBER : DIM);
    }

    /** The 12 indicators, two per group, as last read at a 1-minute bar close. */
    private static void indicators(SpannableStringBuilder t, Signals.Reading r) {
        add(t, "\nINDICATORS", DIM);
        if (r == null) { add(t, "\nWaiting for the first 1-minute futures bar…\n", DIM); return; }
        add(t, "  (" + HM.format(Instant.ofEpochMilli(r.time)) + " bar)\n", DIM);
        add(t, "A Volume\n", AMBER);
        line(t, "Rel volume", n2(r.relVol) + "x", !Double.isNaN(r.relVol) && r.relVol >= 1.5 ? BLUE : TEXT);
        line(t, "VWAP", String.format(Locale.US, "%s (fut %s)", n1(r.vwap), Double.isNaN(r.vwap) ? "-" : r.fut > r.vwap ? "above" : "below"),
                Double.isNaN(r.vwap) ? DIM : r.fut > r.vwap ? GREEN : RED);
        add(t, "B Volatility\n", AMBER);
        line(t, "ATR 5m", n1(r.atr) + (Double.isNaN(r.atrPct) ? "" : String.format(Locale.US, " (%.0fth pct of 20d)", r.atrPct)),
                !Double.isNaN(r.atrPct) && r.atrPct < 20 ? AMBER : TEXT);
        line(t, "India VIX", n2(r.vix) + (Double.isNaN(r.vixChg) ? "" : String.format(Locale.US, " (%+.1f%%)", r.vixChg * 100)),
                Double.isNaN(r.vix) ? DIM : r.vix > 18 ? RED : r.vix < 12 ? GREEN : TEXT);
        add(t, "C Liquidity\n", AMBER);
        boolean spreadOk = !Double.isNaN(r.optSpread) && r.optSpread <= 1.0 && r.optSpread <= 0.01 * r.optPremium;
        line(t, "ATM bid-ask", Double.isNaN(r.optSpread) ? "-" : String.format(Locale.US, "%.2f on %.1f", r.optSpread, r.optPremium),
                Double.isNaN(r.optSpread) ? DIM : spreadOk ? GREEN : RED);
        line(t, "Book buy/sell", n2(r.obi), Double.isNaN(r.obi) ? DIM : r.obi >= 1.3 ? GREEN : r.obi <= 1 / 1.3 ? RED : TEXT);
        add(t, "D Order flow\n", AMBER);
        line(t, "Cum delta 5m", signed(r.delta5) + (r.deltaHigh ? " new high" : r.deltaLow ? " new low" : ""),
                Double.isNaN(r.delta5) ? DIM : r.delta5 > 0 ? GREEN : r.delta5 < 0 ? RED : TEXT);
        line(t, "Tick speed", n2(r.tickSpeed) + "x", !Double.isNaN(r.tickSpeed) && r.tickSpeed >= 1.5 ? BLUE : TEXT);
        add(t, "E Derivatives\n", AMBER);
        line(t, "OI + price", Signals.words(r.oi), oiColor(r.oi));
        line(t, "PCR", n2(r.pcr) + " (15m " + signed2(r.pcrChg) + ")",
                Double.isNaN(r.pcrChg) ? TEXT : r.pcrChg >= 0.02 ? GREEN : r.pcrChg <= -0.02 ? RED : TEXT);
        add(t, "F Participation\n", AMBER);
        line(t, "Breadth", r.up + " up / " + r.down + " down of " + r.known,
                Double.isNaN(r.upShare) ? DIM : r.upShare >= 0.6 ? GREEN : r.upShare <= 0.4 ? RED : AMBER);
        line(t, "FII bias", r.fii > 0 ? "net long" : r.fii < 0 ? "net short" : "neutral / not set", r.fii > 0 ? GREEN : r.fii < 0 ? RED : DIM);
    }

    private static void decision(SpannableStringBuilder t, Signals.Reading r) {
        if (r == null) return;
        add(t, "\nDECISION\n", DIM);
        add(t, "Regime   ", DIM); add(t, r.regime + "\n", regimeColor(r.regime));
        add(t, "  " + r.regimeWhy + "\n", DIM);
        add(t, "Trigger  ", DIM); add(t, (r.trigA || r.trigB ? (r.trigA ? "A " : "") + (r.trigB ? "B" : "") : "none") + "\n", r.trigA || r.trigB ? GREEN : TEXT);
        if (!r.trigWhy.isEmpty()) add(t, "  " + r.trigWhy + "\n", DIM);
        boolean showCe = r.regime != Signals.Regime.DOWN;
        Signals.Card c = showCe ? r.ce : r.pe;
        add(t, (showCe ? "CE" : "PE") + " score ", DIM);
        add(t, c.score + "/10", c.score >= 6 ? GREEN : c.score == 5 ? AMBER : TEXT);
        add(t, "   (" + (showCe ? "PE " + r.pe.score : "CE " + r.ce.score) + "/10)\n", DIM);
        for (String part : c.parts) add(t, "  " + part + "\n", part.startsWith("+") ? GREEN : DIM);
        add(t, "Buy      " + r.modeWhy + "\n", DIM);
        add(t, "Action   ", DIM);
        add(t, r.action + "\n", r.action.startsWith("ENTER") ? GREEN : r.action.startsWith("exit") ? AMBER : TEXT);
    }

    private static void position(SpannableStringBuilder t, BotHub.Snapshot s, long now) {
        add(t, "\nPOSITION\n", DIM);
        if (!s.job.isEmpty()) add(t, "Orders working: " + s.job + "\n", AMBER);
        BotHub.PositionView p = s.position;
        if (p == null) { add(t, "None\n", TEXT); return; }
        add(t, p.title + "  setup " + p.setup + "  score " + p.score + "/10\n", TEXT);
        add(t, p.lots + " lots (" + p.qty + " qty" + (p.qty < p.startQty ? ", started " + p.startQty : "") + ")  expiry " + p.expiry + "\n", DIM);
        for (BotHub.LegView l : p.legs) {
            add(t, l.buy ? "  BUY  " : "  SELL ", l.buy ? GREEN : RED);
            add(t, String.format(Locale.US, "%-16s %.2f → %.2f\n", l.label, l.entry, l.now), TEXT);
        }
        add(t, "Open P&L  ", TEXT);
        add(t, "₹" + BotService.money(p.openPnl) + (p.stale ? "  (prices old)" : "") + "\n", pnl(p.openPnl));
        if (p.bookedNet != 0) { add(t, "Booked    ", TEXT); add(t, "₹" + BotService.money(p.bookedNet) + " (half at 1.5R)\n", pnl(p.bookedNet)); }
        add(t, String.format(Locale.US, "Futures %.1f  →  now %.1f  (%+.2fR)\n", p.entryFut, p.futNow, p.rNow), pnl(p.rNow));
        add(t, "Stop ", DIM); add(t, String.format(Locale.US, "%.1f", p.stopFut), RED);
        add(t, p.target1Done ? "   trailing (best " + String.format(Locale.US, "%.1f", p.bestFut) + ")\n"
                : String.format(Locale.US, "   Target 1 %.1f\n", p.target1Fut), p.target1Done ? AMBER : GREEN);
        add(t, "Held " + (now - p.entryMillis) / 60_000 + " min\n", DIM);
    }

    private void today(SpannableStringBuilder t, BotHub.Snapshot s) {
        DayStats d = s.day;
        Config c = settings.config();
        double dayTotal = d.realizedPnl + (s.position == null ? 0 : s.position.openPnl);
        add(t, "\nTODAY\n", DIM);
        add(t, "P&L  ", TEXT); add(t, "₹" + BotService.money(dayTotal) + "\n", pnl(dayTotal));
        add(t, String.format(Locale.US, "Trades %d/%d   wins %d   losses %d   in a row %d/%d\n",
                d.entries, c.maxTradesPerDay, d.wins, d.losses, d.consecutiveLosses, c.maxConsecutiveLosses), TEXT);
        double used = Math.max(0, -dayTotal) / c.dailyLossLimit * 100;
        add(t, String.format(Locale.US, "Daily loss limit used %.0f%% of ₹%s\n", used, BotService.money(c.dailyLossLimit)), used >= 75 ? RED : DIM);
    }

    // ------------------------------------------------------------------ Signals / Trades / Log

    private void refreshList() {
        SpannableStringBuilder t = new SpannableStringBuilder();
        if (tab == TAB_SIGNALS) {
            List<String> dec = BotHub.decisions();
            if (dec.isEmpty()) add(t, "Nothing yet. One line appears each minute while the bot runs in market hours.\n", DIM);
            for (String l : dec) add(t, l + "\n\n", l.contains("ENTER") ? GREEN : l.contains("exit") ? AMBER : TEXT);
        } else if (tab == TAB_TRADES) {
            List<TradeRecord> tr = new Journal(this).trades(200);
            double total = 0;
            int wins = 0;
            double won = 0, lost = 0;
            for (TradeRecord r : tr) { total += r.net; if (r.net >= 0) { wins++; won += r.net; } else lost -= r.net; }
            add(t, String.format(Locale.US, "%d trades   wins %d   net ", tr.size(), wins), TEXT);
            add(t, "₹" + BotService.money(total) + "\n", pnl(total));
            add(t, lost > 0 ? String.format(Locale.US, "Profit factor %.2f\n", won / lost) : "Profit factor -\n", DIM);
            add(t, "Net = after estimated charges\n\n", DIM);
            if (tr.isEmpty()) add(t, "No trades yet.\n", DIM);
            for (TradeRecord r : tr) {
                add(t, DHM.format(Instant.ofEpochMilli(r.exitMillis)) + "  " + r.mode + "\n", DIM);
                add(t, r.strategy + "  " + r.lots + " lots\n", TEXT);
                add(t, "  " + r.legs + "\n", DIM);
                add(t, "  " + r.regime + "\n", DIM);
                add(t, "  exit " + r.exitReason + "\n", DIM);
                add(t, String.format(Locale.US, "  gross ₹%s  charges ₹%.0f  net ", BotService.money(r.gross), r.charges), DIM);
                add(t, "₹" + BotService.money(r.net) + "\n\n", pnl(r.net));
            }
        } else if (tab == TAB_LOG) {
            List<String> logs = BotHub.logs();
            if (logs.isEmpty()) add(t, "Nothing yet. Start the bot on Home.\n", DIM);
            for (String l : logs) add(t, l + "\n", l.contains("ERROR") ? RED : l.contains("WARN") || l.contains("⚠") ? AMBER : TEXT);
        }
        listText.setText(t);
    }

    private void shareMinuteLog() {
        File f = new Journal(this).latestMinuteFile();
        if (f == null) { Toast.makeText(this, "No minute log yet — it is written during market hours.", Toast.LENGTH_LONG).show(); return; }
        try {
            byte[] bytes = Files.readAllBytes(f.toPath());
            String text = new String(bytes, StandardCharsets.UTF_8);
            if (text.length() > 400_000) text = text.substring(text.length() - 400_000);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_SUBJECT, f.getName());
            send.putExtra(Intent.EXTRA_TEXT, text);
            startActivity(Intent.createChooser(send, "Share " + f.getName()));
        } catch (Exception e) {
            Toast.makeText(this, "Could not read the log: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------------ colours and words

    private static void line(SpannableStringBuilder t, String label, String value, int color) {
        add(t, String.format(Locale.US, "  %-14s", label), DIM);
        add(t, value + "\n", color);
    }

    private static int oiColor(FlowTracker.OiState s) {
        switch (s) {
            case LONG_BUILDUP: case SHORT_COVERING: return GREEN;
            case SHORT_BUILDUP: case LONG_UNWINDING: return RED;
            default: return DIM;
        }
    }

    private static String n1(double v) { return Double.isNaN(v) ? "-" : String.format(Locale.US, "%.1f", v); }
    private static String n2(double v) { return Double.isNaN(v) ? "-" : String.format(Locale.US, "%.2f", v); }
    private static String signed(double v) { return Double.isNaN(v) ? "-" : String.format(Locale.US, "%+,.0f", v); }
    private static String signed2(double v) { return Double.isNaN(v) ? "-" : String.format(Locale.US, "%+.2f", v); }

    private static String explain(BotState s, boolean live) {
        switch (s) {
            case OFF: return "Bot is stopped.";
            case STARTING: return "Connecting to Dhan and loading data…";
            case READY: return "Connected. Tap Start trading to allow " + (live ? "LIVE" : "paper") + " entries.";
            case TRADING: return "Watching every 1-minute bar. Stops, targets and time exits are active.";
            case PAUSED: return "No new entries. The open trade is still managed.";
            case RECOVERY: return "Found something unexpected in your Dhan account. Entries blocked.";
            case ERROR: return "Something needs your attention. Entries blocked.";
            default: return "";
        }
    }

    private static int stateColor(BotState s) {
        switch (s) {
            case TRADING: return GREEN;
            case READY: return BLUE;
            case PAUSED: case STARTING: case RECOVERY: return AMBER;
            case ERROR: return RED;
            default: return DIM;
        }
    }

    private static int regimeColor(Signals.Regime r) {
        switch (r) {
            case UP: return GREEN;
            case DOWN: return RED;
            case SIDEWAYS: return AMBER;
            default: return DIM;
        }
    }
}
