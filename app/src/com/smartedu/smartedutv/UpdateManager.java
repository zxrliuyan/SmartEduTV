package com.smartedu.smartedutv;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Background updater for GitHub Releases.
 *
 * The update path is deliberately best-effort: a failed check, download, verification
 * or install must never interfere with normal app usage. No update work runs on the UI
 * thread, all network calls have timeouts, and the downloaded APK is checked before it
 * is handed to Android's package installer.
 */
final class UpdateManager {
    private static final String TAG = "SmartEduTV/Update";
    private static final String RELEASE_API =
            "https://api.github.com/repos/zxrliuyan/SmartEduTV/releases/latest";
    private static final String APK_NAME = "SmartEduTV.apk";
    private static final String PREFS = "smartedu_tv_update";
    private static final String PREF_LAST_CHECK = "last_check";
    private static final String PREF_LAST_ATTEMPT = "last_attempt";
    private static final String PREF_LAST_LAUNCH = "last_auto_launch";
    private static final long CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    private static final long RETRY_INTERVAL_MS = 30L * 60L * 1000L;
    private static final long AUTO_LAUNCH_DEDUPE_MS = 60L * 1000L;
    private static final int MAX_APK_BYTES = 200 * 1024 * 1024;
    private static final int MAX_RELEASE_JSON_BYTES = 512 * 1024;
    private static final AtomicBoolean BUSY = new AtomicBoolean(false);

    private UpdateManager() {}

    /** Called once from the main screen. At most one automatic check per 24 hours. */
    static void checkOnStart(Context context) {
        try {
            Context app = context.getApplicationContext();
            SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long now = System.currentTimeMillis();
            long lastCheck = prefs.getLong(PREF_LAST_CHECK, 0L);
            long lastAttempt = prefs.getLong(PREF_LAST_ATTEMPT, 0L);
            if (now - lastCheck >= 0L && now - lastCheck < CHECK_INTERVAL_MS) return;
            if (now - lastAttempt >= 0L && now - lastAttempt < RETRY_INTERVAL_MS) return;
            startCheck(app, false);
        } catch (Throwable t) {
            Log.w(TAG, "auto update check skipped", t);
        }
    }

    /** Called from the visible \"检查更新\" button. Bypasses the automatic interval. */
    static void checkNow(Context context) {
        try {
            startCheck(context.getApplicationContext(), true);
        } catch (Throwable t) {
            Log.w(TAG, "manual update check skipped", t);
        }
    }

