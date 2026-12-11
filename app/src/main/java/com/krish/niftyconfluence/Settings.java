package com.krish.niftyconfluence;

import android.content.Context;
import android.content.SharedPreferences;

import com.krish.niftyconfluence.core.Config;
import com.krish.niftyconfluence.core.MarketClock;
import com.krish.niftyconfluence.core.ScripIndex;

import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** User settings. Numbers live in normal prefs; tokens live in {@link SecretStore}. */
public final class Settings {
    public static final String K_TOKEN = "dhan_token", K_TG_TOKEN = "tg_token";

    private final SharedPreferences p;
    private final SecretStore secrets;

    public Settings(Context c) {
        p = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
        secrets = new SecretStore(c);
    }

    // ---- Dhan login
    public String clientId() { return p.getString("client_id", ""); }
    public String token() { return secrets.get(K_TOKEN); }
    public String vixId() { return p.getString("vix_id", "21"); }
    public void saveVixId(String id) { p.edit().putString("vix_id", id.trim()).apply(); }

    public void saveCredentials(String clientId, String token) {
        p.edit().putString("client_id", clientId.trim()).apply();
        if (token != null && !token.trim().isEmpty()) saveToken(token, System.currentTimeMillis());
    }

    /** Save a Dhan token and when it was made (Dhan tokens last 24 hours). commit() so a renewed token is never lost. */
    public void saveToken(String token, long madeMillis) {
        secrets.put(K_TOKEN, token.trim());
        p.edit().putLong("token_made", madeMillis).commit();
    }

    public long tokenMadeMillis() { return p.getLong("token_made", 0L); }
    public long lastRenewMillis() { return p.getLong("last_renew", 0L); }
    public void markRenewed(long t) { p.edit().putLong("last_renew", t).apply(); }
    public boolean autoRenewToken() { return p.getBoolean("auto_renew_token", true); }

    // ---- Telegram
    public String telegramToken() { return secrets.get(K_TG_TOKEN); }
    public String telegramChat() { return p.getString("tg_chat", ""); }
    public void saveTelegram(String botToken, String chat) {
        p.edit().putString("tg_chat", chat.trim()).apply();
        if (botToken != null && !botToken.trim().isEmpty()) secrets.put(K_TG_TOKEN, botToken.trim());
    }

