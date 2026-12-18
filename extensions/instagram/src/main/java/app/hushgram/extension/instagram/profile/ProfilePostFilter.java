/*
 * Copyright 2026 HushGram contributors
 * https://github.com/SysAdminDoc/HushGram
 */
package app.hushgram.extension.instagram.profile;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

import app.hushgram.extension.instagram.download.FeedDownloadButton;
import app.hushgram.extension.instagram.download.InstagramMedia;
import app.hushgram.extension.instagram.download.ProfileBulkDownload;
import app.hushgram.extension.instagram.reels.HomeHeader;
import app.hushgram.extension.instagram.settings.FamilyNames;
import app.hushgram.extension.instagram.settings.Settings;
import app.hushgram.extension.shared.L10n;
import app.hushgram.extension.shared.Utils;
import app.hushgram.extension.shared.diagnostics.HookStatus;
import app.hushgram.extension.shared.settings.HushgramPause;

/**
 * One-tap button on a profile's top bar to filter regular posts from Reels in anyone's profile
 * posts grid.
 *
 * <p>Hooks into {@link app.hushgram.extension.instagram.reels.ReelOrigin#postsTileBound} and
 * {@link GridJump#resumed} (no new bytecode hooks required). When enabled, Reel tiles in the main
 * posts grid are hidden and full-reel rows are collapsed without distorting Instagram's 3-column
 * grid layout; toggling off or recycling a view restores everything cleanly.
 */
public final class ProfilePostFilter {
    static final String ROUTE = FamilyNames.PROFILE_PICTURE;
    static final String HOOK = "profile post filter";
    static final String GRID_FIELD = "recyclerView";
    static final String CELL_CLASS = "com.instagram.igds.components.imagebutton.IgMultiImageButton";

    /** Bound tile View -> its Instagram Media object. */
    private static final Map<View, Object> TILE_MEDIA = Collections.synchronizedMap(new WeakHashMap<>());

    /** Active posts tab (ProfileMediaTabFragment) last resumed on the main posts grid. */
    private static volatile WeakReference<Object> activeTabRef = new WeakReference<>(null);

    /** Whether "Regular posts only" filter is currently active for the profile grid. */
    private static volatile boolean postsOnly = false;

    private ProfilePostFilter() {
    }

    /** Marker subclass so the filter button is distinguished from other profile bar buttons. */
    public static final class FilterButton extends ImageView {
        FilterButton(Context context) {
            super(context);
        }
    }

    public static boolean wanted() {
        try {
            return Utils.settingsReady() && !HushgramPause.isPaused()
                    && Settings.PROFILE_FILTER_POSTS_BUTTON.get();
        } catch (Throwable failure) {
            HookStatus.threw(ROUTE, HOOK, failure);
            return false;
        }
    }

    public static boolean isFiltering() {
        return postsOnly;
    }

    @Nullable
    public static Object activeTab() {
        return activeTabRef.get();
    }

