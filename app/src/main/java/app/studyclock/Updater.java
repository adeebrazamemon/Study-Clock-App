package app.studyclock;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The app updates itself, so nobody has to fetch an APK in a browser.
 *
 * Every build on GitHub publishes app-version.json beside app-debug.apk (see
 * build.yml). Opening the app reads that small file; if it names a newer build,
 * the page asks whether to update. On Wi-Fi the APK is fetched meanwhile, on
 * mobile data only once the answer is yes. Installing goes through Android's
 * own PackageInstaller, which refuses anything not signed with this app's key.
 * From Android 12 an app may update itself without a further question; older
 * versions show the system's "update this app?" first.
 *
 * States told to the page: none, checking, offline, loading, ready, allow
 * (waiting for the "install unknown apps" switch), installing, failed.
 */
final class Updater {

    interface Listener { void onUpdate(String json); }

    static final String PREFS = "updater";
    /** When the user said yes: the app may be restarted on the way (Android
     *  does that when the switch below is turned on), and then carries on. */
    static final String WANTED = "wantedAt";

    private static final String BASE =
            "https://github.com/adeebrazamemon/Study-Clock-App/releases/latest/download/";
    // (For some minutes after a release GitHub goes on answering these addresses
    // with the files before it. Asked with something added, it looks afresh.)
    private static final long EVERY_MS = 15 * 1000L;   // (opening it reports twice)
    private static final long WANTED_MS = 5 * 60 * 1000L;

    /** The one the install result is reported to (see UpdateReceiver). */
    private static volatile Updater live;

    private final Context app;
    private final Listener listener;
    private final ExecutorService work = Executors.newSingleThreadExecutor();

    private volatile String state = "none";
    private volatile String name = "";
    private volatile String sha = "";
    private volatile long size = 0L;
    private volatile long code = 0L;
    private volatile int pct = 0;
    private volatile boolean fetching = false;
    private volatile long checkedAt = 0L;
    private volatile long committedAt = 0L;

    Updater(Context context, Listener listener) {
        this.app = context.getApplicationContext();
        this.listener = listener;
        live = this;
    }

    /** Called when the app opens or comes back (force: the user asked). */
    void check(final boolean force) {
        boolean fresh = checkedAt != 0L && SystemClock.elapsedRealtime() - checkedAt < EVERY_MS;
        if (busy() || (fresh && !force)) { tell(); return; }
        if (force) set("checking");
        work.execute(new Runnable() {
            @Override public void run() {
                if (busy()) return;
                try {
                    if (!newer()) { set("none"); return; }
                    if (wanted()) { set("ready"); install(); return; }
                    // Say so at once; the download goes on behind it, so that
                    // "Update" has little or nothing left to wait for.
                    boolean ahead = !have() && !metered();
                    if (ahead) { pct = 0; fetching = true; }
                    set("ready");
                    if (ahead) {
                        try { download(); } catch (Exception e) { /* asked again on "Update" */ }
                        finally { fetching = false; }
                    }
                } catch (Exception e) {
                    // No connection, most likely. An update already found stays found.
                    if (code > 0L) set("ready"); else set(force ? "offline" : "none");
                }
            }
        });
    }

    /** The user said yes. */
    void install() {
        if (code <= 0L || "installing".equals(state)) return;
        prefs().edit().putLong(WANTED, System.currentTimeMillis()).apply();
        // Already on its way: show how far it has got (what follows waits for it).
        if (fetching) set("loading");
        work.execute(new Runnable() {
            @Override public void run() {
                if ("installing".equals(state)) return;      // (tapped twice)
                try {
                    if (!have()) {
                        pct = 0;
                        set("loading");
                        if (!newer()) { forget(); set("none"); return; }
                        if (!have()) download();
                    }
                    if (!allowed()) { set("allow"); askToAllow(); return; }
                    set("installing");
                    commit();
                } catch (Exception e) {
                    forget();
                    set("failed");
                }
            }
        });
    }

