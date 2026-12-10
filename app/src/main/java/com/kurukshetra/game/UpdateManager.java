package com.kurukshetra.game;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class UpdateManager {
    private static final String RELEASE_API =
        "https://api.github.com/repos/clashingrithu/kurukshetra-android/releases/latest";
    private static final String APK_NAME = "app-release.apk";

    private final Activity activity;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean checking;
    private boolean waitingForInstallPermission;
    private boolean receiverRegistered;
    private long downloadId = -1L;

    private final BroadcastReceiver downloadReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!DownloadManager.ACTION_DOWNLOAD_COMPLETE.equals(intent.getAction())) return;
            long completedId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L);
            if (completedId != downloadId) return;
            DownloadManager manager = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
            DownloadManager.Query query = new DownloadManager.Query().setFilterById(downloadId);
            try (android.database.Cursor cursor = manager.query(query)) {
                if (cursor != null && cursor.moveToFirst()
                    && cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        == DownloadManager.STATUS_SUCCESSFUL) {
                    installDownloadedApk();
                } else {
                    toast("Update download failed. Please try again.");
                }
            } catch (Exception e) {
                toast("Could not prepare the update.");
            }
            unregisterReceiver();
        }
    };

    public UpdateManager(Activity activity) {
        this.activity = activity;
    }

    public void checkForUpdate() {
        if (checking || activity.isFinishing()) return;
        checking = true;
        executor.execute(() -> {
            String tag = null;
            String apkUrl = null;
            try {
                HttpURLConnection connection = (HttpURLConnection)
                    new URL(RELEASE_API).openConnection();
                connection.setRequestMethod("GET");
                connection.setConnectTimeout(10000);
                connection.setReadTimeout(10000);
                connection.setRequestProperty("Accept", "application/vnd.github+json");
                connection.setRequestProperty("User-Agent", "Kurukshetra-Android");
                int status = connection.getResponseCode();
                if (status == 200) {
                    StringBuilder body = new StringBuilder();
                    try (InputStream in = connection.getInputStream()) {
                        byte[] buffer = new byte[4096];
                        int count;
                        while ((count = in.read(buffer)) != -1) body.append(new String(buffer, 0, count, "UTF-8"));
                    }
                    JSONObject release = new JSONObject(body.toString());
                    if (!release.optBoolean("draft", true) && !release.optBoolean("prerelease", true)) {
                        tag = release.optString("tag_name", "");
                        JSONArray assets = release.optJSONArray("assets");
                        if (assets != null) {
                            for (int i = 0; i < assets.length(); i++) {
                                JSONObject asset = assets.getJSONObject(i);
                                if (APK_NAME.equals(asset.optString("name"))) {
                                    apkUrl = asset.optString("browser_download_url", null);
                                    break;
                                }
                            }
                        }
                    }
                }
                connection.disconnect();
            } catch (Exception ignored) {
            }

            final String latestTag = tag;
            final String latestApk = apkUrl;
            main.post(() -> {
                checking = false;
                if (activity.isFinishing() || latestTag == null || latestApk == null) return;
                String installed = installedVersion();
                if (isNewer(latestTag, installed)) showUpdateDialog(latestTag, latestApk);
            });
        });
    }

    private String installedVersion() {
        try {
            PackageInfo info = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            return info.versionName == null ? "0" : info.versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    private boolean isNewer(String latest, String current) {
        String a = latest.startsWith("v") || latest.startsWith("V") ? latest.substring(1) : latest;
        String b = current.startsWith("v") || current.startsWith("V") ? current.substring(1) : current;
        if (b.startsWith("dev-")) return true;
        try {
            String[] left = a.split("\\.");
            String[] right = b.split("\\.");
            for (int i = 0; i < Math.max(left.length, right.length); i++) {
                int x = i < left.length ? Integer.parseInt(left[i].replaceAll("[^0-9].*$", "")) : 0;
                int y = i < right.length ? Integer.parseInt(right[i].replaceAll("[^0-9].*$", "")) : 0;
                if (x != y) return x > y;
            }
            return false;
        } catch (Exception e) {
            return !latest.equals(current);
        }
    }

    private void showUpdateDialog(String version, String apkUrl) {
        if (activity.isFinishing()) return;
        new AlertDialog.Builder(activity)
            .setTitle("Update available")
            .setMessage("Kurukshetra " + version + " is ready. Download and install the latest version?")
            .setNegativeButton("Later", (dialog, which) -> {})
            .setPositiveButton("Update", (dialog, which) -> downloadUpdate(apkUrl, version))
            .show();
    }

    private void downloadUpdate(String apkUrl, String version) {
        try {
            File old = new File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "kurukshetra-update.apk");
            if (old.exists()) old.delete();
            DownloadManager manager = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(apkUrl));
            request.setTitle("Kurukshetra " + version);
            request.setDescription("Downloading game update");
            request.setMimeType("application/vnd.android.package-archive");
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, "kurukshetra-update.apk");
            downloadId = manager.enqueue(request);
            registerReceiver();
            toast("Update download started.");
        } catch (Exception e) {
            toast("Could not start the update download.");
        }
    }

    private void registerReceiver() {
        if (receiverRegistered) return;
        IntentFilter filter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        if (Build.VERSION.SDK_INT >= 33)
            activity.registerReceiver(downloadReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else
            activity.registerReceiver(downloadReceiver, filter);
        receiverRegistered = true;
    }

    private void unregisterReceiver() {
        if (!receiverRegistered) return;
        try { activity.unregisterReceiver(downloadReceiver); } catch (Exception ignored) {}
        receiverRegistered = false;
    }

    private void installDownloadedApk() {
        File apk = new File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "kurukshetra-update.apk");
        if (!apk.isFile() || apk.length() == 0) {
            toast("Downloaded update file is missing.");
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            waitingForInstallPermission = true;
            new AlertDialog.Builder(activity)
                .setTitle("Allow app updates")
                .setMessage("Allow Kurukshetra to request APK installations. Android will ask you to confirm each update.")
                .setPositiveButton("Open settings", (d, w) -> {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName()));
                    activity.startActivity(intent);
                })
                .setNegativeButton("Cancel", (d, w) -> {})
                .show();
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(activity,
                activity.getPackageName() + ".fileprovider", apk);
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(uri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(install);
        } catch (Exception e) {
            toast("Android could not open the installer.");
        }
    }

    public void onResume() {
        if (waitingForInstallPermission) {
            waitingForInstallPermission = false;
            if (Build.VERSION.SDK_INT < 26 || activity.getPackageManager().canRequestPackageInstalls())
                installDownloadedApk();
        }
    }

    private void toast(String message) {
        main.post(() -> {
            if (!activity.isFinishing())
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
        });
    }

    private void release() {
        unregisterReceiver();
        executor.shutdownNow();
    }

    public void releaseManager() { release(); }
}
