package com.mesutuluag.portugeseforkidsbackend.image;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Cloud Firestore persistence store for story image prompts that missed
 * {@link SemanticImageCache}.
 *
 * <p>Documents are keyed by {@code sha256(prompt.trim())} (matching {@link GcsImageStore}
 * and {@code seed-images/process_images.py}) and store the verbatim trimmed frontend
 * {@code imagePrompt} alongside TF-IDF diagnostics and miss frequency counts.
 *
 * <p>All writes run asynchronously on a virtual-thread executor bounded by a non-blocking
 * {@link Semaphore} and an in-memory per-prompt debounce window so client retry storms
 * never add latency or exhaust Firestore write quota.
 */
@Component
@ConditionalOnProperty(
        name = {"firestore.enabled", "image.missed-prompts.enabled"},
        havingValue = "true")
public class FirestoreMissedImageStore implements MissedImagePromptStore {

    private static final Logger log = LoggerFactory.getLogger(FirestoreMissedImageStore.class);

    static final String STATUS_PENDING  = "PENDING";
    static final String STATUS_RESOLVED = "RESOLVED";
    static final String STATUS_IGNORED  = "IGNORED";

    private static final int DEFAULT_MAX_CONCURRENT_OPS = 16;
    private static final int MAX_DEDUP_ENTRIES          = 2000;
    private static final long TRANSACTION_TIMEOUT_SECS  = 10L;

    private final Firestore firestore;
    private final String collectionName;
    private final Semaphore semaphore;
    private final long dedupWindowMs;
    private final long reopenAfterMs;
    private final LongSupplier clock;
    private final ExecutorService writeExecutor;
    private final boolean ownsExecutor;

