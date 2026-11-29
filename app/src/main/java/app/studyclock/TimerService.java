package app.studyclock;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;

/**
 * Owns the running block rather than only drawing it.
 *
 * The page is still where a session is decided, but once a block starts the
 * service holds the end time, the paused state, and one block of lookahead, so
 * it can roll over on its own. That matters because the WebView's timers are
 * throttled when the app is backgrounded, so the page cannot be relied on to
 * notice that a block ended.
 *
 * The page stays authoritative. When it wakes it recomputes and calls
 * startTimer, which overwrites whatever the service decided in the meantime.
 */
public class TimerService extends Service {

    public static final String ACTION_START = "app.studyclock.START";
    public static final String ACTION_TOGGLE = "app.studyclock.TOGGLE";
    public static final String ACTION_SKIP = "app.studyclock.SKIP";
    public static final String ACTION_STOP = "app.studyclock.STOP";
    public static final String ACTION_BLOCK_END = "app.studyclock.BLOCK_END";
    /** Refreshes the notification (mainly the progress bar) every PROGRESS_TICK_MS. */
    private static final String ACTION_TICK = "app.studyclock.TICK";
    private static final long PROGRESS_TICK_MS = 2_000L;

    public static final String EXTRA_END = "end";
    public static final String EXTRA_LABEL = "label";
    public static final String EXTRA_NEXT_LABEL = "nextLabel";
    public static final String EXTRA_NEXT_MS = "nextMs";
    public static final String EXTRA_AUTO = "auto";
    public static final String EXTRA_TOTAL_MS = "totalMs";

    private static final String CH_ONGOING = "timer";
    private static final String CH_ALERT = "blockdone";
    private static final int ID_ONGOING = 1;
    private static final int ID_ALERT = 2;

    /** Wait this long past the end before acting, to let a live page get there first. */
    private static final long GRACE_MS = 1500L;

    private static TimerService instance;

    /** How notification buttons reach the page. Same process, so a plain callback is enough. */
    public interface CommandListener { void onCommand(String cmd); }
    private static CommandListener listener;
    public static void setCommandListener(CommandListener l) { listener = l; }

    private boolean paused = false;
    /** Milliseconds left, frozen, while paused. Zero means the block is spent. */
    private long pausedRemaining = 0L;

    private long endTime;
    private String label = "Focus";

    /** One block of lookahead, handed over by the page when a block starts. */
    private String nextLabel = null;
    private long nextMs = 0L;
    private boolean auto = false;

    /** Full length of the block in progress, for the notification's progress bar. */
    private long totalMs = 0L;

    /**
     * The page's session plan, so the service can always work out the next
     * block itself, however many blocks pass while the page is asleep (one
     * block of lookahead ran out: a focus block that ended after the service
     * had already rolled on once sat at "finished" and never went to its
     * break). Block lengths, sessions before a long break, focus sessions
     * done so far (for when the long break falls), and whether blocks start
     * on their own. Static, because the page sets it before the service may
     * exist. Zero lengths = no plan yet (fall back to the lookahead).
     */
    private static long planFocus = 0L, planShort = 0L, planLong = 0L;
    private static int planCycles = 4, planDone = 0;
    private static boolean planAuto = false;

    public static void setPlan(long focus, long shortBreak, long longBreak,
                               int cycles, int doneCount, boolean autoStart) {
        planFocus = Math.max(0L, focus);
        planShort = Math.max(0L, shortBreak);
        planLong = Math.max(0L, longBreak);
        planCycles = Math.max(1, cycles);
        planDone = Math.max(0, doneCount);
        planAuto = autoStart;
    }

    /** Presses of Skip closer together than this count once (the button can
     *  lag, and a lagging button gets pressed again). */
    private static final long SKIP_DEBOUNCE_MS = 900L;
    private long lastSkipAt = 0L;
    /** When the last recorded block ended: no record may overlap it. */
    private long lastDoneEnd = 0L;

