package com.personal.chatbot.models.embedding;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EmbeddingCalibrationTest {

    @Test
    void switchingModelsChangesWhetherTheSameCosineIsSufficient() {
        var v1 = new EmbeddingFingerprint("onnx", "embeddinggemma-300m", "ef835ae565d8", 768, "gemma-prefix-v1", true);
        var v2 = new EmbeddingFingerprint("ollama", "embeddinggemma-2", "969600645b52", 768, "gemma-prefix-v1", true);

        assertThat(EmbeddingCalibration.forFingerprint(v1).sufficientCosine()).hasValue(0.2830873131752014);
        assertThat(EmbeddingCalibration.forFingerprint(v2).sufficientCosine()).hasValue(0.689956545829773);
        assertThat(EmbeddingCalibration.forFingerprint(v1).accepts(0.587)).isTrue();
        assertThat(EmbeddingCalibration.forFingerprint(v2).accepts(0.587)).isFalse();
    }

    @Test
    void changedWeightsOrEmbeddingSettingsCannotInheritTheCalibration() {
        assertUncalibrated(new EmbeddingFingerprint("ollama", "embeddinggemma-2", "0123456789ab", 768, "gemma-prefix-v1", true));
        assertUncalibrated(new EmbeddingFingerprint("ollama", "embeddinggemma-2", "969600645b52", 256, "gemma-prefix-v1", true));
        assertUncalibrated(new EmbeddingFingerprint("ollama", "embeddinggemma-2", "969600645b52", 768, "gemma-prefix-v2", true));
        assertUncalibrated(new EmbeddingFingerprint("ollama", "embeddinggemma-2", "969600645b52", 768, "gemma-prefix-v1", false));
    }

    private static void assertUncalibrated(EmbeddingFingerprint fingerprint) {
        var calibration = EmbeddingCalibration.forFingerprint(fingerprint);
        assertThat(calibration.sufficientCosine()).isEmpty();
        assertThat(calibration.accepts(1.0)).isFalse();
    }
}
