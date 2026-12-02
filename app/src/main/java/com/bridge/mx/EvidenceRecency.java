package com.bridge.mx;

/**
 * Decides whether MX row evidence is fresh enough to justify a MAL write.
 *
 * <p>This is deliberately pure and Android-free so the rule is unit-testable
 * without the app process.
 *
 * <p>Fresher evidence is evidence the bridge itself observed: any sampler
 * percent, even tiny progress, is newer than MX's cached list label. A row whose
 * only evidence is an ancient "last played" label is real history, but pushing
 * it onto MAL months later is the "it updated although I did not touch it"
 * surprise the user rejected. Such a row is treated as stale, not missing.
 */
public final class EvidenceRecency {

    /** Evidence older than this is history, not news. */
    public static final long STALE_AFTER_MIN = 30L * 24 * 60;

    private EvidenceRecency() {
    }

    /** True when this row's watch evidence must not create a new MAL write. */
    public static boolean stale(Store.Row r) {
        if (r == null) return false;
        if (r.watchedPct > 0) return false;             // the sampler saw it play
        long min = minutesSince(r.playedAt);
        if (min < 0) return false;                     // unknown date: don't guess
        return min > STALE_AFTER_MIN;
    }

    /** Minutes since MX's "last played" label, or -1 when it carries no date. */
    public static long minutesSince(String playedAt) {
        if (playedAt == null || playedAt.isEmpty()) return -1;
        String s = playedAt.trim();
        // "just now" has no trailing "ago" - match it on its own.
        if (java.util.regex.Pattern.compile("(?i)played\\s+just\\s+now")
                .matcher(s).find()) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "(?i)played\\s+(\\d+)\\s+(minute|hour|day)s?\\s+ago").matcher(s);
        if (m.find()) {
            long n = Long.parseLong(m.group(1));
            String unit = m.group(2).toLowerCase();
            if ("minute".equals(unit)) return n;
            if ("hour".equals(unit)) return n * 60L;
            return n * 1440L;
        }
        // "Played on Jul 9" / "Played on 9 Jul" -> distance from today.
        m = java.util.regex.Pattern.compile(
                "(?i)played\\s+on\\s+([a-z]{3})\\.?\\s+(\\d{1,2})").matcher(s);
        String monTxt = null, dayTxt = null;
        if (m.find()) {
            monTxt = m.group(1);
            dayTxt = m.group(2);
        } else {
            m = java.util.regex.Pattern.compile(
                    "(?i)played\\s+on\\s+(\\d{1,2})\\s+([a-z]{3})\\.?").matcher(s);
            if (m.find()) {
                dayTxt = m.group(1);
                monTxt = m.group(2);
            }
        }
        if (monTxt != null) {
            int mon = "janfebmaraprmayjunjulaugsepoctnovdec".indexOf(
                    monTxt.toLowerCase()) / 3;
            if (mon >= 0) {
                try {
                    java.util.Calendar c = java.util.Calendar.getInstance();
                    c.set(java.util.Calendar.MONTH, mon);
                    c.set(java.util.Calendar.DAY_OF_MONTH,
                            Integer.parseInt(dayTxt));
                    c.set(java.util.Calendar.HOUR_OF_DAY, 12);
                    long then = c.getTimeInMillis();
                    long now = System.currentTimeMillis();
                    if (then > now) then -= 365L * 24 * 60 * 60 * 1000; // last year
                    return (now - then) / 60000L;
                } catch (Throwable ignore) {
                    return -1;
                }
            }
        }
        return -1;
    }
}