    /** Back in front: from the "install unknown apps" switch, or from the
     *  system's question. A no is reported (see report); should nothing at all
     *  come back, the page gets its button again after a while. */
    void resume() {
        if ("allow".equals(state)) {
            if (allowed()) install();
            else { forget(); set("ready"); }
        } else if ("installing".equals(state)) {
            final long mine = committedAt;
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    if (mine == 0L || mine != committedAt || !"installing".equals(state)) return;
                    forget();
                    set("ready");
                }
            }, 20000L);
        }
    }

    /** What became of an install (see UpdateReceiver). Success never gets
     *  here: the app is replaced, and restarted, before it could. */
    static void report(boolean saidNo) {
        Updater u = live;
        if (u == null) return;
        u.forget();
        u.set(saidNo ? "ready" : "failed");
    }

    /* ---------- the steps ---------- */

    /** Reads what the newest build is. True if it's newer than this one. */
    private boolean newer() throws Exception {
        JSONObject v = new JSONObject(fetchText(BASE + "app-version.json?t=" + System.currentTimeMillis()));
        long newest = v.getLong("code");
        checkedAt = SystemClock.elapsedRealtime();
        if (newest <= installed()) { code = 0L; clearFiles(null); return false; }
        name = v.getString("name");
        size = v.getLong("size");
        sha = v.getString("sha256").toLowerCase(Locale.US);
        code = newest;
        clearFiles(file());
        return true;
    }

    private void commit() throws IOException {
        PackageInstaller pi = app.getPackageManager().getPackageInstaller();
        for (PackageInstaller.SessionInfo old : pi.getMySessions()) {
            try { pi.abandonSession(old.getSessionId()); } catch (Exception e) { /* already gone */ }
        }
        PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        p.setAppPackageName(app.getPackageName());
        p.setSize(size);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        int id = pi.createSession(p);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new FileInputStream(file());
                 OutputStream out = s.openWrite("base.apk", 0, size)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                s.fsync(out);
            }
            Intent i = new Intent(app, UpdateReceiver.class).setAction(UpdateReceiver.STATUS);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            // Android fills in the result, so this one has to be mutable.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags |= PendingIntent.FLAG_MUTABLE;
            committedAt = SystemClock.elapsedRealtime();
            s.commit(PendingIntent.getBroadcast(app, id, i, flags).getIntentSender());
        }
    }

    private boolean allowed() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || app.getPackageManager().canRequestPackageInstalls();
    }

    private void askToAllow() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + app.getPackageName()));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(i);
    }

    private void download() throws Exception {
        File out = file(), part = new File(out.getPath() + ".part");
        File dir = out.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("no folder");
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        HttpURLConnection c = open(BASE + "app-debug.apk?v=" + code);
        long got = 0L;
        try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(part)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                o.write(buf, 0, n);
                md.update(buf, 0, n);
                got += n;
                if (got > size) throw new IOException("too long");
                int now = (int) (100L * got / Math.max(1L, size));
                if (now != pct) { pct = now; if ("loading".equals(state)) tell(); }
            }
        } finally {
            c.disconnect();
        }
        // Not the file that was announced (a newer build may be going up right now).
        if (got != size || !hex(md.digest()).equals(sha) || !part.renameTo(out)) {
            part.delete();
            checkedAt = 0L;
            throw new IOException("not the announced file");
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setUseCaches(false);
        if (c.getResponseCode() != HttpURLConnection.HTTP_OK) {
            int status = c.getResponseCode();
            c.disconnect();
            throw new IOException("HTTP " + status);
        }
        return c;
    }

    private static String fetchText(String url) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0 && out.size() < 65536) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    /* ---------- small things ---------- */

    private File file() { return new File(new File(app.getCacheDir(), "update"), "app-" + code + ".apk"); }

    /** Only a finished download, checked against its fingerprint, gets this name. */
    private boolean have() { return code > 0L && file().length() == size && size > 0L; }

    private void clearFiles(File keep) {
        File[] all = new File(app.getCacheDir(), "update").listFiles();
        if (all == null) return;
        for (File f : all) if (!f.equals(keep)) f.delete();
    }

    private long installed() throws Exception {
        PackageInfo p = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? p.getLongVersionCode() : p.versionCode;
    }

    private boolean metered() {
        ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        return cm == null || cm.isActiveNetworkMetered();
    }

    private SharedPreferences prefs() { return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    private boolean wanted() {
        long ago = System.currentTimeMillis() - prefs().getLong(WANTED, 0L);
        return ago >= 0L && ago < WANTED_MS && allowed();
    }

    private void forget() { prefs().edit().remove(WANTED).apply(); }

    private boolean busy() {
        String s = state;
        return "loading".equals(s) || "allow".equals(s) || "installing".equals(s);
    }

    private void set(String s) { state = s; tell(); }

    private void tell() {
        try {
            JSONObject o = new JSONObject();
            o.put("state", state);
            o.put("name", name);
            o.put("code", code);
            o.put("pct", pct);
            listener.onUpdate(o.toString());
        } catch (JSONException e) { /* can't happen: plain strings and numbers */ }
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.US, "%02x", x & 0xff));
        return s.toString();
    }
}
