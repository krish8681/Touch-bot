package com.krish.niftyconfluence;

import android.app.Activity;
import android.content.Intent;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import com.krish.niftyconfluence.core.BotState;
import com.krish.niftyconfluence.core.Config;

import java.time.LocalDate;

/** The Settings tab: every setting, checked and saved in one place. */
final class SettingsScreen {
    private final Activity a;
    private final Ui ui;
    private final Settings settings;
    private final Runnable redraw;

    SettingsScreen(Activity a, Ui ui, Settings settings, Runnable redraw) {
        this.a = a;
        this.ui = ui;
        this.settings = settings;
        this.redraw = redraw;
    }

    LinearLayout build() {
        LinearLayout col = ui.column();
        Config c = settings.config();

        ui.section(col, "Dhan login");
        EditText client = ui.field(col, "Client ID", settings.clientId(), false);
        EditText token = ui.field(col, "Access token (leave empty to keep the saved one)", "", true);
        ui.note(col, settings.token().isEmpty() ? "No token saved" : "Token saved (hidden). Dhan tokens last about 24 hours.");
        CheckBox autoRenew = ui.check(col, "Auto-renew the Dhan token before it expires (works for tokens made on Dhan Web)", settings.autoRenewToken());

        ui.section(col, "Money and risk (Step 8)");
        EditText capital = ui.field(col, "Capital ₹ (paper mode uses this as funds)", Ui.num(c.capital), false);
        EditText risk = ui.field(col, "Max loss per trade ₹ (loss at the futures stop; sizes the lots)", Ui.num(c.riskPerTrade), false);
        EditText daily = ui.field(col, "Daily loss limit ₹ (strategy: 2 × max loss per trade)", Ui.num(c.dailyLossLimit), false);
        EditText trades = ui.field(col, "Max trades per day", Ui.num(c.maxTradesPerDay), false);
        EditText consec = ui.field(col, "Stop for the day after this many losses in a row", Ui.num(c.maxConsecutiveLosses), false);

        ui.section(col, "Strategy");
        EditText full = ui.field(col, "Score for full size (out of 10)", Ui.num(c.fullScore), false);
        EditText half = ui.field(col, "Score for half size (below this = skip)", Ui.num(c.halfScore), false);
        ui.note(col, "If you get fewer than 2 trades a day, lower these scores before removing anything.");
        EditText vix = ui.field(col, "Use a debit spread when India VIX is above", Ui.num(c.vixSpreadLevel), false);
        EditText timeStop = ui.field(col, "Time stop: exit if not +0.5R after this many minutes", Ui.num(c.timeStopMinutes), false);
        CheckBox expiryDay = ui.check(col, "On expiry day, trade the expiring contract before 13:00 (off = always next week's)", c.allowExpiryDay);

        ui.section(col, "Contract");
        EditText lot = ui.field(col, "NIFTY lot size (the app also shows Dhan's value on Home)", Ui.num(c.lotSize), false);
        EditText maxLots = ui.field(col, "Max lots per trade", Ui.num(c.maxLots), false);
        CheckBox lotOk = ui.check(col, "I checked this lot size is correct", settings.lotSizeConfirmed());

        ui.section(col, "Instruments");
        ui.note(col, "Found automatically from Dhan's instrument list (refreshed weekly and at each futures expiry).");
        EditText list = ui.field(col, "NIFTY 50 stocks for breadth (NSE symbols, comma separated)", settings.nifty50(), false);
        EditText futId = ui.field(col, "NIFTY futures security ID (leave empty = automatic)", settings.futIdOverride(), false);
        EditText vixId = ui.field(col, "India VIX security ID on Dhan (IDX_I)", settings.vixId(), false);

        ui.section(col, "NSE holidays");
        ui.note(col, "Built in: all 2026 NSE holidays. Add next year's dates when NSE publishes them (usually in December).");
        EditText holidays = ui.field(col, "Extra holidays (yyyy-MM-dd, comma separated)", settings.extraHolidays(), false);

        ui.section(col, "Telegram alerts (optional)");
        EditText tgToken = ui.field(col, "Bot token (leave empty to keep the saved one)", "", true);
        EditText tgChat = ui.field(col, "Chat ID", settings.telegramChat(), false);

        col.addView(ui.button("Save settings", Ui.GREEN, v -> {
            try {
                put("capital", capital, 10_000, 1e8);
                put("risk_per_trade", risk, 500, 200_000);
                put("daily_loss", daily, 500, 1e6);
                put("max_trades", trades, 1, 20);
                put("max_consec_losses", consec, 1, 10);
                put("full_score", full, 1, 10);
                put("half_score", half, 1, 10);
                put("vix_spread", vix, 5, 80);
                put("time_stop_min", timeStop, 2, 120);
                put("lot_size", lot, 1, 5000);
                put("max_lots", maxLots, 1, 100);
                if (settings.config().halfScore > settings.config().fullScore) throw new IllegalArgumentException("Half-size score must not be above the full-size score");
                String hol = dates(holidays);
                boolean newToken = !token.getText().toString().trim().isEmpty();
                boolean listChanged = !list.getText().toString().trim().equals(settings.nifty50());
                settings.saveExtraHolidays(hol);
                settings.saveNifty50(list.getText().toString());
                settings.saveFutIdOverride(futId.getText().toString());
                settings.saveVixId(vixId.getText().toString().trim().isEmpty() ? "21" : vixId.getText().toString());
                settings.putBool("allow_expiry_day", expiryDay.isChecked());
                settings.putBool("auto_renew_token", autoRenew.isChecked());
                settings.saveCredentials(client.getText().toString(), token.getText().toString());
                settings.saveTelegram(tgToken.getText().toString(), tgChat.getText().toString());
                settings.putBool("lot_size_confirmed", lotOk.isChecked());
                if (newToken && BotHub.get().state != BotState.OFF) {
                    BotService.send(a, BotService.ACTION_RELOAD);
                    toast("Saved. Reconnecting with the new token now. Other changes apply after a bot restart.");
                } else {
                    toast("Saved." + (listChanged ? " The stock list is re-read on the next start." : "") + " Stop and start the bot to use new settings.");
                }
                redraw.run();
            } catch (IllegalArgumentException e) {
                toast(e.getMessage());
            }
        }));

        liveSection(col);

        ui.section(col, "Phone");
        col.addView(ui.button("Battery settings (set this app to Unrestricted)", Ui.BLUE, v -> {
            try { a.startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
            catch (Exception e) { toast("Open Android Settings → Apps → this app → Battery"); }
        }));

        ui.section(col, "Files");
        ui.note(col, "Journal (orders, trades, and a CSV row every minute with all 12 indicators): "
                + new Journal(a).directory().getAbsolutePath() + "\nShare the minute log from the Signals tab.");
        return col;
    }

    private void liveSection(LinearLayout col) {
        ui.section(col, "Live orders");
        boolean live = settings.live();
        col.addView(ui.text(live ? "LIVE ORDERS ARE ON — real money" : "Paper mode (no real orders)", 14, live ? Ui.RED : Ui.GREEN, true));
        ui.note(col, "Before turning live on:\n"
                + "• Register a static IP with Dhan (SEBI rule from 1 Apr 2026). Orders from other IPs are refused with error DH-905. "
                + "Phone mobile data IPs change, so live orders from the phone will usually fail unless you route through a registered static IP.\n"
                + "• Run paper mode for 2–3 weeks. Check the Trades tab: profit factor above 1 after charges, and a drawdown you can live with.\n"
                + "• The bot only buys options or debit spreads. Max loss per trade is your setting above.");
        col.addView(ui.button(live ? "Switch to PAPER mode" : "Switch to LIVE mode", live ? Ui.GREEN : Ui.RED, v -> {
            if (BotHub.get().state != BotState.OFF) { toast("Stop the bot first, then switch mode."); return; }
            if (live) { settings.putBool("live", false); redraw.run(); return; }
            ui.confirm("Turn on LIVE orders?", "The bot will place REAL orders on your Dhan account with real money.\n\n"
                    + "Your static IP must be registered with Dhan, or every order fails (DH-905).\n\nAre you sure?", () -> {
                settings.putBool("live", true);
                redraw.run();
            });
        }));
    }

    private void put(String key, EditText e, double min, double max) {
        String s = e.getText().toString().trim().replace(",", "");
        double v;
        try { v = Double.parseDouble(s); } catch (NumberFormatException ex) { throw new IllegalArgumentException("Not a number: " + s); }
        if (v < min || v > max) throw new IllegalArgumentException(key.replace('_', ' ') + " must be between " + Ui.num(min) + " and " + Ui.num(max));
        settings.put(key, v);
    }

    private static String dates(EditText e) {
        String s = e.getText().toString().trim();
        for (String d : s.split("[,\\s]+")) {
            if (d.isEmpty()) continue;
            try { LocalDate.parse(d); } catch (RuntimeException ex) { throw new IllegalArgumentException("Holiday not a date (use yyyy-MM-dd): " + d); }
        }
        return s;
    }

    private void toast(String s) { Toast.makeText(a, s, Toast.LENGTH_LONG).show(); }
}
