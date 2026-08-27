package net.ozanozkan.liberatedframe;

import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import android.os.Handler;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mirrors a public Google Photos shared album into a local directory.
 * Fail-closed: if the album page yields zero photo URLs (network error,
 * page format change), local photos are left untouched.
 */
public class SyncEngine {

    public interface Listener {
        void onSyncFinished(String message, boolean changed);
    }

    private static final Pattern PHOTO_URL =
            Pattern.compile("https://lh3\\.googleusercontent\\.com/pw/[A-Za-z0-9_-]+");
    // exact screen size, scaled/cropped by Google's high-quality resampler so the
    // frame displays 1:1 with no client-side rescaling (-p = subject-aware crop)
    private static final String SUFFIX_FILL = "=w1280-h800-p";
    private static final String SUFFIX_FIT = "=w1280-h800";
    private static final String SUFFIX_PROBE = "=w64-h40"; // tiny fetch just to learn the aspect
    private static final float SCREEN_ASPECT = 1280f / 800f;
    private static final float MAX_CROP_LOSS = 0.20f; // crop only if it discards <=20% of the photo (fills 4:3, letterboxes portraits)
    private static final String USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36";
    private static final int MAX_PAGE_CHARS = 16 * 1024 * 1024;
    private static final int CHUNK = 32 * 1024;
    private static final int TAIL = 1024; // >= longest photo URL, so none is split across chunks

    private final File dir;
    private final SharedPreferences prefs;
    private final Handler main;
    private final Listener listener;
    private volatile boolean running = false;

    public SyncEngine(File dir, SharedPreferences prefs, Handler main, Listener listener) {
        this.dir = dir;
        this.prefs = prefs;
        this.main = main;
        this.listener = listener;
    }

    public void syncAsync() {
        if (running) return;
        running = true;
        new Thread(new Runnable() {
            public void run() {
                String msg;
                boolean changed = false;
                try {
                    changed = doSync();
                    msg = "OK";
                } catch (Throwable t) {
                    // Throwable, and released in finally, because an OutOfMemoryError used to
                    // kill this thread with running still true and syncing then stopped for good.
                    msg = "sync error: " + t.getClass().getSimpleName() + ": " + t.getMessage();
                } finally {
                    running = false;
                }
                final String fmsg = msg;
                final boolean fchanged = changed;
                main.post(new Runnable() {
                    public void run() { listener.onSyncFinished(fmsg, fchanged); }
                });
            }
        }, "album-sync").start();
    }

