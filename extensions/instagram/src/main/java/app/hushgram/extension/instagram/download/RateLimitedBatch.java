/*
 * Copyright 2026 HushGram contributors
 * https://github.com/SysAdminDoc/HushGram
 */
package app.hushgram.extension.instagram.download;

import android.content.Context;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import app.hushgram.extension.shared.L10n;
import app.hushgram.extension.shared.Logger;
import app.hushgram.extension.shared.diagnostics.DiagnosticCategory;
import app.hushgram.extension.shared.diagnostics.HookStatus;

/**
 * Rate-limit-compliant sequential photo batch downloader shared by bulk profile photo/reel-cover
 * downloads and "Save all stories as photos".
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Strictly sequential execution (1 media request at a time, never parallel bursts).</li>
 *   <li>Polite pacing delay between consecutive requests ({@link #MIN_DELAY_MS}..{@link #MAX_DELAY_MS})
 *       that wakes immediately if the user cancels.</li>
 *   <li>Honors HTTP 429 / 503 {@code Retry-After} headers (clamped to {@link #MIN_BACKOFF_MS}..
 *       {@link #MAX_BACKOFF_MS}) or applies exponential backoff (5s, 15s, 45s) with jitter.</li>
 *   <li>Stops gracefully if rate-limited repeatedly so the account is never hammered.</li>
 *   <li>Deduplicates targets and respects HushGram's "Skip what's already saved" history.</li>
 * </ul>
 */
public final class RateLimitedBatch {
    private static final String SOURCE = "RateLimitedBatch";

    /** Polite inter-item pacing window (ms). */
    static final long MIN_DELAY_MS = 1400L;
    static final long MAX_DELAY_MS = 2100L;

    /** Bounds for HTTP 429 / 503 Retry-After and exponential backoff. */
    static final long MIN_BACKOFF_MS = 5000L;
    static final long MAX_BACKOFF_MS = 120000L;
    static final int MAX_RETRIES_PER_ITEM = 2;
    static final int MAX_CONSECUTIVE_RATE_LIMITS = 3;

    /** One photo target (a photo post, carousel photo slide, reel cover, or story still/frame). */
    public static final class PhotoTarget {
        final List<MediaSave.Rendition> pictures;
        @Nullable final List<MediaSave.Rendition> videos;
        @Nullable final String manifest;
        @Nullable final PostDetails details;
        final boolean preferVideoFrame;
        @Nullable final String dedupeKey;

        public PhotoTarget(List<MediaSave.Rendition> pictures,
                @Nullable List<MediaSave.Rendition> videos,
                @Nullable String manifest,
                @Nullable PostDetails details,
                boolean preferVideoFrame,
                @Nullable String dedupeKey) {
            this.pictures = pictures;
            this.videos = videos;
            this.manifest = manifest;
            this.details = details;
            this.preferVideoFrame = preferVideoFrame;
            this.dedupeKey = dedupeKey;
        }
    }

    /** Clock / sleeper seam so unit tests run instantaneously without real sleeps. */
    interface Sleeper {
        boolean sleep(long millis, SaveControl.Save save);
    }

    static Sleeper sleeper = RateLimitedBatch::interruptibleSleep;

    private RateLimitedBatch() {
    }

