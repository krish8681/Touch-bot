package com.krish.niftyconfluence.core;

/**
 * When to renew the Dhan access token. Dhan tokens last 24 hours, and Dhan's RenewToken only
 * works on a token that is still valid. v1.2 tried only between 20 and 24 hours of age, so a
 * bot that was not running overnight never renewed and the token had to be pasted every day.
 * Now the bot renews any time the token is {@link #RENEW_AFTER_HOURS} hours or older — at
 * start-up each morning and while it runs — so using the app once a day keeps the token alive.
 */
public final class TokenRules {
    public enum Action { NONE, RENEW, WARN }

    public static final double RENEW_AFTER_HOURS = 6;
    public static final double WARN_AFTER_HOURS = 20;
    public static final long RETRY_AFTER_FAIL_MILLIS = 30 * 60_000L;

    private TokenRules() {}

    /**
     * @param ageHours    hours since the token was pasted or last renewed
     * @param autoRenew   the "auto-renew" setting
     * @param orderBusy   an order is working (never swap tokens mid-order)
     * @param sinceFail   ms since the last failed renewal (Long.MAX_VALUE if none)
     */
    public static Action decide(double ageHours, boolean autoRenew, boolean orderBusy, long sinceFail) {
        if (ageHours < RENEW_AFTER_HOURS) return Action.NONE;
        if (ageHours < 24 && autoRenew && !orderBusy && sinceFail >= RETRY_AFTER_FAIL_MILLIS) return Action.RENEW;
        return ageHours >= WARN_AFTER_HOURS ? Action.WARN : Action.NONE;
    }
}
