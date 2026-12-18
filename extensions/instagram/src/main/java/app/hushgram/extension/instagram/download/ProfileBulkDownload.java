/*
 * Copyright 2026 HushGram contributors
 * https://github.com/SysAdminDoc/HushGram
 */
package app.hushgram.extension.instagram.download;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import app.hushgram.extension.instagram.profile.ProfilePostFilter;
import app.hushgram.extension.instagram.reels.HomeHeader;
import app.hushgram.extension.instagram.settings.FamilyNames;
import app.hushgram.extension.instagram.settings.Settings;
import app.hushgram.extension.instagram.stories.StorySaveAllPhotosButton;
import app.hushgram.extension.shared.L10n;
import app.hushgram.extension.shared.Utils;
import app.hushgram.extension.shared.diagnostics.HookStatus;
import app.hushgram.extension.shared.settings.HushgramPause;

/**
 * One-tap button on a profile's top bar to download every photo post (including carousel photos)
 * and the cover photo of every Reel in someone's profile, using rate-limit-compliant sequential
 * downloads ({@link RateLimitedBatch}).
 *
 * <p>Uses Instagram's own signed client paging by politely dragging the profile's posts grid
 * (same mechanism as {@link app.hushgram.extension.instagram.reels.ReelsJump}) while collecting
 * every bound {@code Media} object, then hands extracted photo and reel-cover targets to
 * {@link RateLimitedBatch}.
 */
public final class ProfileBulkDownload {
    static final String ROUTE = FamilyNames.PROFILE_PICTURE;
    static final String HOOK = "profile bulk download";

    /** Polite delay between synthetic grid drags so Instagram pages naturally without hammering APIs. */
    private static final long DRAG_INTERVAL_MS = 950L;
    private static final int MAX_STALE_DRAGS = 5;
    private static final long MAX_SCAN_MS = 5L * 60L * 1000L;
    private static final String PREFS_NAME = "hushgram_profile_bulk_prefs";
    private static final String PREF_MODE = "download_mode";

    /** Download mode selected by long-pressing the profile top-bar download button. */
    public enum Mode {
        ALL("All (photos, videos & reel covers)"),
        IMAGES_ONLY("Only images"),
        PHOTOS_AND_VIDEOS("Only photos and videos"),
        REEL_COVERS_ONLY("Only reel covers"),
        STORY_AS_IMAGES("Stories & highlights as images");

        final String label;

        Mode(String label) {
            this.label = label;
        }
    }

    /** Extracted download items for a chosen {@link Mode}. */
    static final class Extracted {
        final List<RateLimitedBatch.PhotoTarget> photos = new ArrayList<>();
        final List<MediaSave.Item> videos = new ArrayList<>();
    }

    static Mode getMode(Context context) {
        try {
            SharedPreferences prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String raw = prefs.getString(PREF_MODE, Mode.ALL.name());
            return Mode.valueOf(raw);
        } catch (Throwable ignored) {
            return Mode.ALL;
        }
    }

    static void setMode(Context context, Mode mode) {
        try {
            context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(PREF_MODE, mode.name())
                    .apply();
        } catch (Throwable ignored) { }
    }

    /** Long-press handler: shows a mode selector dialog so subsequent one-tap downloads use that mode. */
    public static boolean showModePicker(View anchor, @Nullable Object user) {
        try {
            if (!wanted()) return false;
            Context ctx = ProfileExtras.activityOf(anchor);
            Mode[] modes = Mode.values();
            String[] labels = new String[modes.length];
            int checked = 0;
            Mode current = getMode(ctx);
            for (int i = 0; i < modes.length; i++) {
                labels[i] = L10n.t(ctx, modes[i].label);
                if (modes[i] == current) checked = i;
            }
            new AlertDialog.Builder(ctx)
                    .setTitle(L10n.t(ctx, "Profile download mode"))
                    .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                        Mode chosen = modes[which];
                        setMode(ctx, chosen);
                        anchor.setContentDescription(L10n.t(ctx, chosen.label));
                        Utils.showToastShort(L10n.f(ctx, "Download mode: %1$s", labels[which]));
                        dialog.dismiss();
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return true;
        } catch (Throwable failure) {
            HookStatus.threw(ROUTE, HOOK, failure);
            return false;
        }
    }

    private static final Object LOCK = new Object();
    /** Collected Media items for the active profile posts tab, ordered newest-first as bound. */
    private static final LinkedHashMap<String, Object> COLLECTED = new LinkedHashMap<>();
    private static Scanner activeScan;