    /**
     * Starts a rate-limit-compliant sequential download of [targets] as photos.
     *
     * @param context Android context
     * @param targets ordered list of photo targets to save
     * @param poster optional account username for notifications/toasts
     * @param family HushGram diagnostic family name
     * @return true if the batch started
     */
    public static boolean savePhotos(Context context, List<PhotoTarget> targets, @Nullable String poster,
            String family) {
        try {
            if (targets == null || targets.isEmpty()) return false;
            Context application = MediaSave.ready(context);
            if (application == null) return false;

            List<PhotoTarget> unique = deduplicate(targets);
            if (unique.isEmpty()) return false;

            String owner = DownloadHistory.ownerIfOn();
            int total = unique.size();
            String resolvedPoster = poster != null ? poster : firstPoster(unique);

            Thread worker = MediaSave.launch(application, false, total, resolvedPoster, null, save -> {
                int saved = 0;
                int failed = 0;
                int skipped = 0;
                int already = 0;
                int consecutiveRateLimits = 0;
                boolean rateLimitStopped = false;
                boolean cancelled = false;
                List<String> held = new ArrayList<>();

                for (int index = 0; index < total; index++) {
                    if (save.cancelled()) {
                        cancelled = true;
                        break;
                    }
                    PhotoTarget target = unique.get(index);
                    String historyKey = DownloadHistory.key(owner, target.details, DownloadHistory.Kind.PHOTO);
                    if (DownloadHistory.saved(application, historyKey)) {
                        skipped++;
                        already++;
                        continue;
                    }

                    // Polite pacing between consecutive network requests (skip delay before the very first fetch).
                    if (saved + failed > 0) {
                        long delay = pacingDelayMs();
                        if (!sleeper.sleep(delay, save)) {
                            cancelled = true;
                            break;
                        }
                    }

                    save.page(index + 1, false);
                    if (save.cancelled()) {
                        cancelled = true;
                        break;
                    }

                    if (historyKey != null) held.add(historyKey);
                    Downloader.Result result = saveOneWithBackoff(application, target, historyKey, save, family);
                    if (result.status == Downloader.Status.CANCELLED || save.cancelled()) {
                        cancelled = true;
                        break;
                    }
                    String failedKey = target.dedupeKey;
                    if (failedKey == null || failedKey.isEmpty()) {
                        MediaSave.Rendition bestPic = MediaSave.pictureOf(MediaSave.metaOnly(MediaSave.usable(target.pictures)));
                        failedKey = bestPic != null ? bestPic.url : null;
                    }
                    if (result.ok()) {
                        saved++;
                        consecutiveRateLimits = 0;
                        FailedDownloads.remove(application, failedKey);
                    } else if (result.status == Downloader.Status.RATE_LIMITED) {
                        failed++;
                        consecutiveRateLimits++;
                        String rlReason = "Rate limited" + (result.reason != null && !result.reason.isEmpty() ? ": " + result.reason : "");
                        android.util.Log.w("HushGramBulk", "Rate limited " + failedKey + " -> " + rlReason);
                        FailedDownloads.add(application, target, rlReason);
                        if (consecutiveRateLimits >= MAX_CONSECUTIVE_RATE_LIMITS) {
                            rateLimitStopped = true;
                            for (int rem = index + 1; rem < total; rem++) {
                                FailedDownloads.add(application, unique.get(rem), "Paused for rate limit");
                            }
                            Logger.diagnosticInfo(DiagnosticCategory.DOWNLOADS, SOURCE,
                                    () -> "stopping batch after repeated HTTP 429/503 responses");
                            break;
                        }
                    } else {
                        failed++;
                        consecutiveRateLimits = 0;
                        String reason = (result.status != null ? result.status.name() : "ERROR")
                                + (result.reason != null && !result.reason.isEmpty() ? ": " + result.reason : "");
                        android.util.Log.w("HushGramBulk", "Failed " + failedKey + " -> " + reason);
                        FailedDownloads.add(application, target, reason);
                    }
                }

                DownloadHistory.release(held);
                String summary = buildSummary(application, saved, failed, already, total, cancelled, rateLimitStopped);
                Feedback.show(application, summary, failed > 0 || rateLimitStopped);
                Logger.diagnosticInfo(DiagnosticCategory.DOWNLOADS, SOURCE, () -> summary);
            }, save -> { }, () -> { });

            return worker != null;
        } catch (Throwable failure) {
            HookStatus.threw(family, "rate-limited batch", failure);
            Logger.diagnosticError(DiagnosticCategory.DOWNLOADS, SOURCE,
                    () -> "rate-limited batch could not start", failure);
            return false;
        }
    }

