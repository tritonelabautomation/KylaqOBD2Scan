package com.aistudio.obdlogger.updater;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Tiny (~40 KB) standalone companion installer for Kylaq TSI Coach.
 *
 * Bypasses 1.0.917's legacy FileProvider ACTION_VIEW installer by streaming the verified
 * KylaqOBD2Scan.apk directly into Android's PackageInstaller.Session API and displaying
 * the exact Android kernel EXTRA_STATUS_MESSAGE if anything blocks installation.
 */
public final class UpdaterActivity extends Activity implements UpdaterStatusReceiver.Listener {

    private static final String TARGET_PACKAGE = "com.aistudio.obdlogger.kxmpzq";
    private static final String FEED_URL =
        "https://github.com/tritonelabautomation/KylaqOBD2Scan/releases/latest/download/latest.json";
    private static final int REQ_PICK_APK = 4101;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();

    private TextView envSummaryView;
    private TextView statusLogView;
    private ProgressBar progressBar;
    private Button downloadInstallBtn;
    private Button pickLocalApkBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.parseColor("#0D1117"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, dp(36), pad, pad);

        TextView title = new TextView(this);
        title.setText("Kylaq In-Place Updater");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText(
            "Updates Kylaq TSI Coach in place using Android PackageInstaller.Session — " +
                "all trips, raw logs, fuel entries, and permissions stay untouched."
        );
        subtitle.setTextColor(Color.parseColor("#8B949E"));
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        subtitle.setPadding(0, dp(6), 0, dp(16));
        root.addView(subtitle);

