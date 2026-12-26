package com.personal.chatbot.eval;

import com.personal.chatbot.eval.AnswerEvalData.ManualLabel;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceAnswer;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceSet;
import com.personal.chatbot.models.chat.Grounding;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnswerReferenceTest {
    @TempDir
    Path provenanceDir;

    @Test
    void frozenManualReferenceIsCompleteAndMatchesTheCaptureQuestions() {
        ReferenceSet reference = AnswerEvalFixtures.reference();

        AnswerReferenceValidator.validate(reference);
        AnswerReferenceValidator.questionsMatch(reference, AnswerEvalFixtures.questions());

        assertThat(reference.answers()).hasSize(30);
        assertThat(reference.answers().stream().filter(a -> a.categories().contains("negative"))).hasSize(8);
        assertThat(reference.answers().stream().filter(a -> a.categories().contains("multi-chunk"))).hasSizeGreaterThanOrEqualTo(8);
        Set<Grounding> statuses = reference.answers().stream().map(a -> a.manual().grounding())
                .collect(Collectors.toSet());
        assertThat(statuses).containsExactlyInAnyOrder(Grounding.values());
        assertThat(reference.answers()).allSatisfy(answer -> {
            assertThat(answer.manual()).isNotNull();
            assertThat(answer.manual().totalCitations()).isEqualTo(answer.citations().size());
        });
    }

    @Test
    void frozenProvenanceMatchesProductionChunks() {
        ReferenceSet reference = AnswerEvalFixtures.reference();
        ReferenceSet enriched = AnswerReferenceProvenance.enrich(reference, provenanceDir);

        Path preview = AnswerEvalFixtures.writeProvenancePreview(enriched);

        assertThat(preview).isRegularFile();
        assertThat(enriched).isEqualTo(reference);
    }

    @Test
    void citationBackedClaimsCannotExistWithoutASupportingCitation() {
        ReferenceSet reference = AnswerEvalFixtures.reference();
        ReferenceAnswer source = reference.answers().getFirst();
        ManualLabel impossible = new ManualLabel(1, 1, 1, 0, source.citations().size(), Grounding.PARTIAL, "impossible");
        ReferenceSet changed = replaceManual(reference, source, impossible);

        assertThatThrownBy(() -> AnswerReferenceValidator.validate(changed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("requires a supporting citation");
    }

    @Test
    void supportingCitationAlsoRequiresACitationBackedClaim() {
        ReferenceSet reference = AnswerEvalFixtures.reference();
        ReferenceAnswer source = reference.answers().getFirst();
        ManualLabel impossible = new ManualLabel(1, 1, 0, 1, source.citations().size(), Grounding.PARTIAL, "impossible");
        ReferenceSet changed = replaceManual(reference, source, impossible);

        assertThatThrownBy(() -> AnswerReferenceValidator.validate(changed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("same presence");
    }

    @Test
    void inlineMarkersMustBeSystemRecognized() {
        ReferenceSet reference = AnswerEvalFixtures.reference();
        ReferenceAnswer source = reference.answers().getFirst();
        ReferenceAnswer changedAnswer = new ReferenceAnswer(source.id(), source.question(), source.categories(),
                source.answer() + " [2]", source.systemGrounding(), source.citations(), source.passages(), source.manual());
        ReferenceSet changed = replaceAnswer(reference, 0, changedAnswer);

        assertThatThrownBy(() -> AnswerReferenceValidator.validate(changed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("inline marker is absent from recognized citations");
    }

    @Test
    void supportingCitationsCannotExceedDistinctInlineMarkers() {
        ReferenceSet reference = AnswerEvalFixtures.reference();
        ReferenceAnswer source = reference.answers().get(7); // cap-01: recognized markers [1] and [3]
        ReferenceAnswer changedAnswer = new ReferenceAnswer(source.id(), source.question(), source.categories(),
                "Only [1]", source.systemGrounding(), source.citations(), source.passages(), source.manual());
        ReferenceSet changed = replaceAnswer(reference, 7, changedAnswer);

        assertThatThrownBy(() -> AnswerReferenceValidator.validate(changed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceed distinct inline markers");
    }

    @Test
    void groundedManualLabelMustMatchItsCounts() {
        ReferenceSet reference = AnswerEvalFixtures.reference();
        ReferenceAnswer source = reference.answers().getFirst();
        ManualLabel unsupported = new ManualLabel(1, 0, 0, 0, source.citations().size(), Grounding.GROUNDED, "impossible");
        ReferenceSet changed = replaceManual(reference, source, unsupported);

        assertThatThrownBy(() -> AnswerReferenceValidator.validate(changed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("GROUNDED requires");
    }

    private static ReferenceSet replaceAnswer(ReferenceSet reference, int index, ReferenceAnswer changed) {
        List<ReferenceAnswer> answers = new ArrayList<>(reference.answers());
        answers.set(index, changed);
        return new ReferenceSet(reference.description(), reference.generatorModel(), reference.answerMode(),
                reference.capturedAt(), answers);
    }

    private static ReferenceSet replaceManual(ReferenceSet reference, ReferenceAnswer source, ManualLabel label) {
        List<ReferenceAnswer> answers = new ArrayList<>(reference.answers());
        answers.set(0, new ReferenceAnswer(source.id(), source.question(), source.categories(), source.answer(),
                source.systemGrounding(), source.citations(), source.passages(), label));
        return new ReferenceSet(reference.description(), reference.generatorModel(), reference.answerMode(),
                reference.capturedAt(), answers);
    }
}