    private ProfileBulkDownload() {
    }

    /** Marker subclass so this button is distinguished from other profile bar buttons. */
    public static final class BulkDownloadButton extends ImageView {
        BulkDownloadButton(Context context) {
            super(context);
        }
    }

    public static boolean wanted() {
        try {
            return Utils.settingsReady() && !HushgramPause.isPaused()
                    && Settings.PROFILE_BULK_DOWNLOAD_BUTTON.get();
        } catch (Throwable failure) {
            HookStatus.threw(ROUTE, HOOK, failure);
            return false;
        }
    }

    /** Called by {@link ProfilePostFilter#tabResumed} when navigating to a new profile tab. */
    public static void onTabChanged(@Nullable Object tab) {
        synchronized (LOCK) {
            if (activeScan != null) {
                activeScan.stop(false);
                activeScan = null;
            }
            COLLECTED.clear();
        }
    }

    /** Called by {@link ProfilePostFilter#tileBound} whenever a profile grid tile binds a Media. */
    public static void observeTile(@Nullable View tile, @Nullable Object media) {
        if (media == null) return;
        try {
            String id = InstagramMedia.mediaId(media);
            if (id == null || id.isEmpty()) return;
            synchronized (LOCK) {
                COLLECTED.put(id, media);
            }
        } catch (Throwable ignored) { }
    }

    /** Places or updates the bulk-download button in the profile top bar's right [row]. */
    @Nullable
    public static BulkDownloadButton place(ViewGroup row, View bar, @Nullable Object user, int index, boolean folded) {
        BulkDownloadButton existing = find(row);
        if (!wanted() || user == null || folded) {
            if (existing != null) row.removeView(existing);
            return null;
        }
        if (existing != null) {
            if (row.indexOfChild(existing) != index) {
                row.removeView(existing);
                row.addView(existing, Math.min(index, row.getChildCount()), params(row));
            }
            return existing;
        }
        View neighbor = row.getChildCount() > index ? row.getChildAt(index) : (row.getChildCount() > 0 ? row.getChildAt(0) : null);
        BulkDownloadButton button = create(row.getContext(), bar, user, neighbor);
        row.addView(button, Math.min(index, row.getChildCount()), params(row));
        return button;
    }

    @Nullable
    public static BulkDownloadButton find(ViewGroup row) {
        for (int i = 0; i < row.getChildCount(); i++) {
            if (row.getChildAt(i) instanceof BulkDownloadButton) return (BulkDownloadButton) row.getChildAt(i);
        }
        return null;
    }

    /** Starts scanning the active profile's posts grid and downloading all photo posts + reel covers. */
    public static void press(View anchor, @Nullable View bar, @Nullable Object user) {
        try {
            if (!wanted()) return;
            Context ctx = ProfileExtras.activityOf(anchor);
            Mode mode = getMode(ctx);
            String poster = user != null ? InstagramMedia.username(user) : null;

            if (mode == Mode.STORY_AS_IMAGES) {
                List<Object> stories = StorySaveAllPhotosButton.cachedStoriesFor(poster);
                if (stories.isEmpty()) {
                    String who = (poster != null && !poster.isEmpty()) ? "@" + poster : "this profile";
                    Utils.showToastShort(L10n.f(ctx,
                            "Open %1$s's story or highlights once first, then tap Download", who));
                    return;
                }
                StoryDownload.saveStoriesAsPhotos(stories);
                HookStatus.counted(ROUTE, "profile story images download started");
                return;
            }

            ViewGroup grid = ProfilePostFilter.activeRecyclerView();
            if (grid == null) {
                Utils.showToastShort(L10n.t(ctx, "Open the profile's posts grid first"));
                return;
            }
            synchronized (LOCK) {
                if (activeScan != null) {
                    activeScan.stop(true);
                    activeScan = null;
                    return;
                }
                Scanner scanner = new Scanner(ctx, grid, poster, mode);
                activeScan = scanner;
                scanner.start();
            }
            HookStatus.counted(ROUTE, "profile bulk download started");
        } catch (Throwable failure) {
            HookStatus.threw(ROUTE, HOOK, failure);
        }
    }

    /**
     * Converts collected profile {@code Media} objects into {@link RateLimitedBatch.PhotoTarget}s:
     * every photo post (including every carousel photo slide) and the cover photo of every Reel.
     */
    static List<RateLimitedBatch.PhotoTarget> extractTargets(List<Object> mediaList) {
        return extractForMode(mediaList, Mode.ALL).photos;
    }

