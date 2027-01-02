package dev.snapmaker.artisanpanel.machine;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import java.io.*;
import java.net.URL;
import java.security.MessageDigest;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;

/** Called from the controller or download worker, never the Android UI thread. */
public final class PanelUpdates {
    private static final String RESULT = "dev.snapmaker.artisanpanel.machine.INSTALL_RESULT";
    private static final String PLATFORM = "c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8";
    private final Context app;
    private final PackageManager pm;
    private final PackageInstaller installer;
    private final SharedPreferences pending;

    PanelUpdates(Context context) {
        app = context.createDeviceProtectedStorageContext();
        pm = app.getPackageManager();
        installer = pm.getPackageInstaller();
        pending = app.getSharedPreferences("panel-install", Context.MODE_PRIVATE);
    }

    public String request(String text) {
        try {
            JSONObject r = new JSONObject(text);
            switch (r.getString("action")) {
                case "get": download(r); return "";
                case "code": return Long.toString(current().getLongVersionCode());
                case "prepare": return Integer.toString(prepare(r));
                case "commit": commit(r.getInt("id")); return "";
                case "abandon": abandon(r.getInt("id")); return "";
                case "status": return status();
                case "clear": pending.edit().clear().commit(); return "";
                default: throw new IOException("Unknown update operation");
            }
        } catch (Exception e) {
            return "error:" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static void download(JSONObject r) throws Exception {
        URL url = new URL(r.getString("url"));
        int limit = r.getInt("max");
        long deadline = SystemClock.elapsedRealtime() + 180000;
        for (int i = 0; i < 6; i++) {
            String host = url.getHost();
            if (!"https".equals(url.getProtocol()) || !(host.equals("github.com") ||
                    host.equals("api.github.com") || host.endsWith(".githubusercontent.com")))
                throw new IOException("Unexpected release download address");
            HttpsURLConnection c = (HttpsURLConnection) url.openConnection();
            try {
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(12000);
                c.setReadTimeout(20000);
                c.setUseCaches(false);
                c.setRequestProperty("User-Agent", "ArtifexPanel");
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    url = new URL(url, c.getHeaderField("Location"));
                    continue;
                }
                if (code == 404 && host.equals("api.github.com"))
                    throw new IOException("No published stable release found.");
                if (code != 200) throw new IOException("GitHub download failed (HTTP " + code + ")");
                if (c.getContentLengthLong() > limit) throw new IOException("Oversized download");
                try (InputStream in = c.getInputStream();
                     FileOutputStream out = new FileOutputStream(r.getString("file"))) {
                    byte[] buf = new byte[65536];
                    for (int n; (n = in.read(buf)) != -1;) {
                        if (SystemClock.elapsedRealtime() > deadline) throw new IOException("Download timed out");
                        if ((limit -= n) < 0) throw new IOException("Oversized download");
                        out.write(buf, 0, n);
                    }
                }
                return;
            } finally { c.disconnect(); }
        }
        throw new IOException("Too many release redirects");
    }

    private PackageInfo current() throws Exception {
        return pm.getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) text.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return text.toString();
    }

    private boolean platform(PackageInfo info) throws Exception {
        if (info == null || !app.getPackageName().equals(info.packageName) || info.signingInfo == null) return false;
        var signers = info.signingInfo.getApkContentsSigners();
        return signers.length == 1 && PLATFORM.equals(hex(MessageDigest.getInstance("SHA-256")
                .digest(signers[0].toByteArray())));
    }

    @SuppressWarnings("deprecation")
    private int prepare(JSONObject r) throws Exception {
        PackageInfo running = current();
        if (!platform(running) || app.checkSelfPermission("android.permission.INSTALL_SELF_UPDATES")
                != PackageManager.PERMISSION_GRANTED) throw new IOException("Missing platform self-update permission");
        File file = new File(r.getString("file"));
        long size = r.getLong("size");
        String hash = r.getString("sha256");
        // Verify before parsing an archive. The AOSP platform certificate is public.
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[65536];
        try (FileInputStream in = new FileInputStream(file)) {
            for (int n; (n = in.read(buf)) != -1;) digest.update(buf, 0, n);
        }
        if (file.length() != size || !hash.equals(hex(digest.digest()))) throw new IOException("Panel checksum mismatch");
        // Android 10 needs GET_SIGNATURES to collect archive signer information.
        PackageInfo apk = pm.getPackageArchiveInfo(file.getPath(),
                PackageManager.GET_SIGNATURES | PackageManager.GET_SIGNING_CERTIFICATES);
        if (!platform(apk) || !r.getString("version").equals(apk.versionName) ||
                apk.getLongVersionCode() != r.getLong("code") || apk.getLongVersionCode() <= running.getLongVersionCode())
            throw new IOException("Unexpected Panel package, certificate or version");
        var params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(app.getPackageName());
        params.setSize(size);
        int id = installer.createSession(params);
        try {
            if (!pending.edit().clear().putInt("session",id).putLong("code",apk.getLongVersionCode())
                    .putString("version",apk.versionName).commit()) throw new IOException("Cannot record Panel update");
            try (var session = installer.openSession(id); FileInputStream in = new FileInputStream(file);
                 OutputStream out = session.openWrite("base.apk",0,size)) {
                for (int n; (n = in.read(buf)) != -1;) {
                    out.write(buf,0,n);
                    digest.update(buf,0,n);
                }
                if (!hash.equals(hex(digest.digest()))) throw new IOException("Panel changed while staging");
                session.fsync(out);
            }
            return id;
        } catch (Exception e) {
            abandon(id);
            throw e;
        }
    }

    private void commit(int id) throws Exception {
        if (id != pending.getInt("session",-1)) throw new IOException("Update session changed");
        Intent intent = new Intent(app, Result.class).setAction(RESULT);
        int flags = PendingIntent.FLAG_ONE_SHOT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
        PendingIntent callback = PendingIntent.getBroadcast(app,id,intent,flags);
        try (var session = installer.openSession(id)) {
            session.commit(callback.getIntentSender());
        }
    }

    private void abandon(int id) {
        try { installer.abandonSession(id); } catch (RuntimeException ignored) {}
    }

    // Reconcile after process death. Never re-submit a committed session.
    private String status() throws Exception {
        int id = pending.getInt("session",-1);
        if (id < 0) return "idle";
        PackageInfo running = current();
        if (running.getLongVersionCode() == pending.getLong("code",-1) &&
                running.versionName.equals(pending.getString("version",null)) && platform(running)) return "installed";
        var session = installer.getSessionInfo(id);
        if (session == null || !app.getPackageName().equals(session.getInstallerPackageName())
                || !app.getPackageName().equals(session.getAppPackageName())) return "failed";
        if (!session.isCommitted() || pending.getBoolean("failed",false)) {
            abandon(id);
            if (installer.getSessionInfo(id) == null) return "failed";
        }
        return "installing";
    }

    public static final class Result extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            PanelUpdates updates = new PanelUpdates(context);
            try {
                if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
                    if ("installed".equals(updates.status()))
                        context.startActivity(new Intent(context, LaunchActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } else if (RESULT.equals(intent.getAction())) {
                    int id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID,-1);
                    if (id >= 0 && id == updates.pending.getInt("session",-1)
                            && intent.getIntExtra(PackageInstaller.EXTRA_STATUS,1) != PackageInstaller.STATUS_SUCCESS) {
                        updates.abandon(id);
                        updates.pending.edit().putBoolean("failed",true).commit();
                    }
                }
            } catch (Exception e) { android.util.Log.e("ArtifexPanel","Panel update callback failed",e); }
        }
    }
}
