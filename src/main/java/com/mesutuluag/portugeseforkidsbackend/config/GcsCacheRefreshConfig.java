package com.mesutuluag.portugeseforkidsbackend.config;

import com.mesutuluag.portugeseforkidsbackend.image.SemanticImageCache;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Periodically polls GCS for newly uploaded seed images so warm Cloud Run instances
 * pick up newly seeded illustrations automatically without requiring a restart or redeploy.
 *
 * <p>Active only when both {@code image.cache.gcs.enabled=true} and
 * {@code image.cache.gcs.refresh-enabled=true}.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(
        name = {"image.cache.gcs.enabled", "image.cache.gcs.refresh-enabled"},
        havingValue = "true")
public class GcsCacheRefreshConfig {

    private final SemanticImageCache semanticImageCache;

    public GcsCacheRefreshConfig(SemanticImageCache semanticImageCache) {
        this.semanticImageCache = semanticImageCache;
    }

    @Scheduled(
            fixedDelayString = "${image.cache.gcs.refresh-interval-ms:14400000}",
            initialDelayString = "${image.cache.gcs.refresh-interval-ms:14400000}")
    public void refreshSemanticCacheFromGcs() {
        semanticImageCache.refreshFromGcs();
    }
}
