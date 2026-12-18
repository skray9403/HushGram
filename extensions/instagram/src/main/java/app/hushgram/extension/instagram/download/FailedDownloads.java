/*
 * Copyright 2026 HushGram contributors
 * https://github.com/SysAdminDoc/HushGram
 */
package app.hushgram.extension.instagram.download;

import android.app.AlertDialog;
import android.content.Context;
import android.text.format.DateUtils;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import app.hushgram.extension.instagram.settings.FamilyNames;
import app.hushgram.extension.shared.L10n;
import app.hushgram.extension.shared.Logger;
import app.hushgram.extension.shared.Utils;
import app.hushgram.extension.shared.diagnostics.DiagnosticCategory;

/**
 * Persistent list of failed or rate-limit-paused downloads that the user can revisit anytime
 * (in HushGram Settings > Downloads or the Profile Extras menu) and tap to download again.
 */
public final class FailedDownloads {
    private static final String SOURCE = "FailedDownloads";
    private static final String DIRECTORY = "hushgram-downloads";
    private static final String FILE_NAME = "failed-downloads.json";
    private static final int MAX_ENTRIES = 500;

    private static final Object LOCK = new Object();
    private static boolean loaded;
    private static final LinkedHashMap<String, Entry> ENTRIES = new LinkedHashMap<>();

    public static final class Entry {
        public final String key;
        public final String url;
        public final int width;
        public final int height;
        @Nullable public final String owner;
        @Nullable public final String videoId;
        public final long postedMs;
        public final int page;
        public final String reason;
        public final long failedAtMs;

        Entry(String key, String url, int width, int height, @Nullable String owner,
                @Nullable String videoId, long postedMs, int page, String reason, long failedAtMs) {
            this.key = key;
            this.url = url;
            this.width = width;
            this.height = height;
            this.owner = owner;
            this.videoId = videoId;
            this.postedMs = postedMs;
            this.page = page;
            this.reason = reason;
            this.failedAtMs = failedAtMs;
        }

        RateLimitedBatch.PhotoTarget toPhotoTarget() {
            MediaSave.Rendition rendition = new MediaSave.Rendition(url, width, height, 0);
            Date posted = postedMs > 0 ? new Date(postedMs) : null;
            PostDetails details = PostDetails.of(videoId, owner, posted);
            if (page > 0) details = details.onPage(page);
            return new RateLimitedBatch.PhotoTarget(
                    Collections.singletonList(rendition),
                    null,
                    null,
                    details,
                    false,
                    key);
        }

        JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("key", key);
                obj.put("url", url);
                obj.put("width", width);
                obj.put("height", height);
                if (owner != null) obj.put("owner", owner);
                if (videoId != null) obj.put("videoId", videoId);
                obj.put("postedMs", postedMs);
                obj.put("page", page);
                obj.put("reason", reason);
                obj.put("failedAtMs", failedAtMs);
            } catch (Throwable ignored) { }
            return obj;
        }

        @Nullable
        static Entry fromJson(JSONObject obj) {
            if (obj == null) return null;
            String key = obj.optString("key", "");
            String url = obj.optString("url", "");
            if (key.isEmpty() || url.isEmpty()) return null;
            return new Entry(
                    key,
                    url,
                    obj.optInt("width", 0),
                    obj.optInt("height", 0),
                    obj.has("owner") ? obj.optString("owner", null) : null,
                    obj.has("videoId") ? obj.optString("videoId", null) : null,
                    obj.optLong("postedMs", 0L),
                    obj.optInt("page", 0),
                    obj.optString("reason", "Failed"),
                    obj.optLong("failedAtMs", System.currentTimeMillis()));
        }
    }

    private FailedDownloads() {
    }

    /** Records a failed or rate-limit-paused PhotoTarget so the user can retry it later. */
    public static void add(Context context, RateLimitedBatch.PhotoTarget target, String reason) {
        if (context == null || target == null || target.pictures == null || target.pictures.isEmpty()) return;
        try {
            MediaSave.Rendition best = MediaSave.pictureOf(MediaSave.metaOnly(MediaSave.usable(target.pictures)));
            if (best == null || best.url == null || best.url.isEmpty()) return;
            String key = target.dedupeKey != null && !target.dedupeKey.isEmpty() ? target.dedupeKey : best.url;
            PostDetails det = target.details;
            Entry entry = new Entry(
                    key,
                    best.url,
                    best.width,
                    best.height,
                    det != null ? det.owner : null,
                    det != null ? det.videoId : null,
                    det != null && det.posted != null ? det.posted.getTime() : 0L,
                    det != null ? det.page : 0,
                    reason != null && !reason.isEmpty() ? reason : "Failed",
                    System.currentTimeMillis());
            synchronized (LOCK) {
                ensureLoaded(context);
                ENTRIES.remove(key);
                ENTRIES.put(key, entry);
                while (ENTRIES.size() > MAX_ENTRIES) {
                    String oldest = ENTRIES.keySet().iterator().next();
                    ENTRIES.remove(oldest);
                }
                persist(context);
            }
        } catch (Throwable failure) {
            Logger.diagnosticError(DiagnosticCategory.DOWNLOADS, SOURCE,
                    () -> "failed to record failed download", failure);
        }
    }

    /** Removes a previously failed download once it succeeds. */
    public static void remove(Context context, @Nullable String key) {
        if (context == null || key == null || key.isEmpty()) return;
        try {
            synchronized (LOCK) {
                ensureLoaded(context);
                if (ENTRIES.remove(key) != null) {
                    persist(context);
                }
            }
        } catch (Throwable ignored) { }
    }

    /** Clears all failed downloads. */
    public static void clear(Context context) {
        if (context == null) return;
        try {
            synchronized (LOCK) {
                ensureLoaded(context);
                if (!ENTRIES.isEmpty()) {
                    ENTRIES.clear();
                    persist(context);
                }
            }
        } catch (Throwable ignored) { }
    }

    /** Returns the number of currently stored failed downloads. */
    public static int count(Context context) {
        if (context == null) return 0;
        synchronized (LOCK) {
            ensureLoaded(context);
            return ENTRIES.size();
        }
    }

    /** Returns all stored failed downloads, newest first. */
    public static List<Entry> list(Context context) {
        if (context == null) return Collections.emptyList();
        synchronized (LOCK) {
            ensureLoaded(context);
            List<Entry> out = new ArrayList<>(ENTRIES.values());
            Collections.reverse(out);
            return out;
        }
    }

    /**
     * Shows a dialog listing all failed downloads. Tapping an entry retries that download immediately;
     * "Retry all" runs every failed item through {@link RateLimitedBatch#savePhotos}; "Clear list"
     * empties the list.
     */
    public static void showDialog(Context context, @Nullable Runnable onChanged) {
        if (context == null) return;
        List<Entry> items = list(context);
        if (items.isEmpty()) {
            Utils.showToastShort(L10n.t(context, "No failed downloads"));
            return;
        }

        CharSequence[] labels = new CharSequence[items.size()];
        long now = System.currentTimeMillis();
        for (int i = 0; i < items.size(); i++) {
            Entry e = items.get(i);
            String who = (e.owner != null && !e.owner.isEmpty()) ? "@" + e.owner : L10n.t(context, "Instagram media");
            String pageSuffix = e.page > 0 ? " (#" + e.page + ")" : "";
            CharSequence ago = DateUtils.getRelativeTimeSpanString(e.failedAtMs, now, DateUtils.MINUTE_IN_MILLIS);
            labels[i] = who + pageSuffix + " - " + e.reason + " (" + ago + ")";
        }

        new AlertDialog.Builder(context)
                .setTitle(L10n.f(context, "Failed downloads (%1$d)", items.size()))
                .setItems(labels, (dialog, which) -> {
                    if (which < 0 || which >= items.size()) return;
                    Entry picked = items.get(which);
                    List<RateLimitedBatch.PhotoTarget> single = Collections.singletonList(picked.toPhotoTarget());
                    RateLimitedBatch.savePhotos(context, single, picked.owner, FamilyNames.PROFILE_PICTURE);
                    if (onChanged != null) onChanged.run();
                })
                .setPositiveButton(L10n.t(context, "Retry all"), (dialog, which) -> {
                    List<RateLimitedBatch.PhotoTarget> targets = new ArrayList<>(items.size());
                    for (Entry e : items) targets.add(e.toPhotoTarget());
                    RateLimitedBatch.savePhotos(context, targets, null, FamilyNames.PROFILE_PICTURE);
                    if (onChanged != null) onChanged.run();
                })
                .setNeutralButton(L10n.t(context, "Clear list"), (dialog, which) -> {
                    clear(context);
                    Utils.showToastShort(L10n.t(context, "Failed downloads cleared"));
                    if (onChanged != null) onChanged.run();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static File storeFile(Context context) {
        File dir = new File(context.getApplicationContext().getFilesDir(), DIRECTORY);
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, FILE_NAME);
    }

    private static void ensureLoaded(Context context) {
        if (loaded) return;
        loaded = true;
        File file = storeFile(context);
        if (!file.exists()) return;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] bytes = new byte[(int) Math.min(file.length(), 4 * 1024 * 1024)];
            int read = 0;
            while (read < bytes.length) {
                int n = in.read(bytes, read, bytes.length - read);
                if (n < 0) break;
                read += n;
            }
            String text = new String(bytes, 0, read, StandardCharsets.UTF_8);
            JSONArray array = new JSONArray(text);
            for (int i = 0; i < array.length(); i++) {
                Entry e = Entry.fromJson(array.optJSONObject(i));
                if (e != null) ENTRIES.put(e.key, e);
            }
        } catch (Throwable ignored) { }
    }

    private static void persist(Context context) {
        File file = storeFile(context);
        File temp = new File(file.getParentFile(), FILE_NAME + ".tmp");
        try {
            JSONArray array = new JSONArray();
            for (Map.Entry<String, Entry> e : ENTRIES.entrySet()) {
                array.put(e.getValue().toJson());
            }
            byte[] data = array.toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(data);
                out.flush();
            }
            if (!temp.renameTo(file)) {
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(data);
                    out.flush();
                }
                temp.delete();
            }
        } catch (Throwable ignored) { }
    }
}
