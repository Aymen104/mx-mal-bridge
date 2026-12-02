package com.bridge.mx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

/**
 * (state, episode, MAL episode count) -> planned my_list_status write.
 * Watched count comes only from MX Player: a "finished" episode was watched to
 * the end and a "watching" episode was reached — both count as their own ep
 * number (v1.5.30). Files merely present on disk are NOT watched, and a series
 * only completes when MX shows it watched through the last episode. Episode
 * numbers outside the matched series/season are discarded, not counted.
 * Rows of one anime aggregate to a single write.
 */
public class PlannerTest {

    private static int nextMatch = 1;

    private static Store.Row row(String key, String title, String state, int numEp) {
        Store.Row r = new Store.Row();
        r.key = key;
        r.title = title;
        r.state = state;
        r.numEp = numEp;
        r.matchId = nextMatch++; // unique MAL id by default (one group per row)
        // The real flow is parse -> match (numEp comes with the match) -> plan;
        // pre-parsing means the first rebuild won't treat numEp as stale.
        r.parsedTitle = EpisodeParser.parse(title).title;
        Store.upsert(r);
        return r;
    }

    @Before
    public void reset() {
        Store.clear();
        Watched.clear();
        Store.setMalCur(null); // clear the persisted MAL snapshot between tests
    }

    @Test
    public void downloadedEpisodeNeverInheritsMalsNumber() {
        // 2026-11-13 / MAL 53913 "Tensei shitara Ken deshita II": the only row
        // left was الحلقة 6, state=present (never played, no playedAt, no ledger
        // percent). The "MAL is ahead" clamp lifted that zero-evidence row to
        // watching|6 and the push path WROTE it back - the bridge credited an
        // episode it had no evidence for and signed it as its own. MAL's number
        // is left exactly as it is; nothing is written.
        Store.Row r = row("t-present-mal", "\u0627\u0644\u062d\u0644\u0642\u0629 6 Tensei Shitara Ken Deshita II",
                "present", 12);
        java.util.Map<Integer, String> mal = new java.util.HashMap<>();
        mal.put(r.matchId, "watching|6");
        Store.setMalCur(mal);
        Planner.rebuild();
        assertEquals("no evidence -> not planned as watched", "plan_to_watch", r.planStatus);
        assertEquals(0, r.planEps);
        assertFalse(PushGate.needsPush(r));
    }

    @Test
    public void realEvidenceStillAdvancesPastMalsNumber() {
        // The same series, but with the episode the user ACTUALLY watched:
        // evidence must win over MAL's stale number, not inherit it.
        Store.Row r = row("t-evidence-mal", "Tensei Shitara Ken Deshita II - 07", "finished", 12);
        java.util.Map<Integer, String> mal = new java.util.HashMap<>();
        mal.put(r.matchId, "watching|6");
        Store.setMalCur(mal);
        Planner.rebuild();
        assertEquals("watching", r.planStatus);
        assertEquals(7, r.planEps);
        assertTrue(PushGate.needsPush(r));
    }

    @Test
    public void clampStillHoldsAnEvidenceBackedPlan() {
        // The clamp's real job (never walk the user backwards) still works when
        // the plan came from evidence: ep5 finished, MAL already says 6.
        Store.Row r = row("t-clamp", "Show Five EP 05", "finished", 12);
        java.util.Map<Integer, String> mal = new java.util.HashMap<>();
        mal.put(r.matchId, "watching|6");
        Store.setMalCur(mal);
        Planner.rebuild();
        assertEquals("watching", r.planStatus);
        assertEquals(6, r.planEps);
        assertTrue(r.planText.contains("MAL is ahead"));
        // ...but it is a HOLD: MAL already has the number, so nothing is written
        // and `applied` is never re-stamped with a value we cannot support.
        assertTrue(r.hold);
        assertFalse(PushGate.needsPush(r));
    }

    @Test
    public void aStaleHoldNeverBlocksTheNextPlan() {
        // The flag is recomputed every rebuild: a row held today must still push
        // tomorrow when new evidence arrives.
        Store.Row r = row("t-stale-hold", "Show Six EP 06", "finished", 12);
        r.hold = true;
        Planner.rebuild();
        assertFalse("no MAL snapshot -> no clamp, no hold", r.hold);
        assertTrue(PushGate.needsPush(r));
    }

