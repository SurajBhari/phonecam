package com.phonecam.app;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Checks GitHub Releases for a newer APK, downloads it and hands it to the system installer. */
final class Updater {
    static final String LATEST = "https://api.github.com/repos/SurajBhari/phonecam/releases/latest";
    static final String ACTION_INSTALL_STATUS = "com.phonecam.app.INSTALL_STATUS";
    static final String EXTRA_TOKEN = "com.phonecam.app.TOKEN";
    /** Random per-process secret: proves an install-status intent came from our own PendingIntent. */
    static final String TOKEN = java.util.UUID.randomUUID().toString();

    static final class Release {
        String version, apkUrl;
        long size;
    }

    interface Progress { void update(long done, long total); }

    private Updater() { }

    /** Returns the latest release if it is newer than `current`, else null. Network call: use a background thread. */
    static Release checkNewer(String current) throws Exception {
        JSONObject o = new JSONObject(new String(get(LATEST), "UTF-8"));
        String tag = o.optString("tag_name", "").replaceFirst("^[vV]", "");
        if (tag.isEmpty() || compare(tag, current) <= 0) return null;
        JSONArray assets = o.optJSONArray("assets");
        if (assets == null) return null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.getJSONObject(i);
            if (a.optString("name").toLowerCase().endsWith(".apk")) {
                Release r = new Release();
                r.version = tag;
                r.apkUrl = a.getString("browser_download_url");
                r.size = a.optLong("size");
                return r;
            }
        }
        return null;
    }

    static int compare(String a, String b) {
        String[] x = a.split("[.-]"), y = b.split("[.-]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? parse(x[i]) : 0, q = i < y.length ? parse(y[i]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    private static int parse(String s) {
        try { return Integer.parseInt(s.replaceAll("\\D", "")); } catch (NumberFormatException e) { return 0; }
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "PhoneCam-Android");
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setInstanceFollowRedirects(true);
        return c;
    }

    private static byte[] get(String url) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    static File download(Context ctx, Release r, Progress p) throws Exception {
        File f = new File(ctx.getCacheDir(), "PhoneCam-update.apk");
        HttpURLConnection c = open(r.apkUrl);
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(f)) {
            long total = c.getContentLengthLong() > 0 ? c.getContentLengthLong() : r.size, done = 0;
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                p.update(done, total);
            }
        } finally {
            c.disconnect();
        }
        return f;
    }

    /** Streams the APK into a PackageInstaller session; Android then shows its own "Update?" prompt. */
    static void install(Activity a, File apk) throws Exception {
        PackageInstaller pi = a.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        int id = pi.createSession(params);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (OutputStream out = s.openWrite("base.apk", 0, apk.length()); InputStream in = new FileInputStream(apk)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                s.fsync(out);
            }
            Intent i = new Intent(a, MainActivity.class).setAction(ACTION_INSTALL_STATUS)
                    .putExtra(EXTRA_TOKEN, TOKEN)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            s.commit(PendingIntent.getActivity(a, 7, i, flags).getIntentSender());
        }
    }
}
