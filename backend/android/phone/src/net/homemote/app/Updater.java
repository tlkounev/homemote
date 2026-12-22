package net.homemote.app;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Automatická aktualizace aplikace z GitHub Releases.
 *
 * Release obsahuje versions.json (verze a kód aplikace) a homemote.apk. Repozitář hlásí backend
 * v /api/health (update_repo), výchozí je tlkounev/homemote. Když GitHub nejde, záloha je APK
 * z backendu (/download/homemote.apk).
 *
 * Průběh: po otevření aplikace se nová verze stáhne na pozadí do cache; instaluje se, až aplikaci
 * opustíte (onStop), aby vás nevyhodila uprostřed ovládání. Android ji nainstaluje bez dotazu
 * (aplikace aktualizuje sama sebe, má UPDATE_PACKAGES_WITHOUT_USER_ACTION a cílí na nové API).
 * Kdyby přesto chtěl potvrzení, ukáže se při příštím otevření lišta „Aktualizovat / Později“.
 */
final class Updater {
    static final long SNOOZE_MS = 24L * 3600 * 1000;   // „Později“ = připomenout zítra
    static final long CHECK_EVERY_MS = 3600L * 1000;    // kontrola nejvýš jednou za hodinu
    static final String DEFAULT_REPO = "tlkounev/homemote";

    /** Nabízená verze. */
    static final class Offer {
        final String version; final int code; final String url;
        Offer(String version, int code, String url) { this.version = version; this.code = code; this.url = url; }
    }

    interface Progress { void update(int percent); }

    private final Context ctx;
    private final SharedPreferences p;

    Updater(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        p = this.ctx.getSharedPreferences("homemote_update", Context.MODE_PRIVATE);
    }

    boolean dueForCheck() {
        return System.currentTimeMillis() - p.getLong("checked", 0) > CHECK_EVERY_MS;
    }

    /** Volat mimo hlavní vlákno. Vrací novější verzi (GitHub, jinak backend), nebo null. */
    Offer check(String base) {
        p.edit().putLong("checked", System.currentTimeMillis()).apply();
        String repo = DEFAULT_REPO;
        JSONObject health = null;
        try {
            health = Net.get(base + "/api/health", null, 8000);
            String r = health.optString("update_repo", "");
            if (r.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) repo = r;
        } catch (Exception ignored) { }
        Offer o = null;
        try {
            JSONObject v = Net.get("https://github.com/" + repo + "/releases/latest/download/versions.json", null, 15000);
            JSONObject phone = v.getJSONObject("phone");
            String tag = "v" + v.getString("backend");
            o = new Offer(phone.getString("version"), phone.getInt("code"),
                    "https://github.com/" + repo + "/releases/download/" + tag + "/" + phone.optString("apk", "homemote.apk"));
        } catch (Exception e) {
            JSONObject app = health != null ? health.optJSONObject("phone_app") : null;  // záloha: APK z backendu
            if (app != null) {
                String url = app.optString("url", "/download/homemote.apk");
                o = new Offer(app.optString("version", "?"), app.optInt("code", 0), url.startsWith("http") ? url : base + url);
            }
        }
        return o != null && o.code > BuildInfo.VERSION_CODE ? o : null;
    }

    boolean snoozed(Offer o) {
        return p.getInt("snooze_code", -1) == o.code && System.currentTimeMillis() < p.getLong("snooze_until", 0);
    }

    void snooze(Offer o) {
        p.edit().putInt("snooze_code", o.code).putLong("snooze_until", System.currentTimeMillis() + SNOOZE_MS).apply();
    }

    /** Android chtěl při tiché instalaci potvrzení – ukázat lištu při příštím otevření. */
    void markConfirmNeeded() { p.edit().putBoolean("confirm", true).apply(); }
    boolean takeConfirmNeeded() {
        boolean c = p.getBoolean("confirm", false);
        if (c) p.edit().remove("confirm").apply();
        return c;
    }

    /** Smí aplikace instalovat? Jinak je potřeba jednou povolit „Instalovat neznámé aplikace“. */
    static boolean canInstall(Context ctx) {
        return ctx.getPackageManager().canRequestPackageInstalls();
    }

    static void openInstallPermission(Activity a) {
        Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName()));
        try { a.startActivity(i); } catch (Exception e) { a.startActivity(new Intent(Settings.ACTION_SETTINGS)); }
    }

    // --- stažení na pozadí, instalace po opuštění aplikace -----------------------------------
    private File file() { return new File(ctx.getCacheDir(), "update.apk"); }

    /** Je pro tuto verzi už stažené APK? */
    boolean downloaded(Offer o) {
        return p.getInt("downloaded_code", -1) == o.code && file().isFile() && file().length() > 0;
    }

    /** Stáhne APK do cache (mimo hlavní vlákno). */
    void download(Offer o, Progress progress) throws IOException {
        File tmp = new File(ctx.getCacheDir(), "update.apk.part");
        HttpURLConnection c = (HttpURLConnection) new URL(o.url).openConnection();
        try {
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            int status = c.getResponseCode();
            if (status != 200) throw new IOException("HTTP " + status);
            long total = c.getContentLengthLong();
            InputStream in = c.getInputStream();
            OutputStream out = new FileOutputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            int n, last = -1;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                int pct = total > 0 ? (int) (done * 100 / total) : -1;
                if (progress != null && pct != last) { last = pct; progress.update(pct); }
            }
            out.close();
            in.close();
        } finally {
            c.disconnect();
        }
        if (!tmp.renameTo(file())) throw new IOException("nelze uložit aktualizaci");
        p.edit().putInt("downloaded_code", o.code).apply();
    }

    /** Odešle stažené APK k instalaci. Výsledek přijde do UpdateReceiver. */
    void install() throws IOException {
        File f = file();
        PackageInstaller installer = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(ctx.getPackageName());
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        int id = installer.createSession(params);
        PackageInstaller.Session session = installer.openSession(id);
        boolean ok = false;
        try {
            InputStream in = new FileInputStream(f);
            OutputStream out = session.openWrite("homemote.apk", 0, f.length());
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            session.fsync(out);
            out.close();
            in.close();
            Intent result = new Intent(ctx, UpdateReceiver.class).setAction(UpdateReceiver.ACTION);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, id, result, flags);
            session.commit(pi.getIntentSender());
            ok = true;
        } finally {
            if (!ok) session.abandon();
            session.close();
        }
    }

    /** Ruční aktualizace z lišty: stáhnout (pokud ještě není) a nainstalovat hned. */
    void downloadAndInstall(Offer o, Progress progress) throws IOException {
        if (!downloaded(o)) download(o, progress);
        install();
    }
}
