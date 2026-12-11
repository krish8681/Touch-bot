package com.krish.niftyconfluence.core;

/**
 * The alert shown when the bot starts after Android closed it in the background. v1.2 came
 * back quietly in READY (new entries off) and nobody knew. Null when no alert is needed.
 */
public final class RestartNote {
    private RestartNote() {}

    /**
     * @param autoRestart Android restarted the service by itself (no tap)
     * @param endedCleanly the last run ended with Stop bot
     * @param lastState   the bot's state just before it was closed (BotState name, may be "")
     * @param holding     a saved open position was restored
     */
    public static String message(boolean autoRestart, boolean endedCleanly, String lastState, boolean holding) {
        if (!autoRestart && endedCleanly) return null;
        StringBuilder b = new StringBuilder(autoRestart
                ? "Android closed the bot in the background and it has restarted."
                : "The bot was closed in the background last time (not by Stop bot).");
        if (holding) b.append(" The open trade was restored and is being managed again.");
        if ("TRADING".equals(lastState)) b.append(" New entries are OFF until you tap Start trading.");
        b.append(" Set the app's battery use to Unrestricted to stop this.");
        return b.toString();
    }
}
