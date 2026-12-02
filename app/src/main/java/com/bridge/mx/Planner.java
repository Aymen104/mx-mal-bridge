package com.bridge.mx;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns the rows observed in MX Player into planned MyAnimeList writes.
 *
 * <p>Per-episode tracking: every file is ONE episode and its evidence decides
 * how much of it counts as watched:
 *
 * <pre>
 *   finished (gray tag) -> episode watched to end (95%+ playback)  -> N watched
 *   watching (last played) -> episode reached, any play evidence   -> N watched
 *   present (downloaded) -> file exists, NO play evidence          -> 0 watched
 *   new (NEW badge)       -> never opened                          -> 0 watched
 * </pre>
 *
 * <p><b>v1.5.30 — the episode NUMBER is the progress.</b> A reached episode
 * counts as itself, not as the episode before it. That is what lets the bridge
 * follow up exactly when earlier episodes were never tracked: if only episode 9
 * is still visible in MX, the user is at 9 — never "previous + 1". A number
 * outside the matched series' logical bounds (1..MAL total, or any number on a
 * single-episode entry) is not progress at all and is discarded.
 *
 * <p>Only genuine play evidence advances progress. Merely having a downloaded
 * file ("present") is NOT watch evidence: a batch the user has not started is
 * "planned", never "watching N" (2026-10-14).
 *
 * <p><b>Two independent observers, one per-episode truth.</b> The MX list
 * reader and the playback sampler watch the same playback from two angles and
 * are joined per {@code (norm(series), episode)}:
 *
 * <ul>
 *   <li><b>list reader</b> ({@link MxService#readRow}) — qualitative and
 *       persistent: a NEW badge (never opened), a "last played" date (opened at
 *       least once, now kept as {@link Store.Row#playedAt}), or neither. It
 *       survives app restarts and gaps in sampling.</li>
 *   <li><b>player sampler</b> ({@link MxService#probePlayer} and the
 *       MediaSession reader → {@link Watched}) — quantitative and live: the max
 *       percent observed, i.e. how far the episode was played.</li>
 * </ul>
 *
 * <p>The relation, resolved strongest-evidence-first: a grey "finished" tag or
 * a ledger percent &ge; {@link PlaybackTracker#FINISH_PCT} makes the episode
 * itself watched (N); a last-played date or any ledger percent &gt; 0 makes it
 * "reached" (N); a file only on disk is "present" (0 — downloaded is not
 * watched); a NEW badge with no play evidence is nothing (0). The list answers
 * "was it touched?" when the sampler was silent, and the sampler answers "how
 * far?" when the list is blank — neither alone is complete.
 *
 * <p><b>v1.5.30 — the episode NUMBER is the progress.</b> The series progress is
 * the MAXIMUM over its unique episodes: a reached episode N contributes N,
 * exactly like a finished episode N; a merely downloaded (present) or
 * never-opened (new) episode contributes 0. No "highest episode = all previous
 * watched" assumption; a lower finished episode never inflates a higher
 * downloaded-but-unplayed one. A missing earlier episode never blocks a real
 * later one: if only EP 9 is visible and MAL says 3, the plan is 9 — not 4.
 *
 * <p>Episode numbers are bounded: 1..MAL total when the matched entry has one,
 * never above that total; and a file with an explicit season marker is rejected
 * when that season disagrees with the matched MAL entry. A number outside those
 * logical boundaries is a title artefact, not progress, and contributes nothing.
 *
 * <p>A series is "completed" ONLY when the FINAL episode (MAL total when
 * known) carries the "finished" tag. A downloaded final episode without the
 * finished tag is not progress at all, and when the total is unknown the series
 * is never auto-completed.
 *
 * <p>Rows are grouped by matched MAL id, so a multi-episode series produces
 * ONE write, carried by the row that achieved the highest progress (ties go to
 * the row with the strongest evidence state).
 *
 * <p>Plan is pure computation; nothing is sent from here, so rebuild() is a dry run.
 */
public class Planner {

    /**
     * Minimum normalized title agreement before an episode number from a
     * filename with NO explicit episode marker may be trusted for a
     * multi-episode MAL entry. Below this the number is noise, not progress.
     */
    private static final double MATCH_TITLE_AGREE_MIN = 0.70;

    public static void rebuild() {
        // Playback is the strongest single-episode evidence: pull it onto the
        // rows first, so an episode the sampler watched before the list reader
        // ever saw its row still reaches the right state and percent (and so a
        // partially-watched episode is never left looking "new").
        Progress.hydrate();
        // ---- per-row parse + stale-match reset ----
        for (Store.Row r : Store.all()) {
            EpisodeParser.Parsed p = EpisodeParser.parse(r.title);
            if (!p.title.equals(r.parsedTitle)) {
                // source title changed -> stale match
                r.matchId = -1;
                r.matchTitle = "";
                r.numEp = -1;
                r.parsedTitle = p.title;
            }
            r.ep = p.ep;

            r.planStatus = "";
            r.hold = false; // recomputed every rebuild; never let a stale hold block a real push
            r.planEps = -1;
            r.planText = "";
        }

        // ---- group matched rows by MAL id ----
        Map<Integer, List<Store.Row>> groups = new LinkedHashMap<>();
        for (Store.Row r : Store.all()) {
            if (r.matchId <= 0) continue;
            List<Store.Row> g = groups.get(r.matchId);
            if (g == null) {
                g = new ArrayList<>();
                groups.put(r.matchId, g);
            }
            g.add(r);
        }

        for (Map.Entry<Integer, List<Store.Row>> gentry : groups.entrySet()) {
            int groupMatchId = gentry.getKey();
            List<Store.Row> g = gentry.getValue();
            int malTotal = 0;            // MAL total episodes (0 = unknown/airing)
            int groupMaxEp = 0;          // highest episode number seen in MX
            int series = 0;              // max per-episode contribution
            boolean reachedAny = false;  // any finished/watching (real play) evidence
            boolean onlyNew = false;     // evidence is only "new"/"present" (no play)
            boolean finalFinished = false; // the final episode carries "finished"
            Store.Row rep = null;
            int repContrib = -1;

            // MAL total first: a single-entry title (movie) or a feature-length
            // file carries no episode numbering, so a digit in its name is a
            // title artefact, not an episode. This is what "Shibou Yuugi de Meshi
            // wo Kuu. 44: Cloudy Beach" showed: a 1-episode MOVIE whose "44" is
            // part of the title, wrongly written as "44 episodes watched".
            for (Store.Row r : g) {
                if (r.numEp > malTotal) malTotal = r.numEp;
            }

            for (Store.Row r : g) {
                int ef = effectiveEpisode(r, malTotal);
                if (ef <= 0) {
                    // Unnumbered (or feature-length) file: only meaning for an
                    // explicitly finished single-episode entry, handled below.
                    continue;
                }
                if (ef > groupMaxEp) groupMaxEp = ef;

                String state = fuseState(r.state, r.playedAt, r.watchedPct);
                int contrib = episodeValue(state, ef);
                if (contrib > series) series = contrib;
                if ("finished".equals(state) || "watching".equals(state)) {
                    reachedAny = true;
                } else if ("new".equals(state) || "present".equals(state)) {
                    // present = on disk only; like a NEW badge it carries no
                    // watch evidence, so the best it can mean is "planned".
                    onlyNew = true;
                }
                // Carrier row = the one that achieved the highest progress;
                // ties go to the strongest evidence state.
                if (contrib > repContrib
                        || (contrib == repContrib && statePriority(state)
                            > (rep == null ? -1 : statePriority(rep.state)))) {
                    rep = r;
                    repContrib = contrib;
                }
            }

            // Live playback evidence from the Watched ledger: an episode watched
            // in MX counts even when its file is not (or no longer) in the list.
            // v1.5.30: any sampled playback -> the episode itself.
            LinkedHashMap<String, Boolean> seriesTitles = new LinkedHashMap<>();
            for (Store.Row r : g) {
                if (!r.parsedTitle.isEmpty()) seriesTitles.put(Watched.norm(r.parsedTitle), true);
            }
            for (String st : seriesTitles.keySet()) {
                for (Map.Entry<Integer, Integer> en : Watched.episodes(st).entrySet()) {
                    int e = en.getKey();
                    if (e <= 0) continue;
                    if (malTotal > 0 && e > malTotal) continue; // outside series bounds
                    if (e > groupMaxEp) groupMaxEp = e;
                    int contrib = e; // reached IS the episode number (v1.5.30)
                    if (contrib > series) series = contrib;
                    reachedAny = true;
                    if (rep == null) rep = g.get(0);
                    if (contrib > repContrib) repContrib = contrib;
                }
            }

            if (rep == null) {
                // No usable numbered episode at all: this group is a single-entry
                // MAL title (a movie/special) or a feature-length file. A movie
                // completes when it was watched to the end, however its filename
                // spells the name: the episode number in
                // "Shibou Yuugi de Meshi wo Kuu. 44: Cloudy Beach" is TITLE text,
                // not an episode index, and the sampler legitimately records the
                // progress under that number (2026-11-27, v1.5.31). So scan the
                // whole ledger of this title, not just ep 0/1.
                if (malTotal == 1) {
                    Store.Row movie = null;
                    for (Store.Row r : g) {
                        if (effectiveEpisode(r, malTotal) > 0) continue;
                        if (movieFinished(r)) {
                            movie = r;
                            break;
                        }
                    }
                    if (movie != null) {
                        movie.planStatus = "completed";
                        movie.planEps = 1;
                        movie.planText = "\u2192 completed, 1/1 (movie watched to end)";
                    }
                }
                continue;
            }

            // Final episode = MAL total when known, else the highest MX episode.
            int finalEp = malTotal > 0 ? malTotal : groupMaxEp;
            if (finalEp > 0) {
                for (Store.Row r : g) {
                    if (r.ep == finalEp && effectiveEpisode(r, malTotal) > 0
                            && "finished".equals(fuseState(r.state, r.playedAt, r.watchedPct))) {
                        finalFinished = true;
                        break;
                    }
                }
                if (!finalFinished) {
                    for (String st : seriesTitles.keySet()) {
                        if (PlaybackTracker.isFinished(Watched.percent(st, finalEp))) {
                            finalFinished = true;
                            break;
                        }
                    }
                }
            }

            if (malTotal > 0 && finalFinished) {
                rep.planStatus = "completed";
                rep.planEps = malTotal;
                rep.planText = "\u2192 completed, " + malTotal + "/" + malTotal
                        + " (watched in MX)";
            } else if (reachedAny) {
                rep.planStatus = "watching";
                rep.planEps = series;
                rep.planText = "\u2192 watching, " + series
                        + (malTotal > 0 ? "/" + malTotal : "")
                        + (repContrib == 0 ? " (reached ep " + rep.ep + ")" : " (watched in MX)");
            } else if (onlyNew) {
                rep.planStatus = "plan_to_watch";
                rep.planEps = 0;
                rep.planText = "\u2192 planned (0 eps)";
            }
            // else: only unknown/none rows -> planStatus stays "" (skip)

            // MAL is the source of truth: a computed plan must never read lower
            // than what the user's own list already records. Clamp it (and say
            // so) so the bridge only ever advances, never walks them backwards.
            //
            // 2026-11-13: the clamp must NEVER MANUFACTURE progress. It used to
            // lift a zero-evidence row (a downloaded file MX never showed played)
            // to "watching|MAL's number", which the push path then WROTE to MAL
            // and recorded in `applied` - i.e. the bridge credited an episode it
            // had no evidence for and signed its own name to it. That is exactly
            // how "Tensei shitara Ken deshita II" (MAL 53913) came to read
            // watching|6 on the strength of the unwatched الحلقة 6 file alone.
            // Now the clamp only holds a plan we already computed from evidence:
            // with no evidence the row stays unplanned and NOTHING is written
            // (MAL keeps its number untouched, which still never walks backwards).
            boolean hadEvidencePlan = rep.planStatus != null && !rep.planStatus.isEmpty()
                    && !"plan_to_watch".equals(rep.planStatus);
            String malNow = hadEvidencePlan ? Store.malCur(groupMatchId) : null;
            if (malNow != null) {
                int bar = malNow.indexOf('|');
                if (bar > 0) {
                    String mst = malNow.substring(0, bar);
                    int mw = -1;
                    try {
                        mw = Integer.parseInt(malNow.substring(bar + 1));
                    } catch (Exception ignored) {
                    }
                    boolean below;
                    if ("completed".equals(mst) && !"completed".equals(rep.planStatus)) {
                        below = true;
                    } else if ("completed".equals(rep.planStatus) || mw < 0) {
                        below = false;
                    } else {
                        below = rep.planEps >= 0 && rep.planEps < mw;
                    }
                    if (below) {
                        rep.planStatus = mst;
                        rep.planEps = mw;
                        // A HOLD, not a write: MAL already has this number, so
                        // writing it again only re-stamps `applied` and makes the
                        // bridge the author of a number its own evidence cannot
                        // support (2026-11-13: "Sekai Saikyou no Majo",
                        // "Sasaki to Pii-chan" and "Tsuihou Cheat Fuyo" all got
                        // watching|6 that way, 90 s after the ledger purge wiped
                        // the proof, and then the repair deleted those entries).
                        // Leaving it alone still never walks the user backwards.
                        rep.hold = true;
                        rep.planText = "\u2192 kept, " + mw
                                + (malTotal > 0 ? "/" + malTotal : "")
                                + " (MAL is ahead - left untouched)";
                    }
                }
            }
        }
    }

    /**
     * The episode index to trust for progress. Returns 0 (no episode) when the
     * source file cannot plausibly be a numbered episode:
     * <ul>
     *   <li>it has no parsed number, or</li>
     *   <li>it is not a single-episode entry, its filename carries no explicit
     *       episode marker, and its parsed title does not agree with the matched
     *       MAL entry (a leftover digit is title noise), or</li>
     *   <li>the matched entry is a single-episode title (a movie/special has no
     *       episode numbering), or</li>
     *   <li>the file is feature-length (&ge; 40 min) — an episode number is then
     *       almost certainly a digit inside the title, not an episode index,</li>
     *   <li>the number exceeds the matched MAL entry's episode total, or</li>
     *   <li>the file has an explicit season marker that disagrees with the matched
     *       MAL entry (an S1 file cannot credit an S2 entry, or vice versa).</li>
     * </ul>
     * Duration is the tell: a real TV episode is ~24 min, the "Youjo Shenki 2"
     * short-form ONA is ~2 min, and a movie is 40 min+. A short file is still a
     * normal episode; only feature-length files are treated as unnumbered.
     * When MAL has not published a total, the parser's own ceiling applies.
     */
    private static int effectiveEpisode(Store.Row r, int malTotal) {
        if (r.ep <= 0) return 0;
        if (malTotal == 1) return 0;
        // A number parsed out of a file with no explicit episode slot can be a
        // title artefact, not progress. Only discard it when the on-device parsed
        // title also does not agree with the matched MAL entry - that is the
        // "master 14.mp4" -> "Groove Adventure Rave" failure. A no-marker title
        // that genuinely belongs to the matched series is still valid progress.
        if (malTotal != 1 && !LibraryScanner.hasEpisodeMarker(r.title)
                && !titleAgreesWithMatch(r)) return 0;
        if (isFeatureLength(r.duration)) return 0;
        if (malTotal > 0 && r.ep > malTotal) return 0;
        EpisodeParser.Parsed p = EpisodeParser.parse(r.title);
        if (p.season > 0 && Matcher.seasonMismatch(r.parsedTitle, r.matchTitle, p.season)) {
            return 0;
        }
        return r.ep;
    }

    /** True for a feature-length file (&ge; 40 min): a movie, not an episode. */
    static boolean isFeatureLength(String duration) {
        return seconds(duration) >= 40 * 60;
    }

    /** "h:mm:ss" or "m:ss" to seconds, or -1 when unknown/unparseable. */
    static int seconds(String duration) {
        if (duration == null) return -1;
        String[] p = duration.trim().split(":");
        if (p.length < 2 || p.length > 3) return -1;
        try {
            int s = 0;
            for (String x : p) s = s * 60 + Integer.parseInt(x.trim());
            return s;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * Was this single-episode/movie row watched to the end?
     *
     * <p>The watched ledger is keyed by the title as MX/file parsing spells it,
     * which may differ from the MAL entry title. Never join that evidence to the
     * MAL name: use the row's parsed title (falling back to its observed title)
     * so "Shibou Yuugi de Meshi wo Kuu. 44: Cloudy Beach" is recognised even when
     * matched to a differently spelled MAL entry.
     */
    private static boolean movieFinished(Store.Row r) {
        if (r == null) return false;
        if ("finished".equals(fuseState(r.state, r.playedAt, r.watchedPct))) return true;
        String ledgerTitle = !r.parsedTitle.isEmpty() ? r.parsedTitle : r.title;
        if (ledgerTitle.isEmpty()) return false;
        for (int pct : Watched.episodes(ledgerTitle).values()) {
            if (PlaybackTracker.isFinished(pct)) return true;
        }
        return false;
    }

    /**
     * Does the parsed on-device title agree with the matched MAL entry strongly
     * enough that a number with no explicit episode slot can still be progress?
     *
     * <p>"master 14.mp4" matched to "Groove Adventure Rave" is the negative
     * control: the titles do not agree, so the parsed 14 is noise. A display
     * title that loses its episode marker while still naming the matched series
     * is the positive control and must not be dropped.
     *
     * <p><b>v1.5.38:</b> this is also the gate for a NEW MAL entry. A learned
     * alias ("master" -> "Groove Adventure Rave") is a guess; when MAL has no
     * entry at all the row's own filename must still name the matched series, or
     * the bridge would register a show the user never had on the device. This is
     * what "Groove Adventure Rave didnt exist on phone ever" surfaced (2026-12-02).
     */
    static boolean titleAgreesWithMatch(Store.Row r) {
        if (r == null || r.parsedTitle == null || r.matchTitle == null) return false;
        if (r.parsedTitle.isEmpty() || r.matchTitle.isEmpty()) return false;
        return TitleTools.score(r.parsedTitle, r.matchTitle)
                >= MATCH_TITLE_AGREE_MIN;
    }

    /**
     * Per-episode watched contribution (package-private so the rule is unit-testable
     * on the plain JVM): a finished or reached episode contributes its own number;
     * present/new/unknown/none contributes nothing. Bounds are applied before this
     * method by {@link #effectiveEpisode(Store.Row, int)}.
     *
     * <p>"present" (a file on disk that MX never showed played) is NOT watch
     * evidence: downloading an episode is not watching it.
     */
    static int episodeValue(String state, int ep) {
        if ("finished".equals(state)) return ep;
        if ("watching".equals(state)) return ep;
        return 0;
    }

    /**
     * Fuse the two independent observers of one episode into a single state,
     * strongest evidence first. This is the relation between the MX list reader
     * (badge / last-played date, persistent) and the playback sampler (ledger
     * percent, live) — see the class doc.
     *
     * <pre>
     *   grey "finished" tag (state)          -> finished
     *   ledger percent &ge; 95               -> finished
     *   last-played date OR ledger pct &gt; 0  -> watching   (reached)
     *   file on disk only (present)          -> present
     *   NEW badge, no play evidence          -> new
     * </pre>
     *
     * @param state    list-reader state: new | watching | present | finished | unknown | none
     * @param playedAt MX "last played" date text ("" when MX showed none)
     * @param ledgerPct max percent observed by the sampler, or -1 when never sampled
     * @return the resolved state, suitable for {@link #episodeValue(String, int)}
     */
    static String fuseState(String state, String playedAt, int ledgerPct) {
        if ("finished".equals(state)) return "finished";
        if (PlaybackTracker.isFinished(ledgerPct)) return "finished";
        boolean played = ledgerPct > 0 || (playedAt != null && !playedAt.isEmpty());
        if (played) return "watching";
        if ("watching".equals(state)) return "watching";
        if ("present".equals(state)) return "present";
        if ("new".equals(state)) return "new";
        return state;
    }

    /**
     * Priority for picking representative row: finished > watching > present > new > unknown/none
     */
    private static int statePriority(String state) {
        if ("finished".equals(state)) return 4;
        if ("watching".equals(state)) return 3;
        if ("present".equals(state)) return 2;
        if ("new".equals(state)) return 1;
        return 0;
    }

    /**
     * True when pushing (status, eps) would REDUCE what MAL already records:
     * a manually completed anime, or a higher watched count. The estimate must
     * never undo the user's own edits.
     *
     * @param mal current MAL value "status|num_watched" (nullable)
     */
    public static boolean wouldDowngrade(String mal, String status, int eps) {
        if (mal == null) return false;
        int bar = mal.indexOf('|');
        if (bar < 0) return false;
        String st = mal.substring(0, bar);
        int nw;
        try {
            nw = Integer.parseInt(mal.substring(bar + 1));
        } catch (Exception e) {
            return false;
        }
        if ("completed".equals(st) && !"completed".equals(status)) return true;
        if ("completed".equals(status)) return false;
        return eps >= 0 && eps < nw;
    }
}