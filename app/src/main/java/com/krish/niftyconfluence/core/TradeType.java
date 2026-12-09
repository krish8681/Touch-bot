package com.krish.niftyconfluence.core;

/** What the bot buys (Step 6). No naked selling: the only sold leg is the hedge of a debit spread. */
public enum TradeType {
    LONG_CALL("Buy call", true),
    LONG_PUT("Buy put", false),
    BULL_CALL_SPREAD("Bull call spread", true),
    BEAR_PUT_SPREAD("Bear put spread", false);

    public final String title;
    public final boolean bullish;

    TradeType(String title, boolean bullish) {
        this.title = title;
        this.bullish = bullish;
    }

    public static TradeType of(boolean bullish, boolean spread) {
        if (bullish) return spread ? BULL_CALL_SPREAD : LONG_CALL;
        return spread ? BEAR_PUT_SPREAD : LONG_PUT;
    }
}