    // ---- holidays
    public String extraHolidays() { return p.getString("extra_holidays", ""); }
    public void saveExtraHolidays(String s) { p.edit().putString("extra_holidays", s.trim()).apply(); }
    public java.util.List<String> extraHolidayList() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String x : extraHolidays().split("[,\\s]+")) if (!x.trim().isEmpty()) out.add(x.trim());
        return out;
    }

    // ---- FII bias (Step 1) — set each morning
    /** +1 FII net long, −1 net short, 0 neutral. Counts only on the day it was set. */
    public int fiiBiasToday() {
        String today = LocalDate.now(MarketClock.IST).toString();
        return today.equals(p.getString("fii_date", "")) ? p.getInt("fii_bias", 0) : 0;
    }
    public boolean fiiSetToday() { return LocalDate.now(MarketClock.IST).toString().equals(p.getString("fii_date", "")); }
    /** Your tap on Home. Always wins over the automatic value for the rest of today. */
    public void saveFiiBias(int bias) {
        synchronized (Settings.class) {
            p.edit().putInt("fii_bias", Integer.signum(bias)).putString("fii_date", LocalDate.now(MarketClock.IST).toString())
                    .putString("fii_source", "manual").commit();
        }
    }

    /** Automatic value from NSE's report. Never replaces a manual tap made today. Returns false if skipped. */
    public boolean saveFiiAuto(int bias, String note) {
        synchronized (Settings.class) {
            if (fiiManualToday()) return false;
            String today = LocalDate.now(MarketClock.IST).toString();
            p.edit().putInt("fii_bias", Integer.signum(bias)).putString("fii_date", today)
                    .putString("fii_source", "auto").putString("fii_note", note).putString("fii_note_date", today).commit();
            return true;
        }
    }

    /** "manual", "auto", or "" when today's bias is not set. */
    public String fiiSourceToday() { return fiiSetToday() ? p.getString("fii_source", "manual") : ""; }
    public boolean fiiManualToday() { return "manual".equals(fiiSourceToday()); }

    /** Today's note from the automatic fetch (what it found, or why it failed). */
    public String fiiNoteToday() {
        return LocalDate.now(MarketClock.IST).toString().equals(p.getString("fii_note_date", "")) ? p.getString("fii_note", "") : "";
    }
    public void saveFiiNote(String note) {
        p.edit().putString("fii_note", note).putString("fii_note_date", LocalDate.now(MarketClock.IST).toString()).apply();
    }

    /** Forget today's tap so the automatic value is used again. */
    public void clearFiiToday() { p.edit().remove("fii_date").remove("fii_source").commit(); }

    // ---- instruments
    public String nifty50() { return p.getString("nifty50", ScripIndex.DEFAULT_NIFTY50); }
    public void saveNifty50(String s) { p.edit().putString("nifty50", s.trim().isEmpty() ? ScripIndex.DEFAULT_NIFTY50 : s.trim()).apply(); }
    public Set<String> nifty50Set() {
        Set<String> out = new LinkedHashSet<>();
        for (String x : nifty50().split("[,\\s]+")) if (!x.trim().isEmpty()) out.add(x.trim().toUpperCase(Locale.US));
        return out;
    }
    public String futIdOverride() { return p.getString("fut_id_override", ""); }
    public void saveFutIdOverride(String s) { p.edit().putString("fut_id_override", s.trim()).apply(); }
    public String scripCache() { return p.getString("scrip_cache", ""); }
    public String scripCacheDate() { return p.getString("scrip_cache_date", ""); }
    public String scripCacheList() { return p.getString("scrip_cache_list", ""); }
    public void saveScripCache(String json, String date, String list) {
        p.edit().putString("scrip_cache", json).putString("scrip_cache_date", date).putString("scrip_cache_list", list).apply();
    }

    // ---- strategy numbers
    public Config config() {
        Config c = new Config();
        c.capital = d("capital", c.capital);
        c.riskPerTrade = d("risk_per_trade", c.riskPerTrade);
        c.dailyLossLimit = d("daily_loss", c.dailyLossLimit);
        c.maxTradesPerDay = (int) d("max_trades", c.maxTradesPerDay);
        c.maxConsecutiveLosses = (int) d("max_consec_losses", c.maxConsecutiveLosses);
        c.lotSize = (int) d("lot_size", c.lotSize);
        c.maxLots = (int) d("max_lots", c.maxLots);
        c.fullScore = (int) d("full_score", c.fullScore);
        c.halfScore = (int) d("half_score", c.halfScore);
        c.vixSpreadLevel = d("vix_spread", c.vixSpreadLevel);
        c.timeStopMinutes = (int) d("time_stop_min", c.timeStopMinutes);
        c.allowExpiryDay = p.getBoolean("allow_expiry_day", c.allowExpiryDay);
        return c;
    }

    public boolean live() { return p.getBoolean("live", false); }
    public boolean lotSizeConfirmed() { return p.getBoolean("lot_size_confirmed", false); }

    public void put(String key, double v) { p.edit().putFloat(key, (float) v).apply(); }

    /** Save several numbers in one go (all or nothing). */
    public void putAll(java.util.Map<String, Double> values) {
        SharedPreferences.Editor e = p.edit();
        for (java.util.Map.Entry<String, Double> x : values.entrySet()) e.putFloat(x.getKey(), x.getValue().floatValue());
        e.commit();
    }

    // ---- restart detection
    /** True while the bot service runs; still true at the next start if Android killed it. */
    public boolean serviceAlive() { return p.getBoolean("service_alive", false); }
    public void setServiceAlive(boolean v) { p.edit().putBoolean("service_alive", v).commit(); }
    public String lastState() { return p.getString("last_state", ""); }
    public void saveLastState(String s) { p.edit().putString("last_state", s).apply(); }
    public void putBool(String key, boolean v) { p.edit().putBoolean(key, v).apply(); }
    public double d(String key, double def) { return p.contains(key) ? p.getFloat(key, (float) def) : def; }

    public String dayStatsJson() { return p.getString("day_stats", ""); }
    public void saveDayStats(String json) { p.edit().putString("day_stats", json).apply(); }

    /** The open position, saved so a restart keeps managing it. */
    public String positionJson() { return p.getString("position", ""); }
    public void savePosition(String json) { p.edit().putString("position", json).commit(); }
}