    @Nullable
    public static ViewGroup activeRecyclerView() {
        Object tab = activeTabRef.get();
        if (tab == null) return null;
        try {
            Field f = tab.getClass().getField(GRID_FIELD);
            Object grid = f.get(tab);
            return grid instanceof ViewGroup ? (ViewGroup) grid : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Called when ProfileMediaTabFragment resumes. Resets filter when switching to a fresh profile tab. */
    public static void tabResumed(@Nullable Object tab) {
        try {
            if (tab == null) return;
            Method getArgs = tab.getClass().getMethod("getArguments");
            Object args = getArgs.invoke(tab);
            if (args instanceof Bundle) {
                String tabId = ((Bundle) args).getString(PostsList.TAB_KEY);
                if (tabId != null && !PostsList.POSTS_TAB.equals(tabId)) return;
            }
            Object previous = activeTabRef.get();
            if (previous != tab) {
                postsOnly = false;
                activeTabRef = new WeakReference<>(tab);
                ProfileBulkDownload.onTabChanged(tab);
            }
        } catch (Throwable failure) {
            HookStatus.threw(ROUTE, HOOK, failure);
        }
    }

    /**
     * Called from {@link app.hushgram.extension.instagram.reels.ReelOrigin#postsTileBound} on every
     * profile posts grid tile bind. Records the tile's Media and applies the active filter.
     */
    public static void tileBound(@Nullable Object tileObj, @Nullable Object media) {
        try {
            if (!(tileObj instanceof View)) return;
            View tile = (View) tileObj;
            if (media != null) {
                TILE_MEDIA.put(tile, media);
                ProfileBulkDownload.observeTile(tile, media);
            } else {
                TILE_MEDIA.remove(tile);
            }
            applyToTile(tile, media, postsOnly && wanted());
        } catch (Throwable failure) {
            HookStatus.threw(ROUTE, HOOK, failure);
        }
    }

    /** Returns the last bound Media for [tile], if known. */
    @Nullable
    public static Object mediaForTile(@Nullable View tile) {
        return tile == null ? null : TILE_MEDIA.get(tile);
    }

    /**
     * Determines whether [media] (or its grid [tile]) represents a Reel rather than a regular post.
     */
    public static boolean isReel(@Nullable View tile, @Nullable Object media) {
        if (media != null) {
            try {
                if (InstagramMedia.clipsMetadata(media) != null) return true;
            } catch (Throwable ignored) { }
            try {
                List<?> carousel = InstagramMedia.carouselMedia(media);
                if (carousel != null && !carousel.isEmpty()) return false;
            } catch (Throwable ignored) { }
        }
        if (tile != null) {
            CharSequence desc = tile.getContentDescription();
            if (desc != null) {
                String lower = desc.toString().toLowerCase(Locale.US);
                if (lower.startsWith("reel") || lower.contains(" reel ")) return true;
            }
        }
        return false;
    }

    /** Places or updates the filter toggle button in the profile top bar's right [row]. */
    @Nullable
    public static FilterButton place(ViewGroup row, View bar, @Nullable Object user, int index, boolean folded) {
        FilterButton existing = find(row);
        if (!wanted() || user == null || folded) {
            if (existing != null) row.removeView(existing);
            return null;
        }
        if (existing != null) {
            updateIcon(existing);
            if (row.indexOfChild(existing) != index) {
                row.removeView(existing);
                row.addView(existing, Math.min(index, row.getChildCount()), params(row));
            }
            return existing;
        }
        View neighbor = row.getChildCount() > index ? row.getChildAt(index) : (row.getChildCount() > 0 ? row.getChildAt(0) : null);
        FilterButton button = create(row.getContext(), bar, neighbor);
        row.addView(button, Math.min(index, row.getChildCount()), params(row));
        return button;
    }

    @Nullable
    public static FilterButton find(ViewGroup row) {
        for (int i = 0; i < row.getChildCount(); i++) {
            if (row.getChildAt(i) instanceof FilterButton) return (FilterButton) row.getChildAt(i);
        }
        return null;
    }

    /** Toggles regular-posts-only filtering and immediately refreshes all visible grid tiles. */
    public static void toggle(View anchor, @Nullable View bar) {
        try {
            if (!wanted()) return;
            postsOnly = !postsOnly;
            HookStatus.counted(ROUTE, postsOnly ? "profile filter enabled" : "profile filter disabled");
            if (anchor instanceof FilterButton) {
                updateIcon((FilterButton) anchor);
            }
            refreshVisibleGrid();
            Context ctx = anchor.getContext();
            Utils.showToastShort(postsOnly
                    ? L10n.t(ctx, "Showing regular posts only (Reels hidden)")
                    : L10n.t(ctx, "Showing all posts and Reels"));
        } catch (Throwable failure) {
            HookStatus.threw(ROUTE, HOOK, failure);
        }
    }

    private static void refreshVisibleGrid() {
        ViewGroup grid = activeRecyclerView();
        if (grid == null) return;
        boolean filterOn = postsOnly && wanted();
        walkAndApply(grid, filterOn);
        grid.requestLayout();
    }

    private static void walkAndApply(View view, boolean filterOn) {
        if (isGridCell(view)) {
            applyToTile(view, TILE_MEDIA.get(view), filterOn);
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                walkAndApply(group.getChildAt(i), filterOn);
            }
        }
    }

    private static void applyToTile(View tile, @Nullable Object media, boolean filterOn) {
        boolean hide = filterOn && isReel(tile, media);
        View target = cellContainer(tile);
        if (hide) {
            target.setVisibility(View.INVISIBLE);
            target.setClickable(false);
            target.setEnabled(false);
        } else {
            target.setVisibility(View.VISIBLE);
            target.setClickable(true);
            target.setEnabled(true);
        }
        updateRowCollapse(target, filterOn);
    }

    /**
     * Collapses a 3-column grid row when every cell in that row is hidden by the filter,
     * and restores it otherwise.
     */
    private static void updateRowCollapse(View cellTarget, boolean filterOn) {
        ViewParent parent = cellTarget.getParent();
        if (!(parent instanceof ViewGroup)) return;
        ViewGroup row = (ViewGroup) parent;
        // Only touch direct row containers inside a RecyclerView (avoid collapsing the RecyclerView itself).
        if (row.getClass().getName().contains("RecyclerView")) return;
        if (!filterOn) {
            if (row.getVisibility() != View.VISIBLE) row.setVisibility(View.VISIBLE);
            return;
        }
        boolean anyVisible = false;
        int cellCount = 0;
        for (int i = 0; i < row.getChildCount(); i++) {
            View child = row.getChildAt(i);
            if (containsGridCell(child)) {
                cellCount++;
                if (child.getVisibility() == View.VISIBLE) {
                    anyVisible = true;
                    break;
                }
            }
        }
        if (cellCount > 0) {
            row.setVisibility(anyVisible ? View.VISIBLE : View.GONE);
        }
    }

    /** Returns the tile itself or its immediate single-cell wrapper inside the 3-column row. */
    private static View cellContainer(View tile) {
        ViewParent p = tile.getParent();
        if (p instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) p;
            ViewParent gp = parent.getParent();
            if (gp instanceof ViewGroup && !parent.getClass().getName().contains("RecyclerView")
                    && parent.getChildCount() <= 4 && countGridCells(parent) == 1) {
                return parent;
            }
        }
        return tile;
    }

