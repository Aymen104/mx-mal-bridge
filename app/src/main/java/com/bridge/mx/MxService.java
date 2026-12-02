package com.bridge.mx;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.StrictMode;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Background worker + read-only observer of MX Player's file list.
 *
 * Local channel (instant, event driven, never touches MX):
 *   list_item rows -> title / NEW badge / last-played label
 *   one screen capture (API 30+, only while MX is foreground) classifies
 *   label-less rows against the calibrated centroids:
 *     blue (103,125,179) = Last played, dim (167,149,132) = Finished,
 *     dark (123,105,101) = normal (no label)
 *
 * Network channel (background, ~24 minute cadence):
 *   collect -> parse -> MAL search for new titles -> plan -> auto-apply ONLY
 *   if the user enabled Auto (default off = dry-run).
 *
 * All failures are written to error-report.log (see Report).
 */
public class MxService extends AccessibilityService {

    /** MX Player variants observed (free + paid). */
    public static boolean isMx(String pkg) {
        return "com.mxtech.videoplayer.ad".equals(pkg)
                || "com.mxtech.videoplayer.pro".equals(pkg);
    }
    /** Search cadence for newly seen info. */
    public static final long PIPELINE_PERIOD_MS = 24 * 60 * 1000L;
    /** Retry cadence while offline; the network callback normally wakes us first. */
    private static final long OFFLINE_RETRY_MS = 2 * 60 * 1000L;

    /** Throttle for the "offline: idle" log line (at most one per 30 min). */
    private static final long OFFLINE_LOG_MS = 30 * 60 * 1000L;
    private long lastOfflineLog = 0L;
    /**
     * True when Android unbound this accessibility service while the phone had
     * no network (realme's background management does this on an idle,
     * screen-off device). We cannot force Android to rebind, so the status
     * notification says so and its tap action opens the Accessibility settings
     * instead of the app. Cleared by onServiceConnected().
     */
    private boolean serviceUnboundWhileOffline = false;
    private static final String TAG = "MxService";
    private static final String CH = "mxbridge_status";
    private static final int NOTIFY_ID = 1001;

    // Colour classification lives in ColorClassify (pure, unit-tested): the
    // calibrated blue/grey/dark centroids are defined there.

    private static MxService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService shotExec = Executors.newSingleThreadExecutor();
    private final ExecutorService pipeline = Executors.newSingleThreadExecutor();
    private boolean scanPending = false;
    private long lastClassify = 0;
    private String lastNotify = "";
    private NotificationManager notifMgr;
    volatile long nextRunAt = 0;
    /** True while a background pass is using the pipeline thread. */
    private volatile boolean pipelineActive;
    /** Last MediaStore scan, so offline retries do not walk the library every time. */
    private long lastLibScan;

    public static MxService get() {
        return instance;
    }

    /** Milliseconds until the next background sync tick (0 = unknown/off). */
    public long nextRunInMs() {
        return nextRunAt == 0 ? 0 : Math.max(0, nextRunAt - System.currentTimeMillis());
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            StrictMode.setThreadPolicy(new StrictMode.ThreadPolicy.Builder()
                    .detectNetwork()
                    .penaltyLog()
                    .build());
        }
        Store.init(this);
        Retention.init(this);
        notifMgr = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (notifMgr != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(CH,
                    "MX-MAL Bridge status", NotificationManager.IMPORTANCE_LOW);
            c.setShowBadge(false);
            notifMgr.createNotificationChannel(c);
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        serviceUnboundWhileOffline = false; // bound again: the warning is stale
        AccessibilityHelper.ensureEnabled(this); // self-heal + arm the watchdog
        // A FOREGROUND service is what keeps this process out of the OEM's
        // freezer. Without it realme freezes the bridge whenever the
        // accessibility binding is dropped, the MediaSession watcher stops
        // sampling and NO watch progress is recorded at all - which is why an
        // episode the user finished in MX looked "never played" to the bridge
        // (Ao no Hako S2 ep5, 2026-11-12).
        promoteToForeground();
        Store.init(this);
        Watched.init(this);
        Retention.init(this);
        // One-time v1.5.28 migration: pre-season-guard matches ignored "S2" /
        // "S02" in the filename and could land on the base series. Invalidate
        // ONLY those contradictions so the season-aware matcher re-runs. Every
        // other match, and all watch/ledger/progress data, is left untouched.
        SharedPreferences cfg = getSharedPreferences("cfg", MODE_PRIVATE);
        if (!cfg.getBoolean("season_mig_v128", false)) {
            int n = Store.rematchSeasonSuspects();
            cfg.edit().putBoolean("season_mig_v128", true).apply();
            if (n > 0) Report.info("match", "season migration invalidated " + n + " row(s)");
        }
        if (Retention.purgeIfDue(this)) {
            Report.info("service", "weekly retention purge ran on connect");
        }
        AliasStore.load(this);
        configureServiceInfo(); // interaction with other apps = code only
        Report.info("service", "accessibility service connected");
        boolean online = NetWatch.isOnline(this);
        NetWatch.start(this, this::onOnlineChanged);
        Report.info("service", "network " + (online ? "online" : "offline"));
        updateNotification(null);
        // Populate the Download allowlist early so the observation gate has
        // data before the first MX event (the ~24 min tick re-arms it later).
        kickLibScan();
        // first background sync shortly after connect, then every ~24 min.
        // Offline starts with a short retry so the local state stays fresh and
        // the MAL pass resumes as soon as the network callback fires.
        armNext(online ? 8_000 : OFFLINE_RETRY_MS);
        // If MX is already on screen (the common case when the service is
        // re-enabled mid-playback, or after an app update), start sampling at
        // once. No MX accessibility event is guaranteed to arrive, so without
        // this a whole playback session could pass unseen.
        ensurePlayerWatch();
        Log.i(TAG, "service connected");
    }

    /** Prime the Download allowlist right after connect (non-blocking). */
    private void kickLibScan() {
        pipeline.execute(() -> {
            try {
                if (LibraryScanner.canRead(this)) {
                    LibraryScanner.scan(this);
                    lastLibScan = System.currentTimeMillis();
                    Store.save();
                    Store.notifyChanged();
                }
            } catch (Throwable t) {
                Report.err("service", "initial library scan failed", t);
            }
        });
    }