    @Test
    public void newGoesPlannedWithZeroEps() {
        Store.Row r = row("t-new", "Fresh Show EP 03", "new", 12);
        Planner.rebuild();
        assertEquals("Fresh Show", r.parsedTitle);
        assertEquals(3, r.ep);
        assertEquals("plan_to_watch", r.planStatus);
        assertEquals(0, r.planEps);
    }

    @Test
    public void lastPlayedEpisodeCreditsItsOwnNumber() {
        // MX labels ep 05 "last played": v1.5.30 treats the reached episode as
        // the progress itself (it is NOT auto-marked finished, though).
        Store.Row r = row("t-watch", "Show Two EP 05", "watching", 12);
        Planner.rebuild();
        assertEquals("watching", r.planStatus);
        assertEquals(5, r.planEps);
    }

    @Test
    public void finishedLastEpisodeCompletes() {
        // MX Player marks the last episode finished -> the series is completed.
        Store.Row r = row("t-fin-last", "Show Three EP 25", "finished", 25);
        Planner.rebuild();
        assertEquals("completed", r.planStatus);
        assertEquals(25, r.planEps);
    }

    @Test
    public void finishedMidSeriesCountsWatchedEpisode() {
        // A finished episode was watched to the end, so it counts as watched.
        Store.Row r = row("t-fin-mid", "Show Four EP 07", "finished", 25);
        Planner.rebuild();
        assertEquals("watching", r.planStatus);
        assertEquals(7, r.planEps);
    }

    @Test
    public void playedWithoutEpisodeNumberIsNotPushed() {
        // A played row whose episode number is unknown must never be pushed:
        // pushing "completed" with no episode number is what created the bogus
        // 0-episode MAL entry.
        Store.Row r = row("t-fin-noep", "Plain Show", "finished", 25);
        Planner.rebuild();
        assertEquals("", r.planStatus);
        assertEquals(-1, r.planEps);
    }

    @Test
    public void playedSingleEpisodeAnimeCompletes() {
        Store.Row r = row("t-fin-movie", "Plain Movie", "finished", 1);
        Planner.rebuild();
        assertEquals("completed", r.planStatus);
        assertEquals(1, r.planEps); // completed always carries a real episode count
    }

    @Test
    public void featureLengthMovieNumberIsNotAnEpisode() {
        // Shibou Yuugi de Meshi wo Kuu. 44: Cloudy Beach is a 1-episode MOVIE
        // (90 min). Its "44" is part of the title, not episode 44; the file was
        // never watched. It must complete 1/1 at most, never "watching 44".
        Store.Row r = row("shibou", "Shibou Yuugi de Meshi wo Kuu - 44-Cloudy Beach",
                "finished", 1);
        r.duration = "1:30:28";
        r.matchId = 63819;
        Planner.rebuild();
        assertEquals("completed", r.planStatus);
        assertEquals(1, r.planEps); // never 44
    }

    @Test
    public void singleEpisodeEntryIgnoresNumberInTitle() {
        // Even without a duration, a single-episode MAL entry has no episode
        // numbering, so a digit in the name is a title artefact.
        Store.Row r = row("movie44", "Some Movie - 44 - Cloudy Beach", "finished", 1);
        r.matchId = 60001;
        Planner.rebuild();
        assertEquals("completed", r.planStatus);
        assertEquals(1, r.planEps);
    }

    @Test
    public void movieWatchedOverFinishingPercentCompletes() {
        // A single-episode entry whose playback passed FINISH_PCT is watched:
        // "present" only means the file has not been classified from the list.
        Store.Row r = row("movie-progress", "Galaxy Beach", "present", 1);
        r.watchedPct = PlaybackTracker.FINISH_PCT;
        Planner.rebuild();
        assertEquals("completed", r.planStatus);
        assertEquals(1, r.planEps);
        assertTrue(r.planText.contains("1/1"));
    }

