package com.cleantube.tv;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Updates the app from the latest GitHub release. Android only installs an update
 * signed with the same key. Before Android 12 it always asks the user to confirm on the
 * TV. From 12 on an app may update itself without asking, but installing closes the app,
 * so the update waits until the user leaves CleanTube.
 */
final class Updater {

    interface Listener {
        /** Called on any thread whenever state() changes. */
        void updateChanged(Updater u);

        /** Installs from CleanTube are not allowed yet: explain the one-time step on the TV. */
        void explainSetup(Updater u, String version);
    }

    private static final String LATEST =
            "https://api.github.com/repos/nirajrajgor/cleantube/releases/latest";
    // With "Get beta updates" on. A beta is a release marked "pre-release" on GitHub, which
    // LATEST leaves out. Its tag is a plain, higher number, like v1.11.1.
    private static final String ALL =
            "https://api.github.com/repos/nirajrajgor/cleantube/releases?per_page=20";
    private static final String ACTION_STATUS = "com.cleantube.tv.INSTALL_STATUS";

    // Before Android 12 any app on the TV can send ACTION_STATUS. Only Android's answers to our
    // own installs carry this key. It is saved, because a prompt can outlive CleanTube.
    private final String key;

    private static volatile int abandoned = -1;   // the last session we gave up ourselves

    // The Updater of the open app, for InstallResult. Only used on the main thread.
    static Updater alive;

    private final Activity activity;
    private final Listener listener;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    // Turning on "install unknown apps" makes Android close CleanTube, so the version
    // the user asked for is remembered and installed on the next start.
    private final SharedPreferences prefs;
    final String installed;

    // Guarded by this.
    private String latest = "";
    private String apkUrl = "";
    private boolean latestBeta;
    // idle, checking, uptodate, available, setup, downloading, ready, confirm, failed
    private String status = "idle";
    private int progress;
    private String error = "";
    private boolean visible = true;      // CleanTube is on the screen
    private int readyId = -1;            // downloaded session that waits for the user to leave
    private String readyVersion = "";
    private String sentVersion = "";     // version of the last session given to Android
    private String askVersion = "";      // Android wanted a confirmation after the user had left
    private String canceled = "";        // the user said no to this version since the last install()
    private boolean checkedBetas;        // the last check looked at betas too

