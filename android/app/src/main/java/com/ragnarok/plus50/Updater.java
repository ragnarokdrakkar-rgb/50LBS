package com.ragnarok.plus50;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Posodobitve iz GitHub Releases: najnovejša izdaja ima oznako "v<številka>" in datoteko plus50.apk.
 *
 * APK se prenese s sistemskim upraviteljem prenosov v mapo Prenosi (ne v začasni predpomnilnik),
 * zato datoteka ostane na voljo, tudi če telefon (npr. Huawei) med vpisom gesla zapre okno namestitve.
 */
final class Updater {
    static final String LATEST_APK =
            "https://github.com/" + BuildConfig.UPDATE_REPO + "/releases/latest/download/plus50.apk";
    private static final String PREFS = "updater";
    private static final long SNOOZE_MS = 3L * 24 * 60 * 60 * 1000;   // »Kasneje« = 3 dni mir za to različico

    private static Uri pendingApk;     // prenesen APK, ki čaka na dovoljenje za nameščanje

    private Updater() { }

    static void check(MainActivity a, boolean manual) {
        if (manual) a.notifyWeb("Preverjam posodobitve…");
        new Thread(() -> {
            try {
                String body = get("https://api.github.com/repos/" + BuildConfig.UPDATE_REPO + "/releases/latest");
                JSONObject rel = new JSONObject(body);
                int latest = parseVersion(rel.optString("tag_name"));
                String apkUrl = null;
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject as = assets.getJSONObject(i);
                        if (as.optString("name").endsWith(".apk")) { apkUrl = as.optString("browser_download_url"); break; }
                    }
                }
                final String url = apkUrl;
                final String notes = cleanNotes(rel.optString("body", ""));
                a.runOnUiThread(() -> {
                    if (a.isFinishing()) return;
                    if (latest > BuildConfig.VERSION_CODE && url != null) {
                        if (!manual && snoozed(a, latest)) return;
                        new AlertDialog.Builder(a)
                                .setTitle("Nova različica 1." + latest)
                                .setMessage("Imaš " + BuildConfig.VERSION_NAME + ". Podatki ostanejo shranjeni."
                                        + (notes.isEmpty() ? "" : "\n\n" + notes))
                                .setPositiveButton("Posodobi", (d, w) -> download(a, url, latest))
                                .setNegativeButton("Kasneje", (d, w) -> snooze(a, latest))
                                .setNeutralButton("V brskalniku", (d, w) -> openInBrowser(a, url))
                                .show();
                    } else if (manual) {
                        a.notifyWeb("Imaš najnovejšo različico (" + BuildConfig.VERSION_NAME + ").");
                    }
                });
            } catch (Exception e) {
                if (manual) a.notifyWeb("Preverjanje ni uspelo – si povezan z internetom?");
            }
        }).start();
    }

    private static void download(MainActivity a, String url, int ver) {
        final String name = "plus50-1." + ver + ".apk";
        final DownloadManager dm = (DownloadManager) a.getSystemService(Context.DOWNLOAD_SERVICE);
        final long id;
        try {
            DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url))
                    .setTitle("Program +50 1." + ver)
                    .setMimeType("application/vnd.android.package-archive")
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            if (Build.VERSION.SDK_INT >= 29) {
                r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            } else {
                // Android 9 in starejši: javna mapa bi zahtevala dodatno dovoljenje
                r.setDestinationInExternalFilesDir(a, Environment.DIRECTORY_DOWNLOADS, name);
            }
            id = dm.enqueue(r);
        } catch (Exception e) {
            showInstallError(a, "Prenosa ni bilo mogoče začeti.", url);
            return;
        }

        final AlertDialog dlg = new AlertDialog.Builder(a)
                .setTitle("Prenašam posodobitev")
                .setMessage("0 %")
                .setCancelable(false)
                .show();
        final Handler h = new Handler(Looper.getMainLooper());
        h.post(new Runnable() {
            @Override
            public void run() {
                int status = -1;
                long done = 0, total = -1;
                try (Cursor c = dm.query(new DownloadManager.Query().setFilterById(id))) {
                    if (c != null && c.moveToFirst()) {
                        status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                        done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                        total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                    }
                } catch (Exception ignored) { }
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    dlg.dismiss();
                    Uri apk = dm.getUriForDownloadedFile(id);
                    if (apk == null) { showInstallError(a, "Prenesene datoteke ni mogoče odpreti.", url); return; }
                    readyToInstall(a, apk, name);
                } else if (status == DownloadManager.STATUS_FAILED || status == -1) {
                    dlg.dismiss();
                    showInstallError(a, "Prenos posodobitve ni uspel – preveri internetno povezavo.", url);
                } else {
                    if (total > 0) dlg.setMessage((int) (done * 100 / total) + " %");
                    if (!a.isFinishing()) h.postDelayed(this, 400);
                }
            }
        });
    }

    /** Prenos končan: povej, kje je datoteka, in odpri namestitev. */
    private static void readyToInstall(Activity a, Uri apk, String name) {
        if (a.isFinishing()) return;
        new AlertDialog.Builder(a)
                .setTitle("Posodobitev prenesena")
                .setMessage("Datoteka " + name + " je v mapi Prenosi.\n\n"
                        + "Tapni »Namesti«. Če telefon vpraša za geslo ali preverjanje in se okno zapre, "
                        + "odpri aplikacijo Datoteke → Prenosi → " + name + " in namesti od tam.")
                .setPositiveButton("Namesti", (d, w) -> install(a, apk))
                .setNegativeButton("Zapri", null)
                .show();
    }

    private static void install(Activity a, Uri apk) {
        if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) {
            pendingApk = apk;
            new AlertDialog.Builder(a)
                    .setTitle("Dovoli posodobitve")
                    .setMessage("Android mora enkrat dovoliti, da Program +50 namesti posodobitev. Vklopi »Dovoli iz tega vira« in se vrni.")
                    .setPositiveButton("Odpri nastavitve", (d, w) -> a.startActivity(
                            new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName()))))
                    .setNegativeButton("Prekliči", (d, w) -> pendingApk = null)
                    .show();
            return;
        }
        pendingApk = null;
        Intent i = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(apk, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            a.startActivity(i);
        } catch (ActivityNotFoundException e) {
            showInstallError(a, "Namestitve ni bilo mogoče odpreti.", LATEST_APK);
        }
    }

    /** Ko se uporabnik vrne iz nastavitev z dovoljenjem, namestitev nadaljuj. */
    static void resumePendingInstall(Activity a) {
        if (pendingApk == null) return;
        if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) return;
        install(a, pendingApk);
    }

    /** Posodobitev ni uspela: pokaži razlog in ponudi prenos v brskalniku. */
    static void showInstallError(Activity a, String reason, String url) {
        if (a == null || a.isFinishing()) return;
        new AlertDialog.Builder(a)
                .setTitle("Posodobitev ni uspela")
                .setMessage(reason + "\n\nNamesti ročno: tapni »V brskalniku«, nato odpri Datoteke → Prenosi → plus50.apk.")
                .setPositiveButton("V brskalniku", (d, w) -> openInBrowser(a, url))
                .setNegativeButton("Zapri", null)
                .show();
    }

    private static void openInBrowser(Activity a, String url) {
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url == null ? LATEST_APK : url)));
        } catch (Exception ignored) { }
    }

    private static boolean snoozed(Context c, int ver) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return p.getInt("snoozeVer", 0) == ver && System.currentTimeMillis() - p.getLong("snoozeAt", 0) < SNOOZE_MS;
    }

    private static void snooze(Context c, int ver) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt("snoozeVer", ver).putLong("snoozeAt", System.currentTimeMillis()).apply();
    }

    /** Opis izdaje brez tehnične vrstice »Merge pull request …«. */
    private static String cleanNotes(String body) {
        StringBuilder sb = new StringBuilder();
        for (String line : body.split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("Merge pull request")) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(t);
        }
        String s = sb.toString();
        return s.length() > 400 ? s.substring(0, 400) + "…" : s;
    }

    private static int parseVersion(String tag) {
        String digits = tag.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) return 0;
        try { return Integer.parseInt(digits); } catch (NumberFormatException e) { return 0; }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "Plus50Android/" + BuildConfig.VERSION_NAME);
        int code = c.getResponseCode();
        if (code != 200) { c.disconnect(); throw new IOException("HTTP " + code); }
        return c;
    }

    private static String get(String url) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString(StandardCharsets.UTF_8.name());
        } finally {
            c.disconnect();
        }
    }
}
