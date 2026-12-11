# Nifty Confluence

An Android app that trades NIFTY options on Dhan with the **NIFTY Flow Confluence** strategy.
It runs fully on the phone. No PC or server is needed.

**Paper mode is on by default.** No real orders are sent until you switch Live on in Settings.

## The strategy in simple words

It follows the trend. It does not try to predict it. It only buys options (or debit spreads).
It never sells a naked option.

1. **Before the open** — the app sets the FII bias by itself from NSE's participant-wise open interest file
   for the last trading day (`fao_participant_oi_DDMMYYYY.csv`). FII net = index futures long − short.
   Net long if net is at least +10% of FII's long + short index futures, net short if at most −10%, otherwise neutral.
   It tries when the app opens, when the bot starts (then every 10 min until it works) and at 09:00.
   A tap on Net long / Neutral / Net short overrides it for that day. If NSE can't be read, the day is neutral and Home says why.
   India VIX decides what to buy.
2. **Hard filters (all must pass)** — entries only 09:30–14:45; the option's bid-ask is at most ₹1 and at most 1% of its price;
   the 5-min ATR is not in the quietest 20% of the last 20 days.
3. **Regime** — UP: futures above VWAP and 30+ of 50 NIFTY stocks up. DOWN: below VWAP and 20 or fewer up. Otherwise no trade.
4. **Triggers (checked on every 1-minute futures bar)**
   - **A, VWAP pullback:** price came within 0.3 × ATR of VWAP, then a 1-min bar closes above the previous bar's high (below its low for puts).
   - **B, breakout:** a 1-min bar closes beyond the day's high (or low) with volume speed at least 1.5 × normal.
5. **Score (0–10)**

   | # | Indicator | Call side (put side is the mirror) | Points |
   |---|---|---|---|
   | 1 | Relative volume | 1.5 × normal or more | +1 |
   | 2 | Cumulative delta | rising over 5 min, at a new high | +2 (rising only: +1) |
   | 3 | Order book imbalance | buy qty ÷ sell qty ≥ 1.3 | +1 |
   | 4 | OI + price | long buildup +2, short covering +1 | +2 / +1 |
   | 5 | PCR | rising over 15 min | +1 |
   | 6 | Tick (volume) speed | 1.5 × the last 5 min | +1 |
   | 7 | Breadth | 35+ stocks up | +1 |
   | 8 | FII bias | same direction | +1 |

   6 or more = full size. 5 = half size. 4 or less = skip.
6. **What to buy** — VIX below 18: an ATM or 1-in-the-money option (delta near 0.55).
   VIX above 18, or VIX up more than 8% today: a debit spread (buy that option, sell 2 strikes out-of-the-money).
7. **Exits, all on the NIFTY futures price**
   - Stop: 1 × ATR (Setup A: just beyond VWAP if that is closer; never under 0.5 × ATR).
   - Target 1 at 1.5R: book half, move the stop to breakeven (with 1 lot: just move the stop).
   - Then trail: exit when a 1-min bar closes back across VWAP, or after a 1 × ATR pullback from the best price.
   - Flow turns: cumulative delta against the trade for 3 minutes while price stalls, or OI flips against it.
   - Time stop: not +0.5R after 10 minutes. Safety: the option lost 40% of its price.
   - Hard exit 15:10.
8. **Risk** — lots = max loss per trade ÷ (stop points × delta × lot size), with a 1.2 safety margin.
   Max 4 trades a day. Stop for the day after 2 losses in a row or at the daily loss limit. One trade at a time.

## Where the data comes from (Dhan)

- NIFTY futures (near month) full packets: price, VWAP (Dhan's average traded price), volume, order book totals, OI.
- NIFTY 50 stocks: live prices and previous close, for breadth. The list is editable in Settings.
- NIFTY index and India VIX live; VIX previous close from daily history.
- Option chain every 12 seconds: prices, deltas, OI (for PCR).
- History at start: 20 days of 5-min futures bars (ATR and normal volume per time slot) and today's 1-min bars.
- Ids come from Dhan's instrument list (downloaded once a week and at each futures expiry).

Dhan does not say if a trade was a buy or a sell, so cumulative delta classes each volume change:
price at the ask = buy, at the bid = sell, otherwise up-tick = buy, down-tick = sell.

## Tuning

Every minute the app writes one CSV row with all 12 indicators, the regime, triggers, both scores and the action
(Signals tab → Share today's minute log). Run paper mode for 2–3 weeks, then tune the score thresholds.
Judge by profit factor and drawdown (Trades tab), not win rate.

## Code

Brain (`app/src/main/java/com/krish/niftyconfluence/core/`, plain Java, unit-tested):

| Part | Job |
| --- | --- |
| `FlowTracker` | Futures tape: VWAP, cumulative delta, order book imbalance, OI state, 1-min bars, ATR, relative volume, tick speed |
| `Breadth` | NIFTY 50 stocks up / down |
| `PcrTracker` | Put-call ratio and its 15-min change |
| `Signals` | Regime, score card, spread mode |
| `Engine` | Joins the parts: one decision per 1-min bar, exits every second |
| `StrategyBuilder` / `Sizer` | Strikes and lots |
| `OrderRunner` / `Ledger` / `PaperBroker` | Orders (LIMIT only), half exits, bookkeeping |

App: `BotService` · `DhanLink` · `DhanFeed` · `ScripMaster` · `MainActivity` · `SettingsScreen` · `StatusBuilder` · `Journal`.

The order, feed and token code is reused from Nifty Regime Bot v2.0.

## What changed in v1.3 (safety fixes)

1. Futures prices stop while holding → alert, and exits run on the option price (planned loss, breakeven after target 1, 40% stop).
2. Re-priced orders never sit more than ₹5 beyond the bid/ask; an exit that will not fill says "close it in the Dhan app".
3. Normal volume uses only days when the current futures contract was the main one (relative volume is off for the first 3 days after the monthly change).
4. The first 5-min bar of each day ignores the overnight gap, so the morning ATR and stop are not inflated.
5. Option prices older than 10 s are "old": no entry, no order, no paper fill, and the P&L shows "prices old".
6. Lot sizing adds the bid-ask paid to the loss per unit.
7. The Dhan token is renewed from 6 hours old, at every start and while running.
8. An alert when Android closed or restarted the bot in the background.
9. Live orders talk to Dhan on their own thread, so stops keep being checked.
10. RBI policy and Union Budget days: no new entries before 12:30.
11. Settings are checked in full first and saved all or nothing.

## Install

1. Download `NiftyConfluence-v1.3-release.apk` from the GitHub release `nifty-confluence-v1.3`.
2. Settings: Dhan client ID and access token, max loss per trade, lot size (tick "I checked"). Save.
3. Home: Start bot → wait for the self-test ticks → check the FII line (set from NSE; tap to override) → Start trading.
4. Set the app's battery use to Unrestricted so Android does not stop it.
