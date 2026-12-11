package com.krish.niftyconfluence.core;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Step 1 bias from NSE's daily "F&O participant wise open interest" file
 * (fao_participant_oi_DDMMYYYY.csv, published each evening after the close).
 *
 * Rule: FII net = index futures long − index futures short (contracts).
 * Net long if net is more than {@link #NEUTRAL_BAND} of FII's total index futures (long + short),
 * net short if below −band, otherwise neutral. This is the "FII net long / net short in index
 * futures" read the Home buttons always asked for, with a small band so a near-flat book is neutral.
 *
 * Pure Java (no Android) so it is unit tested.
 */
public final class FiiReport {
    /** |net| must be at least 10% of FII's long + short index futures to count as long or short. */
    public static final double NEUTRAL_BAND = 0.10;

    public static final String[] HOSTS = {
            "https://nsearchives.nseindia.com/content/nsccl/",
            "https://archives.nseindia.com/content/nsccl/"
    };

    private static final DateTimeFormatter FILE_DATE = DateTimeFormatter.ofPattern("ddMMyyyy", Locale.US);
    private static final DateTimeFormatter TITLE_DATE = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);

    public final long longs, shorts;
    /** Date printed inside the file ("as on Dec 10, 2026"), or null if the file had none. */
    public final LocalDate asOn;

    public FiiReport(long longs, long shorts, LocalDate asOn) {
        this.longs = longs;
        this.shorts = shorts;
        this.asOn = asOn;
    }

    public long net() { return longs - shorts; }

    /** FII long share of index futures, 0..1. */
    public double longShare() { return longs + shorts == 0 ? 0.5 : (double) longs / (longs + shorts); }

    public int bias() { return bias(longs, shorts); }

    /** +1 net long, −1 net short, 0 neutral (see class comment). */
    public static int bias(long longs, long shorts) {
        long total = longs + shorts;
        if (total <= 0) return 0;
        double net = (double) (longs - shorts) / total;
        if (net >= NEUTRAL_BAND) return 1;
        if (net <= -NEUTRAL_BAND) return -1;
        return 0;
    }

    public static String fileName(LocalDate d) { return "fao_participant_oi_" + FILE_DATE.format(d) + ".csv"; }

    public static List<String> urls(LocalDate d) {
        List<String> out = new ArrayList<>();
        for (String h : HOSTS) out.add(h + fileName(d));
        return out;
    }

    /**
     * Report dates to try, newest first: the last trading day before {@code today}, then up to
     * {@code extra} earlier trading days (in case that day was a holiday the app does not know).
     */
    public static List<LocalDate> candidates(LocalDate today, Predicate<LocalDate> tradingDay, int extra) {
        List<LocalDate> out = new ArrayList<>();
        LocalDate d = today;
        for (int i = 0; i < 40 && out.size() < 1 + extra; i++) {
            d = d.minusDays(1);
            if (tradingDay.test(d)) out.add(d);
        }
        return out;
    }

    /** One-line summary for Home and the log. */
    public String summary(LocalDate reportDate) {
        return String.format(Locale.US, "%s (NSE %s: FII index futures long %,d, short %,d, net %+,d)",
                words(bias()), reportDate, longs, shorts, net());
    }

    public static String words(int bias) { return bias > 0 ? "net long" : bias < 0 ? "net short" : "neutral"; }

    // ------------------------------------------------------------------ parsing

    private static final Pattern AS_ON = Pattern.compile("as on\\s+([A-Za-z]{3})[a-z]*\\.?\\s+(\\d{1,2}),?\\s+(\\d{4})", Pattern.CASE_INSENSITIVE);

    /**
     * Read the FII row of the file. Columns are found by header name ("Future Index Long",
     * "Future Index Short"), so a moved column does not break it.
     *
     * @throws IllegalArgumentException with a plain reason if the file is not the expected report
     */
    public static FiiReport parse(String csv) {
        if (csv == null || csv.trim().isEmpty()) throw new IllegalArgumentException("empty file");
        String[] lines = csv.replace("\r", "").split("\n");
        LocalDate asOn = null;
        int longCol = -1, shortCol = -1, typeCol = 0;
        for (String raw : lines) {
            String line = raw.replace("﻿", "");
            if (line.trim().isEmpty()) continue;
            List<String> cells = cells(line);
            if (asOn == null) {
                Matcher m = AS_ON.matcher(line);
                if (m.find()) {
                    String mon = m.group(1).substring(0, 1).toUpperCase(Locale.US) + m.group(1).substring(1, 3).toLowerCase(Locale.US);
                    try { asOn = LocalDate.parse(mon + " " + m.group(2) + ", " + m.group(3), TITLE_DATE); } catch (RuntimeException ignored) {}
                }
            }
            if (longCol < 0) {
                for (int i = 0; i < cells.size(); i++) {
                    String h = norm(cells.get(i));
                    if (h.equals("future index long")) longCol = i;
                    else if (h.equals("future index short")) shortCol = i;
                    else if (h.equals("client type")) typeCol = i;
                }
                if (longCol >= 0 && shortCol < 0) longCol = -1;  // need both on the header line
                continue;
            }
            if (typeCol < cells.size() && norm(cells.get(typeCol)).equals("fii")) {
                if (cells.size() <= Math.max(longCol, shortCol)) throw new IllegalArgumentException("FII row is short");
                long l = number(cells.get(longCol)), s = number(cells.get(shortCol));
                if (l < 0 || s < 0) throw new IllegalArgumentException("FII numbers are negative");
                return new FiiReport(l, s, asOn);
            }
        }
        if (longCol < 0) throw new IllegalArgumentException("no 'Future Index Long/Short' columns (not the NSE participant OI file)");
        throw new IllegalArgumentException("no FII row in the file");
    }

    private static String norm(String s) { return s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.US); }

    private static long number(String s) {
        String t = s.trim().replace(",", "");
        try { return Math.round(Double.parseDouble(t)); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("bad number '" + s.trim() + "'"); }
    }

    /** Split one CSV line; handles "quoted, cells". */
    static List<String> cells(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder b = new StringBuilder();
        boolean q = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                if (q && i + 1 < line.length() && line.charAt(i + 1) == '"') { b.append('"'); i++; }
                else q = !q;
            } else if (c == ',' && !q) { out.add(b.toString()); b.setLength(0); }
            else b.append(c);
        }
        out.add(b.toString());
        return out;
    }
}
