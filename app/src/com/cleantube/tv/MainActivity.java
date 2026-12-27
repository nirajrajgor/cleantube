package com.cleantube.tv;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CleanTube: YouTube's own TV interface (youtube.com/tv) in a full-screen web view,
 * with a small script that removes ads. Nothing else.
 */
public class MainActivity extends Activity implements PhoneRemote.Player, Updater.Listener {

    private static final String HOME = "https://www.youtube.com/tv";
    private static final int MIC_REQUEST = 1;
    /** Away from the screen this long, the page is replaced on return instead of resumed. */
    private static final long STALE_MS = 30 * 60 * 1000L;

    WebView web;
    String script;
    String userAgent;
    PermissionRequest pendingMic;
    Mic mic;
    final String micKey = UUID.randomUUID().toString();   // only our script on the page knows it
    private boolean stopped;   // not on the screen, so nothing may start recording
    int micAsked;          // recording that waits for Android's microphone question, 0 for none
    /** True once YouTube's TV page has loaded (not offline/error/loading). */
    volatile boolean pageReady;
    PhoneRemote remote;
    Updater updater;
    TextView badge;
    boolean onWatchPage;
    boolean roomForQr;     // the page has nothing of its own in the corner, such as a sign-in code
    String ip;             // the TV's Wi-Fi address, looked up on start and resume
    boolean backPressed;   // saw the Back press, so its release is ours
    long pausedAt;         // when we left the screen (elapsedRealtime), 0 while on it
    boolean freshStart;    // restarting to drop an old page, so don't save it
    String webViewVersion = "";    // "138", or "" when unknown
    volatile JSONObject media;     // what the web view can play, null until the page has said

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);

        script = readAsset("inject.js").replace("@MIC_KEY@", micKey);
        userAgent = buildUserAgent();
        Matcher chrome = Pattern.compile("Chrome/(\\d+)").matcher(WebSettings.getDefaultUserAgent(this));
        if (chrome.find()) webViewVersion = chrome.group(1);

        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);

        // The phone remote's QR code and address, in a corner of the screen while browsing (not watching).
        badge = new TextView(this);
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(14);
        badge.setGravity(Gravity.CENTER_VERTICAL);
        badge.setCompoundDrawablePadding(dp(12));
        badge.setVisibility(android.view.View.GONE);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END);
        lp.setMargins(0, 0, dp(32), dp(24));
        FrameLayout root = new FrameLayout(this);
        root.addView(web);
        root.addView(badge, lp);
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUserAgentString(userAgent);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(web, true);

        mic = new Mic(getApplicationContext(), new Mic.Listener() {
            @Override
            public void started(int id) {
                runOnUiThread(() -> micCall("started(" + id + ")"));
            }

            @Override
            public void ready(int id) {
                runOnUiThread(() -> micCall("ready(" + id + ")"));
            }

            @Override
            public void sound(int id, String pcm) {
                runOnUiThread(() -> micCall("sound(" + id + ",'" + pcm + "')"));
            }

            @Override
            public void failed(int id) {
                runOnUiThread(() -> micCall("failed(" + id + ",'NotReadableError')"));
            }
        });
        web.addJavascriptInterface(new Bridge(this), "CleanTubeNative");
        web.setWebViewClient(new Client(this));
        web.setWebChromeClient(new Chrome(this));

        if (state == null || web.restoreState(state) == null) web.loadUrl(HOME);
        web.requestFocus();

        updater = new Updater(this, this);
        remote = new PhoneRemote(this, this, updater, readAsset("remote.html"));
        remote.start();
        updater.check(true);
    }

    // ---------- Updates ----------

    @Override
    public void updateChanged(Updater u) {
        if (remote != null) remote.refresh();
    }

    @Override
    public void explainSetup(Updater u, String version) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;   // a slow check can end after Back
            AlertDialog d = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("CleanTube " + version + " is ready")
                    .setMessage("Before the first update, Android needs a one-time OK:\n\n"
                            + "1. On the next screen, turn on CleanTube\n"
                            + (Build.VERSION.SDK_INT >= 31
                            ? "2. Press Back. If CleanTube closed, open it again.\n\n"
                            + "The update installs when you leave CleanTube. Later updates need no steps."
                            : "2. Press Back\n"
                            + "3. Press Install\n"
                            + "4. CleanTube closes. Open it again.\n\n"
                            + "Later updates only need steps 3 and 4."))
                    .setPositiveButton("Set up", (x, w) -> u.install(true, version))
                    .setNegativeButton("Later", (x, w) -> u.skip(version))
                    .setOnCancelListener(x -> u.skip(version))
                    .setOnDismissListener(x -> {
                        if (web != null) web.requestFocus();
                    })
                    .create();
            d.show();
            d.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus();
        });
    }

    // ---------- Phone remote ----------

    @Override
    public void playVideo(final String id, final int from) {
        // id is checked to be 11 safe characters before it gets here.
        runOnUiThread(() -> {
            if (web == null) return;
            if (pageReady) remoteCall("play('" + id + "'," + from + ")");
            else web.loadUrl(HOME + "#/watch?v=" + id + (from > 0 ? "&t=" + from : ""));
        });
    }

    @Override
    public void pauseVideo(final boolean pause) {
        runOnUiThread(() -> remoteCall(pause ? "pause()" : "resume()"));
    }

    @Override
    public void seekVideo(final double seconds) {
        runOnUiThread(() -> remoteCall("seek(" + seconds + ")"));
    }

    /** Runs a playback call from inject.js on the TV page. UI thread only. */
    private void remoteCall(String call) {
        if (web != null) web.evaluateJavascript("window.__ctRemote&&__ctRemote." + call, null);
    }

    @Override
    public void remoteReady() {
        runOnUiThread(() -> {
            ip = localIp();
            updateBadge();
        });
    }

    /**
     * For the "About this TV" card. People paste it into public issues, so it must never
     * hold anything personal, such as the TV's own name ("Sam's TV") or its address.
     */
    @Override
    public JSONObject device() throws JSONException {
        String tv = Build.MODEL.toLowerCase(Locale.ROOT).startsWith(Build.MANUFACTURER.toLowerCase(Locale.ROOT))
                ? Build.MODEL : Build.MANUFACTURER + " " + Build.MODEL;
        boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        return new JSONObject().put("tv", tv).put("system", systemName())
                .put("webView", webViewVersion).put("mic", mic).put("media", media);
    }

    private String systemName() {
        if (!getPackageManager().hasSystemFeature("amazon.hardware.fire_tv")) {
            return "Android " + Build.VERSION.RELEASE;
        }
        // Fire OS has no public version call. Each version is built on one Android version.
        switch (Build.VERSION.SDK_INT) {
            case 25: return "Fire OS 6";
            case 28: return "Fire OS 7";
            case 30: return "Fire OS 8";
            case 34: return "Fire OS 14";
            default: return "Fire OS on Android " + Build.VERSION.RELEASE;
        }
    }

    void updateBadge() {
        boolean show = remote != null && remote.port > 0 && ip != null && !onWatchPage;
        if (show) {
            String address = ip + ":" + remote.port;
            String label = "Phone remote" + (roomForQr ? "\n" : ": ") + address;
            if (!label.contentEquals(badge.getText())) {
                badge.setText(label);
                // Whole pixels per module keep the edges sharp for the phone's camera.
                BitmapDrawable qr = roomForQr
                        ? new BitmapDrawable(getResources(), QrCode.bitmap("HTTP://" + address, dp(5) / 2)) : null;
                badge.setCompoundDrawablesWithIntrinsicBounds(qr, null, null, null);
                // Solid behind the QR code: videos showing through distract the phone's camera.
                badge.setBackgroundColor(roomForQr ? Color.BLACK : 0xCC000000);
                if (roomForQr) badge.setPadding(dp(4), dp(4), dp(14), dp(4));
                else badge.setPadding(dp(16), dp(8), dp(16), dp(8));
            }
        }
        badge.setVisibility(show ? android.view.View.VISIBLE : android.view.View.GONE);
    }

    /** The TV's address on the home network, e.g. 192.168.0.3. Needs no extra permission. */
    static String localIp() {
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback()) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // Pretend to be a Cobalt TV app, the same way VacuumTube does on desktop.
    private static String buildUserAgent() {
        String abi = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "arm64-v8a";
        String chip = abi.startsWith("arm64") ? "arm64" : abi.startsWith("x86_64") ? "x8664"
                : abi.startsWith("x86") ? "x86" : "arm";
        String os = abi.startsWith("x86") ? "X11; Linux x86_64" : "X11; Linux aarch64";
        int year = Calendar.getInstance().get(Calendar.YEAR);
        return "Mozilla/5.0 (" + os + ") Cobalt/27.lts.3.1040976-gold (unlike Gecko) "
                + "v8/13.8.258.54-jit gles Starboard/18, CleanTube_DESKTOP_" + chip + "_" + year
                + "/1.0 (CleanTube, Linux) com.cleantube.tv/1.0";
    }

    // ---------- Remote control ----------

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            // A release without its press belongs to another screen, like the Back that
            // left Android's settings and reopened CleanTube. Ignore it.
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) backPressed = true;
            else if (e.getAction() == KeyEvent.ACTION_UP && !backPressed) return true;
            if (e.getAction() == KeyEvent.ACTION_UP) backPressed = false;
            // Fallback 1: YouTube isn't showing (offline page, still loading) -> Back closes the app.
            if (!pageReady) {
                if (e.getAction() == KeyEvent.ACTION_UP) finish();
                return true;
            }
            // Fallback 2: holding Back for 1.5 seconds always closes the app.
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getEventTime() - e.getDownTime() >= 1500) {
                finish();
                return true;
            }
            // Normal case: YouTube's TV page treats Escape as "Back". Its own menu handles exiting.
            KeyEvent esc = new KeyEvent(e.getDownTime(), e.getEventTime(), e.getAction(),
                    KeyEvent.KEYCODE_ESCAPE, e.getRepeatCount(), e.getMetaState());
            if (!web.hasFocus()) web.requestFocus();
            web.dispatchKeyEvent(esc);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    // ---------- Lifecycle ----------

    @Override
    protected void onPause() {
        super.onPause();
        if (remote != null) remote.onAppPaused();
        // Android's microphone question also pauses us. Pausing the page then makes YouTube
        // close its listening screen, while the microphone still opens and stays on.
        if (pendingMic == null && micAsked == 0) web.onPause();
        CookieManager.getInstance().flush();
        pausedAt = SystemClock.elapsedRealtime();
    }

    @Override
    protected void onStart() {
        super.onStart();
        stopped = false;
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopped = true;
        // YouTube would wait for this recording when the user comes back.
        int listening = mic.stop();
        if (listening != 0) micCall("failed(" + listening + ",'AbortError')");
        web.onPause();   // left the app while the microphone question was open
        // A fresh start after a long break also stops us, but the user is coming back.
        if (updater != null && !isChangingConfigurations()) updater.left();
    }

    @Override
    protected void onResume() {
        super.onResume();
        long away = pausedAt == 0 ? 0 : SystemClock.elapsedRealtime() - pausedAt;
        pausedAt = 0;
        if (away >= STALE_MS) {
            // YouTube's page hangs when it is resumed after hours in the background, like
            // the first open after the TV slept overnight. Start over with a new web view,
            // the same as closing the app and opening it again.
            freshStart = true;
            web.setVisibility(android.view.View.INVISIBLE);
            recreate();
            return;
        }
        web.onResume();
        remoteCall("sync()");   // the video may have gone on or stopped while we were away
        ip = localIp();   // the TV may have joined another network meanwhile
        updateBadge();
        if (remote != null) remote.refresh();   // the microphone may have been allowed in Settings
        if (updater != null) updater.entered();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (!freshStart) web.saveState(out);
    }

    @Override
    protected void onDestroy() {
        mic.stop();
        if (remote != null) remote.stop();
        if (updater != null) updater.stop();
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    // ---------- Bridge used by inject.js ----------

    static final class Bridge {
        final MainActivity a;
        Bridge(MainActivity a) { this.a = a; }

        @JavascriptInterface
        public void setPlaying(final boolean playing) {
            a.runOnUiThread(() -> {
                if (playing) a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        /** The watch page's video started, paused, buffered or jumped. */
        @JavascriptInterface
        public void progress(double pos, double dur, boolean paused, boolean advancing, double rate) {
            if (a.remote != null) a.remote.onProgress(pos, dur, paused, advancing, rate);
        }

        /**
         * What the web view can play. vp9 and av1 are the tallest frame it decodes in
         * hardware, 0 for none. channels is how many it can output, and dolby is 1 or 0.
         * -1 anywhere means it didn't say.
         */
        @JavascriptInterface
        public void mediaSupport(int vp9, int av1, int channels, int dolby) {
            try {
                a.media = new JSONObject().put("vp9", vp9).put("av1", av1)
                        .put("channels", channels).put("dolby", dolby);
            } catch (JSONException e) {
                return;
            }
            if (a.remote != null) a.remote.refresh();
        }

        /**
         * YouTube's voice search wants to listen. The answer goes to __ctMic in inject.js.
         * Every frame on the page can call this, such as an ad, so it takes the key.
         */
        @JavascriptInterface
        public void micStart(String key, final int id) {
            if (a.micKey.equals(key)) a.runOnUiThread(() -> a.startMic(id));
        }

        @JavascriptInterface
        public void micStop(String key, final int id) {
            if (a.micKey.equals(key)) a.runOnUiThread(() -> a.mic.stop(id));
        }

        /** A video finished playing. Returns the next queued video to open, or "". */
        @JavascriptInterface
        public String videoEnded(String id) {
            return a.remote != null && id != null ? a.remote.onEnded(id) : "";
        }

        /** Whether the page on screen has room for the phone remote's QR code. */
        @JavascriptInterface
        public void roomForQr(boolean room) {
            a.runOnUiThread(() -> {
                a.roomForQr = room;
                a.updateBadge();
            });
        }

        /**
         * The TV page changed; id is the video being watched, or "" when not on a watch page.
         * Returns a queued video for the page to open instead, or "".
         */
        @JavascriptInterface
        public String watching(String id) {
            final boolean watch = id != null && !id.isEmpty();
            a.runOnUiThread(() -> {
                if (a.onWatchPage == watch) return;
                a.onWatchPage = watch;
                a.updateBadge();
            });
            return a.remote != null && id != null ? a.remote.onWatching(id) : "";
        }

        @JavascriptInterface
        public void exitApp() {
            a.runOnUiThread(a::finish);
        }

        /** fps > 0: match the TV to this frame rate. fps <= 0: back to the TV's own setting. */
        @JavascriptInterface
        public void matchFrameRate(final float fps) {
            a.runOnUiThread(() -> a.matchFrameRate(fps));
        }
    }

    // ---------- Frame-rate matching ----------
    // A 24 fps video on a 60 Hz screen shows frames for uneven times (3 refreshes, then 2),
    // so slow pans judder. Switching the TV to a rate the video divides into evenly fixes it.
    // Uses Display.Mode (Android 6+), so it works on every device this app supports.

    void matchFrameRate(float fps) {
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        int want = fps > 0 ? pickMode(fps, lp.preferredDisplayModeId) : 0;
        if (lp.preferredDisplayModeId == want) return;
        lp.preferredDisplayModeId = want;   // 0 = no preference, the TV's normal mode
        getWindow().setAttributes(lp);
    }

    /** Returns the display mode to ask for; current = the mode we asked for last (0 = none). */
    private int pickMode(float fps, int current) {
        Display display = getWindowManager().getDefaultDisplay();
        Display.Mode[] modes = display.getSupportedModes();
        Display.Mode active = display.getMode();
        for (Display.Mode m : modes) if (m.getModeId() == current) active = m;

        // Already a good fit (e.g. 30 fps on 60 Hz): don't switch, a switch blanks the screen.
        if (frameError(active.getRefreshRate(), fps) < 0.0015f) return current;

        int best = 0;
        float bestError = 0.0015f;   // 0.15%: treats 23.976 and 24 as the same rate
        for (Display.Mode m : modes) {
            if (m.getPhysicalWidth() != active.getPhysicalWidth()
                    || m.getPhysicalHeight() != active.getPhysicalHeight()) continue;
            float err = frameError(m.getRefreshRate(), fps);
            if (err < bestError) {
                bestError = err;
                best = m.getModeId();
            }
        }
        return best;   // 0 when the TV has no matching mode: stay on its normal mode
    }

    /** How far the refresh rate is from a whole multiple of fps, as a fraction of the rate. */
    private static float frameError(float hz, float fps) {
        int k = Math.round(hz / fps);
        return k < 1 ? 1f : Math.abs(hz - k * fps) / hz;
    }

    // ---------- Page loading ----------

    static boolean isYouTube(String host) {
        if (host == null) return false;
        host = host.toLowerCase(Locale.ROOT);
        return host.equals("youtube.com") || host.endsWith(".youtube.com");
    }

    private static boolean isYouTubeOrGoogle(String host) {
        if (host == null) return false;
        host = host.toLowerCase(Locale.ROOT);
        String[] ok = {"youtube.com", "google.com", "googlevideo.com", "ytimg.com",
                "gstatic.com", "googleusercontent.com", "youtube-nocookie.com"};
        for (String d : ok) if (host.equals(d) || host.endsWith("." + d)) return true;
        return false;
    }

    static final class Client extends WebViewClient {
        final MainActivity a;
        Client(MainActivity a) { this.a = a; }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
            // Stay inside YouTube/Google; ignore links anywhere else.
            return !isYouTubeOrGoogle(req.getUrl().getHost());
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            if (req.isForMainFrame() && "GET".equalsIgnoreCase(req.getMethod())
                    && "www.youtube.com".equalsIgnoreCase(u.getHost())
                    && u.getPath() != null && u.getPath().startsWith("/tv")) {
                try {
                    return a.loadWithScript(req);
                } catch (Exception ignored) {
                    // Fall back to a normal load; onPageStarted still injects the script.
                }
            }
            return null;
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            a.pageReady = false;
            a.mic.stop();   // whoever listened, or asked to, is gone
            a.micAsked = 0;
            // Backup path in case the page didn't come through loadWithScript().
            if (isYouTube(Uri.parse(url).getHost())) view.evaluateJavascript(a.script, null);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            Uri u = Uri.parse(url);
            a.pageReady = "www.youtube.com".equalsIgnoreCase(u.getHost())
                    && u.getPath() != null && u.getPath().startsWith("/tv");
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
            if (req.isForMainFrame()) a.showOffline(view);
        }
    }

    /**
     * Download YouTube's TV page ourselves so our script is the first thing in it.
     * Returns null only when the response isn't a web page (the web view then loads it itself).
     */
    WebResourceResponse loadWithScript(WebResourceRequest req) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {   // one quick retry on a network hiccup
            try {
                return fetchOnce(req);
            } catch (IOException e) {
                last = e;
            }
        }
        throw last;
    }

    private WebResourceResponse fetchOnce(WebResourceRequest req) throws IOException {
        String url = req.getUrl().toString();
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        for (Map.Entry<String, String> h : req.getRequestHeaders().entrySet()) {
            String k = h.getKey();
            if (k.equalsIgnoreCase("Accept-Encoding") || k.equalsIgnoreCase("Cookie")) continue;
            c.setRequestProperty(k, h.getValue());
        }
        c.setRequestProperty("User-Agent", userAgent);
        CookieManager cm = CookieManager.getInstance();
        String cookie = cm.getCookie(url);
        if (cookie != null) c.setRequestProperty("Cookie", cookie);

        try {
            int code = c.getResponseCode();
            Map<String, List<String>> headers = c.getHeaderFields();
            for (Map.Entry<String, List<String>> h : headers.entrySet()) {
                if (h.getKey() != null && h.getKey().equalsIgnoreCase("Set-Cookie")) {
                    for (String v : h.getValue()) cm.setCookie(url, v);
                }
            }

            // Redirect: hand the web view a tiny page that navigates to the new address.
            // That navigation comes back through here, so the script still goes in first.
            if (code >= 300 && code < 400) {
                String location = c.getHeaderField("Location");
                if (location == null) return null;
                String target = new URL(new URL(url), location).toString();
                return htmlResponse(200, "OK", redirectPage(target), new HashMap<String, String>());
            }

            String type = c.getContentType();
            if (type == null || !type.toLowerCase(Locale.ROOT).contains("text/html")) return null;

            Charset cs = Charset.forName("UTF-8");
            int i = type.toLowerCase(Locale.ROOT).indexOf("charset=");
            if (i >= 0) {
                try { cs = Charset.forName(type.substring(i + 8).replace("\"", "").trim()); }
                catch (Exception ignored) {}
            }

            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String html = in == null ? "" : new String(readAll(in), cs);
            if (in != null) in.close();

            Map<String, String> out = new HashMap<>();
            for (Map.Entry<String, List<String>> h : headers.entrySet()) {
                String k = h.getKey();
                if (k == null || h.getValue().isEmpty()) continue;
                String lk = k.toLowerCase(Locale.ROOT);
                if (lk.startsWith("content-security-policy") || lk.equals("content-length")
                        || lk.equals("content-encoding") || lk.equals("transfer-encoding")
                        || lk.equals("set-cookie") || lk.equals("content-type")) continue;
                out.put(k, h.getValue().get(0));
            }
            // The web view only accepts 1xx/2xx/4xx/5xx codes here.
            int status = (code >= 200 && code < 300) || code >= 400 ? code : 200;
            String reason = c.getResponseMessage();
            if (reason == null || reason.isEmpty()) reason = status < 400 ? "OK" : "Error";
            return new WebResourceResponse("text/html", cs.name(), status, reason, out,
                    new ByteArrayInputStream(HtmlInjector.inject(html, script).getBytes(cs)));
        } finally {
            c.disconnect();
        }
    }

    static String redirectPage(String target) {
        String js = target.replace("\\", "\\\\").replace("'", "\\'")
                .replace("<", "\\u003c").replace(">", "\\u003e");
        return "<!doctype html><html><head><script>location.replace('" + js + "');</script>"
                + "</head><body style='background:#000'></body></html>";
    }

    private static WebResourceResponse htmlResponse(int code, String reason, String html,
                                                    Map<String, String> headers) {
        return new WebResourceResponse("text/html", "UTF-8", code, reason, headers,
                new ByteArrayInputStream(html.getBytes(Charset.forName("UTF-8"))));
    }

    void showOffline(WebView view) {
        pageReady = false;
        String page = "<html><body style='background:#000;color:#ddd;font-family:sans-serif;"
                + "display:flex;align-items:center;justify-content:center;height:100vh;margin:0'>"
                + "<div style='text-align:center'><h2>Can't reach YouTube</h2>"
                + "<p>Check the TV's internet, then press OK to try again.</p>"
                + "<button autofocus onclick=\"location.href='" + HOME + "'\" "
                + "style='font-size:22px;padding:12px 32px'>Try again</button></div></body></html>";
        view.loadDataWithBaseURL("https://www.youtube.com/", page, "text/html", "UTF-8", HOME);
    }

    // ---------- Video poster, microphone (voice search), protected video ----------

    static final class Chrome extends WebChromeClient {
        final MainActivity a;
        Chrome(MainActivity a) { this.a = a; }

        @Override
        public Bitmap getDefaultVideoPoster() {
            // Hides the grey "play" placeholder that web views show before a video starts.
            return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        }

        @Override
        public void onPermissionRequest(final PermissionRequest request) {
            boolean wantsMic = false;
            boolean wantsDrm = false;
            for (String r : request.getResources()) {
                if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) wantsMic = true;
                if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(r)) wantsDrm = true;
            }
            String host = request.getOrigin() != null ? request.getOrigin().getHost() : null;
            if (!isYouTube(host) || (!wantsMic && !wantsDrm)) {
                request.deny();
                return;
            }
            // Protected (Widevine) videos, e.g. label music videos, need this or the player
            // reports "This video format is not supported".
            if (!wantsMic) {
                request.grant(new String[]{PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID});
                return;
            }
            if (a.pendingMic != null) {   // only one request waiting at a time
                a.pendingMic.deny();
                a.pendingMic = null;
            }
            if (a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            } else {
                a.pendingMic = request;
                a.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_REQUEST);
            }
        }

        @Override
        public void onPermissionRequestCanceled(PermissionRequest request) {
            if (a.pendingMic == request) a.pendingMic = null;
        }

        @Override
        public void onCloseWindow(WebView window) {
            a.finish();
        }
    }

    /** Records for the page, after Android's question the first time. UI thread only. */
    void startMic(int id) {
        if (stopped || web == null || web.getUrl() == null
                || !isYouTube(Uri.parse(web.getUrl()).getHost())) {
            micCall("failed(" + id + ",'NotAllowedError')");
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            mic.start(id);
            web.postDelayed(() -> mic.giveUpUnlessOpen(id), 5000);
            return;
        }
        boolean asking = micAsked != 0;
        if (asking) micCall("failed(" + micAsked + ",'AbortError')");
        micAsked = id;
        if (!asking) requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC_REQUEST);
    }

    /** Runs a microphone call from inject.js on the TV page. UI thread only. */
    private void micCall(String call) {
        if (web != null) web.evaluateJavascript("window.__ctMic&&__ctMic." + call, null);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (remote != null) remote.refresh();
        if (code == MIC_REQUEST && micAsked != 0) {
            int id = micAsked;
            micAsked = 0;
            stopped = false;   // before Android 12 the answer comes before onStart()
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startMic(id);
            else micCall("failed(" + id + ",'NotAllowedError')");
        }
        if (code != MIC_REQUEST || pendingMic == null) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            pendingMic.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
        } else {
            pendingMic.deny();
        }
        pendingMic = null;
    }

    // ---------- Helpers ----------

    String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            return new String(readAll(in), "UTF-8");
        } catch (IOException e) {
            return "";
        }
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] b = new byte[16384];
        int n;
        while ((n = in.read(b)) > 0) buf.write(b, 0, n);
        return buf.toByteArray();
    }
}
