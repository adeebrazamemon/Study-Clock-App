package app.studyclock;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.credentials.ClearCredentialStateRequest;
import androidx.credentials.CredentialManager;
import androidx.credentials.CredentialManagerCallback;
import androidx.credentials.CustomCredential;
import androidx.credentials.GetCredentialRequest;
import androidx.credentials.GetCredentialResponse;
import androidx.credentials.exceptions.ClearCredentialException;

import com.google.firebase.FirebaseApp;
import com.google.firebase.analytics.FirebaseAnalytics;
import androidx.credentials.exceptions.GetCredentialException;

import com.google.android.libraries.identity.googleid.GetGoogleIdOption;
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential;

import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private WebView web;
    private Updater updater;
    /** The app was really left, not just covered by a dialog: coming back is
     *  opening it again (the page then looks for an update). */
    private boolean left = false;
    private boolean immersive = false;
    /** Firebase "Web SDK configuration" OAuth client id. Credential Manager
     *  needs the SERVER (web) client id; the page then exchanges the returned
     *  Google ID token for a Firebase credential and syncs like the web app. */
    private static final String WEB_CLIENT_ID =
            "118951224761-jskq7sn8ekjqnis2u0aj6aiqecokdgm5.apps.googleusercontent.com";

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);

        // Edge-to-edge for the whole app, not just the in-page "Full screen"
        // clock mode: without this, hiding the system bars below just leaves
        // their reserved space blank instead of handing it to the WebView,
        // so the page never actually gets the room back.
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);

        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportZoom(false);

        web.setWebViewClient(new WebViewClient());
        // Without this, WebView silently no-ops window.confirm/alert/prompt --
        // no dialog, no error, confirm() just returns false immediately. That
        // made deleting a task with logged time (which asks for confirmation)
        // look like the button did nothing at all.
        web.setWebChromeClient(new WebChromeClient());
        // The page asks for the first check itself, once it can show the answer.
        updater = new Updater(this, new Updater.Listener() {
            @Override public void onUpdate(final String json) {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (web != null) {
                            web.evaluateJavascript(
                                    "window.__update && window.__update(" + json + ");", null);
                        }
                    }
                });
            }
        });
        NotificationManagerCompat.from(this).cancel(UpdateReceiver.NOTE_ID);
        web.addJavascriptInterface(new Bridge(), "AndroidTimer");
        web.loadUrl("file:///android_asset/index.html");

        askForNotificationPermission();
        // The whole app runs edge-to-edge, not just the in-page "Full
        // screen" clock mode -- the status bar and nav bar were otherwise
        // always visible during ordinary use, quietly eating into the
        // height every layout calculation on the page assumed it had.
        hideSystemBars();

        // Buttons on the ongoing notification call straight into the page.
        TimerService.setCommandListener(new TimerService.CommandListener() {
            @Override public void onCommand(String cmd) { callWeb(cmd); }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (immersive) {
                    // Leave full screen rather than the app.
                    callWeb("exitfs");
                    return;
                }
                // A <dialog> (Settings, Categories, ...) is a page-side concept the
                // system back button knows nothing about. Ask the page to close
                // whichever one is open; only background the app if there wasn't one.
                web.evaluateJavascript(
                        "window.__closeTopDialog ? window.__closeTopDialog() : false",
                        new ValueCallback<String>() {
                            @Override public void onReceiveValue(String value) {
                                if (!"true".equals(value)) moveTaskToBack(true);
                            }
                        });
            }
        });
    }

    /** Run one of the page's commands: toggle, skip, exitfs. */
    private void callWeb(final String cmd) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (web != null) {
                    web.evaluateJavascript(
                            "window.__nativeCmd && window.__nativeCmd('" + cmd + "');", null);
                }
            }
        });
    }

    private void askForNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
            }
        }
    }

    /** System bars hidden (swipe from an edge to peek them back temporarily)
     *  for ordinary use of the whole app -- separate from applyImmersive()
     *  below, which additionally keeps the screen on and is tied to the
     *  in-page "Full screen" clock mode specifically (including the back
     *  button's exitfs handling). This one has no such side effects, so
     *  it's safe to call any time the bars might have crept back. */
    private void hideSystemBars() {
        View decor = getWindow().getDecorView();
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), decor);
        c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsetsCompat.Type.systemBars());
    }

    /** Every return to the foreground: have the page reconcile with the timer
     *  service (credit any blocks it finished while we were backgrounded).
     *  The page used to rely on the DOM visibilitychange event for this, which
     *  an Android WebView doesn't reliably fire. Before the page has loaded the
     *  hook doesn't exist yet and this is a no-op. */
    @Override
    protected void onStop() {
        super.onStop();
        left = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (updater != null) updater.resume();
        if (web != null) {
            web.evaluateJavascript("window.__nativeResume && window.__nativeResume(" + left + ");", null);
        }
        left = false;
    }

    /** Android tends to let the system bars creep back after the window
     *  loses and regains focus (backgrounding, a permission dialog, the
     *  keyboard) -- re-hide them whenever focus returns. */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemBars();
            // Pulling the notification shade / quick settings and swiping it
            // back leaves the bars stuck visible: this focus-regained hide can
            // fire before the shade's close animation finishes and get
            // overridden. Re-hide once more a moment later so they actually
            // tuck away on their own, the way other full-screen apps do.
            getWindow().getDecorView().postDelayed(this::hideSystemBars, 600);
        }
    }

    /** The manifest lists orientation/screenSize/etc. under
     *  android:configChanges, which means Android hands changes like a
     *  rotation to this method instead of destroying and recreating the
     *  Activity -- onCreate() (and its one-time hideSystemBars() call)
     *  never runs again. Some devices re-show the system bars on exactly
     *  that kind of change, so without this they'd stay shown from the
     *  first rotation onward for the rest of the session. */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        hideSystemBars();
    }

    /** Hide or restore the status and navigation bars.
     *  Deliberately not called setImmersive: Activity already declares a public
     *  method of that name, and a private override will not compile. */
    private void applyImmersive(boolean on) {
        immersive = on;
        View decor = getWindow().getDecorView();
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), decor);
        if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            c.setSystemBarsBehavior(
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            c.hide(WindowInsetsCompat.Type.systemBars());
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            // The app's baseline is edge-to-edge (bars hidden), so leaving the
            // in-page Full screen clock must NOT c.show() the bars -- that was
            // exactly why the status/nav bars reappeared for good after one
            // Full-screen -> Exit round trip and never tucked away again.
            hideSystemBars();
        }
    }

    /** Hands the Google ID token (or a failure) back to the page on the UI
     *  thread; the page finishes sign-in with Firebase signInWithCredential. */
    private void finishSignIn(final String token) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (web == null) return;
                if (token != null) {
                    web.evaluateJavascript(
                            "window.__googleToken && window.__googleToken('" + token + "')", null);
                } else {
                    web.evaluateJavascript(
                            "window.__googleSignInFailed && window.__googleSignInFailed()", null);
                }
            }
        });
    }

    private class Bridge {

        /** Native Google sign-in: the WebView can't run the OAuth popup the web
         *  build uses, so fetch a Google ID token via Credential Manager and
         *  pass it to the page (see finishSignIn). */
        @JavascriptInterface
        public void signInGoogle() {
            GetGoogleIdOption opt = new GetGoogleIdOption.Builder()
                    .setServerClientId(WEB_CLIENT_ID)
                    .setFilterByAuthorizedAccounts(false)
                    .build();
            GetCredentialRequest req = new GetCredentialRequest.Builder()
                    .addCredentialOption(opt)
                    .build();
            CredentialManager.create(MainActivity.this).getCredentialAsync(
                    MainActivity.this, req, null, Executors.newSingleThreadExecutor(),
                    new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
                        @Override public void onResult(GetCredentialResponse result) {
                            String token = null;
                            try {
                                if (result.getCredential() instanceof CustomCredential
                                        && GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
                                            .equals(result.getCredential().getType())) {
                                    token = GoogleIdTokenCredential.createFrom(
                                            ((CustomCredential) result.getCredential()).getData())
                                            .getIdToken();
                                }
                            } catch (Exception e) { token = null; }
                            finishSignIn(token);
                        }
                        @Override public void onError(GetCredentialException e) {
                            finishSignIn(null);
                        }
                    });
        }

        @JavascriptInterface
        public void signOutGoogle() {
            CredentialManager.create(MainActivity.this).clearCredentialStateAsync(
                    new ClearCredentialStateRequest(), null, Executors.newSingleThreadExecutor(),
                    new CredentialManagerCallback<Void, ClearCredentialException>() {
                        @Override public void onResult(Void result) { }
                        @Override public void onError(ClearCredentialException e) { }
                    });
        }

        /**
         * nextLabel and nextMs are one block of lookahead, so the service can roll
         * over on its own when the page is throttled in the background. totalMs is
         * the current block's full length, so the notification's progress bar can
         * show elapsed/total rather than just a countdown.
         */
        @JavascriptInterface
        public void startTimer(final String endTime, final String label,
                               final String nextLabel, final String nextMs,
                               final boolean auto, final String totalMs) {
            final long end;
            try { end = Long.parseLong(endTime); } catch (Exception e) { return; }
            long parsedNext;
            try { parsedNext = Long.parseLong(nextMs); } catch (Exception e) { parsedNext = 0L; }
            final long next = parsedNext;
            long parsedTotal;
            try { parsedTotal = Long.parseLong(totalMs); } catch (Exception e) { parsedTotal = 0L; }
            final long total = parsedTotal;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (TimerService.isRunning()) {
                        TimerService.updateRunning(end, label, nextLabel, next, auto, total);
                    } else {
                        Intent i = new Intent(MainActivity.this, TimerService.class);
                        i.setAction(TimerService.ACTION_START);
                        i.putExtra(TimerService.EXTRA_END, end);
                        i.putExtra(TimerService.EXTRA_LABEL, label);
                        i.putExtra(TimerService.EXTRA_NEXT_LABEL, nextLabel);
                        i.putExtra(TimerService.EXTRA_NEXT_MS, next);
                        i.putExtra(TimerService.EXTRA_AUTO, auto);
                        i.putExtra(TimerService.EXTRA_TOTAL_MS, total);
                        ContextCompat.startForegroundService(MainActivity.this, i);
                    }
                }
            });
        }

        /** Freeze the notification instead of tearing the service down. */
        @JavascriptInterface
        public void pauseTimer(final String remainingMs, final String label) {
            long parsed;
            try { parsed = Long.parseLong(remainingMs); } catch (Exception e) { parsed = 0L; }
            final long remaining = parsed;
            runOnUiThread(new Runnable() {
                @Override public void run() { TimerService.pause(remaining, label); }
            });
        }

        /** The session plan (see TimerService.setPlan): block lengths in ms,
         *  sessions before a long break, focus sessions done so far, auto-start. */
        @JavascriptInterface
        public void setPlan(final String focusMs, final String shortMs, final String longMs,
                            final String cycles, final String doneCount, final boolean auto) {
            final long f, sb, lb;
            final int cy, dc;
            try {
                f = Long.parseLong(focusMs);
                sb = Long.parseLong(shortMs);
                lb = Long.parseLong(longMs);
                cy = Integer.parseInt(cycles);
                dc = Integer.parseInt(doneCount);
            } catch (Exception e) { return; }
            runOnUiThread(new Runnable() {
                @Override public void run() { TimerService.setPlan(f, sb, lb, cy, dc, auto); }
            });
        }

        /** Length of the paused/queued block (see TimerService.setTotal). */
        @JavascriptInterface
        public void setTotal(final String totalMs) {
            long parsed;
            try { parsed = Long.parseLong(totalMs); } catch (Exception e) { parsed = 0L; }
            final long total = parsed;
            runOnUiThread(new Runnable() {
                @Override public void run() { TimerService.setTotal(total); }
            });
        }

        /** Reports which screen of the page is showing (Overview, Clock, Tasks)
         *  to Firebase Analytics. Does nothing until the app is built with
         *  google-services.json (no Firebase app configured). */
        @JavascriptInterface
        public void trackScreen(final String name) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        if (FirebaseApp.getApps(MainActivity.this).isEmpty()) return;
                        Bundle b = new Bundle();
                        b.putString(FirebaseAnalytics.Param.SCREEN_NAME, name);
                        b.putString(FirebaseAnalytics.Param.SCREEN_CLASS, "MainActivity");
                        FirebaseAnalytics.getInstance(MainActivity.this)
                                .logEvent(FirebaseAnalytics.Event.SCREEN_VIEW, b);
                    } catch (Exception ignored) {
                        // Analytics must never break the app.
                    }
                }
            });
        }

        /** One of the bundled ambient recordings (assets/sounds/NAME.mp3), as
         *  base64, or "" if there's no such file. The page is loaded from
         *  file:///android_asset, where fetch() can't read other files; this
         *  reads only that one folder, and only plain names like "rain-light.mp3". */
        @JavascriptInterface
        public String readSound(String name) {
            if (name == null || !name.matches("[a-z0-9-]{1,40}\\.mp3")) return "";
            return readAsset("sounds/" + name);
        }

        /** The same for a scene's painted pictures (assets/scenes/NAME.webp). */
        @JavascriptInterface
        public String readScene(String name) {
            if (name == null || !name.matches("[a-z0-9-]{1,40}\\.webp")) return "";
            return readAsset("scenes/" + name);
        }

        private String readAsset(String path) {
            try (java.io.InputStream in = getAssets().open(path)) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void stopTimer() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    stopService(new Intent(MainActivity.this, TimerService.class));
                }
            });
        }

        @JavascriptInterface
        public void blockDone(final String title, final String body) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    TimerService.alertFinished(MainActivity.this, title, body);
                }
            });
        }

        /** Called by the page when full screen is entered or left. */
        @JavascriptInterface
        public void setFullscreen(final boolean on) {
            runOnUiThread(new Runnable() {
                @Override public void run() { applyImmersive(on); }
            });
        }

        /** Looks for a newer build (see Updater); the answer comes to
         *  window.__update. now: even if it looked a moment ago. */
        @JavascriptInterface
        public void checkUpdate(boolean now) { updater.check(now); }

        @JavascriptInterface
        public void installUpdate() { updater.install(); }

        @JavascriptInterface
        public boolean isNative() {
            return true;
        }

        /** So the page can adopt the truth when it wakes up possibly stale
            about a Pause/Skip pressed on the notification while it wasn't
            around to hear about it. Null (as a string) if nothing is running. */
        @JavascriptInterface
        public String getServiceState() {
            return TimerService.snapshotJson();
        }
    }
}
