package com.wavemedia.player;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * WaveRetailer Player: a full-screen kiosk browser for the WaveRetailer web player.
 *
 * Hidden admin menu: tap the top-right corner of the screen 5 times within 3 seconds,
 * then enter the admin PIN (default 1234).
 */
public class MainActivity extends Activity {

    private static final String DEFAULT_URL = "https://waveretailer.com/player";
    private static final String DEFAULT_PIN = "1234";
    // Always the newest Wave Remote support app (waveretailer/Wave-Desktop-Remote releases)
    private static final String WAVE_REMOTE_APK_URL = WaveRemoteInstaller.APK_URL;
    private static final String JS_BRIDGE_NAME = "WaveRetailerPlayer";
    private static final String USER_AGENT_TAG = " WaveRetailerPlayer/";

    private static final int RETRY_DELAY_MS = 15_000;
    private static final int ADMIN_TAPS = 5;
    private static final long ADMIN_TAP_WINDOW_MS = 3_000;
    private static final int REQ_CAMERA = 42;

    private static final String PREF_URL = "url";
    private static final String PREF_PIN = "pin";
    private static final String PREF_RELOAD_MIN = "reload_minutes";
    private static final String PREF_ORIENTATION = "orientation";

    // Screen power: a touch keeps the display on this long, even in scheduled off hours
    private static final long TOUCH_WAKE_MS = 10 * 60_000L;
    private static final long POWER_TICK_MS = 60_000L;
    private static final long POWER_TEST_MS = 30_000L;

    /** The open player, so the power alarm can reach it. */
    private static WeakReference<MainActivity> current = new WeakReference<>(null);

    private final Handler handler = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private FrameLayout root;
    private WebView webView;
    private TextView statusOverlay;
    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;

    private boolean mainFrameError = false;
    private int adminTapCount = 0;
    private long firstAdminTapAt = 0;
    private boolean adminDialogOpen = false;
    private PermissionRequest pendingPermissionRequest;
    // Direct USB camera reader, for screens whose Android hides USB cameras from the web page
    private UsbCamera usbCamera;
    private String pendingUsbCameraId;
    private ConnectivityManager.NetworkCallback networkCallback;

    // Screen power state (changed on the main thread only)
    private View blackout;
    private volatile boolean displayOff = false;
    private boolean offByLockNow = false;
    private long displayOffAt = 0;
    private boolean overrideOn = true;
    private long overrideUntil = 0;

    private final Runnable retryRunnable = new Runnable() {
        @Override public void run() { loadPlayer(); }
    };

    private final Runnable scheduledReload = new Runnable() {
        @Override public void run() {
            if (webView != null && !adminDialogOpen) webView.reload();
            scheduleAutoReload();
        }
    };

    /** Re-checks the power schedule every minute, as a backup to the alarm. */
    private final Runnable powerTick = new Runnable() {
        @Override public void run() {
            applyPowerState();
            handler.postDelayed(this, POWER_TICK_MS);
        }
    };

    static MainActivity running() {
        return current.get();
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("player", MODE_PRIVATE);
        installCrashRestart();
        setupWindow();
        applyOrientation();

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root);

        statusOverlay = new TextView(this);
        statusOverlay.setTextColor(Color.WHITE);
        statusOverlay.setBackgroundColor(Color.BLACK);
        statusOverlay.setGravity(Gravity.CENTER);
        statusOverlay.setTextSize(22);
        statusOverlay.setTypeface(Typeface.DEFAULT_BOLD);
        statusOverlay.setText("WaveRetailer Player\n\nConnecting…");

        createWebView();
        root.addView(statusOverlay, matchParent());

        registerNetworkCallback();
        loadPlayer();
        scheduleAutoReload();

        current = new WeakReference<>(this);
        PowerSchedule.armNext(this);
        handler.post(powerTick);

        usbCamera = new UsbCamera(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUi();
        if (webView != null) webView.onResume();
        startLockTaskIfOwner();
        // Someone woke a locked screen (power button or remote): keep it on for a while
        if (displayOff && offByLockNow && SystemClock.elapsedRealtime() - displayOffAt > 3_000) {
            wakeByTouch();
        }
    }

