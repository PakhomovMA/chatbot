package com.personal.chatbot.observability;

import com.personal.chatbot.models.embedding.EmbeddingCalibration;
import com.personal.chatbot.models.embedding.EmbeddingFingerprint;
import com.personal.chatbot.service.embedding.KnowledgeEmbeddingService;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EmbeddingHealthIndicatorTest {

    @Test
    void warmedUpModelWithAnUnknownDigestReportsDegradedHealth() {
        var fingerprint = new EmbeddingFingerprint("ollama", "embeddinggemma-2", "0123456789ab", 768, "gemma-prefix-v1", true);
        var service = mock(KnowledgeEmbeddingService.class);
        when(service.provider()).thenReturn(fingerprint.provider());
        when(service.modelName()).thenReturn(fingerprint.model());
        when(service.dimensions()).thenReturn(fingerprint.dimensions());
        when(service.fingerprint()).thenReturn(fingerprint);
        when(service.warmupDuration()).thenReturn(Optional.of(Duration.ofMillis(20)));

        var health = new EmbeddingHealthIndicator(service, EmbeddingCalibration.forFingerprint(fingerprint)).health();

        assertThat(health.getStatus().getCode()).isEqualTo("DEGRADED");
        assertThat(health.getDetails()).containsEntry("fingerprint", fingerprint.value())
                .containsEntry("warning", "No retrieval calibration for this embedding fingerprint; retrieval evidence is marked insufficient")
                .doesNotContainKey("sufficientCosine");
    }
}