    /**
     * Blocks this service finished on its own (ran out, or Skip on the
     * notification), oldest first, each numbered by seq. The page only learns
     * about the CURRENT block from snapshotJson(), so without this a focus block
     * that ended while the app was backgrounded rolled into the break and the
     * page never logged the rest of it. The page credits each entry once,
     * remembering the last seq it handled.
     */
    private static final int MAX_DONE = 8;
    private final java.util.ArrayList<JSONObject> done = new java.util.ArrayList<>();
    private long seq = 0L;
    /** Identifies this service instance. seq restarts at 0 whenever the service
     *  is recreated, so the page tracks "last seq handled" per instance. */
    private final long sid = System.currentTimeMillis();

    private void recordDone(long elapsedMs, long endAt) {
        long el = Math.max(0L, Math.min(elapsedMs, totalMs > 0 ? totalMs : elapsedMs));
        // Nobody studies twice at once: a block can't reach back past the end
        // of the one recorded before it.
        if (lastDoneEnd > 0L) el = Math.min(el, Math.max(0L, endAt - lastDoneEnd));
        if (el <= 0L) return;
        lastDoneEnd = Math.max(lastDoneEnd, endAt);
        try {
            JSONObject o = new JSONObject();
            o.put("label", label);
            o.put("elapsed", el);
            o.put("end", endAt);
            synchronized (done) {
                o.put("seq", ++seq);
                done.add(o);
                while (done.size() > MAX_DONE) done.remove(0);
            }
        } catch (JSONException ignored) {
            // Nothing sensible to do; the page falls back to the current block.
        }
    }

    public static boolean isRunning() {
        return instance != null;
    }

    /** Update an already-running service, safe from the background. */
    public static void updateRunning(long end, String label,
                                     String nextLabel, long nextMs, boolean auto, long totalMs) {
        TimerService s = instance;
        if (s == null) return;
        s.endTime = end;
        s.label = label;
        s.nextLabel = nextLabel;
        s.nextMs = nextMs;
        s.auto = auto;
        s.totalMs = totalMs;
        s.paused = false;
        s.pausedRemaining = 0L;
        s.scheduleEnd();
        s.post();
    }

    /** The paused/queued block's full length. pause() alone leaves the previous
     *  block's totalMs in place, so a block resumed from the notification would
     *  be recorded with the wrong length. */
    public static void setTotal(long totalMs) {
        TimerService s = instance;
        if (s == null || totalMs <= 0L) return;
        s.totalMs = totalMs;
        s.post();
    }

