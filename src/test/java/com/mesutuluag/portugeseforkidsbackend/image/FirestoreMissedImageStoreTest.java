package com.mesutuluag.portugeseforkidsbackend.image;

import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.google.api.core.ApiFutures;
import com.google.cloud.Timestamp;
import com.google.cloud.firestore.CollectionReference;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.Transaction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FirestoreMissedImageStoreTest {

    private static final long START_TIME = 1_796_500_000_000L;
    private static final long DEDUP_WINDOW_MS = TimeUnit.SECONDS.toMillis(60);
    private static final long REOPEN_AFTER_MS = TimeUnit.HOURS.toMillis(24);

    @Mock
    private Firestore firestore;

    @Mock
    private CollectionReference collectionReference;

    @Mock
    private DocumentReference documentReference;

    @Mock
    private Transaction transaction;

    @Mock(strictness = Mock.Strictness.LENIENT)
    private DocumentSnapshot snapshot;

    private AtomicLong clock;
    private FirestoreMissedImageStore store;

    @BeforeEach
    void setUp() {
        clock = new AtomicLong(START_TIME);
        store = new FirestoreMissedImageStore(
                firestore,
                "missed_image_prompts",
                4,
                DEDUP_WINDOW_MS,
                REOPEN_AFTER_MS,
                clock::get,
                directExecutor()
        );

        lenient().when(firestore.collection("missed_image_prompts")).thenReturn(collectionReference);
        lenient().when(collectionReference.document(anyString())).thenReturn(documentReference);
        lenient().when(transaction.get(documentReference)).thenReturn(ApiFutures.immediateFuture(snapshot));
        lenient().when(firestore.runTransaction(any())).thenAnswer(invocation -> {
            Transaction.Function<?> fn = invocation.getArgument(0);
            try {
                Object result = fn.updateCallback(transaction);
                return ApiFutures.immediateFuture(result);
            } catch (Throwable t) {
                return ApiFutures.immediateFailedFuture(t);
            }
        });
    }

    private MissedImagePromptRecord sampleRecord(String prompt, long observedAt) {
        return new MissedImagePromptRecord(
                prompt,
                0.42,
                "closest prompt in cache",
                0.61,
                "blocked domain prompt",
                List.of("restaurant"),
                List.of("restaurant", "bread"),
                MissedImagePromptRecord.FallbackOutcome.POLLINATIONS_OK,
                768,
                336,
                "restaurant",
                observedAt
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void recordMissAsync_newPrompt_createsPendingDocumentWithSha256IdAndExactPrompt() {
        String rawPrompt = "  a friendly waiter bringing fresh bread, colorful cute kids illustration, no text  ";
        String expectedPrompt = rawPrompt.trim();
        String expectedHash = FirestoreMissedImageStore.sha256(expectedPrompt);
        when(snapshot.exists()).thenReturn(false);

        store.recordMissAsync(sampleRecord(rawPrompt, START_TIME));

        verify(collectionReference).document(expectedHash);
        ArgumentCaptor<Map<String, Object>> mapCaptor = ArgumentCaptor.forClass(Map.class);
        verify(transaction).set(eq(documentReference), mapCaptor.capture());

        Map<String, Object> written = mapCaptor.getValue();
        assertThat(written.get("promptHash")).isEqualTo(expectedHash);
        assertThat(written.get("prompt")).isEqualTo(expectedPrompt);
        assertThat(written.get("status")).isEqualTo("PENDING");
        assertThat(written.get("missCount")).isEqualTo(1L);
        assertThat(written.get("firstSeenAt")).isEqualTo(START_TIME);
        assertThat(written.get("lastSeenAt")).isEqualTo(START_TIME);
        assertThat(written.get("bestScore")).isEqualTo(0.42);
        assertThat(written.get("bestCandidatePrompt")).isEqualTo("closest prompt in cache");
        assertThat(written.get("bestBlockedScore")).isEqualTo(0.61);
        assertThat(written.get("bestBlockedPrompt")).isEqualTo("blocked domain prompt");
        assertThat(written.get("detectedDomains")).isEqualTo(List.of("restaurant"));
        assertThat(written.get("normalizedTokens")).isEqualTo(List.of("restaurant", "bread"));
        assertThat(written.get("fallbackOutcome")).isEqualTo("POLLINATIONS_OK");
        assertThat(written.get("context")).isEqualTo("restaurant");
        assertThat(written).doesNotContainKeys("uid", "email", "displayName", "ip");
    }

    @Test
    @SuppressWarnings("unchecked")
    void recordMissAsync_existingPending_incrementsMissCountAndPreservesFirstSeen() {
        long earlier = START_TIME - 3_600_000L;
        when(snapshot.exists()).thenReturn(true);
        when(snapshot.getString("status")).thenReturn("PENDING");
        when(snapshot.getLong("missCount")).thenReturn(4L);
        when(snapshot.getLong("firstSeenAt")).thenReturn(earlier);

        store.recordMissAsync(sampleRecord("a waiter bringing bread", START_TIME));

        ArgumentCaptor<Map<String, Object>> mapCaptor = ArgumentCaptor.forClass(Map.class);
        verify(transaction).set(eq(documentReference), mapCaptor.capture());
        Map<String, Object> written = mapCaptor.getValue();
        assertThat(written.get("status")).isEqualTo("PENDING");
        assertThat(written.get("missCount")).isEqualTo(5L);
        assertThat(written.get("firstSeenAt")).isEqualTo(earlier);
        assertThat(written.get("lastSeenAt")).isEqualTo(START_TIME);
    }

    @Test
    @SuppressWarnings("unchecked")
    void recordMissAsync_existingResolvedWithinCooldown_staysResolvedAndIncrementsPostResolutionCount() {
        long resolvedAt = START_TIME - TimeUnit.HOURS.toMillis(2);
        Timestamp expireAt = Timestamp.ofTimeSecondsAndNanos((START_TIME / 1000L) + TimeUnit.DAYS.toSeconds(14), 0);
        when(snapshot.exists()).thenReturn(true);
        when(snapshot.getString("status")).thenReturn("RESOLVED");
        when(snapshot.getLong("missCount")).thenReturn(7L);
        when(snapshot.getLong("postResolutionMissCount")).thenReturn(1L);
        when(snapshot.getLong("firstSeenAt")).thenReturn(START_TIME - TimeUnit.DAYS.toMillis(2));
        when(snapshot.getLong("resolvedAt")).thenReturn(resolvedAt);
        when(snapshot.get("resolvedAt")).thenReturn(resolvedAt);
        when(snapshot.get("resolutionType")).thenReturn("TYPE_B_SEED_IMAGE");
        when(snapshot.get("resolvedBySeedId")).thenReturn("M-152");
        when(snapshot.get("expireAt")).thenReturn(expireAt);

        store.recordMissAsync(sampleRecord("a waiter bringing bread", START_TIME));

        ArgumentCaptor<Map<String, Object>> mapCaptor = ArgumentCaptor.forClass(Map.class);
        verify(transaction).set(eq(documentReference), mapCaptor.capture());
        Map<String, Object> written = mapCaptor.getValue();
        assertThat(written.get("status")).isEqualTo("RESOLVED");
        assertThat(written.get("missCount")).isEqualTo(7L);
        assertThat(written.get("postResolutionMissCount")).isEqualTo(2L);
        assertThat(written.get("resolvedBySeedId")).isEqualTo("M-152");
        assertThat(written.get("expireAt")).isEqualTo(expireAt);
    }

    @Test
    @SuppressWarnings("unchecked")
    void recordMissAsync_existingResolvedPastCooldown_reopensToPending() {
        long resolvedAt = START_TIME - TimeUnit.HOURS.toMillis(25);
        when(snapshot.exists()).thenReturn(true);
        when(snapshot.getString("status")).thenReturn("RESOLVED");
        when(snapshot.getLong("missCount")).thenReturn(7L);
        when(snapshot.getLong("firstSeenAt")).thenReturn(START_TIME - TimeUnit.DAYS.toMillis(3));
        when(snapshot.getLong("resolvedAt")).thenReturn(resolvedAt);

        store.recordMissAsync(sampleRecord("a waiter bringing bread", START_TIME));

        ArgumentCaptor<Map<String, Object>> mapCaptor = ArgumentCaptor.forClass(Map.class);
        verify(transaction).set(eq(documentReference), mapCaptor.capture());
        Map<String, Object> written = mapCaptor.getValue();
        assertThat(written.get("status")).isEqualTo("PENDING");
        assertThat(written.get("missCount")).isEqualTo(8L);
        assertThat(written.get("reopenedAt")).isEqualTo(START_TIME);
        assertThat(written).doesNotContainKeys("resolvedAt", "resolutionType", "resolvedBySeedId", "expireAt");
    }

    @Test
    @SuppressWarnings("unchecked")
    void recordMissAsync_existingIgnored_staysIgnoredForever() {
        long resolvedAt = START_TIME - TimeUnit.DAYS.toMillis(30);
        when(snapshot.exists()).thenReturn(true);
        when(snapshot.getString("status")).thenReturn("IGNORED");
        when(snapshot.getLong("missCount")).thenReturn(2L);
        when(snapshot.getLong("postResolutionMissCount")).thenReturn(0L);
        when(snapshot.getLong("firstSeenAt")).thenReturn(START_TIME - TimeUnit.DAYS.toMillis(31));
        when(snapshot.get("resolvedAt")).thenReturn(resolvedAt);
        when(snapshot.get("resolutionType")).thenReturn("IGNORED");

        store.recordMissAsync(sampleRecord("junk prompt", START_TIME));

        ArgumentCaptor<Map<String, Object>> mapCaptor = ArgumentCaptor.forClass(Map.class);
        verify(transaction).set(eq(documentReference), mapCaptor.capture());
        Map<String, Object> written = mapCaptor.getValue();
        assertThat(written.get("status")).isEqualTo("IGNORED");
        assertThat(written.get("missCount")).isEqualTo(2L);
        assertThat(written.get("postResolutionMissCount")).isEqualTo(1L);
    }

    @Test
    void recordMissAsync_withinDedupWindow_suppressesDuplicateAndAllowsAfterWindow() {
        when(snapshot.exists()).thenReturn(false);

        store.recordMissAsync(sampleRecord("same prompt", START_TIME));
        // Duplicate 5 seconds later (e.g. client 503 retry) -> debounced
        store.recordMissAsync(sampleRecord("same prompt", START_TIME + 5_000L));
        verify(firestore, times(1)).runTransaction(any());

        // After 61 seconds -> allowed again
        store.recordMissAsync(sampleRecord("same prompt", START_TIME + 61_000L));
        verify(firestore, times(2)).runTransaction(any());
    }

    @Test
    void recordMissAsync_semaphoreSaturated_dropsWithoutBlocking() throws Exception {
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        Firestore blockingFirestore = mock(Firestore.class);
        CollectionReference col = mock(CollectionReference.class);
        DocumentReference doc = mock(DocumentReference.class);
        when(blockingFirestore.collection("missed_image_prompts")).thenReturn(col);
        when(col.document(anyString())).thenReturn(doc);
        when(blockingFirestore.runTransaction(any())).thenAnswer(inv -> {
            inFlight.countDown();
            release.await(5, TimeUnit.SECONDS);
            return ApiFutures.immediateFuture(null);
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            FirestoreMissedImageStore singlePermitStore = new FirestoreMissedImageStore(
                    blockingFirestore,
                    "missed_image_prompts",
                    1,
                    DEDUP_WINDOW_MS,
                    REOPEN_AFTER_MS,
                    clock::get,
                    pool
            );

            singlePermitStore.recordMissAsync(sampleRecord("prompt one", START_TIME));
            assertThat(inFlight.await(2, TimeUnit.SECONDS)).isTrue();

            // Second distinct prompt hits saturated semaphore -> dropped immediately without blocking
            singlePermitStore.recordMissAsync(sampleRecord("prompt two", START_TIME));
            release.countDown();

            pool.shutdown();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            verify(blockingFirestore, times(1)).runTransaction(any());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void recordMissAsync_blankOrNull_isIgnored() {
        store.recordMissAsync(null);
        store.recordMissAsync(sampleRecord("   ", START_TIME));
        verifyNoInteractions(firestore);
    }

    private static ExecutorService directExecutor() {
        return new AbstractExecutorService() {
            private volatile boolean shutdown;

            @Override
            public void shutdown() {
                shutdown = true;
            }

            @Override
            public List<Runnable> shutdownNow() {
                shutdown = true;
                return List.of();
            }

            @Override
            public boolean isShutdown() {
                return shutdown;
            }

            @Override
            public boolean isTerminated() {
                return shutdown;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }
        };
    }
}
