package com.krish.niftyconfluence.core;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Decodes Dhan v2 live market feed binary packets (little-endian).
 * Header (8 bytes): code(1) | length(2) | exchangeSegment(1) | securityId(4).
 * Layouts follow Dhan's live-market-feed docs; verify against a real session before trusting
 * depth prices (the Log screen shows raw parse errors if a layout is off).
 */
public final class FeedParser {
    public static final int TICKER = 2, QUOTE = 4, OI = 5, PREV_CLOSE = 6, MARKET_STATUS = 7, FULL = 8, DISCONNECT = 50;

    /** Exchange segment numbers used in the binary header. */
    public static final int SEG_IDX_I = 0, SEG_NSE_EQ = 1, SEG_NSE_FNO = 2;

    public interface Handler {
        void onPrice(int segment, String securityId, double ltp, double bid, double ask, double oi);
        void onDisconnect(int reasonCode);
        void onParseError(String message);
        /** Five depth levels, best first (full packets only). */
        default void onDepth(int segment, String securityId, double[] bidPx, int[] bidQty, double[] askPx, int[] askQty) {}
        /** Every number of a full packet (used for NIFTY futures). */
        default void onFull(int segment, String securityId, Full f) {}
        /** Previous day's close, sent once after subscribing. */
        default void onPrevClose(int segment, String securityId, double prevClose) {}
    }

    /** One full packet. Volume and quantities are the day's totals. */
    public static final class Full {
        public double ltp, atp, oi, bid, ask;
        public int ltq;
        public long ltt, volume, totalSellQty, totalBuyQty;
    }

    static int fixedSize(int code) {
        switch (code) {
            case TICKER: return 16;
            case QUOTE: return 50;
            case OI: return 12;
            case PREV_CLOSE: return 16;
            case MARKET_STATUS: return 8;
            case FULL: return 162;
            case DISCONNECT: return 10;
            default: return -1;
        }
    }

    public static void parse(byte[] data, Handler h) {
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int pos = 0;
        while (data.length - pos >= 8) {
            int code = b.get(pos) & 0xFF;
            int declared = b.getShort(pos + 1) & 0xFFFF;
            int seg = b.get(pos + 3) & 0xFF;
            String sid = Long.toString(b.getInt(pos + 4) & 0xFFFFFFFFL);
            int size = fixedSize(code);
            if (size < 0) {
                if (declared >= 8 && pos + declared <= data.length) { pos += declared; continue; }
                h.onParseError("unknown packet code " + code);
                return;
            }
            if (pos + size > data.length) {
                h.onParseError("short packet code " + code + " (" + (data.length - pos) + " < " + size + ")");
                return;
            }
            switch (code) {
                case TICKER:
                    h.onPrice(seg, sid, b.getFloat(pos + 8), 0, 0, -1);
                    break;
                case QUOTE:
                    h.onPrice(seg, sid, b.getFloat(pos + 8), 0, 0, -1);
                    break;
                case OI:
                    h.onPrice(seg, sid, 0, 0, 0, b.getInt(pos + 8));
                    break;
                case PREV_CLOSE:
                    h.onPrevClose(seg, sid, b.getFloat(pos + 8));
                    break;
                case FULL: {
                    double ltp = b.getFloat(pos + 8);
                    double oi = b.getInt(pos + 34) & 0xFFFFFFFFL;
                    int d = pos + 62;  // first (best) depth level
                    double bid = b.getFloat(d + 12);
                    double ask = b.getFloat(d + 16);
                    h.onPrice(seg, sid, ltp, bid, ask, oi);
                    Full f = new Full();
                    f.ltp = ltp;
                    f.ltq = b.getShort(pos + 12) & 0xFFFF;
                    f.ltt = b.getInt(pos + 14) & 0xFFFFFFFFL;
                    f.atp = b.getFloat(pos + 18);
                    f.volume = b.getInt(pos + 22) & 0xFFFFFFFFL;
                    f.totalSellQty = b.getInt(pos + 26) & 0xFFFFFFFFL;
                    f.totalBuyQty = b.getInt(pos + 30) & 0xFFFFFFFFL;
                    f.oi = oi;
                    f.bid = bid;
                    f.ask = ask;
                    h.onFull(seg, sid, f);
                    // depth level (20 bytes): bidQty int, askQty int, bidOrders short, askOrders short, bidPx float, askPx float
                    double[] bp = new double[5], ap = new double[5];
                    int[] bq = new int[5], aq = new int[5];
                    for (int i = 0; i < 5; i++) {
                        int at = d + i * 20;
                        bq[i] = b.getInt(at);
                        aq[i] = b.getInt(at + 4);
                        bp[i] = b.getFloat(at + 12);
                        ap[i] = b.getFloat(at + 16);
                    }
                    h.onDepth(seg, sid, bp, bq, ap, aq);
                    break;
                }
                case DISCONNECT:
                    h.onDisconnect(b.getShort(pos + 8));
                    break;
                default:
                    break; // market status not needed
            }
            pos += size;
        }
    }
}
