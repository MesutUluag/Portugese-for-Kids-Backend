package com.mesutuluag.portugeseforkidsbackend.config;

import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.FirestoreOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Provides a single shared Cloud Firestore client bean when {@code firestore.enabled=true}.
 *
 * <p>Reused by {@code FirestoreUserStore} and {@code FirestoreMissedImageStore} so the JVM
 * opens a single gRPC channel pool and closes it cleanly on shutdown.
 */
@Configuration
@ConditionalOnProperty(name = "firestore.enabled", havingValue = "true")
public class FirestoreConfig {

    private static final Logger log = LoggerFactory.getLogger(FirestoreConfig.class);

    @Bean(destroyMethod = "close")
    public Firestore firestore(
            @Value("${firestore.project-id:${GOOGLE_CLOUD_PROJECT:placeholder-gcp-project}}") String projectId) {
        FirestoreOptions options;
        try {
            options = FirestoreOptions.newBuilder().setProjectId(projectId).build();
        } catch (Exception e) {
            log.warn("[firestore-config] Falling back to default FirestoreOptions: {}", e.getMessage());
            options = FirestoreOptions.getDefaultInstance();
        }
        Firestore client = options.getService();
        log.info("[firestore-config] Initialized shared Firestore client for project='{}'", options.getProjectId());
        return client;
    }
}