    /** Freeze the countdown with this much left, keeping the notification up. */
    public static void pause(long remainingMs, String label) {
        TimerService s = instance;
        if (s == null) return;
        s.paused = true;
        s.pausedRemaining = Math.max(0L, remainingMs);
        if (label != null) s.label = label;
        s.cancelEnd();
        s.post();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createChannels(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();

        if (ACTION_START.equals(action)) {
            endTime = intent.getLongExtra(EXTRA_END, System.currentTimeMillis());
            String l = intent.getStringExtra(EXTRA_LABEL);
            if (l != null) label = l;
            nextLabel = intent.getStringExtra(EXTRA_NEXT_LABEL);
            nextMs = intent.getLongExtra(EXTRA_NEXT_MS, 0L);
            auto = intent.getBooleanExtra(EXTRA_AUTO, false);
            totalMs = intent.getLongExtra(EXTRA_TOTAL_MS, 0L);
            paused = false;
            pausedRemaining = 0L;
            scheduleEnd();

        } else if (ACTION_TOGGLE.equals(action)) {
            // Act locally first, so the button still works when the page is gone.
            if (paused) {
                endTime = System.currentTimeMillis() + pausedRemaining;
                paused = false;
                pausedRemaining = 0L;
                scheduleEnd();
            } else {
                paused = true;
                pausedRemaining = Math.max(0L, endTime - System.currentTimeMillis());
                cancelEnd();
            }
            if (listener != null) listener.onCommand("toggle");

        } else if (ACTION_SKIP.equals(action)) {
            // Act locally (see ACTION_TOGGLE above): Skip always moves the
            // notification on, whether or not the page is around; the page
            // then adopts what happened here (it doesn't skip a second time).
            long now = System.currentTimeMillis();
            if (now - lastSkipAt >= SKIP_DEBOUNCE_MS) {
                lastSkipAt = now;
                cancelEnd();
                // Only the time actually spent in THIS block is recorded, and
                // only once. A block that already ran out was recorded when it
                // did (nothing left now); one that never started has nothing
                // spent. (Recording "the whole block" on every press is what
                // turned a dozen presses on a finished block into hours.)
                long left = paused ? pausedRemaining : Math.max(0L, endTime - now);
                boolean finishedAlready = paused && pausedRemaining <= 0L;
                long elapsed = finishedAlready ? 0L : Math.max(0L, totalMs - left);
                // A running block that already ran out (its alarm late) ended
                // when it ran out, not now.
                if (elapsed > 0L) recordDone(elapsed, paused ? now : Math.min(now, endTime));
                advanceQueued(now, elapsed > 0L);
                if (listener != null) listener.onCommand("skip");
            }

        } else if (ACTION_BLOCK_END.equals(action)) {
            onBlockEnd();

        } else if (ACTION_TICK.equals(action)) {
            // Mainly wakes up to refresh the progress bar. It also catches a
            // block whose end-of-block alarm is running late (a power-saving
            // tablet can hold it back), so the notification never sits at 0:00.
            if (!paused && System.currentTimeMillis() >= endTime + GRACE_MS) onBlockEnd();

        } else if (ACTION_STOP.equals(action)) {
            if (listener != null) listener.onCommand("stop");
            cancelEnd();
            cancelTick();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (paused) cancelTick(); else scheduleTick();
        startForeground(ID_ONGOING, build());
        // Restart if Android kills us under memory pressure.
        return START_STICKY;
    }

    /**
     * The block ran out while nobody was watching. If the page was alive it has
     * already pushed the end time forward, and the second check sends us home.
     */
    private void onBlockEnd() {
        if (paused) return;
        if (System.currentTimeMillis() < endTime) return;
        String finished = label;
        boolean lock = isLockIn();
        // It ran its whole length, ending at endTime (not now: this alarm can
        // fire late under Doze, and that lag isn't study time).
        recordDone(totalMs, endTime);
        advanceQueued(endTime, true);
        boolean more = !(paused && pausedRemaining <= 0L);
        alertFinished(this, lock ? "Lock-in ended" : finished + " done",
                more ? "Next: " + label : "Session finished.");
    }

    /**
     * Move on to whatever block was queued next, shared by a natural end
     * (onBlockEnd) and an explicit Skip. Skip does not also call
     * alertFinished: it is a deliberate foreground action, so it just updates
     * the notification quietly rather than also firing a heads-up alert.
     */
    private void advanceQueued(long startAt, boolean focusCounted) {
        String queuedLabel = null;
        long queuedMs = 0L;
        boolean autoStart = auto;
        if (planFocus > 0L && !isLockIn()) {
            // The same rule as the page's blockFinished(): a finished focus
            // session goes to a break (a long one every planCycles sessions),
            // a break goes back to focus.
            if ("Focus".equals(label)) {
                if (focusCounted) planDone++;
                boolean longOne = focusCounted && planDone % planCycles == 0;
                queuedLabel = longOne ? "Long break" : "Short break";
                queuedMs = longOne ? planLong : planShort;
            } else {
                queuedLabel = "Focus";
                queuedMs = planFocus;
            }
            autoStart = planAuto;
        } else if (nextLabel != null && nextMs > 0L) {
            queuedLabel = nextLabel;
            queuedMs = nextMs;
        }
        // The one block of lookahead is spent either way; the page refills it.
        nextLabel = null;
        nextMs = 0L;
        if (queuedLabel == null || queuedMs <= 0L) {
            // Nothing follows (a lock-in): stop counting rather than run into negative time.
            paused = true;
            pausedRemaining = 0L;
            return;
        }
        label = queuedLabel;
        // queuedMs is the queued block's full length (focus/short/long break all
        // differ), so it doubles as the new totalMs for the progress bar.
        totalMs = queuedMs;

        if (autoStart) {
            // From when the previous block really ended, not from whenever this
            // ran (a late alarm). If that's already past, the next alarm fires
            // straight away and records this block as finished too.
            endTime = startAt + queuedMs;
            paused = false;
            scheduleEnd();
        } else {
            paused = true;
            pausedRemaining = queuedMs;
        }
    }

    /**
     * A snapshot the page can adopt when it (re)gains a JS context and might
     * be stale about what actually happened while it didn't -- e.g. Pause or
     * Skip pressed on the notification while the app was backgrounded enough
     * that the WebView never ran the usual callback. Null if nothing is running.
     */
    public static String snapshotJson() {
        TimerService s = instance;
        if (s == null) return null;
        try {
            JSONObject o = new JSONObject();
            o.put("label", s.label);
            o.put("paused", s.paused);
            o.put("endTime", s.endTime);
            o.put("pausedRemaining", s.pausedRemaining);
            o.put("totalMs", s.totalMs);
            // getServiceState runs on the WebView's bridge thread, while
            // recordDone runs on the main thread: hold the list's lock, and
            // read seq under it too so the two always agree.
            org.json.JSONArray arr = new org.json.JSONArray();
            o.put("sid", s.sid);
            synchronized (s.done) {
                o.put("seq", s.seq);
                for (JSONObject e : s.done) arr.put(e);
            }
            o.put("done", arr);
            return o.toString();
        } catch (JSONException e) {
            return null;
        }
    }

    private void scheduleEnd() {
        AlarmManager am = getSystemService(AlarmManager.class);
        if (am == null) return;
        long at = endTime + GRACE_MS;
        PendingIntent pi = servicePi(ACTION_BLOCK_END, 13);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (SecurityException e) {
            // Exact alarms not permitted here. Inexact still fires, just later.
            am.set(AlarmManager.RTC_WAKEUP, at, pi);
        }
    }

    private void cancelEnd() {
        AlarmManager am = getSystemService(AlarmManager.class);
        if (am != null) am.cancel(servicePi(ACTION_BLOCK_END, 13));
    }

    /** Purely cosmetic, so a plain inexact alarm is fine -- being off by a
        minute under Doze doesn't matter for a progress bar. */
    private void scheduleTick() {
        AlarmManager am = getSystemService(AlarmManager.class);
        if (am == null) return;
        am.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + PROGRESS_TICK_MS,
                servicePi(ACTION_TICK, 14));
    }

    private void cancelTick() {
        AlarmManager am = getSystemService(AlarmManager.class);
        if (am != null) am.cancel(servicePi(ACTION_TICK, 14));
    }

    private void post() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(ID_ONGOING, build());
    }

