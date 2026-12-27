package com.mesutuluag.portugeseforkidsbackend.image;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Iterator;
import java.util.Optional;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Orchestrates image retrieval and generation with a semantic cache.
 *
 * <p>Resolution order:
 * <ol>
 *   <li>Semantic cache — returns a cached JPEG for a semantically similar prompt.</li>
 *   <li>Gemini (when enabled) — optional AI provider; result is JPEG-converted and cached.</li>
 * </ol>
 *
 * <p>When no cached or generated image is available, genuine cache misses are persisted
 * asynchronously via {@link MissedImagePromptStore} for offline seed generation and
 * {@code null} is returned immediately.
 */
@Service
public class ImageService {

    private static final Logger log = LoggerFactory.getLogger(ImageService.class);

    private static final float DEFAULT_JPEG_QUALITY = 0.60f;

    private final float jpegQuality;
    private final boolean requireNonEmptyCache;
    private final SemanticImageCache semanticImageCache;
    private final GeminiImageClient geminiImageClient;
    private final Optional<MissedImagePromptStore> missedImagePromptStore;

    @Autowired
    public ImageService(
            SemanticImageCache semanticImageCache,
            GeminiImageClient geminiImageClient,
            Optional<MissedImagePromptStore> missedImagePromptStore,
            @Value("${image.jpeg.quality:0.60}") float jpegQuality,
            @Value("${image.missed-prompts.require-non-empty-cache:true}") boolean requireNonEmptyCache) {
        this.semanticImageCache      = semanticImageCache;
        this.geminiImageClient       = geminiImageClient;
        this.missedImagePromptStore  = missedImagePromptStore != null ? missedImagePromptStore : Optional.empty();
        this.jpegQuality             = jpegQuality;
        this.requireNonEmptyCache    = requireNonEmptyCache;
    }

    public ImageService(
            SemanticImageCache semanticImageCache,
            GeminiImageClient geminiImageClient,
            float jpegQuality) {
        this(semanticImageCache, geminiImageClient, Optional.empty(), jpegQuality, true);
    }

    public ImageService(
            SemanticImageCache semanticImageCache,
            GeminiImageClient geminiImageClient) {
        this(semanticImageCache, geminiImageClient, Optional.empty(), DEFAULT_JPEG_QUALITY, true);
    }

    /**
     * Returns {@code true} while initial GCS semantic-cache warmup is still in progress.
     */
    public boolean isCacheWarmingUp() {
        return !semanticImageCache.isWarmupComplete();
    }

    /**
     * Generate or retrieve a JPEG image for the given prompt.
     *
     * @param prompt  image description
     * @param width   desired width in pixels
     * @param height  desired height in pixels
     * @return JPEG bytes, or {@code null} on cache miss / unavailable image
     */
    public byte[] generateJpeg(String prompt, int width, int height) {
        return generateJpeg(prompt, width, height, null);
    }

    /**
     * Generate or retrieve a JPEG image for the given prompt, recording genuine
     * cache misses asynchronously when a {@link MissedImagePromptStore} is configured.
     *
     * @param prompt  exact frontend image prompt
     * @param width   desired width in pixels
     * @param height  desired height in pixels
     * @param context optional story context (e.g. {@code school}, {@code restaurant})
     * @return JPEG bytes, or {@code null} on cache miss / unavailable image
     */
    public byte[] generateJpeg(String prompt, int width, int height, String context) {
        String normalizedPrompt = prompt != null ? prompt.trim() : null;

        // 1. Semantic cache
        SemanticImageCache.LookupResult lookup = semanticImageCache.lookup(normalizedPrompt);
        if (lookup != null && lookup.hit() && lookup.jpeg() != null) {
            return lookup.jpeg();
        }

        // 2. Gemini (only when enabled) — cache result on success (not persisted as a miss)
        boolean geminiAttempted = false;
        if (geminiImageClient.isEnabled()) {
            geminiAttempted = true;
            try {
                byte[] raw = geminiImageClient.generate(normalizedPrompt);
                if (raw != null) {
                    byte[] jpeg = toJpeg(raw, jpegQuality);
                    semanticImageCache.put(normalizedPrompt, jpeg);
                    return jpeg;
                }
            } catch (Exception e) {
                log.warn("[image-service] Gemini path failed: {} ({})", e.getClass().getSimpleName(), e.getMessage());
            }
        }

        // 3. Persist genuine cache miss asynchronously for offline seed generation
        MissedImagePromptRecord.FallbackOutcome outcome = geminiAttempted
                ? MissedImagePromptRecord.FallbackOutcome.GEMINI_FAILED
                : MissedImagePromptRecord.FallbackOutcome.CACHE_MISS_404;
        recordCacheMissIfEligible(normalizedPrompt, lookup, outcome, width, height, context);

        String preview = normalizedPrompt != null
                ? normalizedPrompt.substring(0, Math.min(60, normalizedPrompt.length()))
                : "null";
        String scoreStr = lookup != null ? String.format("%.3f", lookup.bestScore()) : "n/a";
        if (geminiAttempted) {
            log.warn("[image-service] Cache miss and Gemini failed for prompt='{}' (bestScore={})",
                    preview, scoreStr);
        } else {
            log.debug("[image-service] Cache miss for prompt='{}' (bestScore={})",
                    preview, scoreStr);
        }
        return null;
    }

    private void recordCacheMissIfEligible(
            String prompt,
            SemanticImageCache.LookupResult lookup,
            MissedImagePromptRecord.FallbackOutcome outcome,
            int width,
            int height,
            String context) {
        if (missedImagePromptStore.isEmpty() || prompt == null || prompt.isBlank() || lookup == null) {
            return;
        }
        if (!lookup.cacheReady()) {
            log.debug("[image-service] Skipping miss persistence while semantic cache warmup is in progress");
            return;
        }
        if (requireNonEmptyCache && lookup.cacheSize() <= 0) {
            log.debug("[image-service] Skipping miss persistence because semantic cache is empty");
            return;
        }
        try {
            MissedImagePromptRecord record = new MissedImagePromptRecord(
                    prompt,
                    lookup.bestScore(),
                    lookup.bestCandidatePrompt(),
                    lookup.bestBlockedScore(),
                    lookup.bestBlockedPrompt(),
                    lookup.detectedDomains(),
                    lookup.normalizedTokens(),
                    outcome,
                    width,
                    height,
                    context,
                    System.currentTimeMillis()
            );
            missedImagePromptStore.get().recordMissAsync(record);
        } catch (Exception e) {
            log.warn("[image-service] Failed to enqueue missed prompt record", e);
        }
    }

    // -----------------------------------------------------------------------
    // JPEG conversion
    // -----------------------------------------------------------------------

    /**
     * Convert arbitrary image bytes (PNG, WebP, …) to JPEG at the given quality.
     * Flattens alpha onto a white background because JPEG has no transparency.
     */
    private static byte[] toJpeg(byte[] imageBytes, float quality) throws Exception {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(imageBytes));
        BufferedImage rgb   = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);

        Graphics2D g = rgb.createGraphics();
        try {
            g.drawImage(image, 0, 0, java.awt.Color.WHITE, null);
        } finally {
            g.dispose();
        }

        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        ImageWriter writer = writers.next();
        ImageWriteParam param = writer.getDefaultWriteParam();
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality(quality);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(ios);
            writer.write(null, new IIOImage(rgb, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }
}