    static Extracted extractForMode(List<Object> mediaList, Mode mode) {
        Extracted out = new Extracted();
        if (mode == Mode.STORY_AS_IMAGES) return out;
        boolean wantImages = (mode == Mode.ALL || mode == Mode.IMAGES_ONLY || mode == Mode.PHOTOS_AND_VIDEOS);
        boolean wantVideos = (mode == Mode.ALL || mode == Mode.PHOTOS_AND_VIDEOS);
        boolean wantReelCovers = (mode == Mode.ALL || mode == Mode.REEL_COVERS_ONLY);

        for (Object media : mediaList) {
            if (media == null) continue;
            try {
                String id = InstagramMedia.mediaId(media);
                List<?> carousel = InstagramMedia.carouselMedia(media);
                if (carousel != null && !carousel.isEmpty()) {
                    if (!wantImages && !wantVideos) continue;
                    for (int i = 0; i < carousel.size(); i++) {
                        Object slide = carousel.get(i);
                        if (slide == null) continue;
                        List<MediaSave.Rendition> vids = ReelDownload.renditions(slide);
                        String manifest = InstagramMedia.dashManifest(slide);
                        boolean isVideoSlide = !vids.isEmpty() || manifest != null;
                        PostDetails det = ReelDownload.details(media).onPage(i + 1);
                        if (isVideoSlide) {
                            if (wantVideos) out.videos.add(new MediaSave.Item(true, vids, manifest, det));
                        } else if (wantImages) {
                            List<MediaSave.Rendition> pics = coverPictures(slide);
                            if (pics.isEmpty()) continue;
                            String slideId = InstagramMedia.mediaId(slide);
                            String key = (slideId != null && !slideId.isEmpty()) ? slideId : (id != null ? id + "_p" + (i + 1) : null);
                            out.photos.add(new RateLimitedBatch.PhotoTarget(pics, null, null, det, false, key));
                        }
                    }
                } else {
                    boolean isReel = ProfilePostFilter.isReel(null, media);
                    List<MediaSave.Rendition> vids = ReelDownload.renditions(media);
                    String manifest = InstagramMedia.dashManifest(media);
                    boolean isVideo = !vids.isEmpty() || manifest != null;
                    PostDetails det = ReelDownload.details(media);

                    if (isReel) {
                        if (!wantReelCovers) continue;
                        List<MediaSave.Rendition> pics = coverPictures(media);
                        if (pics.isEmpty()) continue;
                        out.photos.add(new RateLimitedBatch.PhotoTarget(
                                pics,
                                isVideo ? vids : null,
                                isVideo ? manifest : null,
                                det,
                                isVideo,
                                id));
                    } else if (isVideo) {
                        if (!wantVideos) continue;
                        out.videos.add(new MediaSave.Item(true, vids, manifest, det));
                    } else {
                        if (!wantImages) continue;
                        List<MediaSave.Rendition> pics = coverPictures(media);
                        if (pics.isEmpty()) continue;
                        out.photos.add(new RateLimitedBatch.PhotoTarget(pics, null, null, det, false, id));
                    }
                }
            } catch (Throwable ignored) { }
        }
        return out;
    }

    /**
     * Collects all available image candidates for a photo post or Reel cover (including
     * {@code additional_candidates} first_frame / igtv_first_frame / smart_frame when present).
     */
    static List<MediaSave.Rendition> coverPictures(Object media) {
        List<MediaSave.Rendition> out = new ArrayList<>(StoryDownload.pictures(media));
        try {
            Object versions = InstagramMedia.imageVersions(media);
            Object extra = versions == null ? null : InstagramMedia.additionalCandidates(versions);
            if (extra != null) {
                addCandidate(out, InstagramMedia.firstFrame(extra));
                addCandidate(out, InstagramMedia.igtvFirstFrame(extra));
                addCandidate(out, InstagramMedia.smartFrame(extra));
            }
        } catch (Throwable ignored) { }
        return out;
    }

    private static void addCandidate(List<MediaSave.Rendition> out, @Nullable Object candidate) {
        if (candidate == null) return;
        String url = InstagramMedia.candidateUrl(candidate);
        if (url == null || url.isEmpty()) return;
        out.add(new MediaSave.Rendition(url, InstagramMedia.candidateWidth(candidate),
                InstagramMedia.candidateHeight(candidate), 0));
    }

