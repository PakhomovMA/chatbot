package com.personal.chatbot.eval;

import com.personal.chatbot.eval.AnswerEvalData.ClaimCitation;
import com.personal.chatbot.eval.AnswerEvalData.ClaimVerdict;
import com.personal.chatbot.eval.AnswerEvalData.CitationVerdict;
import com.personal.chatbot.eval.AnswerEvalData.Item;
import com.personal.chatbot.eval.AnswerEvalData.JudgeVerdict;
import com.personal.chatbot.eval.AnswerEvalData.ManualLabel;
import com.personal.chatbot.eval.AnswerEvalData.Score;
import com.personal.chatbot.models.chat.Grounding;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.offset;

class AnswerEvalMetricsTest {

    @Test
    void scoresFaithfulnessAndSemanticCitationPrecisionAndRecall() {
        JudgeVerdict verdict = new JudgeVerdict(List.of(
                new ClaimVerdict("one", true, List.of(new ClaimCitation(1, true))),
                new ClaimVerdict("two", true, List.of(new ClaimCitation(2, false))),
                new ClaimVerdict("three", false, List.of())),
                List.of(new CitationVerdict(1, true), new CitationVerdict(2, false)), Grounding.PARTIAL);

        Score score = AnswerEvalMetrics.score(verdict);

        assertThat(score.faithful()).isFalse();
        assertThat(score.faithfulness()).isCloseTo(2.0 / 3, offset(1e-9));
        assertThat(score.citationPrecision()).isEqualTo(0.5);
        assertThat(score.citationRecall()).isCloseTo(1.0 / 3, offset(1e-9));
    }

    @Test
    void sharedCitationSupportsEachClaimAttachmentIndependently() {
        JudgeVerdict verdict = new JudgeVerdict(List.of(
                new ClaimVerdict("supported by shared source", true, List.of(new ClaimCitation(1, true))),
                new ClaimVerdict("not supported by shared source", true, List.of(new ClaimCitation(1, false)))),
                List.of(new CitationVerdict(1, true)), Grounding.PARTIAL);

        Score score = AnswerEvalMetrics.score(verdict);

        assertThat(score.citationPrecision()).isEqualTo(1.0);
        assertThat(score.citationRecall()).isEqualTo(0.5);
        assertThat(score.citationBackedClaims()).isEqualTo(1);
    }

    @Test
    void emptyDenominatorsAreNullAndExcludedFromAverages() {
        Score refusal = AnswerEvalMetrics.score(new ManualLabel(0, 0, 0, 0, 0,
                Grounding.INSUFFICIENT_EVIDENCE, "no answerable claim"));
        Score scored = AnswerEvalMetrics.score(new ManualLabel(2, 1, 1, 1, 1,
                Grounding.PARTIAL, "one unsupported claim"));

        assertThat(refusal.faithful()).isTrue();
        assertThat(refusal.faithfulness()).isNull();
        assertThat(refusal.citationPrecision()).isNull();
        assertThat(refusal.citationRecall()).isNull();
        var quality = AnswerEvalMetrics.quality(List.of(refusal, scored));
        assertThat(quality.faithfulness().n()).isEqualTo(1);
        assertThat(quality.faithfulness().value()).isEqualTo(0.5);
        assertThat(quality.citationPrecision().n()).isEqualTo(1);
        assertThat(quality.citationRecall().n()).isEqualTo(1);
    }

    @Test
    void emptyJudgeClaimsAreIncompleteRatherThanFaithfulAgreement() {
        ManualLabel manualLabel = new ManualLabel(1, 1, 0, 0, 0, Grounding.PARTIAL, "supported but uncited");
        JudgeVerdict empty = new JudgeVerdict(List.of(), List.of(), Grounding.PARTIAL);
        Item item = new Item("empty", AnswerEvalMetrics.score(empty), AnswerEvalMetrics.score(manualLabel),
                Grounding.PARTIAL, empty);

        var agreement = AnswerEvalMetrics.agreement(List.of(item));

        assertThat(agreement.faithfulnessAgreement()).isZero();
        assertThat(agreement.claimCountAgreement()).isZero();
        assertThat(agreement.claimCountMae().value()).isEqualTo(1.0);
        assertThat(agreement.claimCoverage().value()).isZero();
        assertThat(agreement.incompleteJudgments()).isEqualTo(1);
    }

