package com.aistudio.obdlogger.updater;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.os.Build;
import java.io.File;

/**
 * Receives asynchronous PackageInstaller.Session status callbacks and forwards both
 * confirmation intents and exact Android OS failure codes to UpdaterActivity.
 */
public final class UpdaterStatusReceiver extends BroadcastReceiver {

    public static final String ACTION_STATUS = "com.aistudio.obdlogger.updater.ACTION_INSTALL_STATUS";
    public static final String PREFS_NAME = "kylaq_updater_status";
    public static final String KEY_STATUS_TEXT = "status_text";
    public static final String KEY_IS_ERROR = "is_error";

    public interface Listener {
        void onInstallStatus(String message, boolean isError);
    }

    private static volatile Listener activeListener;

    public static void setListener(Listener listener) {
        activeListener = listener;
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_STATUS.equals(intent.getAction())) {
            return;
        }
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        int sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        String rawMsg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmIntent;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                confirmIntent = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
            } else {
                confirmIntent = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            }
            if (confirmIntent != null) {
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                publish(context, "Android confirmation opened (session " + sessionId + ") — tap \"Update\" to finish.", false);
                try {
                    context.startActivity(confirmIntent);
                } catch (Exception e) {
                    publish(context, "Failed to launch Android confirmation screen: " + e, true);
                }
            } else {
                publish(context, "STATUS_PENDING_USER_ACTION arrived without EXTRA_INTENT.", true);
            }
            return;
        }

        if (status == PackageInstaller.STATUS_SUCCESS) {
            cleanupStagedApks(context);
            publish(
                context,
                "SUCCESS! Kylaq TSI Coach was updated in place with all trips, recordings, " +
                    "fuel logs, and permissions intact.\n\nYou can now open Kylaq TSI Coach " +
                    "(and uninstall this Kylaq Updater helper anytime).",
                false
            );
            return;
        }

        String statusName = statusName(status);
        String detail = (rawMsg != null && !rawMsg.trim().isEmpty()) ? rawMsg.trim() : "(no extra message)";
        String report = "INSTALL FAILED\n" +
            "• Status code: " + status + " (" + statusName + ")\n" +
            "• Android OS detail: " + detail + "\n\n" +
            explain(status, detail);
        publish(context, report, true);
    }

    private static void cleanupStagedApks(Context context) {
        try {
            File dir = new File(context.getFilesDir(), "staged");
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void publish(Context context, String message, boolean isError) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs.edit()
                .putString(KEY_STATUS_TEXT, message)
                .putBoolean(KEY_IS_ERROR, isError)
                .apply();
        } catch (Exception ignored) {
        }
        Listener l = activeListener;
        if (l != null) {
            l.onInstallStatus(message, isError);
        }
    }

    private static String statusName(int status) {
        switch (status) {
            case PackageInstaller.STATUS_FAILURE: return "STATUS_FAILURE";
            case PackageInstaller.STATUS_FAILURE_BLOCKED: return "STATUS_FAILURE_BLOCKED";
            case PackageInstaller.STATUS_FAILURE_ABORTED: return "STATUS_FAILURE_ABORTED";
            case PackageInstaller.STATUS_FAILURE_INVALID: return "STATUS_FAILURE_INVALID";
            case PackageInstaller.STATUS_FAILURE_CONFLICT: return "STATUS_FAILURE_CONFLICT";
            case PackageInstaller.STATUS_FAILURE_STORAGE: return "STATUS_FAILURE_STORAGE";
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE: return "STATUS_FAILURE_INCOMPATIBLE";
            default: return "UNKNOWN_" + status;
        }
    }

    private static String explain(int status, String detail) {
        String up = detail.toUpperCase();
        if (status == PackageInstaller.STATUS_FAILURE_BLOCKED || up.contains("VERIFICATION") || up.contains("PLAY PROTECT")) {
            return "Cause: Google Play Protect or ColorOS security blocked or timed out scanning the APK.\n" +
                "Fix: Open Play Store -> Profile -> Play Protect -> Settings gear -> turn OFF 'Scan apps with Play Protect' for 30 seconds, tap Install again, then turn it back ON.";
        }
        if (status == PackageInstaller.STATUS_FAILURE_CONFLICT || up.contains("INCOMPATIBLE") || up.contains("SIGNATURE")) {
            return "Cause: Signature mismatch between the installed Kylaq TSI Coach and the new APK.";
        }
        if (status == PackageInstaller.STATUS_FAILURE_STORAGE || up.contains("STORAGE")) {
            return "Cause: Insufficient free internal storage in /data.";
        }
        if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
            return "Cause: Confirmation dialog was cancelled or dismissed.";
        }
        return "Share or copy this diagnostic text so we can pinpoint the exact OS check.";
    }
}
