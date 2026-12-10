package com.wavemedia.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Downloads the Wave Remote APK and installs it with Android's own installer,
 * so the screen reports the exact reason when an install is refused
 * (the browser / file manager route only says "App not installed").
 */
final class WaveRemoteInstaller {

    static final String APK_URL =
            "https://github.com/waveretailer/Wave-Desktop-Remote/releases/latest/download/WaveRetailer-Remote.apk";
    static final String REMOTE_PACKAGE = "com.wavemedia.remote";
    static final String ACTION_RESULT = "com.wavemedia.player.WAVE_REMOTE_INSTALL_RESULT";

    /** Shows install progress and results inside the player. */
    interface Ui {
        void progress(String message);
        void finished(String title, String message, boolean offerBrowser);
    }

    private final Activity activity;
    private final Ui ui;
    private final Handler main = new Handler(Looper.getMainLooper());

    WaveRemoteInstaller(Activity activity, Ui ui) {
        this.activity = activity;
        this.ui = ui;
    }

    /** True when Android lets the player install apps (asked once per screen on Android 8+). */
    boolean canInstall() {
        return Build.VERSION.SDK_INT < 26 || activity.getPackageManager().canRequestPackageInstalls();
    }

    /** Opens the "Install unknown apps" switch for the player. */
    void openInstallPermission() {
        if (Build.VERSION.SDK_INT < 26) return;
        Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + activity.getPackageName()));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            activity.startActivity(i);
        } catch (Exception e) {
            activity.startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
    }

    void start() {
        new Thread(this::run, "wave-remote-install").start();
    }

    private void run() {
        File apk = new File(activity.getCacheDir(), "wave-remote.apk");
        try {
            download(apk);
        } catch (Exception e) {
            finish("Download failed", "Couldn't download Wave Remote. Check the screen is online.\n\n"
                    + "Reason: " + e, true);
            return;
        }

        String check = checkArchive(apk);
        if (check != null) {
            finish("Can't install Wave Remote", check, true);
            return;
        }

        try {
            install(apk);
            post(() -> ui.progress("Installing Wave Remote…\n\nIf Android asks, tap Install."));
        } catch (Exception e) {
            finish("Install failed", "Android refused to start the install.\n\nReason: " + e, true);
        }
    }

    private void download(File out) throws Exception {
        URL url = new URL(APK_URL);
        // GitHub redirects to its file host; follow up to 5 hops by hand (covers host changes)
        HttpURLConnection c = null;
        boolean ok = false;
        for (int hop = 0; hop < 5; hop++) {
            c = (HttpURLConnection) url.openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20_000);
            c.setReadTimeout(30_000);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                url = new URL(url, c.getHeaderField("Location"));
                c.disconnect();
                continue;
            }
            if (code != 200) throw new Exception("server answered " + code);
            ok = true;
            break;
        }
        if (!ok) throw new Exception("too many redirects");

        long total = c.getContentLength();
        long done = 0;
        int lastPct = -1;
        try (InputStream in = c.getInputStream(); OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                done += n;
                int pct = total > 0 ? (int) (done * 100 / total) : -1;
                if (pct != lastPct) {
                    lastPct = pct;
                    final String msg = pct >= 0 ? "Downloading Wave Remote… " + pct + "%"
                            : "Downloading Wave Remote… " + (done / 1_000_000) + " MB";
                    post(() -> ui.progress(msg));
                }
            }
        } finally {
            c.disconnect();
        }
        if (total > 0 && done != total) throw new Exception("download incomplete (" + done + " of " + total + " bytes)");
    }

    /** Catches problems Android would only report as "App not installed". Returns null when OK. */
    private String checkArchive(File apk) {
        PackageManager pm = activity.getPackageManager();
        PackageInfo info = pm.getPackageArchiveInfo(apk.getPath(), 0);
        if (info == null) {
            return "This screen's Android can't read the Wave Remote file (it may be damaged or unsupported).\n\n"
                    + "Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), "
                    + Build.MANUFACTURER + " " + Build.MODEL;
        }
        if (Build.VERSION.SDK_INT >= 24 && info.applicationInfo != null
                && info.applicationInfo.minSdkVersion > Build.VERSION.SDK_INT) {
            return "Wave Remote needs a newer Android (API " + info.applicationInfo.minSdkVersion
                    + "); this screen has API " + Build.VERSION.SDK_INT + ".";
        }
        // A hidden or half-removed old copy also blocks the install silently
        try {
            int flags = Build.VERSION.SDK_INT >= 24 ? PackageManager.MATCH_UNINSTALLED_PACKAGES : 0;
            PackageInfo old = pm.getPackageInfo(REMOTE_PACKAGE, flags);
            long oldCode = Build.VERSION.SDK_INT >= 28 ? old.getLongVersionCode() : old.versionCode;
            long newCode = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            if (oldCode > newCode) {
                return "A newer Wave Remote (" + old.versionName + ") is already on this screen. "
                        + "Uninstall it in Settings > Apps first.";
            }
        } catch (PackageManager.NameNotFoundException ignored) {
            // Not installed: the normal case
        }
        return null;
    }

    private void install(File apk) throws Exception {
        PackageInstaller installer = activity.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(REMOTE_PACKAGE);
        params.setSize(apk.length());
        int id = installer.createSession(params);
        try (PackageInstaller.Session s = installer.openSession(id)) {
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = s.openWrite("wave-remote.apk", 0, apk.length())) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                s.fsync(out);
            }
            Intent result = new Intent(activity, WaveRemoteInstallReceiver.class).setAction(ACTION_RESULT);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            // Android fills in the result, so the intent must stay mutable on Android 12+
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(activity, id, result, flags);
            s.commit(pi.getIntentSender());
        }
    }

    /** Turns Android's install result into a plain message. */
    static String[] describe(int status, String detail) {
        String extra = detail == null || detail.isEmpty() ? "" : "\n\nAndroid says: " + detail;
        switch (status) {
            case PackageInstaller.STATUS_SUCCESS:
                return new String[]{"Wave Remote installed",
                        "Open Wave Remote to pair this screen, then turn on Accessibility and "
                                + "\"Display over other apps\" when it asks."};
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                return new String[]{"Install cancelled", "The install was cancelled on the screen." + extra};
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                return new String[]{"Blocked by the screen",
                        "This screen's security settings or its supplier's device management blocked the install. "
                                + "If Play Protect is on, turn off \"Scan apps with Play Protect\" and try again." + extra};
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
                return new String[]{"Conflicts with another app",
                        "Another copy of Wave Remote (possibly hidden) is on this screen. "
                                + "Uninstall it in Settings > Apps (Show system) and try again." + extra};
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                return new String[]{"Not compatible with this screen",
                        "Wave Remote doesn't support this screen's Android or processor." + extra};
            case PackageInstaller.STATUS_FAILURE_INVALID:
                return new String[]{"Install file rejected",
                        "The screen rejected the Wave Remote file as invalid." + extra};
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                return new String[]{"Not enough storage", "Free up storage on the screen and try again." + extra};
            default:
                return new String[]{"Install failed", "Android couldn't install Wave Remote." + extra};
        }
    }

    private void finish(String title, String message, boolean offerBrowser) {
        post(() -> ui.finished(title, message, offerBrowser));
    }

    private void post(Runnable r) {
        main.post(r);
    }

    /** Builds a simple progress dialog whose text can be updated. */
    static AlertDialog progressDialog(Context ctx) {
        return new AlertDialog.Builder(ctx, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Wave Remote")
                .setMessage("Starting download…")
                .setCancelable(false)
                // Escape hatch in case Android never reports back
                .setNegativeButton("Hide", null)
                .create();
    }
}