    private Notification build() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CH_ONGOING)
                .setSmallIcon(R.drawable.ic_stat_timer)
                .setContentTitle(label)
                .setContentIntent(pi)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                // Asks for the API 36 Live Update / expanded card treatment.
                // The compat class no-ops on older Android versions, which just
                // show a normal ongoing notification.
                .setRequestPromotedOngoing(true);

        // Lock in counts UP from when it started, has no progress bar, and its
        // only button is End (it has no pause).
        boolean lock = isLockIn();

        // Android draws and ticks the clock; nothing here runs per second.
        if (!paused && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            b.setUsesChronometer(true);
            b.setChronometerCountDown(!lock);
            // endTime - totalMs is when the lock-in started (the page hands over
            // the remaining time against its full, fixed length).
            b.setWhen(lock ? endTime - totalMs : endTime);
        }
        if (paused) {
            b.setShowWhen(false);
            b.setContentText(lock ? "Lock-in ended"
                    : pausedRemaining > 0 ? "Paused at " + mmss(pausedRemaining)
                    : "Block finished");
        }

        if (totalMs > 0 && !lock) {
            // setStyledByProgress(false) -- what the previous two attempts
            // both had -- explicitly tells the OS *not* to visually
            // distinguish behind-progress from ahead-of-progress at all, so
            // setProgress() had no visual effect and a single segment just
            // rendered fully colored for its whole length regardless of
            // progress (the original "always 100%" bug). The follow-up
            // "fix" of splitting into two segments and resizing them worked
            // around that instead of using it, which is almost certainly
            // also why the two segments' shared edge looked like a seam.
            // true is what actually makes setProgress() mean something: one
            // segment, and the OS itself renders filled-vs-unfilled based
            // on where progress sits along it.
            long remainingNow = paused ? pausedRemaining
                    : Math.max(0L, endTime - System.currentTimeMillis());
            int totalSec = (int) Math.max(1L, totalMs / 1000L);
            int remainingSec = (int) Math.max(0L, Math.min(totalSec, remainingNow / 1000L));

            b.setStyle(new NotificationCompat.ProgressStyle()
                    .setStyledByProgress(true)
                    .setProgressSegments(Collections.singletonList(
                            new NotificationCompat.ProgressStyle.Segment(totalSec)
                                    .setColor(progressColor())))
                    // remainingSec, not elapsed: "behind progress" (0..progress)
                    // is the filled/emphasized region, so passing the shrinking
                    // value here is what makes the bar drain full -> empty as a
                    // countdown, rather than fill up like a completion meter.
                    .setProgress(remainingSec));
        }

        if (lock) {
            // Ending a lock-in records it exactly like Skip does for a block
            // (elapsed so far, then nothing queued), so it reuses that action.
            if (!paused) b.addAction(0, "End", servicePi(ACTION_SKIP, 11));
        } else {
            b.addAction(0, paused ? "Resume" : "Pause", servicePi(ACTION_TOGGLE, 10));
            b.addAction(0, "Skip", servicePi(ACTION_SKIP, 11));
            b.addAction(0, "Stop", servicePi(ACTION_STOP, 12));
        }

        return b.build();
    }

    /* label is always exactly "Focus", "Short break", "Long break" or "Lock in"
       (see labelFor() in index.html), so these string checks are safe rather
       than fragile. Both break lengths share one color; focus differs. */
    private boolean isLockIn() {
        return "Lock in".equals(label);
    }

    private int progressColor() {
        return getColor("Focus".equals(label) ? R.color.ink : R.color.progress_break);
    }

    static String mmss(long ms) {
        long secs = Math.max(0L, ms) / 1000L;
        long m = secs / 60L, s = secs % 60L;
        return m + ":" + (s < 10 ? "0" : "") + s;
    }

    private PendingIntent servicePi(String action, int req) {
        Intent i = new Intent(this, TimerService.class);
        i.setAction(action);
        return PendingIntent.getService(this, req, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** Heads-up alert when a block ends. Fires even from the lock screen. */
    public static void alertFinished(Context ctx, String title, String body) {
        createChannels(ctx);
        Intent open = new Intent(ctx, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                ctx, 1, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification n = new NotificationCompat.Builder(ctx, CH_ALERT)
                .setSmallIcon(R.drawable.ic_stat_timer)
                .setContentTitle(title)
                .setContentText(body)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .build();
        try {
            NotificationManagerCompat.from(ctx).notify(ID_ALERT, n);
        } catch (SecurityException ignored) {
            // Notification permission was declined. The in-app chime still plays.
        }
    }

    private static void createChannels(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;

        NotificationChannel ongoing = new NotificationChannel(
                CH_ONGOING, "Running timer", NotificationManager.IMPORTANCE_LOW);
        ongoing.setDescription("The countdown shown while a block is running.");
        ongoing.setShowBadge(false);
        ongoing.setSound(null, null);
        nm.createNotificationChannel(ongoing);

        NotificationChannel alert = new NotificationChannel(
                CH_ALERT, "Block finished", NotificationManager.IMPORTANCE_HIGH);
        alert.setDescription("Alerts you when a focus block or break ends.");
        alert.enableVibration(true);
        nm.createNotificationChannel(alert);
    }

    @Override
    public void onDestroy() {
        cancelEnd();
        cancelTick();
        instance = null;
        listener = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
