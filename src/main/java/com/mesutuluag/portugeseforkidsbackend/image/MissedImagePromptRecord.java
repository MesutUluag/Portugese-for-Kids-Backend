package com.mesutuluag.portugeseforkidsbackend.image;

import java.util.List;

/**
 * Immutable event capturing a genuine {@link SemanticImageCache} miss for offline
 * remediation and seed-image generation.
 *
 * <p>Contains strictly scene prompt and TF-IDF diagnostic metadata — never any user PII.
 */
public record MissedImagePromptRecord(
        String prompt,
        double bestScore,
        String bestCandidatePrompt,
        double bestBlockedScore,
        String bestBlockedPrompt,
        List<String> detectedDomains,
        List<String> normalizedTokens,
        FallbackOutcome fallbackOutcome,
        int requestedWidth,
        int requestedHeight,
        String context,
        long observedAt
) {
    public enum FallbackOutcome {
        POLLINATIONS_OK,
        ALL_FAILED_503
    }
}