    private static Downloader.Result saveOneWithBackoff(Context application, PhotoTarget target,
            @Nullable String historyKey, SaveControl.Save save, String family) {
        List<MediaSave.Rendition> found = MediaSave.metaOnly(MediaSave.usable(target.pictures));
        MediaSave.Rendition still = MediaSave.pictureOf(found);
        if (still == null) {
            return Downloader.Result.fail(Downloader.Status.BUILD_ERROR, "no photo url available");
        }
        MediaSave.Rendition videoFrame = target.preferVideoFrame
                ? CoverFrame.sameShapeSource(target.videos, target.manifest, still)
                : null;

        long backoffMs = MIN_BACKOFF_MS;
        Downloader.Result lastResult = Downloader.Result.fail(Downloader.Status.HTTP_ERROR, "not attempted");

        for (int attempt = 0; attempt <= MAX_RETRIES_PER_ITEM; attempt++) {
            if (save.cancelled()) return Downloader.Result.fail(Downloader.Status.CANCELLED, "cancelled");
            MediaStoreWriter writer = null;
            try {
                MediaSave.observeDetails(target.details);
                writer = new MediaStoreWriter(application, false, target.details);
                MediaSave.Job stillJob = MediaSave.fileJob(application, still.url, Downloader.Kind.IMAGE);
                if (videoFrame != null) {
                    Downloader.Result frameRes = CoverFrame.save(application, videoFrame, writer,
                            MediaSave.policyFor(application), MediaSave.cap(), save, family);
                    if (frameRes.ok() || frameRes.status == Downloader.Status.CANCELLED
                            || frameRes.status == Downloader.Status.RATE_LIMITED) {
                        lastResult = frameRes;
                    } else {
                        lastResult = stillJob.run(writer, save);
                    }
                } else {
                    lastResult = stillJob.run(writer, save);
                }
                if (lastResult.ok()) {
                    if (historyKey != null) {
                        DownloadHistory.record(application, historyKey, writer, target.details);
                    }
                    PhotoScrub.scrub(application, writer);
                    PostMetadata.tag(application, writer, target.details);
                    PostDate.apply(application, writer, target.details);
                }
            } catch (Throwable t) {
                String msg = t.getMessage();
                lastResult = Downloader.Result.fail(Downloader.Status.NETWORK_ERROR,
                        t.getClass().getSimpleName() + (msg != null && !msg.isEmpty() ? ": " + msg : ""));
            } finally {
                if (writer != null && !lastResult.ok()) {
                    try { writer.abandon(); } catch (Throwable ignored) { }
                }
            }

            if (lastResult.status != Downloader.Status.RATE_LIMITED) {
                return lastResult;
            }
            if (attempt < MAX_RETRIES_PER_ITEM) {
                long waitMs = computeBackoffMs(lastResult.retryAfterMs, backoffMs);
                final long logWait = waitMs;
                Logger.diagnosticInfo(DiagnosticCategory.DOWNLOADS, SOURCE,
                        () -> "rate limited, backing off for " + logWait + " ms");
                if (!sleeper.sleep(waitMs, save)) {
                    return Downloader.Result.fail(Downloader.Status.CANCELLED, "cancelled during backoff");
                }
                backoffMs = Math.min(backoffMs * 3L, MAX_BACKOFF_MS);
            }
        }
        return lastResult;
    }

    static long computeBackoffMs(long retryAfterMs, long fallbackMs) {
        long base = retryAfterMs > 0 ? retryAfterMs : fallbackMs;
        long clamped = Math.max(MIN_BACKOFF_MS, Math.min(base, MAX_BACKOFF_MS));
        long jitter = ThreadLocalRandom.current().nextLong(0L, 1000L);
        return Math.min(clamped + jitter, MAX_BACKOFF_MS);
    }

    static long pacingDelayMs() {
        return ThreadLocalRandom.current().nextLong(MIN_DELAY_MS, MAX_DELAY_MS + 1L);
    }

    private static boolean interruptibleSleep(long millis, SaveControl.Save save) {
        long remaining = millis;
        while (remaining > 0) {
            if (save != null && save.cancelled()) return false;
            long step = Math.min(remaining, 250L);
            try {
                Thread.sleep(step);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            remaining -= step;
        }
        return save == null || !save.cancelled();
    }

    static List<PhotoTarget> deduplicate(List<PhotoTarget> targets) {
        List<PhotoTarget> result = new ArrayList<>(targets.size());
        Set<String> seen = new HashSet<>();
        for (PhotoTarget t : targets) {
            if (t == null || t.pictures == null || t.pictures.isEmpty()) continue;
            String key = t.dedupeKey;
            if (key == null || key.isEmpty()) {
                MediaSave.Rendition best = MediaSave.pictureOf(MediaSave.metaOnly(MediaSave.usable(t.pictures)));
                key = best != null ? best.url : null;
            }
            if (key != null && !seen.add(key)) continue;
            result.add(t);
        }
        return result;
    }

    @Nullable
    private static String firstPoster(List<PhotoTarget> targets) {
        for (PhotoTarget t : targets) {
            if (t.details != null && t.details.owner != null && !t.details.owner.isEmpty()) {
                return t.details.owner;
            }
        }
        return null;
    }

    static String buildSummary(Context ctx, int saved, int failed, int already, int total,
            boolean cancelled, boolean rateLimitStopped) {
        if (rateLimitStopped) {
            return L10n.f(ctx, "Paused for rate limit: saved %1$d of %2$d photos", saved, total);
        }
        if (cancelled) {
            return L10n.f(ctx, "Canceled: saved %1$d of %2$d photos", saved, total);
        }
        if (failed == 0 && already == 0) {
            return L10n.f(ctx, "Saved %1$d photos", saved);
        }
        if (failed == 0) {
            return L10n.f(ctx, "Saved %1$d photos (%2$d already saved)", saved, already);
        }
        return L10n.f(ctx, "Saved %1$d of %2$d photos (%3$d failed)", saved, total, failed);
    }
}
