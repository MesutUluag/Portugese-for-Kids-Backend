package com.mesutuluag.portugeseforkidsbackend.image;

/**
 * Asynchronous persistence contract for story image requests that missed
 * {@link SemanticImageCache}.
 *
 * <p>Implementations must be non-blocking and never propagate exceptions to the
 * request path.
 */
public interface MissedImagePromptStore {

    /**
     * Record a cache miss asynchronously (fire-and-forget).
     *
     * @param record verbatim frontend prompt and cache diagnostic metadata
     */
    void recordMissAsync(MissedImagePromptRecord record);
}