    private static int countGridCells(View view) {
        if (isGridCell(view)) return 1;
        if (!(view instanceof ViewGroup)) return 0;
        ViewGroup g = (ViewGroup) view;
        int count = 0;
        for (int i = 0; i < g.getChildCount(); i++) count += countGridCells(g.getChildAt(i));
        return count;
    }

    private static boolean containsGridCell(View view) {
        return countGridCells(view) > 0;
    }

    static boolean isGridCell(View view) {
        for (Class<?> c = view.getClass(); c != null && c != View.class; c = c.getSuperclass()) {
            if (CELL_CLASS.equals(c.getName())) return true;
        }
        return false;
    }

    private static FilterButton create(Context context, View bar, @Nullable View neighbor) {
        FilterButton button = new FilterButton(context);
        updateIcon(button);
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
        button.setContentDescription(L10n.t(context, "Filter regular posts from Reels"));
        final WeakReference<View> owner = new WeakReference<>(bar);
        button.setOnClickListener(view -> toggle(view, owner.get()));
        return button;
    }

    private static void updateIcon(FilterButton button) {
        Context ctx = button.getContext();
        float density = ctx.getResources().getDisplayMetrics().density;
        int color = FeedDownloadButton.iconColor(ctx);
        button.setImageDrawable(new FunnelDrawable(density, color, postsOnly));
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

    /** Crisp funnel icon: outline when showing all, filled when filtering regular posts only. */
    private static final class FunnelDrawable extends Drawable {
        private final float density;
        private final boolean active;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        FunnelDrawable(float density, int color, boolean active) {
            this.density = density;
            this.active = active;
            paint.setColor(color);
            paint.setStyle(active ? Paint.Style.FILL_AND_STROKE : Paint.Style.STROKE);
            paint.setStrokeWidth(1.8f * density);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override public int getIntrinsicWidth() { return Math.round(24f * density); }
        @Override public int getIntrinsicHeight() { return Math.round(24f * density); }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect b = getBounds();
            float s = Math.min(b.width(), b.height()) / 24f;
            float ox = b.left + (b.width() - 24f * s) * 0.5f;
            float oy = b.top + (b.height() - 24f * s) * 0.5f;
            Path p = new Path();
            p.moveTo(ox + 3.5f * s, oy + 5f * s);
            p.lineTo(ox + 20.5f * s, oy + 5f * s);
            p.lineTo(ox + 14f * s, oy + 12.5f * s);
            p.lineTo(ox + 14f * s, oy + 19f * s);
            p.lineTo(ox + 10f * s, oy + 17f * s);
            p.lineTo(ox + 10f * s, oy + 12.5f * s);
            p.close();
            canvas.drawPath(p, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(@Nullable ColorFilter cf) { paint.setColorFilter(cf); }
        @Override @SuppressWarnings("deprecation") public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