    /**
     * Politely drags the profile's RecyclerView to collect all posts/reels, with a floating
     * "Download now" / "Cancel" pill, then launches {@link RateLimitedBatch#savePhotos}.
     */
    private static final class Scanner implements Runnable {
        private final Context context;
        private final WeakReference<ViewGroup> gridRef;
        @Nullable private final String poster;
        private final Mode mode;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final long deadline = SystemClock.uptimeMillis() + MAX_SCAN_MS;
        private int lastCount = -1;
        private int staleDrags = 0;
        private boolean stopped = false;
        @Nullable private View pill;
        @Nullable private TextView statusLabel;

        Scanner(Context context, ViewGroup grid, @Nullable String poster, Mode mode) {
            this.context = context;
            this.gridRef = new WeakReference<>(grid);
            this.poster = poster;
            this.mode = mode;
        }

        void start() {
            showPill();
            updateLabel();
            main.postDelayed(this, 350L);
        }

        @Override
        public void run() {
            if (stopped) return;
            ViewGroup grid = gridRef.get();
            if (grid == null || !grid.isAttachedToWindow() || !grid.isShown()) {
                stop(false);
                return;
            }
            int currentCount;
            synchronized (LOCK) {
                currentCount = COLLECTED.size();
            }
            updateLabel();

            if (SystemClock.uptimeMillis() >= deadline) {
                stop(true);
                return;
            }
            if (currentCount == lastCount) {
                staleDrags++;
                if (staleDrags >= MAX_STALE_DRAGS) {
                    stop(true);
                    return;
                }
            } else {
                lastCount = currentCount;
                staleDrags = 0;
            }

            dragUp(grid);
            main.postDelayed(this, DRAG_INTERVAL_MS);
        }

        void stop(boolean startDownload) {
            if (stopped) return;
            stopped = true;
            main.removeCallbacks(this);
            removePill();
            List<Object> snapshot;
            synchronized (LOCK) {
                if (activeScan == this) activeScan = null;
                snapshot = new ArrayList<>(COLLECTED.values());
            }
            if (!startDownload) return;
            Extracted extracted = extractForMode(snapshot, mode);
            if (extracted.photos.isEmpty() && extracted.videos.isEmpty()) {
                Utils.showToastShort(L10n.t(context, "No matching items found on this profile"));
                return;
            }
            if (!extracted.photos.isEmpty()) {
                RateLimitedBatch.savePhotos(context, extracted.photos, poster, ROUTE);
            }
            if (!extracted.videos.isEmpty()) {
                for (int i = 0; i < extracted.videos.size(); i += MediaSave.MAX_BATCH_PAGES) {
                    int end = Math.min(i + MediaSave.MAX_BATCH_PAGES, extracted.videos.size());
                    MediaSave.saveBatch(context, new ArrayList<>(extracted.videos.subList(i, end)), null);
                }
            }
        }

        private void dragUp(ViewGroup grid) {
            try {
                int w = grid.getWidth();
                int h = grid.getHeight();
                if (w <= 0 || h <= 0) return;
                float x = w * 0.5f;
                float startY = h * 0.80f;
                float endY = h * 0.22f;
                long downTime = SystemClock.uptimeMillis();
                MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, startY, 0);
                down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                grid.dispatchTouchEvent(down);
                down.recycle();

                int steps = 6;
                for (int i = 1; i <= steps; i++) {
                    float y = startY + (endY - startY) * (i / (float) steps);
                    MotionEvent move = MotionEvent.obtain(downTime, downTime + i * 16L, MotionEvent.ACTION_MOVE, x, y, 0);
                    move.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                    grid.dispatchTouchEvent(move);
                    move.recycle();
                }

                MotionEvent up = MotionEvent.obtain(downTime, downTime + (steps + 1) * 16L, MotionEvent.ACTION_UP, x, endY, 0);
                up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                grid.dispatchTouchEvent(up);
                up.recycle();
            } catch (Throwable ignored) { }
        }

        private void showPill() {
            if (!(context instanceof Activity)) return;
            ViewGroup decor = (ViewGroup) ((Activity) context).findViewById(android.R.id.content);
            if (decor == null) return;
            float d = context.getResources().getDisplayMetrics().density;

            LinearLayout bar = new LinearLayout(context);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            int padH = Math.round(14f * d);
            int padV = Math.round(10f * d);
            bar.setPadding(padH, padV, padH, padV);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xE61C1C1E);
            bg.setCornerRadius(24f * d);
            bar.setBackground(bg);

            TextView label = new TextView(context);
            label.setTextColor(Color.WHITE);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            bar.addView(label);
            this.statusLabel = label;