    // Before Android 12 only. From 12 on the result goes to InstallResult.
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            try {
                if (!key.equals(i.getStringExtra("key"))) return;
            } catch (RuntimeException e) {   // another app sent something unreadable
                return;
            }
            result(i);
        }
    };

    Updater(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
        String v = "0";
        try {
            v = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0).versionName;
        } catch (Exception ignored) {}
        installed = v;
        prefs = prefs(activity);
        if (v.equals(prefs.getString("sentBeta", ""))) markBeta(v);   // that beta is installed now
        String saved = prefs.getString("key", "");
        key = saved.isEmpty() ? UUID.randomUUID().toString() : saved;
        if (saved.isEmpty()) prefs.edit().putString("key", key).commit();
        alive = this;
        if (Build.VERSION.SDK_INT < 31) activity.registerReceiver(receiver, new IntentFilter(ACTION_STATUS));
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("update", Context.MODE_PRIVATE);
    }

    void stop() {
        if (alive == this) alive = null;   // a new activity may have started already
        try {
            activity.unregisterReceiver(receiver);
        } catch (Exception ignored) {}
        worker.shutdownNow();
        int id;
        synchronized (this) {
            id = readyId;
            readyId = -1;
        }
        abandon(id);
    }

    // ---------- What Android says about an install ----------

    void result(Intent i) {
        int code = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        int session = i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        if (code == PackageInstaller.STATUS_PENDING_USER_ACTION && !isVisible()) {
            // The user left during the download, or Android 12 and up still asks, e.g. within
            // 30 seconds of the last update. Don't put the prompt over another app, and from
            // Android 10 on that is blocked. Show it when the user comes back.
            synchronized (this) {
                askVersion = sentVersion();
            }
            abandon(session);
            set("available", 0, "");
        } else if (code == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm == null) {
                set("failed", 0, "The TV did not show the install prompt");
                return;
            }
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (Build.VERSION.SDK_INT >= 31) prefs.edit().putInt("askedId", session).commit();
            if (unknownSourcesOff()) prefs.edit().putString("blocked", sentVersion()).commit();
            set("confirm", 100, "");
            activity.startActivity(confirm);
            // Android closes the app it updates and never reopens it.
            Toast.makeText(activity, "After installing, open CleanTube again", Toast.LENGTH_LONG).show();
        } else if (code == PackageInstaller.STATUS_SUCCESS) {
            set("uptodate", 0, "");
        } else if (code == PackageInstaller.STATUS_FAILURE_ABORTED
                && Build.VERSION.SDK_INT >= 31 && !canceledByUser(prefs, session)) {
            // The user canceled nothing. Android reports our own abandon() this way, and it may
            // when it blocks an update that installs without a prompt. The next start asks.
            if (session == prefs.getInt("sentId", -1)) set("available", 0, "");
        } else if (code == PackageInstaller.STATUS_FAILURE_ABORTED && session >= 0 && session == abandoned) {
            // Our own abandon() before Android 12, not the user.
        } else if (code == PackageInstaller.STATUS_FAILURE_ABORTED) {
            // Cancel means later: don't ask again until the next version.
            skip(Build.VERSION.SDK_INT < 31 ? sentVersion() : prefs.getString("sentVersion", ""));
            set("available", 0, "Install was canceled on the TV");
        } else {
            String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            set("failed", 0, msg != null ? msg : "Install failed");
        }
    }

    /** Android 12 and up: a result that arrives when CleanTube is not running. */
    static void resultWhileClosed(Context c, Intent i) {
        int code = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        int session = i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        if (code == PackageInstaller.STATUS_FAILURE_ABORTED) canceledByUser(prefs(c), session);
        // Nobody is there to answer a prompt. The next start downloads the update and asks.
        else if (code == PackageInstaller.STATUS_PENDING_USER_ACTION) abandon(c, session);
    }

    /**
     * Remembers a Cancel on Android's prompt as "not this version". Returns false when the
     * session is not the saved one, because abandon() forgets a session before it ends it, or
     * when no prompt was shown for it.
     */
    private static boolean canceledByUser(SharedPreferences prefs, int session) {
        if (session < 0 || session != prefs.getInt("sentId", -1)
                || session != prefs.getInt("askedId", -1)) return false;
        addSkipped(prefs, prefs.getString("sentVersion", ""));
        prefs.edit().remove("sentId").commit();
        return true;
    }

    // ---------- Updates without a prompt ----------

    /** True when this update can install without asking. One try per version, then ask. */
    private boolean quiet() {
        return Build.VERSION.SDK_INT >= 31 && !latest().equals(prefs.getString("quietTried", ""));
    }

    private synchronized boolean isVisible() {
        return visible;
    }

    private synchronized String sentVersion() {
        return sentVersion.isEmpty() ? latest : sentVersion;
    }

    /** CleanTube is on the screen again. */
    void entered() {
        boolean ask;
        String version;
        synchronized (this) {
            visible = true;
            // Not when the user has turned betas on or off since: that is another version.
            version = latest;
            ask = !askVersion.isEmpty() && askVersion.equals(version);
            askVersion = "";
        }
        // Back from the one-time setup, and Android did not close CleanTube for it: go on.
        boolean setUp = status().equals("setup") && allowed()
                && version.equals(prefs.getString("pending", ""));
        if (ask || setUp) install(setUp, version);
    }

    /** The user left CleanTube, so a waiting update can close it now. */
    void left() {
        synchronized (this) {
            visible = false;
        }
        installReady();
    }

    private void installReady() {
        int id;
        String version;
        synchronized (this) {
            if (visible || readyId < 0) return;
            id = readyId;
            version = readyVersion;
            readyId = -1;
        }
        try (PackageInstaller.Session s =
                     activity.getPackageManager().getPackageInstaller().openSession(id)) {
            commit(s, id, version);
        } catch (Exception e) {
            abandon(id);
            set("available", 0, "");
        }
    }

    private void commit(PackageInstaller.Session s, int id, String version) {
        synchronized (this) {
            sentVersion = version;
        }
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        Intent result = new Intent(ACTION_STATUS).setPackage(activity.getPackageName())
                .putExtra("key", key);
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= PendingIntent.FLAG_MUTABLE;   // Android fills in the result
            result = new Intent(activity, InstallResult.class);
            // Written to disk first: Android may close CleanTube before the result comes.
            prefs.edit().putInt("sentId", id).putString("sentVersion", version)
                    .putLong("sentAt", System.currentTimeMillis()).commit();
        }
        s.commit(PendingIntent.getBroadcast(activity, id, result, flags).getIntentSender());
    }

    /**
     * Gives up the waiting update when the latest release is no longer that version, or its
     * APK was taken down.
     * Returns true when it did.
     */
    private boolean dropOutdated() {
        int id;
        synchronized (this) {
            if (readyId < 0 || (readyVersion.equals(latest) && !apkUrl.isEmpty())) return false;
            id = readyId;
            readyId = -1;
        }
        abandon(id);
        return true;
    }

    /**
     * Removes updates that stayed behind: ones that waited when Android closed CleanTube, and
     * ones Android refused after the user had left. A recent one may still be installing.
     */
    private void dropLeftovers() {
        if (Build.VERSION.SDK_INT < 31) return;   // nothing waits there
        try {
            int recent = recentlySent();
            for (PackageInstaller.SessionInfo s
                    : activity.getPackageManager().getPackageInstaller().getMySessions()) {
                if (s.getSessionId() != recent) abandon(s.getSessionId());
            }
        } catch (Exception ignored) {}
    }

    /** The session given to Android in the last minute, or -1. */
    private int recentlySent() {
        // Android gives no usable time for a session it is installing, so use our own.
        // Below 0 the clock was set back: treat it as old, or it could stay forever.
        long age = System.currentTimeMillis() - prefs.getLong("sentAt", 0);
        return age >= 0 && age < 60 * 1000L ? prefs.getInt("sentId", -1) : -1;
    }

    /**
     * True while Android installs this version without a prompt, for a user who left and came
     * straight back. Installing it again would only show a prompt that closes by itself.
     */
    private boolean installing(String version) {
        if (Build.VERSION.SDK_INT < 31 || !version.equals(prefs.getString("sentVersion", ""))) return false;
        int id = recentlySent();
        return id >= 0 && id != prefs.getInt("askedId", -1)
                && activity.getPackageManager().getPackageInstaller().getSessionInfo(id) != null;
    }

    private void abandon(int id) {
        abandon(activity, id);
    }

    private static void abandon(Context c, int id) {
        if (id < 0) return;
        abandoned = id;
        // Forget it first, so the cancel Android reports for it is not taken for the user's.
        SharedPreferences prefs = prefs(c);
        if (id == prefs.getInt("sentId", -1)) prefs.edit().remove("sentId").commit();
        try {
            c.getPackageManager().getPackageInstaller().abandonSession(id);
        } catch (Exception ignored) {}
    }

    synchronized JSONObject state() {
        try {
            return new JSONObject().put("installed", installed).put("latest", latest)
                    .put("status", status).put("progress", progress).put("error", error)
                    .put("quiet", quiet()).put("beta", beta()).put("latestBeta", latestBeta)
                    .put("installedBeta", installed.equals(prefs.getString("betaVersion", "")));
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    synchronized String latest() {
        return latest;
    }

    private boolean beta() {
        return prefs.getBoolean("beta", false);
    }

    /** The "Get beta updates" switch. Turning it off gives up a beta that is not installed yet. */
    void setBeta(boolean on) {
        boolean drop;
        synchronized (this) {   // so a check can't slip in a result for the old choice
            if (on == beta()) return;
            prefs.edit().putBoolean("beta", on).commit();
            drop = !on && latestBeta;
            if (drop) {
                latest = "";
                apkUrl = "";
                latestBeta = false;
            }
        }
        // It never got its try without a prompt, so it keeps that for when betas are on again.
        if (drop && dropOutdated()) prefs.edit().remove("quietTried").commit();
        // Behind a check or download that is still running with the old choice.
        run(() -> check(false));
    }

    private void run(Runnable work) {
        try {
            worker.execute(work);
        } catch (RejectedExecutionException ignored) {}   // CleanTube is closing
    }

    // Every version the user said no to, with spaces between. A no to a beta must not undo an
    // earlier no to the full version. 1.10 saved a single version here, which reads the same.
    private static boolean isSkipped(SharedPreferences prefs, String version) {
        return (" " + prefs.getString("skipped", "") + " ").contains(" " + version + " ");
    }

    private static synchronized void addSkipped(SharedPreferences prefs, String version) {
        if (version.isEmpty() || isSkipped(prefs, version)) return;
        prefs.edit().putString("skipped", (prefs.getString("skipped", "") + " " + version).trim()).commit();
    }

    /** The user chose Later or Cancel: no automatic prompt again until the next version. */
    void skip(String version) {
        addSkipped(prefs, version);
        // The phone may have downloaded the same version again while the question was open.
        int id = -1;
        synchronized (this) {
            canceled = version;
            if (readyId >= 0 && readyVersion.equals(version)) {
                id = readyId;
                readyId = -1;
            }
        }
        abandon(id);
        if (status().equals("setup") && version.equals(latest())) set("available", 0, "");
    }

    private synchronized String status() {
        return status;
    }

    private void set(String status, int progress, String error) {
        synchronized (this) {
            // The beta this was about is gone, because the user turned betas off.
            if (status.equals("available") && compare(latest, installed) <= 0) {
                status = "uptodate";
                error = "";
            }
            this.status = status;
            this.progress = progress;
            this.error = error;
        }
        listener.updateChanged(this);   // outside the lock, the listener may take its own
    }

    private synchronized boolean busy() {
        return status.equals("checking") || status.equals("downloading");
    }

    /** Moves to a busy status unless already busy, in one step, so two taps can't both start. */
    private boolean start(String busyStatus) {
        synchronized (this) {
            if (busy()) return false;
            status = busyStatus;
            progress = 0;
            error = "";
        }
        listener.updateChanged(this);
        return true;
    }

    /**
     * Asks GitHub for the latest release. Runs in the background.
     * auto: on app start. A new version is then downloaded, and installs when the user leaves
     * or goes straight to Android's install prompt, unless the user skipped it. The phone's
     * "Check now" only reports, or replaces a waiting update with a newer one.
     */
    void check(final boolean auto) {
        if (!start("checking")) return;
        run(() -> {
            if (auto) dropLeftovers();
            try {
                boolean betas = beta();
                HttpURLConnection c = open(betas ? ALL : LATEST);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                if (c.getResponseCode() != 200) throw new IOException("GitHub answered " + c.getResponseCode());
                JSONObject r;
                try (InputStream in = c.getInputStream()) {
                    String body = new String(MainActivity.readAll(in), "UTF-8");
                    r = betas ? highest(new JSONArray(body)) : new JSONObject(body);
                }
                String tag = version(r), url = apk(r);
                boolean isBeta = r.optBoolean("prerelease");
                if (tag.isEmpty() || (isBeta && !betas)) throw new IOException("Not a full release");
                // A beta that worked can become the full release without a new number.
                if (tag.equals(installed)) markBeta(isBeta ? tag : "");
                if (worker.isShutdown()) return;   // CleanTube was closed meanwhile
                boolean switched, stale;
                boolean newer = !url.isEmpty() && compare(tag, installed) > 0;
                synchronized (this) {
                    stale = betas != beta();
                    switched = betas != checkedBetas;
                    if (!stale) {
                        checkedBetas = betas;
                        latest = tag;
                        apkUrl = url;
                        latestBeta = isBeta;
                    }
                }
                if (stale) {   // the switch changed during this check, and its own check comes next
                    set("idle", 0, "");
                    return;
                }
                // Turning betas on or off only offers what is new there. The next start gets it.
                boolean dropped = dropOutdated();
                // It never got its try without a prompt, so it keeps that in case it comes back.
                if (dropped) prefs.edit().remove("quietTried").commit();
                boolean replace = dropped && !switched;
                boolean resume = tag.equals(prefs.getString("pending", "")) && allowed();
                boolean skipped = isSkipped(prefs, tag)
                        || (unknownSourcesOff() && tag.equals(prefs.getString("blocked", "")));
                if ("confirm".equals(status())) {
                    // Android's prompt for the last install opened during this check.
                } else if (newer && installing(tag)) {
                    set("ready", 0, "");
                } else if (newer && (resume || ((auto || replace) && !skipped))) {
                    synchronized (this) {
                        status = "idle";   // not busy, so install() goes ahead
                    }
                    install(resume, tag);
                } else if (isReady()) {
                    set("ready", 0, "");
                } else {
                    set(newer ? "available" : "uptodate", 0, "");
                }
            } catch (Exception e) {
                set("failed", 0, "Could not check for updates");
            }
        });
    }

    private static String version(JSONObject release) {
        return release.optString("tag_name").replaceFirst("^[vV]", "");
    }

    private static String apk(JSONObject release) {
        String url = "";
        JSONArray assets = release.optJSONArray("assets");
        for (int i = 0; assets != null && i < assets.length(); i++) {
            JSONObject a = assets.optJSONObject(i);
            if (a != null && a.optString("name").endsWith(".apk")) url = a.optString("browser_download_url");
        }
        return url;
    }

    /** The release with the highest version that has an APK. GitHub sorts them by date. */
    private static JSONObject highest(JSONArray releases) throws IOException {
        JSONObject best = null;
        for (int i = 0; i < releases.length(); i++) {
            JSONObject r = releases.optJSONObject(i);
            if (r == null || r.optBoolean("draft") || apk(r).isEmpty() || version(r).isEmpty()) continue;
            // An odd tag must not make a beta win. Full releases take any tag, as in LATEST.
            if (r.optBoolean("prerelease") && !version(r).matches("\\d+(\\.\\d+)*")) continue;
            if (best == null || compare(version(r), version(best)) > 0) best = r;
        }
        if (best == null) throw new IOException("No release");
        return best;
    }

    /** Remembers that the installed version is a beta, so the phone can say so. */
    private void markBeta(String version) {
        prefs.edit().putString("betaVersion", version).remove("sentBeta").commit();
    }

    /** Downloads the update and hands it to Android, now or when the user leaves. */
    void install() {
        install(false, latest());
    }

    /**
     * Does nothing when another version was selected since the caller looked.
     * setupSeen: the user already read the one-time setup steps.
     */
    void install(boolean setupSeen, String expected) {
        final String url, version;
        final boolean isBeta;
        synchronized (this) {
            if (busy() || apkUrl.isEmpty() || compare(latest, installed) <= 0
                    || !latest.equals(expected)) return;
            canceled = "";
            url = apkUrl;
            version = latest;
            isBeta = latestBeta;
        }
        if (isReady()) {   // already downloaded
            set("ready", 0, "");
            return;
        }
        prefs.edit().remove("pending").apply();
        if (!allowed()) {
            if (!setupSeen) {
                set("setup", 0, "");
                listener.explainSetup(this, version);
                return;
            }
            try {
                prefs.edit().putString("pending", version).commit();   // before Android closes the app
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())));
                set("setup", 0, "");
                return;
            } catch (Exception e) {
                // No such screen on this TV: Android's own install prompt links to it instead.
                prefs.edit().remove("pending").apply();
            }
        }
        if (start("downloading")) run(() -> download(url, version, isBeta));
    }

    private synchronized boolean isCanceled(String version) {
        return version.equals(canceled);
    }

    private synchronized boolean isReady() {
        return readyId >= 0 && readyVersion.equals(latest);
    }

    /**
     * Android 7 blocks the install while "Unknown sources" is off, and never reports that the
     * user closed its message. So that message shows once per version until it is turned on.
     */
    private boolean unknownSourcesOff() {
        return Build.VERSION.SDK_INT < 26 && Settings.Secure.getInt(activity.getContentResolver(),
                Settings.Secure.INSTALL_NON_MARKET_APPS, 1) == 0;
    }

    private boolean allowed() {
        return Build.VERSION.SDK_INT < 26 || activity.getPackageManager().canRequestPackageInstalls();
    }

    private void download(String url, String version, boolean isBeta) {
        PackageInstaller pi = activity.getPackageManager().getPackageInstaller();
        int id = -1;
        // Not when Android has to ask for installs from CleanTube first: that needs the screen.
        boolean quiet = quiet() && allowed();
        try {
            HttpURLConnection c = open(url);
            if (c.getResponseCode() != 200) throw new IOException("Download failed");
            long size = c.getContentLengthLong();
            PackageInstaller.SessionParams p =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            p.setAppPackageName(activity.getPackageName());
            if (quiet) p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
            id = pi.createSession(p);
            try (PackageInstaller.Session s = pi.openSession(id)) {
                try (InputStream in = c.getInputStream();
                     OutputStream out = s.openWrite("update.apk", 0, size)) {
                    byte[] buf = new byte[16384];
                    long done = 0;
                    int last = -1, n;
                    while (!(isBeta && !beta()) && (n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done += n;
                        int pct = size > 0 ? (int) (done * 100 / size) : 0;
                        if (pct / 10 != last / 10) {   // tell phones every 10%, not every block
                            last = pct;
                            set("downloading", pct, "");
                        }
                    }
                    s.fsync(out);
                }
                if (isBeta && !beta()) {   // turned off during the download
                    abandon(id);
                    set("idle", 0, "");
                    check(false);
                    return;
                }
                if (isCanceled(version)) {   // canceled during the download
                    abandon(id);
                    set("available", 0, "");
                    return;
                }
                if (isBeta) prefs.edit().putString("sentBeta", version).commit();
                if (!quiet) commit(s, id, version);
            }
            if (quiet) {
                int old;
                synchronized (this) {
                    old = readyId;
                    readyId = id;
                    readyVersion = version;
                }
                abandon(old);
                if (isCanceled(version)) {   // in this very moment
                    skip(version);
                    set("available", 0, "");
                    return;
                }
                // If the next start still finds the old version, ask then. Saved now and not
                // when the user leaves: a TV that loses its power never reports that.
                prefs.edit().putString("quietTried", version).commit();
                set("ready", 0, "");
                installReady();   // the user may have left during the download
            }
        } catch (Exception e) {
            abandon(id);
            set("failed", 0, "Download failed, try again");
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "CleanTube");
        return c;
    }

    /** Compares versions like "1.10" and "1.9" by number, part by part. */
    static int compare(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? num(x[i]) : 0, q = i < y.length ? num(y[i]) : 0;
            if (p != q) return p < q ? -1 : 1;
        }
        return 0;
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.replaceAll("\\D.*$", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