    private static void startCheck(final Context app, final boolean manual) {
        if (!BUSY.compareAndSet(false, true)) {
            if (manual) toast(app, "正在检查更新，请稍候…");
            return;
        }
        try {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putLong(PREF_LAST_ATTEMPT, System.currentTimeMillis()).apply();
        } catch (Throwable ignored) {}
        if (manual) toast(app, "正在检查更新…");
        try {
            Thread thread = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        doCheck(app, manual);
                    } catch (Throwable t) {
                        Log.w(TAG, "update check failed", t);
                        if (manual) toast(app, "检查更新失败，不影响正常使用");
                    } finally {
                        BUSY.set(false);
                    }
                }
            }, "SmartEduTV-update");
            thread.setDaemon(true);
            thread.start();
        } catch (Throwable t) {
            BUSY.set(false);
            Log.w(TAG, "unable to start update thread", t);
            if (manual) toast(app, "检查更新失败，不影响正常使用");
        }
    }

    private static void doCheck(Context app, boolean manual) {
        boolean announced = false;
        try {
            JSONObject release = fetchLatestRelease(app);
            String tag = release.optString("tag_name", "").trim();
            String latest = normalizeVersion(tag);
            String current = currentVersionName(app);
            if (latest.isEmpty() || compareVersions(latest, current) <= 0) {
                markChecked(app);
                cleanupDownloads(app);
                if (manual) toast(app, "已是最新版本 v" + current);
                return;
            }
            JSONObject asset = chooseApkAsset(release.optJSONArray("assets"));
            if (asset == null) throw new IOException("最新版本没有可用的 APK");
            announced = true;
            toast(app, "发现新版本 " + tag + "，正在下载更新…");
            File apk = downloadApk(app, asset);
            verifyDownloadedApk(app, apk);
            markChecked(app);
            toast(app, "更新下载完成，正在打开系统安装界面…");
            installApk(app, apk);
        } catch (Throwable t) {
            Log.w(TAG, "update check failed", t);
            if (manual || announced) toast(app, "更新未完成，仍可正常使用");
        }
    }

    private static JSONObject fetchLatestRelease(Context app) throws Exception {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(RELEASE_API).openConnection();
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            connection.setRequestProperty("User-Agent", "SmartEduTV/" + currentVersionName(app));
            int code = connection.getResponseCode();
            if (code != 200) throw new IOException("GitHub API HTTP " + code);
            byte[] body = readAll(connection.getInputStream(), MAX_RELEASE_JSON_BYTES);
            return new JSONObject(new String(body, StandardCharsets.UTF_8));
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static JSONObject chooseApkAsset(JSONArray assets) {
        if (assets == null) return null;
        JSONObject fallback = null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) continue;
            String name = asset.optString("name", "");
            if (!name.toLowerCase(Locale.US).endsWith(".apk")) continue;
            if (APK_NAME.equalsIgnoreCase(name)) return asset;
            if (fallback == null) fallback = asset;
        }
        return fallback;
    }

    private static File downloadApk(Context app, JSONObject asset) throws Exception {
        String url = asset.optString("browser_download_url", "");
        if (!url.startsWith("https://")) throw new IOException("更新地址无效");
        long expected = asset.optLong("size", 0L);
        if (expected <= 0L || expected > MAX_APK_BYTES) throw new IOException("APK 大小异常");
        String digest = asset.optString("digest", "").trim().toLowerCase(Locale.US);
        File dir = updateDir(app);
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建更新目录");
        File target = new File(dir, APK_NAME);
        File part = new File(dir, APK_NAME + ".part");
        deleteQuietly(part);
        HttpURLConnection connection = null;
        boolean success = false;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(20000);
            connection.setReadTimeout(60000);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("User-Agent", "SmartEduTV/" + currentVersionName(app));
            connection.setRequestProperty("Accept", "application/octet-stream");
            int code = connection.getResponseCode();
            if (code != 200) throw new IOException("下载更新 HTTP " + code);
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            long total = 0L;
            try (InputStream in = connection.getInputStream();
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buffer = new byte[65536];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    if (total > MAX_APK_BYTES) throw new IOException("更新包过大");
                    out.write(buffer, 0, read);
                    sha.update(buffer, 0, read);
                }
                out.flush();
                out.getFD().sync();
            }
            if (total != expected) throw new IOException("更新包大小不一致");
            if (digest.startsWith("sha256:")) {
                String actual = hex(sha.digest());
                if (!digest.substring(7).equals(actual)) {
                    throw new IOException("更新包 SHA-256 校验失败");
                }
            } else if (!digest.isEmpty()) {
                throw new IOException("不支持的更新包校验算法");
            }
            if (target.exists() && !target.delete()) throw new IOException("无法替换旧更新包");
            if (!part.renameTo(target)) throw new IOException("无法保存更新包");
            success = true;
            return target;
        } finally {
            if (connection != null) connection.disconnect();
            if (!success) deleteQuietly(part);
        }
    }

    private static void verifyDownloadedApk(Context app, File apk) throws Exception {
        PackageManager pm = app.getPackageManager();
        PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), 0);
        if (archive == null || archive.packageName == null) {
            throw new IOException("下载文件不是有效 APK");
        }
        if (!app.getPackageName().equals(archive.packageName)) {
            throw new IOException("更新包包名不一致");
        }
        PackageInfo current = pm.getPackageInfo(app.getPackageName(), 0);
        if (archive.versionCode <= current.versionCode) {
            throw new IOException("更新包版本未提升");
        }
    }

    private static void installApk(Context app, File apk) throws Exception {
        PackageManager pm = app.getPackageManager();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !pm.canRequestPackageInstalls()) {
            toast(app, "请先允许本应用安装未知应用，再点“检查更新”重试");
            try {
                Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + app.getPackageName()));
                settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                app.startActivity(settings);
            } catch (Throwable ignored) {}
            return;
        }
        PackageInstaller installer = pm.getPackageInstaller();
        if (installer == null) throw new IOException("系统安装器不可用");
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(app.getPackageName());
        params.setSize(apk.length());
        int sessionId = installer.createSession(params);
        boolean committed = false;
        PackageInstaller.Session session = null;
        try {
            session = installer.openSession(sessionId);
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("base.apk", 0L, apk.length())) {
                byte[] buffer = new byte[65536];
                int read;
                while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
                out.flush();
                session.fsync(out);
            }
            Intent result = new Intent(app, UpdateInstallReceiver.class);
            result.setAction(UpdateInstallReceiver.ACTION_INSTALL_RESULT);
            result.setPackage(app.getPackageName());
            PendingIntent pending = PendingIntent.getBroadcast(
                    app, sessionId, result, PendingIntent.FLAG_UPDATE_CURRENT);
            session.commit(pending.getIntentSender());
            committed = true;
        } finally {
            if (session != null) {
                try { session.close(); } catch (Throwable ignored) {}
            }
            if (!committed) {
                try { installer.abandonSession(sessionId); } catch (Throwable ignored) {}
            }
        }
    }

    /** Prevents both PackageInstaller success and MY_PACKAGE_REPLACED from opening two windows. */
    static boolean claimAutoLaunch(Context context) {
        try {
            SharedPreferences prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long now = System.currentTimeMillis();
            long last = prefs.getLong(PREF_LAST_LAUNCH, 0L);
            if (now - last >= 0L && now - last < AUTO_LAUNCH_DEDUPE_MS) return false;
            prefs.edit().putLong(PREF_LAST_LAUNCH, now).commit();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "auto launch claim failed", t);
            return false;
        }
    }

    private static void markChecked(Context app) {
        try {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putLong(PREF_LAST_CHECK, System.currentTimeMillis()).apply();
        } catch (Throwable ignored) {}
    }

    private static void cleanupDownloads(Context app) {
        try {
            File[] files = updateDir(app).listFiles();
            if (files == null) return;
            for (File file : files) if (file.isFile()) deleteQuietly(file);
        } catch (Throwable ignored) {}
    }

    private static File updateDir(Context app) {
        return new File(app.getCacheDir(), "updates");
    }

    private static void deleteQuietly(File file) {
        try { if (file != null && file.exists()) file.delete(); } catch (Throwable ignored) {}
    }

    private static String currentVersionName(Context app) {
        try {
            PackageInfo info = app.getPackageManager()
                    .getPackageInfo(app.getPackageName(), 0);
            return info.versionName == null ? "0" : info.versionName;
        } catch (Throwable t) {
            return "0";
        }
    }

    private static byte[] readAll(InputStream in, int maxBytes) throws IOException {
        try (InputStream input = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) throw new IOException("响应过大");
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static String hex(byte[] data) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] result = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            int value = data[i] & 0xff;
            result[i * 2] = digits[value >>> 4];
            result[i * 2 + 1] = digits[value & 0x0f];
        }
        return new String(result);
    }

    static String normalizeVersion(String value) {
        if (value == null) return "";
        String text = value.trim();
        int start = 0;
        while (start < text.length() && !Character.isDigit(text.charAt(start))) start++;
        StringBuilder result = new StringBuilder();
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isDigit(c) || c == '.') result.append(c);
            else break;
        }
        while (result.length() > 0 && result.charAt(result.length() - 1) == '.') {
            result.deleteCharAt(result.length() - 1);
        }
        return result.toString();
    }

    static int compareVersions(String left, String right) {
        String a = normalizeVersion(left);
        String b = normalizeVersion(right);
        String[] pa = a.isEmpty() ? new String[0] : a.split("\\.");
        String[] pb = b.isEmpty() ? new String[0] : b.split("\\.");
        int count = Math.max(pa.length, pb.length);
        for (int i = 0; i < count; i++) {
            long x = versionPart(pa, i);
            long y = versionPart(pb, i);
            if (x < y) return -1;
            if (x > y) return 1;
        }
        return 0;
    }

    private static long versionPart(String[] parts, int index) {
        if (index >= parts.length || parts[index].isEmpty()) return 0L;
        try {
            return Long.parseLong(parts[index]);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static void toast(final Context context, final String message) {
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override public void run() {
                    try {
                        Toast.makeText(context.getApplicationContext(), message,
                                Toast.LENGTH_LONG).show();
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
    }
}