    @Override
    protected void onPause() {
        // Only happens when an admin opens Android settings; playback resumes on return.
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUi();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        unregisterNetworkCallback();
        if (usbCamera != null) usbCamera.shutdown();
        if (current.get() == this) current = new WeakReference<>(null);
        if (webView != null) {
            root.removeView(webView);
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // Back is disabled on a kiosk. Exit fullscreen video if one is showing.
        if (customView != null) hideCustomView();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            onBackPressed();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    /** Counts taps in the top-right corner without blocking touches to the web page. */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (displayOff) {
            // Any touch wakes a sleeping display; the touch itself isn't passed to the page
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) wakeByTouch();
            return true;
        }
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            int corner = dp(100);
            View decor = getWindow().getDecorView();
            if (ev.getRawX() >= decor.getWidth() - corner && ev.getRawY() <= corner) {
                long now = SystemClock.elapsedRealtime();
                if (now - firstAdminTapAt > ADMIN_TAP_WINDOW_MS) {
                    firstAdminTapAt = now;
                    adminTapCount = 0;
                }
                adminTapCount++;
                if (adminTapCount >= ADMIN_TAPS) {
                    adminTapCount = 0;
                    showPinDialog();
                }
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    // ------------------------------------------------------------------ window

    private void setupWindow() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        }
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
    }