    @Test
    public void movieProgressInLedgerCompletesEvenWhenNamesDiffer() {
        // The MAL name is not necessarily the MX/file name. Progress evidence is
        // keyed by the parsed MX title, so the ledger lookup must use that too.
        // "44:" here is part of the movie title, not an episode number.
        Store.Row r = row("movie-name-caveat",
                "Shibou Yuugi de Meshi wo Kuu. 44: Cloudy Beach", "present", 1);
        r.matchTitle = "Shibou Yuugi de Meshi wo Kuu";
        Watched.record(r.parsedTitle, r.ep, 100);
        Planner.rebuild();
        assertEquals("completed", r.planStatus);
        assertEquals(1, r.planEps);
    }

    @Test
    public void movieBelowFinishingPercentDoesNotComplete() {
        // Reaching 94% of a movie is not watching it to the end.
        Store.Row r = row("movie-progress-low", "Galaxy Beach Low", "present", 1);
        r.watchedPct = PlaybackTracker.FINISH_PCT - 1;
        Planner.rebuild();
        assertEquals("", r.planStatus);
        assertEquals(-1, r.planEps);
    }

    @Test
    public void shortFormOnaStillCountsEpisodes() {
        // The "Youjo Shenki 2" ONA has ~2-minute episodes: still a numbered
        // episode, NOT a movie. Duration only un-numbers feature-length files.
        Store.Row r = row("shenki2", "Youjo Shenki 2 - 10", "finished", 12);
        r.duration = "02:00";
        r.matchId = 64577;
        Planner.rebuild();
        assertEquals("watching", r.planStatus);
        assertEquals(10, r.planEps);
    }

    @Test
    public void featureLengthFileOnMultiEpisodeEntryWritesNothing() {
        // A 100-minute file parsed as episode 44 of a 12-episode series: the
        // number is a title/index artefact, so no progress may be invented.
        Store.Row r = row("long", "Long Show - 44", "finished", 12);
        r.duration = "1:40:00";
        r.matchId = 60002;
        Planner.rebuild();
        assertEquals("", r.planStatus);
        assertEquals(-1, r.planEps);
    }

    @Test
    public void durationSecondsParsing() {
        assertEquals(5428, Planner.seconds("1:30:28"));
        assertEquals(1420, Planner.seconds("23:40"));
        assertEquals(120, Planner.seconds("02:00"));
        assertEquals(-1, Planner.seconds(""));
        assertEquals(-1, Planner.seconds(null));
    }

    @Test
    public void unknownWritesNothing() {
        Store.Row r = row("t-unk", "Mystery Show EP 02", "unknown", 12);
        Planner.rebuild();
        assertEquals("", r.planStatus);
        assertEquals(-1, r.planEps);
    }

    @Test
    public void noneWritesNothing() {
        Store.Row r = row("t-none", "Checked Show EP 04", "none", 12);
        Planner.rebuild();
        assertEquals("", r.planStatus);
    }

    @Test
    public void sameAnimeEpisodesAggregateToOneHighestPlan() {
        // E01..E03 played + E04 NEW, all matching the same MAL anime.
        Store.Row e1 = row("agg-1", "Agg Show EP 01", "watching", 12);
        Store.Row e2 = row("agg-2", "Agg Show EP 02", "watching", 12);
        Store.Row e3 = row("agg-3", "Agg Show EP 03", "watching", 12);
        Store.Row e4 = row("agg-4", "Agg Show EP 04", "new", 12);
        int id = 9001;
        for (Store.Row r : new Store.Row[]{e1, e2, e3, e4}) r.matchId = id;
        Planner.rebuild();

        int planned = 0;
        Store.Row carrier = null;
        for (Store.Row r : new Store.Row[]{e1, e2, e3, e4}) {
            if (!r.planStatus.isEmpty()) {
                planned++;
                carrier = r;
            }
        }
        assertEquals(1, planned);
        assertEquals(e3, carrier);              // highest reached episode carries the plan
        assertEquals("watching", carrier.planStatus);
        assertEquals(3, carrier.planEps);       // reached episode 3 -> ep 3 watched
        assertEquals("", e4.planStatus);        // NEW must not clobber with plan_to_watch
    }

