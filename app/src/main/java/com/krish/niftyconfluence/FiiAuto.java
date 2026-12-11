package com.krish.niftyconfluence;

import android.content.Context;

import com.krish.niftyconfluence.core.FiiReport;
import com.krish.niftyconfluence.core.MarketClock;

import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Sets the Step 1 FII bias by itself: reads NSE's participant-wise open interest file for the
 * last trading day and saves net long / neutral / net short for today. A tap on Home always wins.
 * Runs when the app opens, when the bot starts (and every few minutes while it runs, until it
 * works), and at the 09:00 morning check. If it fails, the day stays neutral and Home says why.
 */
public final class FiiAuto {
    private static final long RETRY_MILLIS = 10 * 60_000L;
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");
    private static final AtomicBoolean busy = new AtomicBoolean(false);
    private static volatile long lastTry;

    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS)
            .build();

    private FiiAuto() {}

    /**
     * Fetch in the background if today's bias is not set yet and the last try was over 10 minutes ago.
     * Returns true if a fetch started ({@code done} then runs when it ends); false if nothing to do.
     */
    public static boolean maybeFetch(Context c, Runnable done) { return start(c.getApplicationContext(), false, done); }

    public static void maybeFetch(Context c) { start(c.getApplicationContext(), false, null); }

    /** Fetch now (the "Use NSE data" button), even if tried recently. */
    public static boolean fetchNow(Context c, Runnable done) { return start(c.getApplicationContext(), true, done); }

    private static boolean start(Context app, boolean force, Runnable done) {
        Settings s = new Settings(app);
        long now = System.currentTimeMillis();
        if (!force && (s.fiiSetToday() || now - lastTry < RETRY_MILLIS)) return false;
        if (!busy.compareAndSet(false, true)) return false;
        lastTry = now;
        new Thread(() -> {
            try { run(app, s); }
            catch (RuntimeException e) { fail(app, s, "error " + e.getClass().getSimpleName()); }
            finally {
                busy.set(false);
                if (done != null) done.run();
            }
        }, "fii-fetch").start();
        return true;
    }

    private static void run(Context app, Settings s) {
        MarketClock.setExtraHolidays(s.extraHolidayList());
        LocalDate today = LocalDate.now(MarketClock.IST);
        List<LocalDate> dates = FiiReport.candidates(today, MarketClock::tradingDay, 2);
        String why = "no file found";
        for (int i = 0; i < dates.size(); i++) {
            LocalDate d = dates.get(i);
            for (String url : FiiReport.urls(d)) {
                Result r = get(url);
                if (r.notFound) { why = "NSE has no file for " + d; continue; }
                if (r.body == null) { why = r.error; continue; }
                FiiReport rep;
                try { rep = FiiReport.parse(r.body); }
                catch (IllegalArgumentException e) { why = "file for " + d + " not readable: " + e.getMessage(); continue; }
                if (rep.asOn != null && !rep.asOn.equals(d)) { why = "file for " + d + " says " + rep.asOn; continue; }
                String note = "Auto from " + rep.summary(d) + (i > 0 ? ". Newest file found; " + dates.get(0) + " was missing" : "");
                boolean saved = s.saveFiiAuto(rep.bias(), note);
                log(app, saved ? "FII bias set: " + note
                        : "FII report read (" + FiiReport.words(rep.bias()) + ") but your tap today is kept");
                if (!saved) s.saveFiiNote(note);
                return;
            }
        }
        fail(app, s, why);
    }

    private static void fail(Context app, Settings s, String why) {
        if (s.fiiSetToday()) return;
        String at = ZonedDateTime.now(MarketClock.IST).format(HM);
        String note = "Auto fetch failed at " + at + " (" + why + "). Counting as neutral. It tries again every 10 min, or tap a button.";
        s.saveFiiNote(note);
        log(app, "FII " + note);
    }

    private static void log(Context app, String text) {
        String hm = ZonedDateTime.now(MarketClock.IST).format(DateTimeFormatter.ofPattern("HH:mm:ss"));
        BotHub.log(hm + " " + text);
        new Journal(app).event(LocalDate.now(MarketClock.IST).toString(), "FII", text);
    }

    private static final class Result {
        String body, error = "";
        boolean notFound;
    }

    private static Result get(String url) {
        Result out = new Result();
        Request req = new Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36")
                .header("Accept", "text/csv,text/plain,*/*")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Referer", "https://www.nseindia.com/")
                .build();
        try (Response resp = HTTP.newCall(req).execute()) {
            if (resp.code() == 404) { out.notFound = true; return out; }
            if (!resp.isSuccessful()) { out.error = "NSE replied " + resp.code(); return out; }
            ResponseBody b = resp.body();
            out.body = b == null ? "" : b.string();
        } catch (java.io.IOException e) {
            out.error = "no connection to NSE (" + e.getClass().getSimpleName() + ")";
        }
        return out;
    }
}