    /**
     * All interaction with other apps is defined here, in code: which app we
     * observe, which events we receive, which flags are active. The XML meta
     * data resource stays only because Android requires it as the registration
     * card and as the ONLY place the platform accepts window-content /
     * screenshot capabilities; every behavioral knob is set from this method.
     */
    private void configureServiceInfo() {
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) info = new AccessibilityServiceInfo();
            info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED;
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
            info.notificationTimeout = 300;
            info.flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                    | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
            info.packageNames = new String[]{
                    "com.mxtech.videoplayer.ad",
                    "com.mxtech.videoplayer.pro"};
            setServiceInfo(info);
            Report.info("service", "interaction configured from code: "
                    + "MX free+pro, window events, report view ids");
            Log.i(TAG, "service info configured from code");
        } catch (Throwable t) {
            Report.err("service", "setServiceInfo failed", t);
        }
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        NetWatch.stop();
        handler.removeCallbacks(tickR);
        pipeline.shutdownNow();
        try {
            if (notifMgr != null) notifMgr.cancel(NOTIFY_ID);
        } catch (Throwable ignored) {
        }
        if (!NetWatch.isOnline(this)) serviceUnboundWhileOffline = true;
        Report.info("service", "accessibility service destroyed");
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent ev) {
        CharSequence pkg = ev.getPackageName();
        if (pkg == null || !isMx(pkg.toString())) return;
        ensurePlayerWatch();
        if (scanPending) return;
        scanPending = true;
        handler.postDelayed(() -> {
            scanPending = false;
            collect("event");
        }, 500);
    }

    @Override
    public void onInterrupt() {
    }

    // ------------------------------------------------------------- local IO

    /**
     * Read the current MX list window into the store (read-only).
     *
     * @return the number of MX rows actually read (0 when no MX window is
     *         reachable — e.g. MX is closed and this bridge is in the foreground)
     */
    public int collect(String why) {
        try {
            AccessibilityNodeInfo root = findMxRoot();
            if (root == null) {
                Log.i(TAG, "collect(" + why + "): no MX window reachable");
                return 0;
            }

            // One pre-order walk (children pushed in reverse, as before) that
            // processes each list_item as it is popped, instead of materializing
            // a list of every node and filtering it afterwards.
            Deque<AccessibilityNodeInfo> st = new ArrayDeque<>();
            st.push(root);
            int found = 0;
            while (!st.isEmpty()) {
                AccessibilityNodeInfo item = st.pop();
                String vid = item.getViewIdResourceName();
                if (vid != null && vid.endsWith(":id/list_item")) {
                    Store.Row row = readRow(item);
                    if (row != null) {
                        Store.upsert(row);
                        found++;
                    }
                }
                for (int i = 0; i < item.getChildCount(); i++) {
                    AccessibilityNodeInfo c = item.getChild(i);
                    if (c != null) st.push(c);
                }
            }
            Log.i(TAG, "collect(" + why + "): " + found + " rows");
            if (found > 0) {
                // Resolve playback-derived states (and credit late rows) before
                // the list read is persisted, then plan against the fresh state.
                Planner.rebuild();
                Store.save();
                Store.notifyChanged();
                updateNotification(null);
                int unknown = 0;
                int watching = 0;
                for (Store.Row r : Store.all()) {
                    if ("unknown".equals(r.state)) unknown++;
                    else if ("watching".equals(r.state)) watching++;
                }
                // "watching" rows are re-checked too: MX shows a last-played
                // label AND a finished tag on the same row, so a text-derived
                // "watching" must still be allowed to become "finished".
                if ((unknown > 0 || watching > 0)
                        && System.currentTimeMillis() - lastClassify > 5000) {
                    requestClassify();
                }
            }
            return found;
        } catch (Throwable t) {
            Report.err("collect", "reading MX list failed (" + why + ")", t);
            return 0;
        }
    }

    /**
     * The root of a reachable MX Player window, or null.
     *
     * <p>The active window is used when it already belongs to MX. Otherwise
     * every interactive window is searched for one owned by MX. This matters
     * because the user taps "Scan" from this bridge's own UI, which makes the
     * bridge — not MX — the active window; relying on the active window alone
     * then reads zero rows.
     */
    private AccessibilityNodeInfo findMxRoot() {
        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (active != null && isMx(String.valueOf(active.getPackageName()))) {
            return active;
        }
        List<AccessibilityWindowInfo> wins = getWindows();
        if (wins != null) {
            for (AccessibilityWindowInfo w : wins) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && isMx(String.valueOf(r.getPackageName()))) {
                    return r;
                }
            }
        }
        return null;
    }

    private Store.Row readRow(AccessibilityNodeInfo item) {
        String title = null, badge = null, played = null, dur = null, status = null, count = null;
        Rect tb = null;

        Deque<AccessibilityNodeInfo> st = new ArrayDeque<>();
        st.push(item);
        while (!st.isEmpty()) {
            AccessibilityNodeInfo n = st.pop();
            String v = n.getViewIdResourceName();
            if (v != null) {
                String id = v.substring(v.indexOf(":id/") + 4);
                String t = n.getText() == null ? null : n.getText().toString();
                String cd = n.getContentDescription() == null
                        ? null : n.getContentDescription().toString();
                switch (id) {
                    case "title":
                        if (t != null) title = t;
                        else if (cd != null) title = cd;
                        tb = new Rect();
                        n.getBoundsInScreen(tb);
                        break;
                    case "new_title":
                        if (t != null) badge = t;
                        else if (cd != null) badge = cd;
                        break;
                    case "tv_last_played":
                        if (t != null) played = t;
                        else if (cd != null) played = cd;
                        break;
                    case "duration":
                        if (t != null) dur = t;
                        break;
                    case "tv_status":
                        if (t != null) status = t;
                        else if (cd != null) status = cd;
                        break;
                    case "count":
                        // Only folder rows expose a "N videos" count node.
                        if (t != null) count = t;
                        else if (cd != null) count = cd;
                        break;
                }
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) st.push(c);
            }
        }
        if (title == null) return null;

        // Folder rows (Download, Movies, ...) carry a "count" node ("N videos")
        // and are NOT watchable episodes. Skip them entirely so a folder's name
        // can never be matched to an anime or pushed to MAL.
        if (count != null && !count.isEmpty()) return null;

        Store.Row r = new Store.Row();
        EpisodeParser.Parsed parsed = EpisodeParser.parse(title);
        r.key = Store.canon(parsed, title);
        r.title = title;
        r.duration = dur == null ? "" : dur;
        r.status = status == null ? "" : status;
        r.parsedTitle = parsed.title;
        r.ep = parsed.ep;
        r.fromLib = false;
        r.playedAt = played == null ? "" : played;
        if (badge != null && !badge.isEmpty()) r.state = "new";
        else if (played != null && !played.isEmpty()) r.state = "watching";
        else r.state = "unknown";
        if (tb != null) {
            r.left = tb.left;
            r.top = tb.top;
            r.right = tb.right;
            r.bottom = tb.bottom;
        }
        return r;
    }

    /** One screen capture to classify label-less rows (API 30+, MX focused). */
    public void requestClassify() {
        if (Build.VERSION.SDK_INT < 30) return;
        if (!mxFocused()) {
            Log.i(TAG, "classify skipped: MX Player not in foreground");
            return;
        }
        lastClassify = System.currentTimeMillis();
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, shotExec, new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult result) {
                    Bitmap screenshot = null;
                    try {
                        HardwareBuffer hb = result.getHardwareBuffer();
                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                        if (hw == null) {
                            Report.err("classify", "wrapHardwareBuffer returned null");
                            return;
                        }
                        // hardware bitmap -> software so we can read pixels
                        try {
                            screenshot = hw.copy(Bitmap.Config.ARGB_8888, false);
                        } catch (Throwable ignored) {
                            screenshot = null;
                        }
                        if (screenshot == null) {
                            screenshot = Bitmap.createBitmap(
                                    hw.getWidth(), hw.getHeight(), Bitmap.Config.ARGB_8888);
                            new Canvas(screenshot).drawBitmap(hw, 0, 0, null);
                        }
                        hw.recycle();
                        classify(screenshot);
                    } catch (Throwable t) {
                        Report.err("classify", "screenshot classification failed", t);
                    } finally {
                        if (screenshot != null) screenshot.recycle();
                        try {
                            result.getHardwareBuffer().close();
                        } catch (Throwable ignored) {
                        }
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    Report.err("classify", "screenshot failed, errorCode=" + errorCode);
                }
            });
        } catch (Throwable t) {
            Report.err("classify", "takeScreenshot threw", t);
        }
    }

    private boolean mxFocused() {
        AccessibilityNodeInfo r = getRootInActiveWindow();
        return r != null && isMx(String.valueOf(r.getPackageName()));
    }

    private void classify(Bitmap bmp) {
        boolean any = false;
        int bw = bmp.getWidth(), bh = bmp.getHeight();
        for (Store.Row r : Store.all()) {
            int l = Math.max(0, r.left), t = Math.max(0, r.top);
            int rr = Math.min(bw, r.right), bb = Math.min(bh, r.bottom);
            int w = rr - l, h = bb - t;
            int rgb = r.rgb;
            // On-screen rows are re-sampled from this screenshot; rows that are
            // scrolled off (or in a folder not shown) fall back to the colour we
            // last measured for them, so the whole list converges to the same
            // verdict the moment it is first seen — not only while visible.
            if (w >= 8 && h >= 8) {
                Integer sampled = sampleInk(bmp, l, t, w, h);
                if (sampled != null) {
                    rgb = sampled;
                    r.rgb = sampled;
                }
            }
            if (rgb < 0) continue; // never sampled and not on screen
            String verdict = ColorClassify.classify((rgb >> 16) & 0xFF,
                    (rgb >> 8) & 0xFF, rgb & 0xFF);
            if (verdict == null) continue;
            // A NEW badge ("never played") and a library "present" row are
            // FINAL verdicts: MX's ink colour may only refine a row MX itself
            // already called played. Letting a colour sample override "new" is
            // what turned Tantei S2 ep6 (a genuinely NEW file) into
            // "finished" and pushed MAL to 6 (2026-11-12).
            boolean textState = "watching".equals(r.state);
            String next = r.state;
            if (textState) {
                // A row MX gave a label/badge: a blue "watching" verdict only
                // agrees with the "Played" text, so only "finished" (grey) may
                // override it (label + grey tag can coexist).
                if ("finished".equals(verdict)) next = "finished";
            } else {
                next = applyInkVerdict(r, verdict);
            }
            if (!next.equals(r.state)) {
                r.state = next;
                any = true;
            }
        }
        if (any) {
            Store.save();
            Store.notifyChanged();
            // A state flip changes the trusted episode number right now; do not
            // wait for the slow pipeline tick to recompute the plan.
            Planner.rebuild();
            updateNotification(null);
            Log.i(TAG, "classify: verdicts updated");
        }
    }

    /**
     * Ink verdict for a label-less row, WITH corroboration required.
     *
     * <p>This is the rule the user has effectively demanded four times. A
     * positive verdict read from ink alone — no "Played ..." label, no playback
     * percent — has produced a false "finished" on 2026-10-13 (grey = the real
     * finished tag), 2026-10-14 (untagged ink), 2026-11-12 (Tantei S2 ep6) and
     * again on 2026-11-13 06:36, when Tantei S2 ep6 was pushed to MAL 6 with
     * {@code state=finished, playedAt="", watchedPct=-1}. Every genuinely played
     * row in the store carries a {@code playedAt} label; the two that did not
     * were exactly the false ones.
     *
     * <p>MX's own list is the source of truth for "was it touched" and it says
     * so in text. So: a positive ink verdict is accepted only when the row has
     * that label or the sampler saw it play. A non-positive verdict ("none" /
     * "new" / unclassifiable) is always accepted — it can only ever withhold a
     * push, never create one.
     *
     * @return the state the row should take
     */
    static String applyInkVerdict(Store.Row r, String verdict) {
        if (verdict == null) return r.state;
        boolean positive = "finished".equals(verdict) || "watching".equals(verdict);
        if (!positive) return verdict; // "none"/"new": safe, cannot create progress
        boolean corroborated =
                (r.playedAt != null && !r.playedAt.isEmpty()) // MX's own label
                        || r.watchedPct >= 0                        // the sampler saw it
                        || "finished".equals(r.state);             // already established
        return corroborated ? verdict : r.state;
    }

    /**
     * Dominant non-background ink colour of one title box, or null when the box
     * is not a light-theme title (dark theme / off-screen / no ink at all).
     */
    private Integer sampleInk(Bitmap bmp, int l, int t, int w, int h) {
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, l, t, w, h);

        long br = 0, bg = 0, bl = 0;
        int bn = 0;
        for (int c : px) {
            if (Color.red(c) > 200 && Color.green(c) > 200 && Color.blue(c) > 200) {
                br += Color.red(c);
                bg += Color.green(c);
                bl += Color.blue(c);
                bn++;
            }
        }
        if (bn < px.length / 12) return null; // dark theme / off-screen
        int BGr = (int) (br / bn), BGg = (int) (bg / bn), BGb = (int) (bl / bn);

        Map<Integer, int[]> bins = new HashMap<>(); // key -> [count, rSum, gSum, bSum]
        for (int c : px) {
            int delta = Math.max(
                    Math.abs(BGr - Color.red(c)),
                    Math.max(Math.abs(BGg - Color.green(c)),
                            Math.abs(BGb - Color.blue(c))));
            if (delta < 90) continue;
            int key = ((Color.red(c) >> 4) << 8) | ((Color.green(c) >> 4) << 4)
                    | (Color.blue(c) >> 4);
            int[] b = bins.get(key);
            if (b == null) {
                b = new int[4];
                bins.put(key, b);
            }
            b[0]++;
            b[1] += Color.red(c);
            b[2] += Color.green(c);
            b[3] += Color.blue(c);
        }
        if (bins.isEmpty()) return null;

        int bestC = 0;
        int[] best = null;
        for (int[] b : bins.values()) {
            if (b[0] > bestC) {
                bestC = b[0];
                best = b;
            }
        }
        int mr = best[1] / best[0], mg = best[2] / best[0], mb = best[3] / best[0];
        return (mr << 16) | (mg << 8) | mb;
    }

    private static List<AccessibilityNodeInfo> flatten(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        Deque<AccessibilityNodeInfo> st = new ArrayDeque<>();
        st.push(root);
        while (!st.isEmpty()) {
            AccessibilityNodeInfo n = st.pop();
            out.add(n);
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) st.push(c);
            }
        }
        return out;
    }

    // ------------------------------------------- player progress (per episode)

    /**
     * While MX's player screen is foreground we sample the playback position
     * and keep the MAX watched percent per episode in {@link Watched}. When an
     * episode passes {@link PlaybackTracker#FINISH_PCT}% it becomes "finished",
     * exactly like MX's own grey tag, but driven by real playback rather than a
     * colour guess. Sampling runs on a short timer (and on every MX event), so
     * it also captures the persisted resume position after the user quits MX.
     *
     * <p>Signals, most precise first:
     * <pre>
     *   VideoSeekbar      RangeInfo getCurrent()/getMax()  -> exact
     *   VideoTimeCurrent/VideoTimeTotal  labels            -> "00:05"/"00:11"
     *   VideoTitle        the playing file name
     * </pre>
     */
    private boolean playerWatchOn;
    private long lastPlayerDump;
    /** Last file name seen on MX's player; MX hides the title when controls are hidden. */
    private volatile String lastMedia;
    private volatile long lastMediaAt;
    /** How long a cached title stays valid for attributing controls-hidden samples. */
    private static final long MEDIA_TTL_MS = 6 * 60 * 60_000L;

    private final Runnable playerWatchR = this::playerWatch;

    private void ensurePlayerWatch() {
        if (playerWatchOn) return;
        playerWatchOn = true;
        handler.postDelayed(playerWatchR, 1200);
    }

    private void playerWatch() {
        boolean active = false;
        try {
            active = probePlayer("watch");
        } catch (Throwable t) {
            Report.err("player", "watch failed", t);
        }
        if (active) {
            handler.postDelayed(playerWatchR, 2000);
        } else {
            playerWatchOn = false;
        }
    }

    /**
     * Sample MX's player screen when it is the active window.
     *
     * @return true when MX's player screen is foreground (so sampling should
     *         continue), false when MX is not (or not on the player).
     */
    public boolean probePlayer(String why) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || !isMx(String.valueOf(root.getPackageName()))) return false;

        List<PlayerScrape.Node> nodes = new ArrayList<>();
        for (AccessibilityNodeInfo n : flatten(root)) {
            String id = null;
            String v = n.getViewIdResourceName();
            if (v != null) {
                int i = v.lastIndexOf('/');
                id = i < 0 ? v : v.substring(i + 1);
            }
            CharSequence cls = n.getClassName();
            String clsS = cls == null ? null : cls.toString();
            AccessibilityNodeInfo.RangeInfo ri = n.getRangeInfo();
            if (ri != null) {
                nodes.add(PlayerScrape.Node.range(id, clsS, ri.getCurrent(), ri.getMax()));
            } else {
                nodes.add(PlayerScrape.Node.of(id, textOf(n), clsS));
            }
        }

        PlayerScrape.Result r;
        try {
            r = PlayerScrape.from(nodes);
        } catch (Throwable t) {
            Report.err("player", "scrape failed", t);
            return false;
        }

        if (!r.isPlayer) {
            // MX is foreground but this is not the player (usually the file
            // list). Dump once so the real hierarchy is captured on-device.
            if (!r.isList) dumpPlayerTree(root, "mx-nonplayer");
            return false;
        }

        // MX only shows the file name while the controls are visible. Cache it so
        // a controls-hidden sample (elapsed_time only) still attributes correctly.
        String media = r.media;
        if (media != null && !media.isEmpty()) {
            lastMedia = media;
            lastMediaAt = System.currentTimeMillis();
        } else {
            media = lastMedia;
            if (media != null
                    && System.currentTimeMillis() - lastMediaAt > MEDIA_TTL_MS) {
                media = null;
            }
        }
        if (media == null || media.isEmpty()) {
            String wt = mxWindowTitle();
            if (looksMedia(wt)) media = wt;
        }
        if (r.percent < 0 || media == null || media.isEmpty()) {
            dumpPlayerTree(root, "player-no-progress");
            return true;
        }

        int pct = r.percent;
        EpisodeParser.Parsed p = EpisodeParser.parse(media);
        String series = p.title.isEmpty() ? media : p.title;
        int ep = p.ep < 0 ? 0 : p.ep;

        int before = Watched.percent(series, ep);
        boolean raised = Watched.record(series, ep, pct, "a11y");
        applyProgress(series, ep, pct);
        if (raised) {
            Report.info("player", "watch " + series + " ep" + ep + " -> " + pct
                    + "% (" + r.posMs / 1000 + "/" + r.durMs / 1000 + "s) "
                    + (pct >= PlaybackTracker.FINISH_PCT ? "FINISHED " : "") + why);
        }
        if (PlaybackTracker.isFinished(pct) && !PlaybackTracker.isFinished(before)) {
            Report.info("player", "completed: " + series + " ep" + ep + " title=" + media);
        }
        return true;
    }

    /** Reflect an observed percent onto the store rows of that series/episode. */
    private void applyProgress(String series, int ep, int pct) {
        if (Progress.apply(series, ep, pct)) {
            // A watch can move the trusted episode number right now; re-plan
            // immediately instead of waiting for the ~24 min tick.
            Planner.rebuild();
            Store.save();
            Store.notifyChanged();
            updateNotification(null);
        }
    }

    /** Title of MX's active window (often the playing file name). */
    private String mxWindowTitle() {
        List<AccessibilityWindowInfo> wins = getWindows();
        if (wins == null) return null;
        for (AccessibilityWindowInfo w : wins) {
            if (!w.isActive() && !w.isFocused()) continue;
            AccessibilityNodeInfo r = w.getRoot();
            if (r == null || !isMx(String.valueOf(r.getPackageName()))) continue;
            CharSequence t = w.getTitle();
            if (t != null && t.length() > 0) return t.toString();
        }
        return null;
    }

    private static String textOf(AccessibilityNodeInfo n) {
        if (n == null) return null;
        CharSequence t = n.getText();
        if (t == null) t = n.getContentDescription();
        return t == null ? null : t.toString();
    }

    /** True when a window title looks like a playable media file name. */
    private static boolean looksMedia(String s) {
        return s != null && MEDIA_NAME.matcher(s).matches();
    }

    /** Precompiled: {@link #looksMedia} runs on every player sample (~2s). */
    private static final java.util.regex.Pattern MEDIA_NAME = java.util.regex.Pattern.compile(
            "(?i).*\\.(mp4|mkv|avi|webm|m4v|mov|ts|flv|wmv|3gp|mpg|mpeg|m2ts|rmvb|ogv)$");

    /**
     * One-shot diagnostic (at most every 5 min): log the player view tree so we
     * can see exactly which ids/texts MX exposes when no progress was read.
     */
    private void dumpPlayerTree(AccessibilityNodeInfo root, String reason) {
        long now = System.currentTimeMillis();
        if (now - lastPlayerDump < 5 * 60_000L) return;
        lastPlayerDump = now;
        try {
            StringBuilder sb = new StringBuilder("player tree (").append(reason).append(")\n");
            int n = 0;
            for (AccessibilityNodeInfo x : flatten(root)) {
                String v = x.getViewIdResourceName();
                String tx = textOf(x);
                if (v == null && tx == null) continue;
                sb.append("  ").append(x.getClassName()).append(" id=").append(v)
                        .append(" t=").append(tx);
                if (x.getRangeInfo() != null) {
                    sb.append(" range=").append(x.getRangeInfo().getCurrent())
                            .append('/').append(x.getRangeInfo().getMax());
                }
                sb.append('\n');
                if (++n >= 200) break;
            }
            Report.info("playerdump", sb.toString());
        } catch (Throwable ignored) {
        }
    }

    // ----------------------------------------------------- background sync

    private final Runnable tickR = this::tick;

    /** Arm the next network tick after delayMs (replaces any pending tick). */
    private void armNext(long delayMs) {
        if (instance != this) return; // destroyed while a worker was finishing
        handler.removeCallbacks(tickR);
        nextRunAt = System.currentTimeMillis() + delayMs;
        handler.postDelayed(tickR, delayMs);
        updateNotification(null);
    }

    private void tick() {
        pipeline.execute(() -> {
            pipelineActive = true;
            boolean networkRan = false;
            try {
                networkRan = runPipeline();
            } finally {
                pipelineActive = false;
                boolean online = NetWatch.isOnline(this);
                long delay;
                if (!networkRan && online) {
                    delay = 1_500;                 // came online during the pass
                } else if (online) {
                    delay = PIPELINE_PERIOD_MS;    // normal ~24 min cadence
                } else {
                    delay = OFFLINE_RETRY_MS;      // local-only retry
                }
                armNext(delay);
            }
        });
    }

    /**
     * Network callback: resume the MAL pass immediately when the phone comes
     * back online after a tick that had to skip it. Do not touch the user's
     * Auto setting, and do not queue a duplicate pass while one is running -
     * the tick's finally block will do the catch-up.
     */
    private void onOnlineChanged(boolean online) {
        handler.post(() -> {
            if (instance != this) return;
            if (online && !pipelineActive) {
                // Coming back online: run a FULL pass at once (the offline tick
                // deliberately does no work, so MX's list, the library scan and
                // the MAL pass all have to happen now).
                lastLibScan = 0;
                if (serviceUnboundWhileOffline) {
                    Report.info("service", "network is back, but the accessibility"
                            + " service is still unbound (realme released it while"
                            + " offline) - MX rows stay unread until it is re-enabled");
                }
                armNext(1_500);
            }
            updateNotification(null);
        });
    }

    /**
     * Network pass: refresh rows, parse, search MAL for not-yet-matched
     * titles (rate-limited internally), plan, and auto-apply only when the
     * Auto toggle is on. Never touches MX Player.
     *
     * @return true when this pass had a working network for the whole run;
     *         false means the MAL channel was skipped or interrupted, so the
     *         caller should retry soon instead of waiting a full day.
     */
    // Evidence staleness is centralized in EvidenceRecency (pure, unit-tested).

    private boolean runPipeline() {
        boolean online = NetWatch.isOnline(this);
        if (!online) {
            // Offline means IDLE. There is no MAL pass to run, and the rows and
            // the local plan cannot change in a way that matters while we are
            // offline, so walking MX's list through the accessibility service
            // and MediaStore (and rebuilding the plan) every two minutes only
            // burns battery. Measured 2026-11-09/10: ~100 such ticks over 3.5 h
            // with no network, each one an accessibility traversal plus a plan
            // rebuild. The connectivity callback in onOnlineChanged() still
            // resumes instantly, so nothing is lost by waiting.
            long now = System.currentTimeMillis();
            if (now - lastOfflineLog >= 30 * 60_000L) {
                lastOfflineLog = now;
                Report.info("sync", "offline: idle until the network returns"
                        + " (no MX read, no library scan, no plan)");
            }
            return false;
        }
        try {
            Retention.purgeIfDue(this);
            if (online && Catalogue.isStale(this)) {
                // Quarterly-ish refresh of the anime-title knowledge base. Runs on
                // its own thread so the ~250-page animeTosho walk never stalls the
                // match/apply pass; Catalogue guards against overlapping runs.
                new Thread(() -> {
                    // refresh() studies and self-tests any new bulk of titles.
                    Catalogue.Result cr = Catalogue.refresh(this, false);
                    if (cr.ok) Report.info("service", "catalogue refresh: " + cr.line);
                }, "catalogue-refresh").start();
            }
            collect("tick");
            int lib = 0;
            long now = System.currentTimeMillis();
            // A local-only offline retry must not walk the whole MediaStore every
            // two minutes; a scan at most every ten minutes is enough.
            if (LibraryScanner.canRead(this)
                    && (online || now - lastLibScan >= 10 * 60_000L)) {
                lib = LibraryScanner.scan(this);
                lastLibScan = now;
            }
            Planner.rebuild();
            boolean loggedIn = MalClient.hasSession(this);
            boolean auto = Store.autoApply();
            int matched = 0;

            if (loggedIn && online) {
                // One MAL search per distinct parsed title (a series has many
                // files); assign the result to every row carrying that title.
                Map<String, List<Store.Row>> byTitle = new LinkedHashMap<>();
                for (Store.Row r : Store.all()) {
                    if (!actionable(r) || r.matchId >= 0 || r.parsedTitle.isEmpty()) continue;
                    // S01 and S02 files can share one parsed title; grouping them
                    // would give both files the same MAL entry.
                    int season = EpisodeParser.parse(r.title).season;
                    String key = r.parsedTitle + (season > 0 ? "|S" + season : "");
                    List<Store.Row> grp = byTitle.get(key);
                    if (grp == null) {
                        grp = new ArrayList<>();
                        byTitle.put(key, grp);
                    }
                    grp.add(r);
                }
                int attempts = 0;
                for (Map.Entry<String, List<Store.Row>> e : byTitle.entrySet()) {
                    if (attempts >= 40) break; // keep each tick bounded
                    String title = e.getKey();
                    List<Store.Row> grp = e.getValue();
                    boolean tried = false;
                    for (Store.Row r : grp) {
                        if (title.equals(r.matchTried)) {
                            tried = true;
                            break;
                        }
                    }
                    // A watched file with no explicit episode marker can carry a
                    // number that is really part of its TITLE ("... 44: Cloudy
                    // Beach"). The first search saw that number as an episode and
                    // refused the movie; allow exactly that case to retry with
                    // no episode hint.
                    boolean watchedMovieNumberCaveat = false;
                    for (Store.Row r : grp) {
                        if (r.matchId >= 0) continue;
                        if (LibraryScanner.hasEpisodeMarker(r.title)) continue;
                        if (PlaybackTracker.isFinished(
                                Watched.percent(r.parsedTitle, r.ep < 0 ? 0 : r.ep))) {
                            watchedMovieNumberCaveat = true;
                            break;
                        }
                    }
                    if (tried && watchedMovieNumberCaveat) {
                        for (Store.Row r : grp) r.matchTried = "";
                        tried = false;
                    }
                    if (tried) continue;
                    attempts++;
                    String parsed = grp.get(0).parsedTitle;
                    int season = EpisodeParser.parse(grp.get(0).title).season;
                    String query = Aliases.apply(parsed);
                    int groupEp = -1;
                    for (Store.Row r : grp) {
                        // No explicit episode slot -> no episode hint; otherwise a
                        // movie's title number would make every movie entry look
                        // structurally impossible.
                        if (!LibraryScanner.hasEpisodeMarker(r.title)) continue;
                        if (r.ep > groupEp) groupEp = r.ep;
                    }
                    try {
                        JSONArray data = MalClient.search(this, query);
                        // The alias may rewrite the search query, but the
                        // matcher's season guard must read the original title.
                        Matcher.Result b = Matcher.bestWithBrain(data, query, groupEp,
                                LlmBrain.get(this), season, parsed);
                        for (Store.Row r : grp) r.matchTried = title;
                        if (b != null) {
                            for (Store.Row r : grp) {
                                r.matchId = b.id;
                                r.matchTitle = b.title;
                                r.numEp = b.numEp;
                            }
                            Aliases.learn(parsed, b.title);
                            AliasStore.persist(this);
                            matched += grp.size();
                            Log.i(TAG, "matched '" + title + "' -> " + b.title);
                        }
                        Thread.sleep(500);
                    } catch (InterruptedException ie) {
                        break;
                    } catch (Throwable t) {
                        Report.err("sync.match", "search failed for '" + title + "'", t);
                    }
                }
                Planner.rebuild(); // plans can now use num_episodes
            }

            int applied = 0, held = 0;
            Map<Integer, String> cur = null;
            boolean guardOk = false;
            if (loggedIn && online) {
                // Snapshot the user's current MAL list; it is the source of
                // truth and is fed into the plan so the bridge never reads
                // lower than the user's own list (only ever advances).
                try {
                    cur = MalClient.myListStatus(this);
                } catch (Throwable t) {
                    Report.err("sync.apply", "MAL list guard unavailable", t);
                }
                if (cur != null) {
                    guardOk = true;
                    Store.setMalCur(cur); // complete snapshot (may be legitimately empty)
                    Planner.rebuild();    // clamp plans to the user's MAL values
                } else {
                    // An incomplete read is not a licence to write blind: with no
                    // guard every unread entry looks "absent" and a plan could
                    // overwrite the user's own data (2026-10-14). Skip the pass.
                    Report.warn("sync.apply",
                            "MAL list guard incomplete; skipping all writes this tick");
                }
            }
            if (auto && loggedIn && guardOk) {
                for (Store.Row r : Store.all()) {
                    if (!actionable(r) || !pushable(r) || MalRepair.pushBlocked(this, r)) continue;
                    String sig = r.planStatus + "|" + r.planEps;
                    String mal = cur.get(r.matchId);
                    boolean absent = false;   // proven: MAL has no entry for this id
                    if (mal == null) {
                        // Not in the (complete) snapshot: confirm directly before
                        // any "add", so a read that missed the entry can never
                        // overwrite it. null = unknown -> never write blind.
                        String one = MalClient.myStatusFor(this, r.matchId);
                        if (one == null) {
                            Report.warn("sync.apply", "MAL status unknown for '"
                                    + r.title + "'; skipping this tick");
                            continue;
                        }
                        if (!one.isEmpty()) mal = one; // it IS on the list
                        else absent = true;            // direct read: no entry
                    }
                    // ROOT FIX (v1.5.36): stale evidence must never author a MAL
                    // write, and it must never keep pretending a write we never
                    // made is in sync. When live MAL disagrees with the plan and
                    // the row's only basis is ancient MX history, adopt the live
                    // value as the group's baseline (MAL is source of truth) and
                    // hold - no PUT. Without this, sig.equals(r.applied) skipped
                    // the row forever and a false "applied=watching|1, MAL=0"
                    // drift stayed invisible (MAL 54000, 2026-12-02).
                    if (mal != null && !mal.equals(sig) && EvidenceRecency.stale(r)) {
                        String recorded = r.applied;
                        for (Store.Row o : Store.all()) {
                            if (o.matchId == r.matchId) o.applied = mal;
                        }
                        // Log only the correction, not every later tick: the
                        // group now already holds `mal`, so the drift is gone.
                        if (!mal.equals(recorded)) {
                            Report.info("sync.apply", "adopted live MAL (stale evidence): "
                                    + r.title + " " + recorded + " -> " + mal);
                        }
                        held++;
                        continue;
                    }
                    // "mal" is exactly what WE last wrote, but the plan moved on
                    // (e.g. a presence-era "completed" that MX evidence now
                    // walks back): correcting it is safe AND required. The stale
                    // signature may sit on a sibling row of the same series, so
                    // the check is group-scoped, not just this row.
                    boolean ownStaleLive = mal != null && !mal.equals(sig)
                            && groupAppliedEquals(mal, r.matchId);
                    // "In sync" only when the entry really exists with our value.
                    // An entry confirmed ABSENT from MAL can never be in sync: the
                    // recorded `applied` is then a false claim (MAL 246, the
                    // user's "it not included in mal", 2026-12-02).
                    if (PushGate.inSync(r.applied, sig, ownStaleLive, absent)) continue;

                    if (mal != null && !ownStaleLive
                            && Planner.wouldDowngrade(mal, r.planStatus, r.planEps)) {
                        // A manual user edit or a higher MAL count: never walk
                        // it backwards (remember it so we do not retry).
                        r.applied = sig;
                        held++;
                        continue;
                    }
                    if (ownStaleLive) {
                        Report.info("sync.apply", "correcting own stale write: "
                                + r.title + " " + mal + " -> " + sig);
                    }
                    // MAL still holds OUR OWN previous write and the new,
                    // evidence-backed plan is LOWER: our earlier write was
                    // wrong (a mis-read row), so walk it back. A user edit can
                    // never reach this branch - it would leave MAL different
                    // from the signature we recorded, so this can only undo
                    // our own mistake (e.g. Tantei S2 ep6 pushed to 6 while MX
                    // actually showed NEW).
                    if (ownStaleLive
                            && Planner.wouldDowngrade(mal, r.planStatus, r.planEps)) {
                        try {
                            MalClient.updateStatus(this, r.matchId, r.planStatus, r.planEps);
                            Report.info("sync.apply", "walked back own bad write: "
                                    + r.title + " " + mal + " -> " + sig);
                            for (Store.Row o : Store.all()) {
                                if (o.matchId == r.matchId) o.applied = sig;
                            }
                            applied++;
                            Store.save();
                        } catch (Throwable t) {
                            Report.err("sync.apply", "walk-back failed for '"
                                    + r.title + "'", t);
                        }
                        continue;
                    }
                    // Never backfill MAL from ANCIENT MX evidence. A "Played on
                    // Jul 9" line is real, but surfacing it on MAL months later
                    // is exactly the "Otome Game Sekai got updated although I
                    // did not touch the first ep" surprise. The decision is
                    // remembered (applied = sig) so it is not retried per tick.
                    // (Reached only when mal is null or equals sig; the drift
                    // case mal != sig was already adopted and held above.)
                    if (EvidenceRecency.stale(r)) {
                        // A stale row that is NOT on MAL must not be added, but it
                        // must not keep claiming a write either: stamping
                        // applied=sig here would assert an entry MAL does not have
                        // and the equality skip would never look again. Clear the
                        // false claim instead (log once, per group).
                        if (PushGate.falseClaimAbsent(r.applied, absent)) {
                            String recorded = r.applied;
                            for (Store.Row o : Store.all()) {
                                if (o.matchId == r.matchId) o.applied = "";
                            }
                            Store.save();
                            Report.info("sync.apply",
                                    "false applied claim cleared (not on MAL): "
                                            + r.title + " " + recorded);
                        } else if (!absent) {
                            r.applied = sig;
                        }
                        held++;
                        continue;
                    }
                    // A NEW entry on the user's list must be named by the row's own
                    // file: a learned alias is a guess, and MAL holds no earlier
                    // write that could justify the match. "master 14.mp4" ->
                    // "Groove Adventure Rave" (alias "master") was registered as
                    // watching|14 on a phone that never had the series
                    // (user report, 2026-12-02) - so an update never learns this.
                    if (mal == null && !Planner.titleAgreesWithMatch(r)) {
                        Report.info("sync.apply", "not added (file does not name the series): "
                                + r.title + " -> " + r.matchTitle);
                        if (PushGate.falseClaimAbsent(r.applied, true)) {
                            String recorded = r.applied;
                            for (Store.Row o : Store.all()) {
                                if (o.matchId == r.matchId) o.applied = "";
                            }
                            Store.save();
                            Report.info("sync.apply", "false applied claim cleared (not on MAL): "
                                    + r.title + " " + recorded);
                        }
                        held++;
                        continue;
                    }
                    try {
                        // If anime not on user's list, add it first; else update.
                        Log.i("MxService", "Applying: " + r.title + " mal=" + mal + " sig=" + sig);
                        try {
                            if (mal == null) {
                                MalClient.addToList(this, r.matchId, r.planStatus, r.planEps);
                                Report.info("sync.apply", "added to list: " + r.title + " -> " + sig);
                            } else {
                                MalClient.updateStatus(this, r.matchId, r.planStatus, r.planEps);
                                Report.info("sync.apply", r.title + " -> " + sig);
                            }
                        } catch (Throwable netErr) {
                            Report.err("sync.apply", "Network error for '" + r.title + "': " + netErr.getMessage(), netErr);
                            // Don't mark as applied, will retry next tick
                            continue;
                        }
                        for (Store.Row o : Store.all()) {
                            if (o.matchId == r.matchId) o.applied = sig;
                        }
                        applied++;
                        Store.save();
                        Thread.sleep(700);
                    } catch (InterruptedException ie) {
                        break;
                    } catch (Throwable t) {
                        Report.err("sync.apply", "update failed for '" + r.title + "'", t);
                    }
                }
            }

            if (loggedIn && online) {
                // Automatic withdrawal of bogus MAL writes (see MalRepair): the
                // once-a-day cooldown makes this cheap on every tick, and it
                // runs on its own thread so a slow MAL pass never stalls the
                // rest of the sync.
                new Thread(() -> {
                    try {
                        MalRepair.autoRepair(this);
                    } catch (Throwable t) {
                        Report.err("sync.repair", "mal repair failed", t);
                    }
                }, "mal-repair").start();
            }

            Store.save();
            Store.notifyChanged();
            updateNotification(null);
            if (!online) {
                Report.info("sync", "offline: local scan/plan only; MAL pass paused");
            } else if (matched > 0 || applied > 0 || held > 0 || lib > 0) {
                Report.info("sync", "tick: lib=" + lib + " matched=" + matched
                        + " applied=" + applied + " held=" + held
                        + (auto ? "" : " (auto off - dry-run)"));
            }
        } catch (Throwable t) {
            Report.err("sync", "background pipeline failed", t);
            // A code error is not a connectivity change: keep the normal
            // cadence instead of hot-looping every 1.5 s.
            return NetWatch.isOnline(this);
        }
        return online && NetWatch.isOnline(this);
    }

    private static boolean actionable(Store.Row r) {
        return !("unknown".equals(r.state) || "none".equals(r.state));
    }

    /**
     * Safe to push to MAL: there must be a real match, and a "completed" mark
     * must carry a concrete episode count. This blocks the old bug where a row
     * with no episode number was sent as "completed" (MAL shows 0/0).
     *
     * <p>{@code plan_to_watch} is excluded for the same reason as in
     * {@link PushGate}: that plan means "downloaded, never played", and pushing
     * it registers the show on the user's list (log: "added to list: ... ->
     * plan_to_watch|0", 2026-11-08) — the fabricated entry MalRepair then has to
     * delete again.
     */
    private static boolean pushable(Store.Row r) {
        if (r.planStatus.isEmpty() || r.matchId <= 0) return false;
        if ("completed".equals(r.planStatus) && r.planEps < 0) return false;
        if ("plan_to_watch".equals(r.planStatus)) return false;
        // A "MAL is ahead" HOLD must not be re-written by the background path:
        // MAL already has the number, so writing it only re-stamps `applied`
        // and claims authorship of a value our evidence does not support. This
        // is the same rule PushGate.needsPush() enforces for the UI path - the
        // background path needed it too (2026-11-13 08:59: it wrote
        // Gin S1 -> watching|76 while the row held hold=true).
        if (r.hold) return false;
        return true;
    }

    /**
     * Any row of the same series still holding the given applied signature
     * (our own previous write, possibly on a now-non-actionable row).
     */
    private static boolean groupAppliedEquals(String mal, int matchId) {
        for (Store.Row o : Store.all()) {
            if (o.matchId == matchId && mal.equals(o.applied)) return true;
        }
        return false;
    }

    // ---------------------------------------------------------- notification

    public void refreshNotification() {
        lastNotify = "";
        updateNotification(null);
    }

    /**
     * Promote this accessibility service to a foreground service.
     *
     * <p>This is the single change that makes watch-progress recording reliable.
     * realme freezes the whole bridge process whenever the accessibility
     * binding is dropped (measured 2026-11-11/12: work happens only in short
     * bursts after each watchdog re-enable). A frozen process cannot sample MX
     * Player's MediaSession and cannot write the playback ledger, so an
     * episode the user actually finished arrived at the bridge as "never
     * played" (Ao no Hako S2 ep5 -> MAL credited 4 instead of 5).
     */
    private void promoteToForeground() {
        try {
            // The channel must exist before the notification is posted, or the
            // system throws CannotPostForegroundServiceNotificationException
            // asynchronously (uncatchable) and the process dies.
            if (notifMgr != null && Build.VERSION.SDK_INT >= 26) {
                notifMgr.createNotificationChannel(new NotificationChannel(CH,
                        "MX-MAL Bridge status", NotificationManager.IMPORTANCE_LOW));
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CH)
                    : new Notification.Builder(this);
            b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("MX-MAL Bridge")
                    .setContentText("watching MX Player -> MyAnimeList")
                    .setContentIntent(PendingIntent.getActivity(this, 1,
                            new Intent(this, MainActivity.class)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                    .setOngoing(true)
                    .setOnlyAlertOnce(true);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFY_ID, b.build(),
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFY_ID, b.build());
            }
            Report.info("service", "foreground service started (process is no longer freezable)");
        } catch (Throwable t) {
            Report.err("service", "startForeground failed: " + t.getMessage());
        }
    }

    private void updateNotification(String force) {
        try {
            if (notifMgr == null) return;
            String text = force;
            if (text == null) {
                int planned = 0;
                List<Store.Row> rows = Store.all();
                for (Store.Row r : rows) {
                    if (!r.planStatus.isEmpty()) planned++;
                }
                text = rows.size() + " rows | " + planned + " planned | auto "
                        + (Store.autoApply() ? "ON" : "off");
                if (!NetWatch.isOnline(this)) {
                    text += " | offline - sync paused";
                } else {
                    long in = nextRunInMs();
                    if (in > 0) text += " | sync in " + ((in + 59_000) / 60_000) + "m";
                }
                text += " | " + Retention.statusLine();
            }
            if (text.equals(lastNotify)) return;
            lastNotify = text;

            // When Android unbound the accessibility service while the phone
            // was offline (realme's background management), the tap must lead
            // straight to the Accessibility settings - opening the app would
            // not rebind it, which is exactly what made this look like "the
            // app never came back".
            boolean a11yOff = serviceUnboundWhileOffline || !AccessibilityHelper.isEnabled(this);
            Intent i = a11yOff
                    ? new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    : new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(this, 1, i,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CH)
                    : new Notification.Builder(this);
            b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(a11yOff
                            ? "MX-MAL Bridge - accessibility service is off (tap to re-enable)"
                            : "MX-MAL Bridge")
                    .setContentText(text)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true);
            boolean notifOk = Build.VERSION.SDK_INT < 33
                    || checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                       == PackageManager.PERMISSION_GRANTED;
            if (notifOk) notifMgr.notify(NOTIFY_ID, b.build());
        } catch (Throwable t) {
            Report.err("notify", "status notification failed", t);
        }
    }
}