    @Test
    public void allNewEpisodesPlanToWatchOnce() {
        Store.Row e1 = row("allnew-1", "Brand New Show EP 01", "new", 12);
        Store.Row e2 = row("allnew-2", "Brand New Show EP 02", "new", 12);
        int id = 9002;
        e1.matchId = id;
        e2.matchId = id;
        Planner.rebuild();
        int planned = 0;
        for (Store.Row r : new Store.Row[]{e1, e2}) {
            if (!r.planStatus.isEmpty()) planned++;
        }
        assertEquals(1, planned);
        assertEquals("plan_to_watch", e1.planStatus);
        assertEquals(0, e1.planEps);
    }

    @Test
    public void downloadedEpisodesPlanToWatchWithoutWatching() {
        // Files on disk alone carry no watch evidence (2026-10-14): a batch that
        // is only downloaded becomes "plan to watch", never "watching N".
        Store.Row e1 = row("lib-1", "Lib Show EP 01", "present", 12);
        Store.Row e5 = row("lib-5", "Lib Show EP 05", "present", 12);
        int id = 9100;
        e1.matchId = id;
        e5.matchId = id;
        Planner.rebuild();
        int planned = 0;
        Store.Row carrier = null;
        for (Store.Row r : new Store.Row[]{e1, e5}) {
            if (!r.planStatus.isEmpty()) {
                planned++;
                carrier = r;
            }
        }
        assertEquals(1, planned);
        assertEquals("plan_to_watch", carrier.planStatus);
        assertEquals(0, carrier.planEps);
    }

    @Test
    public void libraryOnlyBatchIsNeverWrittenAsWatched() {
        // The device bug (2026-10-14): a full 12-episode ONA batch sat on disk
        // under a Download sub-folder, kept only by the MediaStore scan (fromLib,
        // no ink, no playback). The old ep-1 rule wrote "watching 11". Downloaded
        // is not watched: it must be planned only and never completed.
        int id = 9400;
        int[] eps = {1, 6, 12};
        for (int ep : eps) {
            Store.Row r = row("lib-ona-" + ep,
                    "Youjo Shenki 2 EP " + String.format("%02d", ep), "present", 12);
            r.matchId = id;
            r.fromLib = true; // only ever known from the MediaStore scan
        }
        Planner.rebuild();
        int planned = 0;
        for (Store.Row r : Store.all()) {
            if (r.matchId != id || r.planStatus.isEmpty()) continue;
            planned++;
            assertEquals("plan_to_watch", r.planStatus);
            assertEquals(0, r.planEps);
        }
        assertEquals(1, planned);
    }

    @Test
    public void downloadedLastEpisodeDoesNotCompleteWithoutFinishedTag() {
        // The final episode is on disk but carries no "finished" tag: there is
        // no watch evidence at all, so the series is neither completed nor even
        // started — it is only planned (2026-10-14).
        Store.Row e9 = row("lib-cap", "Capped Show EP 09", "present", 9);
        e9.matchId = 9101;
        Planner.rebuild();
        assertEquals("plan_to_watch", e9.planStatus);
        assertEquals(0, e9.planEps);
    }

    @Test
    public void downloadedPlusMxFinishedCompletes() {
        // A present row and an MX-finished last episode belong to the same
        // series: only the finished tag completes it.
        Store.Row lib = row("lib-fin", "Done Show EP 12", "present", 12);
        Store.Row fin = row("mx-fin", "Done Show EP 12", "finished", 12);
        lib.matchId = 9200;
        fin.matchId = 9200;
        Planner.rebuild();
        assertEquals("completed", fin.planStatus);
        assertEquals(12, fin.planEps);
    }

    @Test
    public void presentFinalEpisodeDoesNotAdvancePastLastWatched() {
        // All 12 files present, highest is the last one, but none carries the
        // "finished" tag and only ep 5 was actually reached -> progress is ep 5.
        // The downloaded ep 12 does not inflate it (2026-10-14).
        Store.Row lib = row("lib-mid", "Mid Show EP 12", "present", 12);
        Store.Row play = row("mx-mid", "Mid Show EP 05", "watching", 12);
        lib.matchId = 9201;
        play.matchId = 9201;
        Planner.rebuild();
        assertEquals("watching", play.planStatus);
        assertEquals(5, play.planEps);
        assertEquals("", lib.planStatus); // the downloaded ep 12 is not the carrier
    }

