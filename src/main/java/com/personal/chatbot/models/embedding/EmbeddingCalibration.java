package com.personal.chatbot.models.embedding;

import java.util.Map;
import java.util.OptionalDouble;

/** Evidence threshold fitted for the exact vector space identified by the embedding fingerprint. */
public record EmbeddingCalibration(OptionalDouble sufficientCosine) {

    // Eval 2.0, HYBRID at the production top-k; see docs/eval-log.md (2026-11-24).
    private static final Map<String, Double> THRESHOLDS = Map.of(
            "onnx/embeddinggemma-300m/ef835ae565d8/768/gemma-prefix-v1/l2", 0.2830873131752014,
            "ollama/embeddinggemma-2/969600645b52/768/gemma-prefix-v1/l2", 0.689956545829773
    );

    public EmbeddingCalibration {
        if (sufficientCosine.isPresent()) {
            double threshold = sufficientCosine.getAsDouble();
            if (!(threshold >= -1 && threshold <= 1)) {
                throw new IllegalArgumentException("The sufficient cosine must be between -1 and 1");
            }
        }
    }

    public EmbeddingCalibration(double sufficientCosine) {
        this(OptionalDouble.of(sufficientCosine));
    }

    public static EmbeddingCalibration forFingerprint(EmbeddingFingerprint fingerprint) {
        Double threshold = THRESHOLDS.get(fingerprint.value());
        return threshold == null ? new EmbeddingCalibration(OptionalDouble.empty()) : new EmbeddingCalibration(threshold);
    }

    public boolean accepts(double cosine) {
        return sufficientCosine.isPresent() && cosine >= sufficientCosine.getAsDouble();
    }
}
