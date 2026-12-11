package com.krish.niftyconfluence.core;

/**
 * Every tunable number of the NIFTY Flow Confluence strategy in one place.
 * Steps follow the strategy write-up: pre-open bias → 3 hard filters → regime → trigger →
 * confirmation score → what to buy → exits → risk rules.
 */
public final class Config {

    // ---- money and risk (Step 8)
    public double capital = 300_000;          // ₹ used for paper fills and the funds check
    public double riskPerTrade = 10_000;      // ₹ max loss per trade (loss at the futures stop)
    public double dailyLossLimit = 20_000;    // ₹ stop for the day (default 2 × max loss per trade)
    public int maxTradesPerDay = 4;
    public int maxConsecutiveLosses = 2;
    public double cooldownMinutes = 2;        // wait after an exit before a new entry
    public double sizingSafety = 1.2;         // loss-at-stop estimate × this (gamma, slippage)

    // ---- contract
    public int lotSize = 65;                  // NIFTY lot (NSE, from Jan 2026). The app also reads Dhan's value.
    public int maxLots = 10;
    public int freezeQty = 1800;              // NSE NIFTY quantity freeze per order
    public double strikeStep = 50;

    // ---- clock (IST minutes after midnight) — Step 2 filter 1 and Step 7
    public int entryStart = 9 * 60 + 30;
    public int entryEnd = 14 * 60 + 45;
    public int squareOff = 15 * 60 + 10;      // hard exit
    public boolean allowExpiryDay = true;     // trade the expiring contract on its expiry day…
    public int expiryDayCutoff = 13 * 60;     // …only before 13:00; after that use next week's
    public int eventNoEntryUntil = 12 * 60 + 30; // RBI policy / Union Budget day: no new entries before 12:30

    // ---- Step 2 hard filters
    public double maxSpreadRs = 1.0;          // bought option: bid-ask ≤ ₹1 …
    public double maxSpreadPct = 0.01;        // … and ≤ 1% of its premium
    public double maxSoldSpreadRs = 1.5;      // sold leg of a debit spread: a bit more room
    public double atrDeadPercentile = 20;     // 5-min ATR must be above the quietest 20% of the last 20 days

    // ---- Step 3 regime (VWAP + breadth)
    public double breadthUpPct = 0.60;        // ≥ 30 of 50 stocks up
    public double breadthDownPct = 0.40;      // ≤ 20 of 50 stocks up

    // ---- Step 4 triggers
    public double pullbackAtr = 0.3;          // Setup A: price came within 0.3 × ATR of VWAP …
    public int pullbackLookback = 5;          // … in the last 5 one-minute bars
    public double breakoutTickSpeed = 1.5;    // Setup B: volume speed ≥ 1.5 × its 5-min average

    // ---- Step 5 score
    public double relVolHigh = 1.5;
    public int minRelVolDays = 3;             // days of the current futures contract as main contract needed for relative volume
    public double obiStrong = 1.3;            // buy qty ÷ sell qty (or the reverse for puts)
    public double pcrMinChange = 0.02;        // PCR change over 15 min counted as rising / falling
    public double breadthStrongUpPct = 0.70;  // ≥ 35 of 50
    public double breadthStrongDownPct = 0.30; // ≤ 15 of 50
    public double oiMinChangePct = 0.001;     // futures OI change over 15 min must be ≥ 0.1% to count
    public int fullScore = 6;                 // ≥ 6 → full size
    public int halfScore = 5;                 // = 5 → half size; ≤ 4 → skip

    // ---- Step 6 what to buy
    public double vixSpreadLevel = 18;        // VIX above this → debit spread
    public double vixJumpPct = 0.08;          // or VIX up more than 8% today → debit spread
    public double targetDelta = 0.55;         // ATM or 1 strike in-the-money
    public int spreadStrikesOtm = 2;          // debit spread: sell 2 strikes out-of-the-money

    // ---- Step 7 exits (all on the NIFTY futures price)
    public double stopAtr = 1.0;              // stop = 1 × ATR beyond entry
    public double minStopAtr = 0.5;           // never tighter than 0.5 × ATR (noise)
    public double target1R = 1.5;             // book half at 1.5R, stop → breakeven
    public double trailAtr = 1.0;             // then trail 1 × ATR from the best price …
    public boolean vwapTrail = true;          // … or exit when a 1-min bar closes back across VWAP
    public int flowTurnBars = 3;              // cumulative delta falling 3 bars while price stalls
    public int flowExitMinMinutes = 3;        // flow / OI exits only after the trade is 3 min old
    public int timeStopMinutes = 10;          // not +0.5R after 10 minutes → exit
    public double timeStopR = 0.5;
    public double premiumStopPct = 0.40;      // safety: option lost 40% of its price → exit
    public long futStaleMillis = 15_000;      // futures price older than this while holding → stops on option prices

    // ---- paper fills
    public double paperSlippage = 0.5;        // ₹ per unit per leg
    public double limitBuffer = 1.0;          // ₹ added to ask (buy) / taken from bid (sell)
    public double maxLimitPadRs = 5.0;        // re-priced orders never sit more than this beyond the bid / ask
    public int exitTriesBeforeManual = 6;     // exit still not filled after this many tries → "close it in Dhan" alert
    public long quoteMaxAgeMillis = 10_000;   // option price older than this is old: no entry, no order, no paper fill
    public long depthMaxAgeMillis = 10_000;
    public double entryMaxSpotMove = 25;      // NIFTY moving more than this while legging in → undo
    public double wideGapPct = 0.05;

    public int maxLotsByFreeze() { return Math.max(1, freezeQty / Math.max(1, lotSize)); }
}