    @Test
    void inventedClaimsOnAManualRefusalAreAlsoIncomplete() {
        ManualLabel refusal = new ManualLabel(0, 0, 0, 0, 0, Grounding.INSUFFICIENT_EVIDENCE, "pure refusal");
        JudgeVerdict invented = new JudgeVerdict(List.of(new ClaimVerdict("invented", true, List.of())),
                List.of(), Grounding.PARTIAL);
        Item item = new Item("invented", AnswerEvalMetrics.score(invented), AnswerEvalMetrics.score(refusal),
                Grounding.INSUFFICIENT_EVIDENCE, invented);

        var agreement = AnswerEvalMetrics.agreement(List.of(item));

        assertThat(agreement.faithfulnessAgreement()).isZero();
        assertThat(agreement.incompleteJudgments()).isEqualTo(1);
        assertThat(agreement.claimCountAgreement()).isZero();
        assertThat(agreement.claimCountMae().value()).isEqualTo(1.0);
        assertThat(agreement.claimCoverage().n()).isZero();
        assertThat(agreement.faithfulnessMae().n()).isZero();
    }

    @Test
    void twoEmptyRefusalsKeepVacuousFaithfulnessAgreement() {
        ManualLabel refusal = new ManualLabel(0, 0, 0, 0, 0, Grounding.INSUFFICIENT_EVIDENCE, "pure refusal");
        JudgeVerdict empty = new JudgeVerdict(List.of(), List.of(), Grounding.INSUFFICIENT_EVIDENCE,
                List.of("deterministically normalized"));
        Item item = new Item("empty", AnswerEvalMetrics.score(empty), AnswerEvalMetrics.score(refusal),
                Grounding.INSUFFICIENT_EVIDENCE, empty);

        var agreement = AnswerEvalMetrics.agreement(List.of(item));

        assertThat(agreement.faithfulnessAgreement()).isEqualTo(1.0);
        assertThat(agreement.incompleteJudgments()).isZero();
        assertThat(agreement.correctedVerdicts()).isEqualTo(1);
        assertThat(agreement.claimCountAgreement()).isEqualTo(1.0);
        assertThat(agreement.faithfulnessMae().n()).isZero();
    }

    @Test
    void kappaCorrectsChanceAndHandlesSingleClassAgreement() {
        assertThat(AnswerEvalMetrics.kappa(List.of("a", "a", "b", "b"), List.of("a", "a", "a", "b")))
                .isCloseTo(0.5, offset(1e-9));
        assertThat(AnswerEvalMetrics.kappa(List.of(true, true), List.of(true, true))).isNull();
        assertThat(AnswerEvalMetrics.kappa(List.of(), List.of())).isNull();
    }

    @Test
    void agreementIncludesJudgeAndSystemGroundingAgainstTheSameReference() {
        Item first = item(Grounding.GROUNDED, Grounding.GROUNDED, Grounding.GROUNDED, 1.0);
        Item second = item(Grounding.PARTIAL, Grounding.GROUNDED, Grounding.PARTIAL, 0.5);

        var agreement = AnswerEvalMetrics.agreement(List.of(first, second));

        assertThat(agreement.faithfulnessAgreement()).isEqualTo(0.5);
        assertThat(agreement.groundingAgreement()).isEqualTo(0.5);
        assertThat(agreement.systemGroundingAccuracy()).isEqualTo(1.0);
        assertThat(agreement.faithfulnessMae().value()).isEqualTo(0.25);
        assertThat(agreement.claimCountAgreement()).isEqualTo(1.0);
        assertThat(agreement.groundingConfusion())
                .anyMatch(cell -> cell.expected().equals("PARTIAL") && cell.actual().equals("GROUNDED")
                        && cell.count() == 1);
    }

    @Test
    void invalidCountsCannotLeakIntoAReport() {
        ManualLabel impossible = new ManualLabel(1, 2, 0, 0, 0, Grounding.GROUNDED, "bad");
        assertThatThrownBy(() -> AnswerEvalMetrics.score(impossible)).isInstanceOf(IllegalArgumentException.class);

        ManualLabel noCitation = new ManualLabel(1, 1, 1, 0, 0, Grounding.PARTIAL, "bad");
        assertThatThrownBy(() -> AnswerEvalMetrics.score(noCitation)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires a supporting citation");

        ManualLabel noBackedClaim = new ManualLabel(1, 1, 0, 1, 1, Grounding.PARTIAL, "bad");
        assertThatThrownBy(() -> AnswerEvalMetrics.score(noBackedClaim)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("both be present or both be absent");
    }

    private static Item item(Grounding manual, Grounding judge, Grounding system, double manualFaithfulness) {
        int supported = (int) (2 * manualFaithfulness);
        boolean groundedManual = manual == Grounding.GROUNDED;
        ManualLabel manualLabel = new ManualLabel(2, supported, groundedManual ? supported : 0,
                groundedManual ? 1 : 0, groundedManual ? 1 : 0, manual, "");
        JudgeVerdict verdict = new JudgeVerdict(List.of(
                new ClaimVerdict("one", true, List.of(new ClaimCitation(1, true))),
                new ClaimVerdict("two", true, List.of(new ClaimCitation(1, true)))),
                List.of(new CitationVerdict(1, true)), judge);
        return new Item("id", AnswerEvalMetrics.score(verdict), AnswerEvalMetrics.score(manualLabel), system, verdict);
    }
}
