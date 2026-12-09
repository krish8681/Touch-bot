package com.krish.niftyconfluence.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads Dhan's instrument list (api-scrip-master.csv) once and keeps only what the bot needs:
 * the near-month NIFTY futures contract (id, expiry, lot size), the NIFTY 50 stocks' ids and
 * the India VIX id. Columns are found by name, so a reordered file still works.
 */
public final class ScripIndex {
    public static final class Result {
        public String futId = "", futSymbol = "", futExpiry = "", vixId = "";
        public int futLot;
        public final Map<String, String> stocks = new LinkedHashMap<>();   // securityId → symbol
        public int rows;

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("futId", futId);
            m.put("futSymbol", futSymbol);
            m.put("futExpiry", futExpiry);
            m.put("futLot", (double) futLot);
            m.put("vixId", vixId);
            Map<String, Object> s = new LinkedHashMap<>(stocks);
            m.put("stocks", s);
            return m;
        }

        public static Result fromMap(Map<String, Object> m) {
            Result r = new Result();
            r.futId = Json.str(m, "futId", "");
            r.futSymbol = Json.str(m, "futSymbol", "");
            r.futExpiry = Json.str(m, "futExpiry", "");
            r.futLot = (int) Json.num(m, "futLot", 0);
            r.vixId = Json.str(m, "vixId", "");
            for (Map.Entry<String, Object> e : Json.obj(m.get("stocks")).entrySet()) r.stocks.put(e.getKey(), String.valueOf(e.getValue()));
            return r;
        }
    }

    private ScripIndex() {}

    public static Result scan(BufferedReader in, Set<String> symbols, LocalDate today) throws IOException {
        Result r = new Result();
        String header = in.readLine();
        if (header == null) throw new IOException("empty instrument file");
        List<String> h = split(header);
        int exch = col(h, "SEM_EXM_EXCH_ID", "EXCH_ID"), id = col(h, "SEM_SMST_SECURITY_ID", "SECURITY_ID"),
                inst = col(h, "SEM_INSTRUMENT_NAME", "INSTRUMENT_NAME"), sym = col(h, "SEM_TRADING_SYMBOL", "TRADING_SYMBOL"),
                exp = col(h, "SEM_EXPIRY_DATE", "EXPIRY_DATE"), lot = col(h, "SEM_LOT_UNITS", "LOT_UNITS"),
                series = col(h, "SEM_SERIES", "SERIES"), name = col(h, "SM_SYMBOL_NAME", "SYMBOL_NAME");
        if (id < 0 || inst < 0 || sym < 0) throw new IOException("instrument file has unexpected columns: " + header);
        LocalDate bestExp = null;
        String line;
        while ((line = in.readLine()) != null) {
            r.rows++;
            List<String> f = split(line);
            String ex = get(f, exch), in2 = get(f, inst).toUpperCase(Locale.US), s = get(f, sym).trim();
            if (!ex.isEmpty() && !"NSE".equalsIgnoreCase(ex)) continue;
            if ("FUTIDX".equals(in2) && s.toUpperCase(Locale.US).startsWith("NIFTY-")) {
                String e = get(f, exp);
                LocalDate d;
                try { d = LocalDate.parse(e.length() >= 10 ? e.substring(0, 10) : e); } catch (RuntimeException ex2) { continue; }
                if (!d.isAfter(today)) continue;              // never the contract expiring today
                if (bestExp == null || d.isBefore(bestExp)) {
                    bestExp = d;
                    r.futId = get(f, id);
                    r.futSymbol = s;
                    r.futExpiry = d.toString();
                    try { r.futLot = (int) Math.round(Double.parseDouble(get(f, lot))); } catch (RuntimeException ex3) { r.futLot = 0; }
                }
            } else if ("EQUITY".equals(in2)) {
                String ser = get(f, series);
                if (!ser.isEmpty() && !"EQ".equalsIgnoreCase(ser)) continue;
                if (symbols.contains(s.toUpperCase(Locale.US))) r.stocks.put(get(f, id), s.toUpperCase(Locale.US));
            } else if ("INDEX".equals(in2)) {
                String n = (s + " " + get(f, name)).toUpperCase(Locale.US);
                if (r.vixId.isEmpty() && n.contains("INDIA VIX")) r.vixId = get(f, id);
            }
        }
        return r;
    }

    static int col(List<String> h, String exact, String part) {
        for (int i = 0; i < h.size(); i++) if (h.get(i).trim().equalsIgnoreCase(exact)) return i;
        for (int i = 0; i < h.size(); i++) if (h.get(i).toUpperCase(Locale.US).contains(part)) return i;
        return -1;
    }

    private static String get(List<String> f, int i) { return i >= 0 && i < f.size() ? f.get(i).trim() : ""; }

    /** CSV split that understands "quoted, fields". */
    static List<String> split(String line) {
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

    /** The default NIFTY 50 list (late 2026). Editable in Settings when NSE changes it. */
    public static final String DEFAULT_NIFTY50 = "ADANIENT,ADANIPORTS,APOLLOHOSP,ASIANPAINT,AXISBANK,BAJAJ-AUTO,BAJFINANCE,"
            + "BAJAJFINSV,BEL,BHARTIARTL,CIPLA,COALINDIA,DRREDDY,EICHERMOT,ETERNAL,GRASIM,HCLTECH,HDFCBANK,HDFCLIFE,"
            + "HINDALCO,HINDUNILVR,ICICIBANK,INDIGO,INFY,ITC,JIOFIN,JSWSTEEL,KOTAKBANK,LT,M&M,MARUTI,MAXHEALTH,NESTLEIND,"
            + "NTPC,ONGC,POWERGRID,RELIANCE,SBILIFE,SBIN,SHRIRAMFIN,SUNPHARMA,TATACONSUM,TMPV,TATASTEEL,TCS,TECHM,TITAN,"
            + "TRENT,ULTRACEMCO,WIPRO";
}