    private boolean doSync() throws Exception {
        String album = prefs.getString("url", "");
        if (album.isEmpty()) throw new IllegalStateException("no album configured");
        if (!dir.exists()) dir.mkdirs();

        Set<String> urls = fetchPhotoUrls(album);
        if (urls.isEmpty()) throw new IllegalStateException("no photos parsed (fail-closed, keeping local)");

        boolean changed = false;
        String mode = prefs.getString("mode", "smart");
        Set<String> keep = new HashSet<>();
        for (String u : urls) {
            String name = md5_16(u + "|" + mode + "|" + MAX_CROP_LOSS) + ".jpg"; // mode+threshold aware: tuning re-downloads
            keep.add(name);
            File f = new File(dir, name);
            if (!f.exists()) {
                File tmp = new File(dir, name + ".tmp");
                try {
                    String suffix = "fill".equals(mode) ? SUFFIX_FILL
                            : "fit".equals(mode) ? SUFFIX_FIT
                            : smartSuffix(u);
                    downloadTo(u + suffix, tmp);
                    if (tmp.length() > 4096 && tmp.renameTo(f)) {
                        changed = true;
                    } else {
                        tmp.delete(); // placeholder/error body — skip this cycle
                    }
                } catch (Exception e) {
                    tmp.delete(); // one bad download must not kill the cycle
                }
            }
        }

        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                String n = f.getName();
                if (n.endsWith(".tmp") || (n.endsWith(".jpg") && !keep.contains(n))) {
                    if (f.delete()) changed = true;
                }
            }
        }
        prefs.edit().putLong("lastSync", System.currentTimeMillis())
                .putInt("photoCount", keep.size()).apply();
        return changed;
    }

    /** Fill the screen only when cropping loses little of the photo; otherwise letterbox it whole. */
    private String smartSuffix(String url) {
        try {
            // .tmp and not .jpg, because the slideshow lists *.jpg straight out of this
            // directory, so a probe left behind by a kill mid sync showed up as a photo.
            File probe = File.createTempFile("probe", ".tmp", dir);
            try {
                downloadTo(url + SUFFIX_PROBE, probe);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(probe.getAbsolutePath(), o);
                if (o.outWidth <= 0 || o.outHeight <= 0) return SUFFIX_FIT;
                float aspect = (float) o.outWidth / o.outHeight;
                float loss = 1f - Math.min(aspect, SCREEN_ASPECT) / Math.max(aspect, SCREEN_ASPECT);
                return loss <= MAX_CROP_LOSS ? SUFFIX_FILL : SUFFIX_FIT;
            } finally {
                probe.delete();
            }
        } catch (Exception e) {
            return SUFFIX_FIT; // when unsure, show the whole photo
        }
    }

    /**
     * Scan the album page for photo URLs as it streams in. Buffering the whole page and
     * turning it into one String cost ~3x its size in peak heap, which is a real risk on a
     * 1 GB frame that is also holding two full-screen bitmaps.
     */
    private Set<String> fetchPhotoUrls(String url) throws Exception {
        Set<String> urls = new LinkedHashSet<>();
        HttpURLConnection c = open(url);
        try (Reader r = new InputStreamReader(new BufferedInputStream(c.getInputStream()), "UTF-8")) {
            StringBuilder win = new StringBuilder(CHUNK + TAIL);
            char[] buf = new char[CHUNK];
            long total = 0;
            int n;
            while ((n = r.read(buf)) != -1) {
                if (n == 0) continue;
                total += n;
                if (total > MAX_PAGE_CHARS) break; // drop the chunk whole, never mid-URL
                win.append(buf, 0, n);
                harvest(win, urls, false);
            }
            harvest(win, urls, true);
        } finally {
            c.disconnect();
        }
        return urls;
    }

    /** Take the complete matches out of the window, keep only what could still start one. */
    private static void harvest(StringBuilder win, Set<String> out, boolean eof) {
        Matcher m = PHOTO_URL.matcher(win);
        int keepFrom = -1, consumed = 0;
        while (m.find()) {
            if (!eof && m.end() == win.length()) { keepFrom = m.start(); break; } // continues next chunk
            out.add(m.group());
            consumed = m.end();
        }
        if (eof) { win.setLength(0); return; }
        if (keepFrom < 0) keepFrom = Math.max(consumed, win.length() - TAIL);
        if (keepFrom > 0) win.delete(0, keepFrom);
    }

    private void downloadTo(String url, File target) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = new BufferedInputStream(c.getInputStream());
             OutputStream out = new FileOutputStream(target)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        } finally {
            c.disconnect();
        }
    }

    private HttpURLConnection open(String url) throws Exception {
        // follow redirects manually so cross-host hops (goo.gl -> photos.google.com) always work
        String current = url;
        boolean secure = isHttps(current);
        requireHttp(current);
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", USER_AGENT);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new IllegalStateException("redirect without location");
                String next = new URL(new URL(current), loc).toString();
                // Location is resolved against the current URL, so it can change the scheme.
                // A file:/ hop used to blow up on the cast below, and an https -> http hop
                // used to silently put the album fetch on the wire in the clear.
                requireHttp(next);
                if (secure && !isHttps(next)) throw new IllegalStateException("refusing https -> http redirect");
                current = next;
                continue;
            }
            if (code != 200) {
                c.disconnect();
                throw new IllegalStateException("HTTP " + code);
            }
            return c;
        }
        throw new IllegalStateException("too many redirects");
    }

    private static boolean isHttps(String u) { return u.regionMatches(true, 0, "https://", 0, 8); }

    private static void requireHttp(String u) throws Exception {
        if (!isHttps(u) && !u.regionMatches(true, 0, "http://", 0, 7))
            throw new IllegalStateException("only http/https links are supported");
    }

    private static String md5_16(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest(s.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.substring(0, 16);
    }
}
