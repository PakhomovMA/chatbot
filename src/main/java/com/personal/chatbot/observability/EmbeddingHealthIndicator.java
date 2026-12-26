package com.personal.chatbot.observability;

import com.personal.chatbot.models.embedding.EmbeddingCalibration;
import com.personal.chatbot.service.embedding.KnowledgeEmbeddingService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/** Reports the active embedding model and its fingerprint under the {@code embedding} health component. */
@Component("embedding")
@Slf4j
class EmbeddingHealthIndicator implements HealthIndicator {

    private static final String CALIBRATION_WARNING =
            "No retrieval calibration for this embedding fingerprint; retrieval evidence is marked insufficient";

    private final KnowledgeEmbeddingService service;
    private final EmbeddingCalibration calibration;

    EmbeddingHealthIndicator(KnowledgeEmbeddingService service, EmbeddingCalibration calibration) {
        this.service = service;
        this.calibration = calibration;
        if (calibration.sufficientCosine().isEmpty()) {
            log.warn("{} ({})", CALIBRATION_WARNING, service.fingerprint().value());
        }
    }

    @Override
    public Health health() {
        var warmup = service.warmupDuration();
        Health.Builder builder = warmup.isPresent() ? Health.up() : Health.unknown();
        builder.withDetail("provider", service.provider())
                .withDetail("model", service.modelName())
                .withDetail("dimensions", service.dimensions())
                .withDetail("fingerprint", service.fingerprint().value());
        warmup.ifPresent(d -> builder.withDetail("warmupMs", d.toMillis()));
        calibration.sufficientCosine().ifPresentOrElse(
                threshold -> builder.withDetail("sufficientCosine", threshold),
                () -> builder.status("DEGRADED").withDetail("warning", CALIBRATION_WARNING));
        return builder.build();
    }
}