        envSummaryView = new TextView(this);
        envSummaryView.setBackground(roundedBox("#161B22", "#30363D"));
        envSummaryView.setTextColor(Color.parseColor("#C9D1D9"));
        envSummaryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        envSummaryView.setTypeface(Typeface.MONOSPACE);
        envSummaryView.setPadding(dp(14), dp(12), dp(14), dp(12));
        root.addView(envSummaryView);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(10)
        );
        pbLp.topMargin = dp(14);
        root.addView(progressBar, pbLp);

        downloadInstallBtn = styledButton("Download & Update Kylaq TSI Coach", "#00E676", Color.BLACK);
        downloadInstallBtn.setOnClickListener(v -> startDownloadAndInstall());
        LinearLayout.LayoutParams btn1Lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        btn1Lp.topMargin = dp(16);
        root.addView(downloadInstallBtn, btn1Lp);

        pickLocalApkBtn = styledButton("Install Downloaded .apk From Phone Storage", "#21262D", Color.WHITE);
        pickLocalApkBtn.setOnClickListener(v -> pickApkFromStorage());
        LinearLayout.LayoutParams btn2Lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        btn2Lp.topMargin = dp(10);
        root.addView(pickLocalApkBtn, btn2Lp);

        Button openAppBtn = styledButton("Open Kylaq TSI Coach", "#21262D", Color.parseColor("#58A6FF"));
        openAppBtn.setOnClickListener(v -> {
            Intent launch = getPackageManager().getLaunchIntentForPackage(TARGET_PACKAGE);
            if (launch != null) {
                startActivity(launch);
            } else {
                Toast.makeText(this, "Kylaq TSI Coach is not installed yet.", Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams btn3Lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        btn3Lp.topMargin = dp(10);
        root.addView(openAppBtn, btn3Lp);

        TextView logHeader = new TextView(this);
        logHeader.setText("DIAGNOSTIC & INSTALL STATUS");
        logHeader.setTextColor(Color.parseColor("#8B949E"));
        logHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        logHeader.setTypeface(Typeface.DEFAULT_BOLD);
        logHeader.setPadding(0, dp(18), 0, dp(6));
        root.addView(logHeader);

        statusLogView = new TextView(this);
        statusLogView.setBackground(roundedBox("#161B22", "#30363D"));
        statusLogView.setTextColor(Color.parseColor("#E6EDF3"));
        statusLogView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusLogView.setTypeface(Typeface.MONOSPACE);
        statusLogView.setTextIsSelectable(true);
        statusLogView.setPadding(dp(14), dp(12), dp(14), dp(12));
        statusLogView.setText("Ready. Tap \"Download & Update Kylaq TSI Coach\" above.");
        root.addView(statusLogView);

        Button copyBtn = styledButton("Copy Diagnostic Text", "#21262D", Color.parseColor("#C9D1D9"));
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                String combined = envSummaryView.getText() + "\n\n" + statusLogView.getText();
                cm.setPrimaryClip(ClipData.newPlainText("KylaqUpdaterDiag", combined));
                Toast.makeText(this, "Copied diagnostic text", Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        copyLp.topMargin = dp(10);
        root.addView(copyBtn, copyLp);

        scroll.addView(root);
        setContentView(scroll);

        restoreLastStatus();
        refreshInstalledSummary();
    }

    @Override
    protected void onResume() {
        super.onResume();
        UpdaterStatusReceiver.setListener(this);
        refreshInstalledSummary();
    }

    @Override
    protected void onPause() {
        UpdaterStatusReceiver.setListener(null);
        super.onPause();
    }

    @Override
    public void onInstallStatus(String message, boolean isError) {
        mainHandler.post(() -> {
            setBusy(false, -1);
            statusLogView.setTextColor(isError ? Color.parseColor("#FF7B72") : Color.parseColor("#3FB950"));
            statusLogView.setText(message);
            refreshInstalledSummary();
        });
    }

    private void restoreLastStatus() {
        SharedPreferences prefs = getSharedPreferences(UpdaterStatusReceiver.PREFS_NAME, Context.MODE_PRIVATE);
        String prev = prefs.getString(UpdaterStatusReceiver.KEY_STATUS_TEXT, null);
        boolean isErr = prefs.getBoolean(UpdaterStatusReceiver.KEY_IS_ERROR, false);
        if (prev != null && !prev.isEmpty()) {
            statusLogView.setTextColor(isErr ? Color.parseColor("#FF7B72") : Color.parseColor("#3FB950"));
            statusLogView.setText(prev);
        }
    }

    @SuppressWarnings("deprecation")
    private void refreshInstalledSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("Device: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
            .append(" (Android ").append(Build.VERSION.RELEASE).append(", SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        long freeMb = getFilesDir().getUsableSpace() / (1024L * 1024L);
        sb.append("Free internal space: ").append(String.format(Locale.US, "%.2f GB (%d MB)\n", freeMb / 1024.0, freeMb));

        try {
            PackageManager pm = getPackageManager();
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                ? PackageManager.GET_SIGNING_CERTIFICATES
                : PackageManager.GET_SIGNATURES;
            PackageInfo info = pm.getPackageInfo(TARGET_PACKAGE, flags);
            long vc = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? info.getLongVersionCode() : info.versionCode;
            String certSha = extractCertSha256(info);
            sb.append("Installed app: ").append(info.versionName).append(" (code ").append(vc).append(")\n");
            sb.append("Installed cert: ").append(certSha.length() > 20 ? certSha.substring(0, 20) + "…" : certSha);
        } catch (PackageManager.NameNotFoundException e) {
            sb.append("Installed app: NOT FOUND (fresh install)");
        } catch (Exception e) {
            sb.append("Installed app check error: ").append(e.getMessage());
        }
        envSummaryView.setText(sb.toString());
    }

    private boolean ensureInstallPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !getPackageManager().canRequestPackageInstalls()) {
            updateLog(
                "Step 1 needed: Allow \"Install unknown apps\" for Kylaq Updater on the screen opening now, " +
                    "then press Back and tap \"Download & Update\" again.",
                false
            );
            try {
                Intent i = new Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())
                );
                startActivity(i);
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
            }
            return false;
        }
        return true;
    }

    private void startDownloadAndInstall() {
        if (!ensureInstallPermission()) return;
        setBusy(true, 0);
        updateLog("Fetching latest release metadata from GitHub…", false);

        ioExecutor.execute(() -> {
            try {
                String feedJson = httpGetText(FEED_URL);
                JSONObject obj = new JSONObject(feedJson);
                int targetVc = obj.getInt("versionCode");
                String targetVn = obj.optString("versionName", "build " + targetVc);
                String apkUrl = obj.getString("apkUrl");
                String expectedSha = obj.getString("sha256").trim().toLowerCase(Locale.US);
                long declaredSize = obj.optLong("sizeBytes", 0L);

                File dir = new File(getFilesDir(), "staged");
                if (!dir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                }
                File apkFile = new File(dir, "KylaqOBD2Scan-" + targetVc + ".apk");

                boolean alreadyValid = false;
                if (apkFile.exists() && apkFile.length() > 0L) {
                    String existingSha = sha256File(apkFile);
                    if (expectedSha.equalsIgnoreCase(existingSha)) {
                        alreadyValid = true;
                    } else {
                        //noinspection ResultOfMethodCallIgnored
                        apkFile.delete();
                    }
                }

                if (!alreadyValid) {
                    postLog("Downloading " + targetVn + " (" + humanMb(declaredSize) + ")…", false);
                    downloadFile(apkUrl, apkFile, declaredSize);
                    postLog("Verifying SHA-256 checksum…", false);
                    String actualSha = sha256File(apkFile);
                    if (!expectedSha.equalsIgnoreCase(actualSha)) {
                        //noinspection ResultOfMethodCallIgnored
                        apkFile.delete();
                        throw new IllegalStateException("SHA-256 mismatch (expected " + expectedSha.substring(0, 12) + "…, got " + actualSha.substring(0, 12) + "…)");
                    }
                } else {
                    postLog("Reusing already-downloaded & SHA-256-verified " + targetVn + " (" + humanMb(apkFile.length()) + ")…", false);
                }

                postLog("Streaming " + humanMb(apkFile.length()) + " into Android PackageInstaller.Session…", false);
                commitInstallSession(apkFile);
            } catch (Exception e) {
                mainHandler.post(() -> {
                    setBusy(false, -1);
                    updateLog("Error: " + (e.getMessage() != null ? e.getMessage() : e.toString()), true);
                });
            }
        });
    }

    private void pickApkFromStorage() {
        if (!ensureInstallPermission()) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQ_PICK_APK);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_APK && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            final Uri uri = data.getData();
            setBusy(true, -1);
            updateLog("Copying selected APK into PackageInstaller.Session…", false);
            ioExecutor.execute(() -> {
                try {
                    File dir = new File(getFilesDir(), "staged");
                    if (!dir.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        dir.mkdirs();
                    }
                    File tmp = new File(dir, "picked.apk");
                    try (InputStream in = getContentResolver().openInputStream(uri);
                         OutputStream out = new FileOutputStream(tmp)) {
                        if (in == null) throw new IllegalStateException("Could not open selected file");
                        byte[] buf = new byte[64 * 1024];
                        int r;
                        while ((r = in.read(buf)) > 0) {
                            out.write(buf, 0, r);
                        }
                    }
                    commitInstallSession(tmp);
                } catch (Exception e) {
                    mainHandler.post(() -> {
                        setBusy(false, -1);
                        updateLog("Local APK install error: " + e, true);
                    });
                }
            });
        }
    }

    private void commitInstallSession(File apkFile) throws Exception {
        PackageInstaller installer = getPackageManager().getPackageInstaller();
        for (PackageInstaller.SessionInfo s : installer.getMySessions()) {
            if (!s.isActive()) {
                try {
                    installer.abandonSession(s.getSessionId());
                } catch (Exception ignored) {
                }
            }
        }

        long size = apkFile.length();
        PackageInstaller.SessionParams params =
            new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(TARGET_PACKAGE);
        params.setSize(size);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE);
        }

        int sessionId = -1;
        PackageInstaller.Session session = null;
        try {
            sessionId = installer.createSession(params);
            session = installer.openSession(sessionId);
            try (InputStream in = new FileInputStream(apkFile);
                 OutputStream out = session.openWrite("base.apk", 0L, size)) {
                byte[] buf = new byte[64 * 1024];
                long written = 0L;
                int lastPct = -1;
                int r;
                while ((r = in.read(buf)) > 0) {
                    out.write(buf, 0, r);
                    written += r;
                    int pct = size > 0 ? (int) ((written * 100L) / size) : 0;
                    if (pct != lastPct) {
                        lastPct = pct;
                        final int p = pct;
                        mainHandler.post(() -> setBusy(true, p));
                    }
                }
                session.fsync(out);
            }

            Intent cb = new Intent(this, UpdaterStatusReceiver.class);
            cb.setAction(UpdaterStatusReceiver.ACTION_STATUS);
            cb.setPackage(getPackageName());
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT |
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(this, sessionId, cb, piFlags);

            postLog("Session #" + sessionId + " committed — waiting for Android confirmation / verification…", false);
            session.commit(pi.getIntentSender());
            session.close();
        } catch (Exception e) {
            if (session != null) {
                try { session.close(); } catch (Exception ignored) {}
            }
            if (sessionId >= 0) {
                try { installer.abandonSession(sessionId); } catch (Exception ignored) {}
            }
            throw e;
        }
    }

    private void downloadFile(String urlStr, File dest, long declaredSize) throws Exception {
        File part = new File(dest.getParentFile(), dest.getName() + ".part");
        HttpURLConnection conn = openConn(urlStr);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IllegalStateException("HTTP " + code + " downloading APK");
            }
            long total = conn.getContentLengthLong() > 0 ? conn.getContentLengthLong() : declaredSize;
            long got = 0L;
            int lastPct = -1;
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[64 * 1024];
                int r;
                while ((r = in.read(buf)) > 0) {
                    out.write(buf, 0, r);
                    got += r;
                    int pct = total > 0 ? (int) ((got * 100L) / total) : -1;
                    if (pct != lastPct) {
                        lastPct = pct;
                        final int p = pct;
                        final long g = got;
                        mainHandler.post(() -> {
                            setBusy(true, p);
                            statusLogView.setText("Downloading APK: " + humanMb(g) + " / " + humanMb(total) + " (" + p + "%)");
                        });
                    }
                }
                out.getFD().sync();
            }
            if (dest.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
            }
            if (!part.renameTo(dest)) {
                throw new IllegalStateException("Could not finalize downloaded APK file");
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String httpGetText(String urlStr) throws Exception {
        HttpURLConnection conn = openConn(urlStr);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IllegalStateException("HTTP " + code + " fetching latest.json");
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openConn(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(45_000);
        conn.setRequestProperty("User-Agent", "KylaqUpdater/1.0 (Android " + Build.VERSION.SDK_INT + ")");
        return conn;
    }

    private static String sha256File(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[16 * 1024];
            int r;
            while ((r = in.read(buf)) > 0) {
                md.update(buf, 0, r);
            }
        }
        return toHex(md.digest());
    }

    @SuppressWarnings("deprecation")
    private static String extractCertSha256(PackageInfo info) {
        try {
            Signature sig = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                SigningInfo si = info.signingInfo;
                if (si != null) {
                    Signature[] arr = si.hasMultipleSigners() ? si.getApkContentsSigners() : si.getSigningCertificateHistory();
                    if (arr != null && arr.length > 0) sig = arr[0];
                }
            }
            if (sig == null && info.signatures != null && info.signatures.length > 0) {
                sig = info.signatures[0];
            }
            if (sig == null) return "none";
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(sig.toByteArray()));
        } catch (Exception e) {
            return "error";
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    private static String humanMb(long bytes) {
        if (bytes <= 0L) return "unknown size";
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private void postLog(String msg, boolean isError) {
        mainHandler.post(() -> updateLog(msg, isError));
    }

    private void updateLog(String msg, boolean isError) {
        statusLogView.setTextColor(isError ? Color.parseColor("#FF7B72") : Color.parseColor("#E6EDF3"));
        statusLogView.setText(msg);
    }

    private void setBusy(boolean busy, int pct) {
        downloadInstallBtn.setEnabled(!busy);
        pickLocalApkBtn.setEnabled(!busy);
        if (!busy) {
            progressBar.setVisibility(View.GONE);
        } else {
            progressBar.setVisibility(View.VISIBLE);
            progressBar.setIndeterminate(pct < 0);
            if (pct >= 0) progressBar.setProgress(pct);
        }
    }

    private Button styledButton(String label, String bgHex, int textColor) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setBackground(roundedBox(bgHex, "#30363D"));
        b.setPadding(dp(14), dp(12), dp(14), dp(12));
        b.setGravity(Gravity.CENTER);
        return b;
    }

    private GradientDrawable roundedBox(String fillHex, String strokeHex) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(fillHex));
        gd.setCornerRadius(dp(12));
        gd.setStroke(dp(1), Color.parseColor(strokeHex));
        return gd;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