    /** Bounded insertion-ordered map: promptHash → epoch millis of last accepted record. */
    private final Map<String, Long> recentlyRecorded = new LinkedHashMap<>(256, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > MAX_DEDUP_ENTRIES;
        }
    };

    @Autowired
    public FirestoreMissedImageStore(
            Firestore firestore,
            @Value("${firestore.collection.missed-images:missed_image_prompts}") String collectionName,
            @Value("${firestore.missed-images.max-concurrent-ops:16}") int maxConcurrentOps,
            @Value("${image.missed-prompts.dedup-window-seconds:60}") long dedupWindowSeconds,
            @Value("${image.missed-prompts.reopen-after-hours:24}") long reopenAfterHours) {
        this(
                firestore,
                collectionName,
                maxConcurrentOps,
                TimeUnit.SECONDS.toMillis(Math.max(0L, dedupWindowSeconds)),
                TimeUnit.HOURS.toMillis(Math.max(0L, reopenAfterHours)),
                System::currentTimeMillis,
                Executors.newVirtualThreadPerTaskExecutor(),
                true
        );
        log.info("[firestore-missed-images] initialized collection='{}', dedupWindow={}s, reopenAfter={}h",
                collectionName, dedupWindowSeconds, reopenAfterHours);
    }

    /** Package-private constructor for deterministic unit testing. */
    FirestoreMissedImageStore(
            Firestore firestore,
            String collectionName,
            int maxConcurrentOps,
            long dedupWindowMs,
            long reopenAfterMs,
            LongSupplier clock,
            ExecutorService writeExecutor) {
        this(firestore, collectionName, maxConcurrentOps, dedupWindowMs, reopenAfterMs, clock, writeExecutor, false);
    }

    private FirestoreMissedImageStore(
            Firestore firestore,
            String collectionName,
            int maxConcurrentOps,
            long dedupWindowMs,
            long reopenAfterMs,
            LongSupplier clock,
            ExecutorService writeExecutor,
            boolean ownsExecutor) {
        this.firestore = firestore;
        this.collectionName = collectionName;
        this.semaphore = new Semaphore(maxConcurrentOps > 0 ? maxConcurrentOps : DEFAULT_MAX_CONCURRENT_OPS);
        this.dedupWindowMs = Math.max(0L, dedupWindowMs);
        this.reopenAfterMs = Math.max(0L, reopenAfterMs);
        this.clock = clock;
        this.writeExecutor = writeExecutor;
        this.ownsExecutor = ownsExecutor;
    }

    @PreDestroy
    void shutdown() {
        if (!ownsExecutor) {
            return;
        }
        writeExecutor.shutdown();
        try {
            if (!writeExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                writeExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            writeExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void recordMissAsync(MissedImagePromptRecord record) {
        if (record == null || record.prompt() == null || record.prompt().isBlank()) {
            return;
        }

        String trimmedPrompt = record.prompt().trim();
        String promptHash = sha256(trimmedPrompt);
        long now = record.observedAt() > 0 ? record.observedAt() : clock.getAsLong();

        if (!markIfOutsideDedupWindow(promptHash, now)) {
            log.debug("[firestore-missed-images] Debounced duplicate miss hash='{}'", promptHash.substring(0, 8));
            return;
        }

        if (!semaphore.tryAcquire()) {
            unmarkIfMatchingTimestamp(promptHash, now);
            log.warn("[firestore-missed-images] Write semaphore saturated; dropping miss hash='{}'",
                    promptHash.substring(0, 8));
            return;
        }

        try {
            writeExecutor.execute(() -> {
                try {
                    persistMiss(promptHash, trimmedPrompt, record, now);
                } finally {
                    semaphore.release();
                }
            });
        } catch (RejectedExecutionException e) {
            semaphore.release();
            unmarkIfMatchingTimestamp(promptHash, now);
            log.warn("[firestore-missed-images] Executor rejected miss write hash='{}': {}",
                    promptHash.substring(0, 8), e.getMessage());
        }
    }

    private void persistMiss(String promptHash, String trimmedPrompt, MissedImagePromptRecord record, long now) {
        try {
            DocumentReference docRef = firestore.collection(collectionName).document(promptHash);
            firestore.runTransaction(transaction -> {
                DocumentSnapshot snapshot = transaction.get(docRef).get();
                Map<String, Object> fields = buildUpsertFields(snapshot, promptHash, trimmedPrompt, record, now);
                transaction.set(docRef, fields);
                return null;
            }).get(TRANSACTION_TIMEOUT_SECS, TimeUnit.SECONDS);

            log.debug("[firestore-missed-images] Recorded miss hash='{}' bestScore={}",
                    promptHash.substring(0, 8), String.format("%.3f", record.bestScore()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[firestore-missed-images] Interrupted persisting miss hash='{}'", promptHash.substring(0, 8));
        } catch (Exception e) {
            log.warn("[firestore-missed-images] Failed to persist miss hash='{}': {}",
                    promptHash.substring(0, 8), e.getMessage());
        }
    }

    private Map<String, Object> buildUpsertFields(
            DocumentSnapshot snapshot,
            String promptHash,
            String trimmedPrompt,
            MissedImagePromptRecord record,
            long now) {

        Map<String, Object> fields = new HashMap<>();
        fields.put("promptHash", promptHash);
        fields.put("prompt", trimmedPrompt);
        fields.put("lastSeenAt", now);
        fields.put("bestScore", record.bestScore());
        if (record.bestCandidatePrompt() != null && !record.bestCandidatePrompt().isBlank()) {
            fields.put("bestCandidatePrompt", record.bestCandidatePrompt());
        }
        if (record.bestBlockedScore() > 0.0 && record.bestBlockedPrompt() != null && !record.bestBlockedPrompt().isBlank()) {
            fields.put("bestBlockedScore", record.bestBlockedScore());
            fields.put("bestBlockedPrompt", record.bestBlockedPrompt());
        }
        fields.put("detectedDomains", record.detectedDomains() != null ? record.detectedDomains() : List.of());
        fields.put("normalizedTokens", record.normalizedTokens() != null ? record.normalizedTokens() : List.of());
        fields.put("fallbackOutcome", record.fallbackOutcome() != null
                ? record.fallbackOutcome().name()
                : MissedImagePromptRecord.FallbackOutcome.CACHE_MISS_404.name());
        fields.put("requestedWidth", record.requestedWidth());
        fields.put("requestedHeight", record.requestedHeight());

        if (!snapshot.exists()) {
            fields.put("status", STATUS_PENDING);
            fields.put("missCount", 1L);
            fields.put("firstSeenAt", now);
            if (record.context() != null && !record.context().isBlank()) {
                fields.put("context", record.context());
            }
            return fields;
        }

        String existingStatus = snapshot.getString("status");
        long existingMissCount = getLongOrDefault(snapshot, "missCount", 0L);
        long firstSeenAt = getLongOrDefault(snapshot, "firstSeenAt", now);
        String resolvedContext = (record.context() != null && !record.context().isBlank())
                ? record.context()
                : snapshot.getString("context");
        if (resolvedContext != null && !resolvedContext.isBlank()) {
            fields.put("context", resolvedContext);
        }
        fields.put("firstSeenAt", firstSeenAt);

        if (STATUS_IGNORED.equals(existingStatus)) {
            long existingPostResolutionCount = getLongOrDefault(snapshot, "postResolutionMissCount", 0L);
            fields.put("status", STATUS_IGNORED);
            fields.put("missCount", existingMissCount);
            fields.put("postResolutionMissCount", existingPostResolutionCount + 1L);
            preserveResolutionMetadata(snapshot, fields);
            return fields;
        }

        if (STATUS_RESOLVED.equals(existingStatus)) {
            Long resolvedAt = snapshot.getLong("resolvedAt");
            boolean withinCooldown = resolvedAt != null && (now - resolvedAt) < reopenAfterMs;
            if (withinCooldown) {
                long existingPostResolutionCount = getLongOrDefault(snapshot, "postResolutionMissCount", 0L);
                fields.put("status", STATUS_RESOLVED);
                fields.put("missCount", existingMissCount);
                fields.put("postResolutionMissCount", existingPostResolutionCount + 1L);
                preserveResolutionMetadata(snapshot, fields);
            } else {
                fields.put("status", STATUS_PENDING);
                fields.put("missCount", existingMissCount + 1L);
                fields.put("reopenedAt", now);
            }
            return fields;
        }

        // Default / PENDING
        fields.put("status", STATUS_PENDING);
        fields.put("missCount", existingMissCount + 1L);
        return fields;
    }

    private static void preserveResolutionMetadata(DocumentSnapshot snapshot, Map<String, Object> fields) {
        copyIfPresent(snapshot, fields, "resolvedAt");
        copyIfPresent(snapshot, fields, "resolutionType");
        copyIfPresent(snapshot, fields, "resolvedBySeedId");
        copyIfPresent(snapshot, fields, "resolutionNote");
        copyIfPresent(snapshot, fields, "expireAt");
    }

    private static void copyIfPresent(DocumentSnapshot snapshot, Map<String, Object> fields, String key) {
        Object val = snapshot.get(key);
        if (val != null) {
            fields.put(key, val);
        }
    }

    private static long getLongOrDefault(DocumentSnapshot snapshot, String key, long defaultValue) {
        Long val = snapshot.getLong(key);
        return val != null ? val : defaultValue;
    }

    private boolean markIfOutsideDedupWindow(String promptHash, long now) {
        synchronized (recentlyRecorded) {
            if (dedupWindowMs > 0) {
                Long lastRecorded = recentlyRecorded.get(promptHash);
                if (lastRecorded != null && (now - lastRecorded) < dedupWindowMs) {
                    return false;
                }
            }
            recentlyRecorded.put(promptHash, now);
            return true;
        }
    }

    private void unmarkIfMatchingTimestamp(String promptHash, long expectedTimestamp) {
        synchronized (recentlyRecorded) {
            Long current = recentlyRecorded.get(promptHash);
            if (current != null && current == expectedTimestamp) {
                recentlyRecorded.remove(promptHash);
            }
        }
    }

    static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