    @Test
    public void presentAiringDoesNotCountAsReached() {
        // num_episodes == 0 (still airing) and ep 3 is on disk, not finished:
        // no watch evidence -> planned only.
        Store.Row e3 = row("lib-air", "Airing Show EP 03", "present", 0);
        e3.matchId = 9102;
        Planner.rebuild();
        assertEquals("plan_to_watch", e3.planStatus);
        assertEquals(0, e3.planEps);
    }

    @Test
    public void firstEpisodeWatchingCreditsEpisodeOne() {
        // A single episode 01 file that was reached (watching) now credits ep 1
        // (v1.5.30). It is still "watching", not "completed".
        Store.Row w = row("zero-w", "Zero Show EP 01", "watching", 12);
        Planner.rebuild();
        assertEquals("watching", w.planStatus);
        assertEquals(1, w.planEps);
    }

    @Test
    public void finishedEpisodeDrivesProgressOverHigherDownloaded() {
        // EP 05 was finished (5 watched) but EP 07 is only present (downloaded,
        // not watched): the series is at 5, not 6 or 7 — a downloaded episode
        // adds no progress (2026-10-14).
        Store.Row f5 = row("mix-5", "Mix Show EP 05", "finished", 12);
        Store.Row p7 = row("mix-7", "Mix Show EP 07", "present", 12);
        int id = 9300;
        f5.matchId = id;
        p7.matchId = id;
        Planner.rebuild();
        assertEquals("watching", f5.planStatus);
        assertEquals(5, f5.planEps);
        assertEquals("", p7.planStatus);
    }

    @Test
    public void unknownTotalNeverAutoCompletes() {
        // num_episodes == 0 (still airing / unknown): even a finished high
        // episode stays "watching" - we cannot know it was the final one.
        Store.Row e9 = row("air-fin", "Airing Fin EP 09", "finished", 0);
        e9.matchId = 9301;
        Planner.rebuild();
        assertEquals("watching", e9.planStatus);
        assertEquals(9, e9.planEps);
    }

    @Test
    public void neverDowngradesManualCompletionOrHigherCount() {
        // MAL already completed -> a "watching" estimate must never lower it.
        assertEquals(true, Planner.wouldDowngrade("completed|10", "watching", 9));
        // MAL already watched 12 -> a lower file-based count is refused.
        assertEquals(true, Planner.wouldDowngrade("watching|12", "watching", 9));
        // MAL watched 0 -> adding an episode is fine.
        assertEquals(false, Planner.wouldDowngrade("watching|0", "watching", 5));
        // Equal or higher is fine.
        assertEquals(false, Planner.wouldDowngrade("watching|5", "watching", 5));
        assertEquals(false, Planner.wouldDowngrade("watching|5", "watching", 8));
        // Completing is never a downgrade.
        assertEquals(false, Planner.wouldDowngrade("watching|5", "completed", 12));
        // Not on the list / unknown -> allow the write.
        assertEquals(false, Planner.wouldDowngrade(null, "watching", 3));
        assertEquals(false, Planner.wouldDowngrade("bogus", "watching", 3));
    }

    @Test
    public void malAheadIsKeptNotLowered() {
        // The user's MAL already records 3 watched while MX only shows ep 1
        // reached (raw plan 1). The plan must READ MAL's 3 (kept), never walk
        // back to 1 — even with the v1.5.30 reached=N rule.
        Store.Row r = row("hotaru-1", "Hotaru no Yomeiri EP 01", "watching", 12);
        r.matchId = 63293;
        java.util.Map<Integer, String> cur = new java.util.HashMap<>();
        cur.put(63293, "watching|3");
        Store.setMalCur(cur);
        Planner.rebuild();
        assertEquals("watching", r.planStatus);
        assertEquals(3, r.planEps);
        assertTrue(r.planText.contains("kept"));
        assertTrue(r.hold);
    }

    @Test
    public void malCompletedIsKeptNotLowered() {
        // MAL completed (manual) must survive a file-based "watching" estimate.
        Store.Row r = row("done-1", "Done Show EP 01", "watching", 12);
        r.matchId = 70001;
        java.util.Map<Integer, String> cur = new java.util.HashMap<>();
        cur.put(70001, "completed|12");
        Store.setMalCur(cur);
        Planner.rebuild();
        assertEquals("completed", r.planStatus);
        assertEquals(12, r.planEps);
    }

