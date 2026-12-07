package com.mesutuluag.portugeseforkidsbackend.image;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Optional;
import javax.imageio.ImageIO;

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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ImageServiceTest {

    @Mock
    private SemanticImageCache semanticImageCache;

    @Mock
    private GeminiImageClient geminiImageClient;

    @Mock
    private MissedImagePromptStore missedImagePromptStore;

    private ImageService imageService;

    @BeforeEach
    void setUp() {
        imageService = new ImageService(
                semanticImageCache,
                geminiImageClient,
                Optional.of(missedImagePromptStore),
                0.60f,
                true
        );
    }

    private byte[] createTestImage() throws Exception {
        BufferedImage img = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }

    private static SemanticImageCache.LookupResult readyMiss(double bestScore) {
        return SemanticImageCache.LookupResult.miss(
                bestScore,
                "closest cached prompt",
                0.62,
                "blocked domain prompt",
                List.of("school"),
                List.of("school", "child"),
                true,
                151
        );
    }

    @Test
    void generateJpeg_cacheHit_returnsCachedWithoutCallingProvidersOrRecordingMiss() {
        byte[] cachedImage = new byte[]{1, 2, 3};
        when(semanticImageCache.lookup("classroom"))
                .thenReturn(SemanticImageCache.LookupResult.hit(cachedImage, 0.91, "classroom", true, 151));

        byte[] result = imageService.generateJpeg("classroom", 512, 512);

        assertThat(result).isSameAs(cachedImage);
        verifyNoInteractions(geminiImageClient, missedImagePromptStore);
    }

    @Test
    void generateJpeg_geminiDisabled_cacheMiss_returnsNullAndRecords404Miss() {
        when(semanticImageCache.lookup("classroom scene")).thenReturn(readyMiss(0.41));
        when(geminiImageClient.isEnabled()).thenReturn(false);

        byte[] result = imageService.generateJpeg("  classroom scene  ", 768, 336, "school");

        assertThat(result).isNull();
        verify(geminiImageClient, never()).generate(anyString());

        ArgumentCaptor<MissedImagePromptRecord> captor = ArgumentCaptor.forClass(MissedImagePromptRecord.class);
        verify(missedImagePromptStore).recordMissAsync(captor.capture());
        MissedImagePromptRecord recorded = captor.getValue();
        assertThat(recorded.prompt()).isEqualTo("classroom scene");
        assertThat(recorded.bestScore()).isEqualTo(0.41);
        assertThat(recorded.bestCandidatePrompt()).isEqualTo("closest cached prompt");
        assertThat(recorded.bestBlockedScore()).isEqualTo(0.62);
        assertThat(recorded.bestBlockedPrompt()).isEqualTo("blocked domain prompt");
        assertThat(recorded.detectedDomains()).containsExactly("school");
        assertThat(recorded.normalizedTokens()).containsExactly("school", "child");
        assertThat(recorded.fallbackOutcome()).isEqualTo(MissedImagePromptRecord.FallbackOutcome.CACHE_MISS_404);
        assertThat(recorded.requestedWidth()).isEqualTo(768);
        assertThat(recorded.requestedHeight()).isEqualTo(336);
        assertThat(recorded.context()).isEqualTo("school");
    }

    @Test
    void generateJpeg_geminiEnabled_success_convertsToJpegCachesAndDoesNotRecordMiss() throws Exception {
        byte[] rawImage = createTestImage();
        when(semanticImageCache.lookup("classroom")).thenReturn(readyMiss(0.30));
        when(geminiImageClient.isEnabled()).thenReturn(true);
        when(geminiImageClient.generate("classroom")).thenReturn(rawImage);

        byte[] result = imageService.generateJpeg("classroom", 512, 512);

        assertThat(result).isNotNull();
        verify(semanticImageCache).put(eq("classroom"), any(byte[].class));
        verifyNoInteractions(missedImagePromptStore);
    }

    @Test
    void generateJpeg_geminiEnabled_returnsNull_returnsNullAndRecordsGeminiFailedMiss() {
        when(semanticImageCache.lookup("classroom")).thenReturn(readyMiss(0.33));
        when(geminiImageClient.isEnabled()).thenReturn(true);
        when(geminiImageClient.generate("classroom")).thenReturn(null);

        byte[] result = imageService.generateJpeg("classroom", 512, 512);

        assertThat(result).isNull();
        ArgumentCaptor<MissedImagePromptRecord> captor = ArgumentCaptor.forClass(MissedImagePromptRecord.class);
        verify(missedImagePromptStore).recordMissAsync(captor.capture());
        assertThat(captor.getValue().fallbackOutcome())
                .isEqualTo(MissedImagePromptRecord.FallbackOutcome.GEMINI_FAILED);
    }

    @Test
    void generateJpeg_geminiEnabled_throwsException_returnsNullAndRecordsGeminiFailedMiss() {
        when(semanticImageCache.lookup("classroom")).thenReturn(readyMiss(0.33));
        when(geminiImageClient.isEnabled()).thenReturn(true);
        when(geminiImageClient.generate("classroom")).thenThrow(new RuntimeException("API error"));

        byte[] result = imageService.generateJpeg("classroom", 512, 512);

        assertThat(result).isNull();
        ArgumentCaptor<MissedImagePromptRecord> captor = ArgumentCaptor.forClass(MissedImagePromptRecord.class);
        verify(missedImagePromptStore).recordMissAsync(captor.capture());
        assertThat(captor.getValue().fallbackOutcome())
                .isEqualTo(MissedImagePromptRecord.FallbackOutcome.GEMINI_FAILED);
    }

    @Test
    void generateJpeg_cacheWarmupNotComplete_doesNotRecordMiss() {
        when(semanticImageCache.lookup("classroom")).thenReturn(
                SemanticImageCache.LookupResult.miss(0.0, null, 0.0, null, List.of(), List.of(), false, 10));
        when(geminiImageClient.isEnabled()).thenReturn(false);

        byte[] result = imageService.generateJpeg("classroom", 768, 336);

        assertThat(result).isNull();
        verifyNoInteractions(missedImagePromptStore);
    }

    @Test
    void generateJpeg_cacheEmpty_doesNotRecordMissWhenRequireNonEmptyCacheEnabled() {
        when(semanticImageCache.lookup("classroom")).thenReturn(
                SemanticImageCache.LookupResult.miss(0.0, null, 0.0, null, List.of(), List.of(), true, 0));
        when(geminiImageClient.isEnabled()).thenReturn(false);

        byte[] result = imageService.generateJpeg("classroom", 768, 336);

        assertThat(result).isNull();
        verifyNoInteractions(missedImagePromptStore);
    }

    @Test
    void generateJpeg_missStoreThrowsException_returnsNullGracefully() {
        when(semanticImageCache.lookup("classroom")).thenReturn(readyMiss(0.40));
        when(geminiImageClient.isEnabled()).thenReturn(false);
        doThrow(new RuntimeException("Firestore boom")).when(missedImagePromptStore).recordMissAsync(any());

        byte[] result = imageService.generateJpeg("classroom", 768, 336);

        assertThat(result).isNull();
    }

    @Test
    void isCacheWarmingUp_reflectsSemanticCacheWarmupState() {
        when(semanticImageCache.isWarmupComplete()).thenReturn(false, true);

        assertThat(imageService.isCacheWarmingUp()).isTrue();
        assertThat(imageService.isCacheWarmingUp()).isFalse();
    }
}