    @SuppressWarnings("deprecation")
    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN);
    }

    private void applyOrientation() {
        setRequestedOrientation(prefs.getInt(PREF_ORIENTATION, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED));
    }

    // ------------------------------------------------------------------ web view

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void createWebView() {
        boolean debuggable = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        WebView.setWebContentsDebuggingEnabled(debuggable);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setAllowFileAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setUserAgentString(s.getUserAgentString() + USER_AGENT_TAG + appVersion());

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(webView, true);

        webView.addJavascriptInterface(new PlayerBridge(), JS_BRIDGE_NAME);
        webView.setWebViewClient(new PlayerWebViewClient());
        webView.setWebChromeClient(new PlayerChromeClient());

        root.addView(webView, 0, matchParent());
    }

    private void loadPlayer() {
        handler.removeCallbacks(retryRunnable);
        if (webView == null) return;
        mainFrameError = false;
        webView.loadUrl(playerUrl());
    }

    private String playerUrl() {
        return prefs.getString(PREF_URL, DEFAULT_URL);
    }

    private void showStatus(String message) {
        statusOverlay.setText("WaveRetailer Player\n\n" + message);
        statusOverlay.setVisibility(View.VISIBLE);
    }

    private void onMainFrameError(String reason) {
        mainFrameError = true;
        showStatus("Can't reach the player (" + reason + ").\nRetrying in "
                + (RETRY_DELAY_MS / 1000) + " seconds…");
        handler.removeCallbacks(retryRunnable);
        handler.postDelayed(retryRunnable, RETRY_DELAY_MS);
    }

    private class PlayerWebViewClient extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return blockNonWebScheme(request.getUrl());
        }

        @Override
        @SuppressWarnings("deprecation")
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            return blockNonWebScheme(Uri.parse(url));
        }

        private boolean blockNonWebScheme(Uri uri) {
            String scheme = uri.getScheme();
            // Keep every web page inside the player; ignore tel:, intent:, market: etc.
            return !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme));
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            mainFrameError = false;
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            if (!mainFrameError) statusOverlay.setVisibility(View.GONE);
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (Build.VERSION.SDK_INT >= 23 && request.isForMainFrame()) {
                onMainFrameError(String.valueOf(error.getDescription()));
            }
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
            if (Build.VERSION.SDK_INT < 23) onMainFrameError(description);
        }

        @Override
        public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
            if (request.isForMainFrame() && response.getStatusCode() >= 500) {
                onMainFrameError("server error " + response.getStatusCode());
            }
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            // The page's renderer crashed or was killed for memory: rebuild the web view.
            if (webView != null) {
                root.removeView(webView);
                webView.destroy();
                webView = null;
            }
            createWebView();
            showStatus("Restarting player…");
            loadPlayer();
            return true;
        }
    }

    private class PlayerChromeClient extends WebChromeClient {
        @Override
        public Bitmap getDefaultVideoPoster() {
            // Avoids the grey "play" placeholder before videos start.
            return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        }

        @Override
        public void onPermissionRequest(final PermissionRequest request) {
            runOnUiThread(new Runnable() {
                @Override public void run() { handlePermissionRequest(request); }
            });
        }

        @Override
        public void onShowCustomView(View view, CustomViewCallback callback) {
            if (customView != null) {
                callback.onCustomViewHidden();
                return;
            }
            customView = view;
            customViewCallback = callback;
            root.addView(view, matchParent());
            if (displayOff && blackout != null) blackout.bringToFront();
            hideSystemUi();
        }

        @Override
        public void onHideCustomView() {
            hideCustomView();
        }
    }

    private void hideCustomView() {
        if (customView == null) return;
        root.removeView(customView);
        customView = null;
        if (customViewCallback != null) customViewCallback.onCustomViewHidden();
        customViewCallback = null;
        hideSystemUi();
    }

    // ------------------------------------------------------------------ camera (audience insights)

    /** Grants the camera only to pages on the configured player's own host. */
    private void handlePermissionRequest(PermissionRequest request) {
        String playerHost = Uri.parse(playerUrl()).getHost();
        String requestHost = request.getOrigin() == null ? null : request.getOrigin().getHost();
        if (playerHost == null || !playerHost.equalsIgnoreCase(requestHost)) {
            request.deny();
            return;
        }
        boolean wantsCamera = false;
        for (String r : request.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) wantsCamera = true;
        }
        if (wantsCamera && Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (pendingPermissionRequest != null) pendingPermissionRequest.deny();
            pendingPermissionRequest = request;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        grantAllowed(request);
    }

    private void grantAllowed(PermissionRequest request) {
        List<String> granted = new ArrayList<>();
        for (String r : request.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) {
                if (Build.VERSION.SDK_INT < 23
                        || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    granted.add(r);
                }
            } else if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(r)) {
                granted.add(r);
            }
        }
        if (granted.isEmpty()) request.deny();
        else request.grant(granted.toArray(new String[0]));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA && pendingPermissionRequest != null) {
            grantAllowed(pendingPermissionRequest);
            pendingPermissionRequest = null;
        }
        if (requestCode == REQ_CAMERA && pendingUsbCameraId != null) {
            String id = pendingUsbCameraId;
            pendingUsbCameraId = null;
            if (hasCameraPermission() && usbCamera != null) usbCamera.start(id);
        }
    }

    private boolean hasCameraPermission() {
        return Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    /** Android only lets an app open a USB camera once it holds the normal camera permission. */
    private void startUsbCamera(String id) {
        if (usbCamera == null || id == null) return;
        if (!hasCameraPermission()) {
            pendingUsbCameraId = id;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        usbCamera.start(id);
    }

    // ------------------------------------------------------------------ JavaScript bridge

    /** Available to the web player as window.WaveRetailerPlayer. */
    private class PlayerBridge {
        @JavascriptInterface
        public String getDeviceId() {
            return Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
        }

        @JavascriptInterface
        public String getAppVersion() {
            return appVersion();
        }

        @JavascriptInterface
        public String getDeviceModel() {
            return Build.MANUFACTURER + " " + Build.MODEL + " (Android " + Build.VERSION.RELEASE + ")";
        }

        @JavascriptInterface
        public void reload() {
            runOnUiThread(new Runnable() {
                @Override public void run() { loadPlayer(); }
            });
        }

        // ---- screen power (new in the power bridge; the web player checks these exist first)

        /** JSON describing what this device can do, e.g. {"bridgeVersion":1,"method":"lockNow",...}. */
        @JavascriptInterface
        public String getPowerCapabilities() {
            try {
                JSONObject o = new JSONObject();
                o.put("bridgeVersion", 1);
                o.put("displayControl", true);
                o.put("method", lockNowManager() != null ? "lockNow" : "overlay");
                o.put("schedule", true);
                o.put("exactAlarms", PowerSchedule.canExactAlarm(MainActivity.this));
                o.put("displayOn", !displayOff);
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public boolean isDisplayOn() {
            return !displayOff;
        }

        /** Turns the display off until the next scheduled change (touch still wakes it). */
        @JavascriptInterface
        public void setDisplayOff() {
            runOnUiThread(new Runnable() {
                @Override public void run() { setManualPower(false); }
            });
        }

        /** Turns the display on until the next scheduled change. */
        @JavascriptInterface
        public void setDisplayOn() {
            runOnUiThread(new Runnable() {
                @Override public void run() { setManualPower(true); }
            });
        }

        /** Saves the weekly schedule on the device. Returns {"ok":true} or {"ok":false,"error":"..."}. */
        @JavascriptInterface
        public String setPowerSchedule(String json) {
            JSONObject result = new JSONObject();
            try {
                String clean = json == null ? "" : json.trim();
                String saved = prefs.getString(PowerSchedule.PREF_SCHEDULE, "");
                boolean clear = clean.isEmpty() || clean.equals("null");
                if (!clear) PowerSchedule.parse(clean);
                boolean changed = !(clear ? saved.isEmpty() : clean.equals(saved));
                if (changed) {
                    if (clear) prefs.edit().remove(PowerSchedule.PREF_SCHEDULE).apply();
                    else prefs.edit().putString(PowerSchedule.PREF_SCHEDULE, clean).apply();
                    PowerSchedule.armNext(MainActivity.this);
                    // A new schedule replaces any earlier "on now" / "off now"
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            overrideUntil = 0;
                            applyPowerState();
                        }
                    });
                }
                result.put("ok", true);
            } catch (Exception e) {
                try {
                    result.put("ok", false);
                    result.put("error", String.valueOf(e.getMessage()));
                } catch (Exception ignored) { }
            }
            return result.toString();
        }

        /** The schedule saved on the device, or "" if none. */
        @JavascriptInterface
        public String getPowerSchedule() {
            return prefs.getString(PowerSchedule.PREF_SCHEDULE, "");
        }

        // ---- direct USB camera (new; the web player checks these exist first)

        /** JSON list of plugged-in USB cameras: [{"id":"usb:1234:5678","label":"USB camera: ..."}]. */
        @JavascriptInterface
        public String getUsbCameras() {
            return usbCamera == null ? "[]" : usbCamera.listJson();
        }

        @JavascriptInterface
        public void startUsbCamera(final String id) {
            runOnUiThread(new Runnable() {
                @Override public void run() { MainActivity.this.startUsbCamera(id); }
            });
        }

        @JavascriptInterface
        public void stopUsbCamera() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    pendingUsbCameraId = null;
                    if (usbCamera != null) usbCamera.stop();
                }
            });
        }

        /** {"state":"live","label":"...","width":1280,"height":720}. */
        @JavascriptInterface
        public String getUsbCameraState() {
            return usbCamera == null ? "{}" : usbCamera.stateJson();
        }

        /** "<seq>|<base64 jpeg>" when a frame newer than `after` exists, else "". */
        @JavascriptInterface
        public String getUsbCameraFrame(double after) {
            return usbCamera == null ? "" : usbCamera.frameAfter((long) after);
        }
    }

    // ------------------------------------------------------------------ screen power

    /** Called by PowerAlarmReceiver at each scheduled change. */
    void onPowerAlarm() {
        runOnUiThread(new Runnable() {
            @Override public void run() { applyPowerState(); }
        });
    }

    /** Puts the display in the state the schedule (or a manual override) asks for. Fail-safe: on. */
    private void applyPowerState() {
        boolean on;
        try {
            long now = System.currentTimeMillis();
            if (overrideUntil > now) {
                on = overrideOn;
            } else {
                overrideUntil = 0;
                on = PowerSchedule.shouldBeOn(PowerSchedule.load(prefs), now);
            }
        } catch (Throwable t) {
            on = true;
        }
        if (on) turnDisplayOn();
        else turnDisplayOff();
    }

    /** "On now" / "off now": holds until the next scheduled change, or until changed again. */
    private void setManualPower(boolean on) {
        long now = System.currentTimeMillis();
        long next = -1;
        try {
            PowerSchedule s = PowerSchedule.load(prefs);
            if (s != null) next = s.nextChangeAfter(now);
        } catch (Throwable ignored) { }
        overrideOn = on;
        overrideUntil = next > 0 ? next : Long.MAX_VALUE;
        applyPowerState();
    }

    private void wakeByTouch() {
        overrideOn = true;
        overrideUntil = System.currentTimeMillis() + TOUCH_WAKE_MS;
        turnDisplayOn();
    }

    /** Standby: lock the screen when the app is a device admin, otherwise a black, dimmed screen. */
    private void turnDisplayOff() {
        if (displayOff) return;
        try {
            displayOff = true;
            offByLockNow = false;
            displayOffAt = SystemClock.elapsedRealtime();
            if (blackout == null) {
                blackout = new View(this);
                blackout.setBackgroundColor(Color.BLACK);
            }
            if (blackout.getParent() == null) root.addView(blackout, matchParent());
            blackout.bringToFront();
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            setWindowBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF);
            notifyWebPower(false);
        } catch (Throwable t) {
            turnDisplayOn();
            return;
        }
        DevicePolicyManager dpm = lockNowManager();
        if (dpm != null) {
            try {
                // Otherwise the window's "turn screen on" flag can light the backlight straight back up
                setTurnScreenOnFlag(false);
                dpm.lockNow();
                offByLockNow = true;
            } catch (Throwable ignored) {
                // Black overlay stays as the fallback
                setTurnScreenOnFlag(true);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void setTurnScreenOnFlag(boolean on) {
        try {
            if (Build.VERSION.SDK_INT >= 27) {
                setTurnScreenOn(on);
            } else if (on) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
            }
        } catch (Throwable ignored) { }
    }

    /** One-time Android prompt that lets the app switch the backlight fully off (true black). */
    private void requestFullScreenOff() {
        if (lockNowManager() != null) {
            Toast.makeText(this, "Already allowed: the screen goes fully black when off", Toast.LENGTH_LONG).show();
            return;
        }
        leaveLockTask();
        try {
            Intent i = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
            i.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, new ComponentName(this, AdminReceiver.class));
            i.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "Lets Wave Player switch the screen fully off (no backlight glow) during scheduled off hours.");
            startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(this, "This screen doesn't support full screen off", Toast.LENGTH_LONG).show();
        }
    }

    private void turnDisplayOn() {
        if (!displayOff) return;
        displayOff = false;
        offByLockNow = false;
        setTurnScreenOnFlag(true);
        try {
            if (blackout != null && blackout.getParent() != null) root.removeView(blackout);
        } catch (Throwable ignored) { }
        setWindowBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE);
        try {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Throwable ignored) { }
        PowerSchedule.wakeScreen(this);
        hideSystemUi();
        notifyWebPower(true);
    }

    private void setWindowBrightness(float value) {
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = value;
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) { }
    }

    /** Lets the web page react, e.g. pause camera counting while the display is off. */
    private void notifyWebPower(boolean on) {
        if (webView == null) return;
        try {
            webView.evaluateJavascript("window.dispatchEvent(new CustomEvent('waveretailerpower',"
                    + "{detail:{displayOn:" + on + "}}))", null);
        } catch (Throwable ignored) { }
    }

    /** The device policy manager when the app may lock the screen, otherwise null. */
    private DevicePolicyManager lockNowManager() {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
            ComponentName admin = new ComponentName(this, AdminReceiver.class);
            return dpm != null && dpm.isAdminActive(admin) ? dpm : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Admin-menu test: display off for 30 seconds, then back on by itself. */
    private void testDisplayOff() {
        overrideOn = false;
        overrideUntil = System.currentTimeMillis() + POWER_TEST_MS;
        applyPowerState();
        handler.postDelayed(new Runnable() {
            @Override public void run() { applyPowerState(); }
        }, POWER_TEST_MS + 500);
    }

    // ------------------------------------------------------------------ reliability

    private void scheduleAutoReload() {
        handler.removeCallbacks(scheduledReload);
        int minutes = prefs.getInt(PREF_RELOAD_MIN, 0);
        if (minutes > 0) handler.postDelayed(scheduledReload, minutes * 60_000L);
    }

    private void registerNetworkCallback() {
        if (Build.VERSION.SDK_INT < 24) return;
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                handler.postDelayed(new Runnable() {
                    @Override public void run() { if (mainFrameError) loadPlayer(); }
                }, 2_000);
            }
        };
        try {
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Exception e) {
            networkCallback = null;
        }
    }

    private void unregisterNetworkCallback() {
        if (networkCallback == null || Build.VERSION.SDK_INT < 24) return;
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        try {
            if (cm != null) cm.unregisterNetworkCallback(networkCallback);
        } catch (Exception ignored) { }
        networkCallback = null;
    }

    /** If the app ever crashes, reopen it a few seconds later instead of leaving a blank screen. */
    private void installCrashRestart() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    Intent i = new Intent(getApplicationContext(), MainActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    int flags = PendingIntent.FLAG_ONE_SHOT;
                    if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
                    PendingIntent pi = PendingIntent.getActivity(getApplicationContext(), 0, i, flags);
                    AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
                    if (am != null) am.set(AlarmManager.RTC, System.currentTimeMillis() + 3_000, pi);
                } catch (Throwable ignored) { }
                if (previous != null) previous.uncaughtException(t, e);
                else System.exit(2);
            }
        });
    }

    // ------------------------------------------------------------------ kiosk lockdown

    private void startLockTaskIfOwner() {
        if (Build.VERSION.SDK_INT < 23) return;
        DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
        if (dpm == null || !dpm.isDeviceOwnerApp(getPackageName())) return;
        try {
            ComponentName admin = new ComponentName(this, AdminReceiver.class);
            dpm.setLockTaskPackages(admin, new String[]{getPackageName()});
            dpm.setKeyguardDisabled(admin, true);
            dpm.setStatusBarDisabled(admin, true);
            startLockTask();
        } catch (Exception ignored) { }
    }

    private void leaveLockTask() {
        if (Build.VERSION.SDK_INT < 23) return;
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm != null && dpm.isDeviceOwnerApp(getPackageName())) {
                dpm.setStatusBarDisabled(new ComponentName(this, AdminReceiver.class), false);
            }
            stopLockTask();
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------ admin menu

    private AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert);
    }

    private void showDialog(AlertDialog.Builder b) {
        adminDialogOpen = true;
        AlertDialog d = b.create();
        d.setOnDismissListener(di -> {
            adminDialogOpen = false;
            hideSystemUi();
        });
        d.show();
    }

    private EditText input(String value, int inputType) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setInputType(inputType);
        e.setSingleLine(true);
        if (value != null) e.setSelection(value.length());
        return e;
    }

    private View padded(View v) {
        LinearLayout l = new LinearLayout(this);
        int p = dp(20);
        l.setPadding(p, dp(8), p, 0);
        l.addView(v, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return l;
    }

    private void showPinDialog() {
        if (adminDialogOpen) return;
        final EditText pin = input("", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pin.setHint("Admin PIN");
        showDialog(dialog()
                .setTitle("WaveRetailer Player admin")
                .setView(padded(pin))
                .setPositiveButton("Open", (d, w) -> {
                    if (pin.getText().toString().equals(prefs.getString(PREF_PIN, DEFAULT_PIN))) {
                        handler.post(this::showAdminMenu);
                    } else {
                        Toast.makeText(this, "Wrong PIN", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void showAdminMenu() {
        String[] items = {
                "Change player URL",
                "Reload player now",
                "Auto-reload interval",
                "Screen orientation",
                "Change admin PIN",
                "Allow start on boot (display over other apps)",
                "Set as home app",
                "Clear player cache and data",
                "Open Android settings",
                "Test screen off (30 seconds)",
                "Allow full screen off (no glow)",
                "Download Wave Remote app",
        };
        showDialog(dialog()
                .setTitle("Player " + appVersion() + "  ·  Device ID "
                        + Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID))
                .setItems(items, (d, which) -> handler.post(() -> onAdminItem(which)))
                .setNegativeButton("Close", null));
    }

    private void onAdminItem(int which) {
        switch (which) {
            case 0: editUrl(); break;
            case 1: loadPlayer(); break;
            case 2: chooseReloadInterval(); break;
            case 3: chooseOrientation(); break;
            case 4: changePin(); break;
            case 5: openOverlayPermission(); break;
            case 6: openSystemScreen(Settings.ACTION_HOME_SETTINGS); break;
            case 7: clearData(); break;
            case 8: openSystemScreen(Settings.ACTION_SETTINGS); break;
            case 9: handler.postDelayed(this::testDisplayOff, 500); break;
            case 10: requestFullScreenOff(); break;
            case 11: downloadWaveRemote(); break;
        }
    }

    private AlertDialog waveRemoteProgress;

    /** Downloads and installs Wave Remote inside the player, showing Android's exact answer. */
    private void downloadWaveRemote() {
        final WaveRemoteInstaller installer = new WaveRemoteInstaller(this, new WaveRemoteInstaller.Ui() {
            @Override public void progress(String message) {
                if (waveRemoteProgress != null) waveRemoteProgress.setMessage(message);
            }
            @Override public void finished(String title, String message, boolean offerBrowser) {
                onWaveRemoteInstallResult(title, message, false, offerBrowser);
            }
        });
        if (!installer.canInstall()) {
            showDialog(dialog()
                    .setTitle("Allow the player to install apps")
                    .setMessage("Android needs your OK once on this screen.\n\n"
                            + "On the next screen switch on \"Allow from this source\", "
                            + "then come back and tap \"Download Wave Remote app\" again.")
                    .setPositiveButton("Open setting", (d, w) -> {
                        leaveLockTask();
                        installer.openInstallPermission();
                    })
                    .setNegativeButton("Cancel", null));
            return;
        }
        waveRemoteProgress = WaveRemoteInstaller.progressDialog(this);
        adminDialogOpen = true;
        waveRemoteProgress.setOnDismissListener(di -> {
            adminDialogOpen = false;
            hideSystemUi();
        });
        waveRemoteProgress.show();
        installer.start();
    }

    /** Called with the install outcome (from the installer or Android's result). */
    void onWaveRemoteInstallResult(String title, String message, boolean success) {
        onWaveRemoteInstallResult(title, message, success, !success);
    }

    private void onWaveRemoteInstallResult(String title, String message, boolean success, boolean offerBrowser) {
        handler.post(() -> {
            if (waveRemoteProgress != null) {
                // Drop its listener so it can't mark the result dialog as closed
                waveRemoteProgress.setOnDismissListener(null);
                waveRemoteProgress.dismiss();
                waveRemoteProgress = null;
            }
            String details = message + "\n\n" + Build.MANUFACTURER + " " + Build.MODEL
                    + " · Android " + Build.VERSION.RELEASE + " · Player " + appVersion();
            AlertDialog.Builder b = dialog().setTitle(title).setMessage(details)
                    .setPositiveButton("OK", null);
            if (success) {
                b.setNeutralButton("Open Wave Remote", (d, w) -> openWaveRemote());
            } else if (offerBrowser) {
                b.setNeutralButton("Try with browser", (d, w) -> downloadWaveRemoteInBrowser());
            }
            showDialog(b);
        });
    }

    private void openWaveRemote() {
        Intent i = getPackageManager().getLaunchIntentForPackage(WaveRemoteInstaller.REMOTE_PACKAGE);
        if (i == null) {
            Toast.makeText(this, "Wave Remote isn't installed yet", Toast.LENGTH_LONG).show();
            return;
        }
        leaveLockTask();
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
    }

    /** Old route: opens the newest Wave Remote APK in the screen's browser. */
    private void downloadWaveRemoteInBrowser() {
        leaveLockTask();
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(WAVE_REMOTE_APK_URL));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            Toast.makeText(this, "Downloading Wave Remote. Open the file when it finishes to install.",
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            // No browser on this screen: show the address so it can be typed on another device
            showDialog(dialog()
                    .setTitle("No web browser found")
                    .setMessage("Download Wave Remote from:\n\n" + WAVE_REMOTE_APK_URL)
                    .setPositiveButton("OK", null));
        }
    }

    private void editUrl() {
        final EditText url = input(playerUrl(), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        showDialog(dialog()
                .setTitle("Player URL")
                .setView(padded(url))
                .setPositiveButton("Save", (d, w) -> {
                    String v = url.getText().toString().trim();
                    if (!v.startsWith("http://") && !v.startsWith("https://")) v = "https://" + v;
                    prefs.edit().putString(PREF_URL, v).apply();
                    showStatus("Connecting…");
                    loadPlayer();
                })
                .setNeutralButton("Default", (d, w) -> {
                    prefs.edit().remove(PREF_URL).apply();
                    showStatus("Connecting…");
                    loadPlayer();
                })
                .setNegativeButton("Cancel", null));
    }

    private void chooseReloadInterval() {
        final String[] labels = {"Off", "Every 15 minutes", "Every 30 minutes", "Every hour",
                "Every 6 hours", "Every 24 hours"};
        final int[] minutes = {0, 15, 30, 60, 360, 1440};
        int current = 0;
        int saved = prefs.getInt(PREF_RELOAD_MIN, 0);
        for (int i = 0; i < minutes.length; i++) if (minutes[i] == saved) current = i;
        showDialog(dialog()
                .setTitle("Auto-reload")
                .setSingleChoiceItems(labels, current, (d, which) -> {
                    prefs.edit().putInt(PREF_RELOAD_MIN, minutes[which]).apply();
                    scheduleAutoReload();
                    d.dismiss();
                }));
    }

    private void chooseOrientation() {
        final String[] labels = {"Follow device", "Portrait", "Landscape",
                "Portrait (upside down)", "Landscape (reversed)"};
        final int[] values = {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE};
        int current = 0;
        int saved = prefs.getInt(PREF_ORIENTATION, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        for (int i = 0; i < values.length; i++) if (values[i] == saved) current = i;
        showDialog(dialog()
                .setTitle("Screen orientation")
                .setSingleChoiceItems(labels, current, (d, which) -> {
                    prefs.edit().putInt(PREF_ORIENTATION, values[which]).apply();
                    applyOrientation();
                    d.dismiss();
                }));
    }

    private void changePin() {
        final EditText pin = input("", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pin.setHint("New PIN (4+ digits)");
        showDialog(dialog()
                .setTitle("Change admin PIN")
                .setView(padded(pin))
                .setPositiveButton("Save", (d, w) -> {
                    String v = pin.getText().toString();
                    if (v.length() >= 4) {
                        prefs.edit().putString(PREF_PIN, v).apply();
                        Toast.makeText(this, "PIN changed", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, "PIN must be at least 4 digits", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void openOverlayPermission() {
        if (Build.VERSION.SDK_INT >= 23) {
            if (Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Already allowed: the player will open on boot", Toast.LENGTH_LONG).show();
                return;
            }
            openSystemScreen(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
        } else {
            Toast.makeText(this, "Not needed on this Android version", Toast.LENGTH_SHORT).show();
        }
    }

    private void openSystemScreen(String action) {
        openSystemScreen(action, null);
    }

    private void openSystemScreen(String action, Uri data) {
        leaveLockTask();
        try {
            Intent i = new Intent(action);
            if (data != null) i.setData(data);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) {
                Toast.makeText(this, "Settings aren't available on this device", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void clearData() {
        if (webView != null) {
            webView.clearCache(true);
            webView.clearHistory();
        }
        WebStorage.getInstance().deleteAllData();
        CookieManager.getInstance().removeAllCookies(null);
        CookieManager.getInstance().flush();
        Toast.makeText(this, "Player data cleared", Toast.LENGTH_SHORT).show();
        showStatus("Connecting…");
        loadPlayer();
    }

    // ------------------------------------------------------------------ helpers

    private String appVersion() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pi.versionName;
        } catch (Exception e) {
            return "1.0";
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static FrameLayout.LayoutParams matchParent() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
    }
}