    @Test
    public void staleMatchResetWhenParsedTitleChanges() {
        Store.Row r = row("t-stale", "Renamed Show EP 01", "watching", 12);
        r.matchId = 42;      // match made against a previous (old) title
        r.numEp = 50;
        r.parsedTitle = "Old Name";
        Planner.rebuild();
        assertEquals("Renamed Show", r.parsedTitle);
        assertEquals(-1, r.matchId); // stale match dropped
        assertEquals(-1, r.numEp);   // stale episode count dropped with it

        // once parsed, a later rebuild keeps the match
        r.matchId = 42;
        r.numEp = 50;
        Planner.rebuild();
        assertEquals(42, r.matchId);
        assertEquals(50, r.numEp);
    }

    // --------------------------------- v1.5.30 exact episode / boundary rules

    @Test
    public void laterEpisodeIsTrackedExactlyWhenEarlierOnesWereNeverSeen() {
        // Only EP 9 is still visible; MAL says 3. The plan follows the number
        // the user actually reached — no +1 from MAL, no need for EP 1..8 rows.
        Store.Row r = row("gap-9", "Gap Show EP 09", "watching", 12);
        r.matchId = 9409;
        java.util.Map<Integer, String> mal = new java.util.HashMap<>();
        mal.put(r.matchId, "watching|3");
        Store.setMalCur(mal);
        Planner.rebuild();
        assertEquals("watching", r.planStatus);
        assertEquals(9, r.planEps);
        assertFalse("ahead of MAL -> a real push, not a hold", r.hold);
    }

    @Test
    public void episodeAboveMalTotalIsNotProgress() {
        // A 12-episode entry cannot contain episode 44. Without the bound this
        // stray number became the group's "latest" and was written to MAL.
        Store.Row r = row("range-44", "Range Show EP 44", "finished", 12);
        Planner.rebuild();
        assertEquals("", r.planStatus);
        assertEquals(-1, r.planEps);
    }

    @Test
    public void episodeAboveTotalCannotCompleteTheSeries() {
        // A single row numbered 44 on a 12-episode series used to satisfy the
        // "final episode finished" check and mark the whole series completed.
        Store.Row r = row("range-44-final", "Range Final Show EP 44", "finished", 12);
        Planner.rebuild();
        assertTrue(!("completed".equals(r.planStatus)));
    }

    @Test
    public void explicitSeasonDisagreementRejectsEpisode() {
        // An S1 file must never credit an S2 MAL entry, even if the number fits.
        Store.Row r = row("season-bad", "Season Show S1 EP 09", "finished", 12);
        r.matchTitle = "Season Show 2nd Season";
        Planner.rebuild();
        assertEquals("", r.planStatus);
        assertEquals(-1, r.planEps);
    }

    @Test
    public void matchingSeasonEpisodeIsTracked() {
        // The boundary must not over-reject: S2 file -> S2 entry is valid.
        Store.Row r = row("season-good", "Season Show S2 EP 09", "finished", 12);
        r.matchTitle = "Season Show 2nd Season";
        Planner.rebuild();
        assertEquals("watching", r.planStatus);
        assertEquals(9, r.planEps);
    }

    @Test
    public void titleNumberIsNotSeriesProgress() {
        // Regression: "master 14.mp4" was watched, but it has no explicit episode
        // slot; the 14 is a short generic title artefact, not episode 14 of a
        // 51-episode series. Only a single-episode movie may use such a number.
        Store.Row r = row("master-14", "master 14", "finished", 51);
        r.matchTitle = "Groove Adventure Rave";
        Planner.rebuild();
        assertEquals("", r.planStatus);
        assertEquals(-1, r.planEps);
    }

    @Test
    public void noMarkerButMatchingSeriesStillCounts() {
        // A display title can lose its explicit "EP" marker while still naming
        // the matched series. That row must not be dropped by the no-marker rule.
        Store.Row r = row("no-marker-match", "The Same Show 08", "finished", 12);
        r.matchTitle = "The Same Show";
        Planner.rebuild();
        assertEquals("watching", r.planStatus);
        assertEquals(8, r.planEps);
    }

