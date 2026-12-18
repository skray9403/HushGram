/*
 * Copyright 2026 HushGram contributors
 * https://github.com/SysAdminDoc/HushGram
 */
package app.hushgram.extension.instagram.stories;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.TypedValue;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;

import app.hushgram.extension.instagram.download.DownloadTick;
import app.hushgram.extension.instagram.download.InstagramMedia;
import app.hushgram.extension.instagram.download.StoryDownload;
import app.hushgram.extension.instagram.settings.FamilyNames;
import app.hushgram.extension.instagram.settings.Settings;
import app.hushgram.extension.shared.L10n;
import app.hushgram.extension.shared.Utils;
import app.hushgram.extension.shared.diagnostics.HookStatus;

/**
 * Dedicated one-tap button in the story viewer header to download all stories in the current reel
 * as photos while respecting rate limits (sequential pacing + HTTP 429/503 Retry-After backoff).
 */
public final class StorySaveAllPhotosButton {
    static final String HOOK = "story save all photos button";

    private static volatile boolean added;
    private static final int MAX_CACHED_USERS = 16;
    private static final Map<String, Map<String, WeakReference<Object>>> CACHED_BY_USER =
            new LinkedHashMap<String, Map<String, WeakReference<Object>>>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Map<String, WeakReference<Object>>> eldest) {
                    return size() > MAX_CACHED_USERS;
                }
            };

    /** Returns all cached story and highlight media items viewed for [username] in this session. */
    @NonNull
    public static List<Object> cachedStoriesFor(@Nullable String username) {
        if (username == null || username.trim().isEmpty()) return Collections.emptyList();
        String key = username.trim().toLowerCase(Locale.ROOT);
        List<WeakReference<Object>> refs;
        synchronized (CACHED_BY_USER) {
            Map<String, WeakReference<Object>> byMediaId = CACHED_BY_USER.get(key);
            if (byMediaId == null || byMediaId.isEmpty()) return Collections.emptyList();
            refs = new ArrayList<>(byMediaId.values());
        }
        List<Object> out = new ArrayList<>(refs.size());
        for (WeakReference<Object> ref : refs) {
            Object m = ref.get();
            if (m != null) out.add(m);
        }
        return out;
    }

    private static void cacheStories(Object currentMedia, @Nullable Object reel, @Nullable Object session,
            StoryDownloadButton.Reader reader) {
        try {
            Object owner = InstagramMedia.owner(currentMedia);
            String username = owner != null ? InstagramMedia.username(owner) : null;
            if (username == null || username.trim().isEmpty()) return;
            String userKey = username.trim().toLowerCase(Locale.ROOT);
            List<Object> collected = new ArrayList<>();
            List<?> items = reel == null || session == null ? null : reader.items(reel, session);
            if (items != null) {
                for (Object item : items) {
                    Object m = item == null ? null : reader.media(item);
                    if (m != null) collected.add(m);
                }
            }
            if (collected.isEmpty()) {
                collected.add(currentMedia);
            }
            synchronized (CACHED_BY_USER) {
                Map<String, WeakReference<Object>> byMediaId = CACHED_BY_USER.get(userKey);
                if (byMediaId == null) {
                    byMediaId = new LinkedHashMap<>();
                    CACHED_BY_USER.put(userKey, byMediaId);
                }
                for (Object m : collected) {
                    String mediaId = InstagramMedia.mediaId(m);
                    String itemKey = (mediaId != null && !mediaId.isEmpty()) ? mediaId : ("obj_" + System.identityHashCode(m));
                    byMediaId.put(itemKey, new WeakReference<>(m));
                }
            }
        } catch (Throwable ignored) { }
    }

    private StorySaveAllPhotosButton() {
    }

    static final class PhotosButton extends ImageView {
        PhotosButton(Context context) {
            super(context);
        }
    }

    private static final class Bound {
        final WeakReference<Object> media;
        final WeakReference<Object> reel;
        final WeakReference<Object> session;

        Bound(Object media, @Nullable Object reel, @Nullable Object session) {
            this.media = new WeakReference<>(media);
            this.reel = new WeakReference<>(reel);
            this.session = new WeakReference<>(session);
        }
    }

    static void bind(@Nullable Object item, @Nullable Object holder, @Nullable Object reel,
            @Nullable Object session, StoryDownloadButton.Reader reader, BooleanSupplier on) {
        try {
            boolean showing = on.getAsBoolean();
            if (!showing && !added) return;
            View root = holder == null ? null : reader.itemView(holder);
            if (root == null) return;
            LinearLayout row = StoryDownloadButton.row(root, showing);
            if (row == null) return;
            PhotosButton button = find(row);
            Object media = showing && item != null ? reader.media(item) : null;
            if (media == null) {
                if (button != null) {
                    button.setTag(null);
                    button.setVisibility(View.GONE);
                }
                return;
            }
            if (button == null) {
                button = create(row.getContext(), reader, on);
                StoryDownloadButton.insert(row, button);
                added = true;
            }
            button.setTag(new Bound(media, reel, session));
            button.setVisibility(View.VISIBLE);
            cacheStories(media, reel, session, reader);
        } catch (Throwable failure) {
            HookStatus.threw(FamilyNames.STORY_DOWNLOAD, HOOK, failure);
        }
    }

    static void tapped(ImageView button, StoryDownloadButton.Reader reader, BooleanSupplier on) {
        try {
            if (!(button.getTag() instanceof Bound)) return;
            if (!on.getAsBoolean()) {
                button.setVisibility(View.GONE);
                return;
            }
            Bound bound = (Bound) button.getTag();
            Object currentMedia = bound.media.get();
            if (currentMedia == null) return;

            HookStatus.counted(FamilyNames.STORY_DOWNLOAD, "story save all photos tapped");
            DownloadTick.tick(button, FamilyNames.STORY_DOWNLOAD);

            List<Object> stories = collectStories(bound, reader, currentMedia);
            StoryDownload.saveStoriesAsPhotos(stories);
        } catch (Throwable failure) {
            HookStatus.threw(FamilyNames.STORY_DOWNLOAD, HOOK, failure);
        }
    }

    private static List<Object> collectStories(Bound bound, StoryDownloadButton.Reader reader, Object fallbackMedia) {
        List<Object> stories = new ArrayList<>();
        try {
            Object reel = bound.reel.get();
            Object session = bound.session.get();
            List<?> items = reel == null || session == null ? null : reader.items(reel, session);
            if (items != null) {
                for (Object item : items) {
                    Object m = item == null ? null : reader.media(item);
                    if (m != null) stories.add(m);
                }
            }
        } catch (Throwable failure) {
            HookStatus.threw(FamilyNames.STORY_DOWNLOAD, HOOK, failure);
        }
        if (stories.isEmpty()) {
            return Collections.singletonList(fallbackMedia);
        }
        return stories;
    }

    static boolean switchedOn() {
        return Utils.settingsReady() && Settings.STORY_SAVE_ALL_PHOTOS_BUTTON.get();
    }

    @Nullable
    static PhotosButton find(LinearLayout row) {
        for (int i = 0; i < row.getChildCount(); i++) {
            if (row.getChildAt(i) instanceof PhotosButton) return (PhotosButton) row.getChildAt(i);
        }
        return null;
    }

    private static PhotosButton create(Context context, StoryDownloadButton.Reader reader, BooleanSupplier on) {
        PhotosButton button = new PhotosButton(context);
        float density = context.getResources().getDisplayMetrics().density;
        button.setImageDrawable(new StackedPhotosIcon(density, Color.WHITE));
        button.setScaleType(ImageView.ScaleType.CENTER);
        int pad = Math.round(8f * density);
        button.setPadding(pad, pad, pad, pad);
        button.setClickable(true);
        button.setFocusable(true);
        button.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        TypedValue ripple = new TypedValue();
        if (context.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true)
                && ripple.resourceId != 0) {
            button.setBackgroundResource(ripple.resourceId);
        }
        button.setContentDescription(L10n.t(context, "Save all stories as photos"));
        button.setOnClickListener(view -> tapped(button, reader, on));
        return button;
    }

    /** Crisp stacked-photos + download-arrow vector icon for the story header. */
    private static final class StackedPhotosIcon extends Drawable {
        private final float density;
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);

        StackedPhotosIcon(float density, int color) {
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
            // Back card
            canvas.drawLine(ox + 7f * s, oy + 4f * s, ox + 19f * s, oy + 4f * s, stroke);
            canvas.drawLine(ox + 19f * s, oy + 4f * s, ox + 19f * s, oy + 16f * s, stroke);
            // Front photo frame
            RectF front = new RectF(ox + 4f * s, oy + 7f * s, ox + 16f * s, oy + 19f * s);
            canvas.drawRoundRect(front, 2f * s, 2f * s, stroke);
            // Downward save arrow inside front frame
            canvas.drawLine(ox + 10f * s, oy + 10f * s, ox + 10f * s, oy + 15.5f * s, stroke);
            canvas.drawLine(ox + 7.5f * s, oy + 13.2f * s, ox + 10f * s, oy + 15.8f * s, stroke);
            canvas.drawLine(ox + 12.5f * s, oy + 13.2f * s, ox + 10f * s, oy + 15.8f * s, stroke);
        }

        @Override public void setAlpha(int alpha) { stroke.setAlpha(alpha); }
        @Override public void setColorFilter(@Nullable ColorFilter cf) { stroke.setColorFilter(cf); }
        @Override @SuppressWarnings("deprecation") public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
