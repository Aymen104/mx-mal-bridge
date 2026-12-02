package com.bridge.mx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Pure-JVM tests for the stale-evidence rule that gates MAL writes. */
public class EvidenceRecencyTest {

    private static Store.Row row(int pct, String playedAt) {
        Store.Row r = new Store.Row();
        r.watchedPct = pct;
        r.playedAt = playedAt;
        return r;
    }

    @Test
    public void sampledProgressIsAlwaysFresh() {
        // Even a tiny sampler percent is our own observation of MX's progress
        // bar, so it outranks an ancient cached "last played" label.
        assertFalse(EvidenceRecency.stale(row(1, "Played on Jul 9")));
        assertFalse(EvidenceRecency.stale(row(95, "Played on Jul 9")));
    }

    @Test
    public void unknownDateIsNotStale() {
        // No date => we cannot decide; never guess and never backfill.
        assertFalse(EvidenceRecency.stale(row(-1, "")));
        assertFalse(EvidenceRecency.stale(row(-1, null)));
        assertFalse(EvidenceRecency.stale(row(-1, "Played sometime")));
        assertEquals(-1, EvidenceRecency.minutesSince(""));
        assertEquals(-1, EvidenceRecency.minutesSince(null));
    }

    @Test
    public void recentRelativeLabelIsFresh() {
        assertFalse(EvidenceRecency.stale(row(-1, "Played just now")));
        assertFalse(EvidenceRecency.stale(row(-1, "Played 3 minutes ago")));
        assertFalse(EvidenceRecency.stale(row(-1, "Played 2 hours ago")));
        assertFalse(EvidenceRecency.stale(row(-1, "Played 3 days ago")));
        assertEquals(0, EvidenceRecency.minutesSince("Played just now"));
        assertEquals(2, EvidenceRecency.minutesSince("Played 2 minutes ago"));
        assertEquals(120, EvidenceRecency.minutesSince("Played 2 hours ago"));
        assertEquals(4320, EvidenceRecency.minutesSince("Played 3 days ago"));
    }

    @Test
    public void ancientRelativeLabelIsStale() {
        assertTrue(EvidenceRecency.stale(row(-1, "Played 45 days ago")));
        assertEquals(45 * 1440L, EvidenceRecency.minutesSince("Played 45 days ago"));
        // Exactly 30 days is still inside the window (the rule is strictly >).
        assertFalse(EvidenceRecency.stale(row(-1, "Played 30 days ago")));
        assertTrue(EvidenceRecency.stale(row(-1, "Played 31 days ago")));
    }

    @Test
    public void ancientAbsoluteLabelIsStale() {
        // The MAL 54000 row that exposed the drift: only "Played on Jul 9".
        assertTrue(EvidenceRecency.stale(row(-1, "Played on Jul 9")));
        long min = EvidenceRecency.minutesSince("Played on Jul 9");
        assertTrue("Jul 9 must resolve to a past date", min > 30L * 24 * 60);
    }

    @Test
    public void nullRowIsNotStale() {
        assertFalse(EvidenceRecency.stale(null));
    }
}