            TextView downloadNow = new TextView(context);
            downloadNow.setText(L10n.t(context, "Download now"));
            downloadNow.setTextColor(0xFF4EA8FF);
            downloadNow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            downloadNow.setPadding(Math.round(14f * d), 0, Math.round(8f * d), 0);
            downloadNow.setOnClickListener(v -> stop(true));
            bar.addView(downloadNow);

            TextView cancel = new TextView(context);
            cancel.setText(L10n.t(context, "Cancel"));
            cancel.setTextColor(0xFFFF6B6B);
            cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            cancel.setPadding(Math.round(8f * d), 0, 0, 0);
            cancel.setOnClickListener(v -> stop(false));
            bar.addView(cancel);

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            lp.bottomMargin = Math.round(72f * d);
            decor.addView(bar, lp);
            this.pill = bar;
        }

        private void updateLabel() {
            TextView label = this.statusLabel;
            if (label == null) return;
            int count;
            synchronized (LOCK) {
                count = COLLECTED.size();
            }
            label.setText(L10n.f(context, "Scanning... %1$d posts", count));
        }

        private void removePill() {
            View p = this.pill;
            this.pill = null;
            this.statusLabel = null;
            if (p != null && p.getParent() instanceof ViewGroup) {
                ((ViewGroup) p.getParent()).removeView(p);
            }
        }
    }

    private static BulkDownloadButton create(Context context, View bar, Object user, @Nullable View neighbor) {
        BulkDownloadButton button = new BulkDownloadButton(context);
        float density = context.getResources().getDisplayMetrics().density;
        button.setImageDrawable(new BulkPhotosDrawable(density, FeedDownloadButton.iconColor(context)));
        button.setScaleType(ImageView.ScaleType.CENTER);
        HomeHeader.padLike(button, neighbor);
        button.setClickable(true);
        button.setFocusable(true);
        button.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        TypedValue ripple = new TypedValue();
        if (context.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
                && ripple.resourceId != 0) {
            button.setBackgroundResource(ripple.resourceId);
        }
        button.setContentDescription(L10n.t(context, getMode(context).label));
        final WeakReference<View> owner = new WeakReference<>(bar);
        final WeakReference<Object> userRef = new WeakReference<>(user);
        button.setOnClickListener(view -> press(view, owner.get(), userRef.get()));
        button.setOnLongClickListener(view -> showModePicker(view, userRef.get()));
        return button;
    }

    private static ViewGroup.LayoutParams params(ViewGroup row) {
        if (row instanceof LinearLayout) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            params.gravity = Gravity.CENTER_VERTICAL;
            return params;
        }
        return new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    /** Crisp stacked-photos + download-arrow icon for the profile top bar. */
    private static final class BulkPhotosDrawable extends Drawable {
        private final float density;
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);

        BulkPhotosDrawable(float density, int color) {
            this.density = density;
            stroke.setColor(color);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(1.8f * density);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override public int getIntrinsicWidth() { return Math.round(24f * density); }
        @Override public int getIntrinsicHeight() { return Math.round(24f * density); }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect b = getBounds();
            float s = Math.min(b.width(), b.height()) / 24f;
            float ox = b.left + (b.width() - 24f * s) * 0.5f;
            float oy = b.top + (b.height() - 24f * s) * 0.5f;
            canvas.drawLine(ox + 7f * s, oy + 4f * s, ox + 19f * s, oy + 4f * s, stroke);
            canvas.drawLine(ox + 19f * s, oy + 4f * s, ox + 19f * s, oy + 16f * s, stroke);
            RectF front = new RectF(ox + 4f * s, oy + 7f * s, ox + 16f * s, oy + 19f * s);
            canvas.drawRoundRect(front, 2f * s, 2f * s, stroke);
            canvas.drawLine(ox + 10f * s, oy + 10f * s, ox + 10f * s, oy + 15.5f * s, stroke);
            canvas.drawLine(ox + 7.5f * s, oy + 13.2f * s, ox + 10f * s, oy + 15.8f * s, stroke);
            canvas.drawLine(ox + 12.5f * s, oy + 13.2f * s, ox + 10f * s, oy + 15.8f * s, stroke);
        }

        @Override public void setAlpha(int alpha) { stroke.setAlpha(alpha); }
        @Override public void setColorFilter(@Nullable ColorFilter cf) { stroke.setColorFilter(cf); }
        @Override @SuppressWarnings("deprecation") public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