    // ---------------------------------------------------------------
    // v1.5.38: a NEW MAL entry must be named by the file's own title
    // ---------------------------------------------------------------

    /** Row factory for the real on-device filenames below. */
    private static Store.Row real(String key, String title, String matchTitle) {
        Store.Row r = row(key, title, "finished", 0);
        r.matchTitle = matchTitle;
        return r;
    }

    @Test
    public void genericAliasMismatchNeverCreatesAMalEntry() {
        // The 2026-12-02 user report - "Groove Adventure Rave didnt exist on
        // phone ever". The learned alias "master" -> "Groove Adventure Rave" let
        // a 14 out of a file that does not name the series, and v1.5.37 then
        // registered watching|14 on a show the device never had.
        Store.Row r = real("master-14", "master 14", "Groove Adventure Rave");
        assertFalse("a generic stem does not name the series",
                Planner.titleAgreesWithMatch(r));
    }

    @Test
    public void realDownloadedFilesNameTheirSeries() {
        // Positive controls: the filenames actually observed on the phone, each
        // matched to its own MAL entry. All of them MUST pass, or the fix would
        // block legitimate progress.
        assertTrue(Planner.titleAgreesWithMatch(real("k",
                "\u0627\u0644\u062d\u0644\u0642\u0629 8 Kyouran Reijou Nia Liston_ Byoujaku Reijou ni Tensei shita Kamigoroshi no Bujin no Karei Naru Musouroku",
                "Kyouran Reijou Nia Liston: Byoujaku Reijou ni Tensei shita Kamigoroshi no Bujin no Karei Naru Musouroku")));
        assertTrue(Planner.titleAgreesWithMatch(real("g",
                "[Anime-Rift-A-Land] Gintama - EP098 \u0645\u062a\u0631\u062c\u0645 \u0639\u0631\u0628\u064a [1080p]",
                "Gintama")));
        assertTrue(Planner.titleAgreesWithMatch(real("a",
                "Seitokai ni mo Ana wa Aru!S01E08.1080p.UNCENSORED.OVA",
                "Seitokai ni mo Ana wa Aru!")));
        assertTrue(Planner.titleAgreesWithMatch(real("ao",
                "Ao Ashi Season 2 \u0627\u0644\u062d\u0644\u0642\u0629 8", "Ao Ashi Season 2")));
        assertTrue(Planner.titleAgreesWithMatch(real("s",
                "Shuiro no Kamen EP 07 FHD", "Shuiro no Kamen")));
        assertTrue(Planner.titleAgreesWithMatch(real("d",
                "[Ironclad] Dark Summoner to Dekiteiru - S01E08 [WEB.1080p.AV1]",
                "Dark Summoner to Dekiteiru")));
        assertTrue(Planner.titleAgreesWithMatch(real("t",
                "[DKB] Tetsuryou! Meet with Tetsudou Musume - S01E08 [1080p][ABC123]",
                "Tetsuryou! Meet with Tetsudou Musume")));
        assertTrue(Planner.titleAgreesWithMatch(real("o",
                "Otome Game Sekai wa Mob ni Kibishii Sekai desu 2 EP 01 FHD",
                "Otome Game Sekai wa Mob ni Kibishii Sekai desu 2")));
        assertTrue(Planner.titleAgreesWithMatch(real("b",
                "Seishun Buta Yarou wa Santa Claus no Yume wo Minai Episode 13",
                "Seishun Buta Yarou wa Santa Claus no Yume wo Minai")));
    }

    @Test
    public void noMatchOrNoTitleIsNeverAnAdd() {
        Store.Row blank = real("blank", "master 14", "");
        assertFalse(Planner.titleAgreesWithMatch(blank));
        Store.Row none = row("none", "Koori no Jouheki 2nd Season", "finished", 9);
        none.matchTitle = "";
        none.parsedTitle = "Koori no Jouheki 2nd Season";
        assertFalse(Planner.titleAgreesWithMatch(none));
        assertFalse(Planner.titleAgreesWithMatch(null));
    }
}
