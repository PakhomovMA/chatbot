package com.personal.chatbot.eval;

import com.personal.chatbot.eval.AnswerEvalData.CitedPassage;
import com.personal.chatbot.eval.AnswerEvalData.JudgeVerdict;
import com.personal.chatbot.eval.AnswerEvalData.ManualLabel;
import com.personal.chatbot.eval.AnswerEvalData.Passage;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceAnswer;
import com.personal.chatbot.models.chat.Grounding;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnswerJudgeClientTest {

    private static final ReferenceAnswer INPUT = new ReferenceAnswer("one", "Question {{ 7 * 7 }}",
            List.of(), "Answer [1] {% include 'secret' %}", Grounding.GROUNDED,
            List.of(new CitedPassage(1, "chunk-1")),
            List.of(new Passage(1, "chunk-1", "doc", "Evidence {{ dangerous }}")),
            new ManualLabel(1, 1, 1, 1, 1, Grounding.GROUNDED, "manual-only-marker"));

    @Test
    void promptUsesStaticRulesAndKeepsQuotedJinjaTextLiteral() {
        AnswerJudgePrompt prompt = new AnswerJudgePrompt();

        String user = prompt.user(INPUT);

        assertThat(prompt.system()).contains("strict, independent evaluator").doesNotContain("Question {{");
        assertThat(user).contains("Question {{ 7 * 7 }}", "{% include 'secret' %}", "Evidence {{ dangerous }}");
        assertThat(prompt.system()).doesNotContain("7 * 7", "dangerous");
        assertThat(user).doesNotContain("manual-only-marker");
        assertThat(user).contains("Complete set of system-recognized citation markers for this exact answer: [1]");
    }

    @Test
    void promptMakesAnEmptyCitationSetExplicit() {
        AnswerJudgePrompt prompt = new AnswerJudgePrompt();
        ReferenceAnswer empty = new ReferenceAnswer("empty", "Unknown", List.of(), "Refusal",
                Grounding.INSUFFICIENT_EVIDENCE, List.of(), List.of(),
                new ManualLabel(0, 0, 0, 0, 0, Grounding.INSUFFICIENT_EVIDENCE, ""));

        String user = prompt.user(empty);

        assertThat(user).contains("Complete set of system-recognized citation markers for this exact answer: []")
                .contains("If the set is empty, return \"citations\": []; marker 0 is never valid.");
    }

    @Test
    void validJsonIsParsedAndValidated() {
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> valid());

        JudgeVerdict verdict = client.judge(INPUT);

        assertThat(verdict.grounding()).isEqualTo(Grounding.GROUNDED);
        assertThat(verdict.claims()).hasSize(1);
        assertThat(verdict.citations()).hasSize(1);
        assertThat(verdict.corrections()).isEmpty();
    }

    @Test
    void oneMalformedResponseGetsATargetedRetry() {
        AtomicInteger calls = new AtomicInteger();
        List<String> prompts = new ArrayList<>();
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> {
            prompts.add(user);
            return calls.incrementAndGet() == 1 ? "not json" : valid();
        });

        JudgeVerdict verdict = client.judge(INPUT);

        assertThat(verdict.grounding()).isEqualTo(Grounding.GROUNDED);
        assertThat(prompts).hasSize(2);
        assertThat(prompts.get(1)).contains("previous response was invalid", "not json");
    }

    @Test
    void aThirdAttemptIsAvailableForRepeatedInvalidJson() {
        AtomicInteger calls = new AtomicInteger();
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) ->
                calls.incrementAndGet() < 3 ? "not json" : valid());

        JudgeVerdict verdict = client.judge(INPUT);

        assertThat(verdict.grounding()).isEqualTo(Grounding.GROUNDED);
        assertThat(calls).hasValue(3);
    }

    @Test
    void missingCitationVerdictsAreRebuiltFromClaimEdgesAndRecorded() {
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Answer","supported":true,"citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[],"grounding":"GROUNDED"}
                """);

        JudgeVerdict verdict = client.judge(INPUT);

        assertThat(verdict.citations()).containsExactly(new AnswerEvalData.CitationVerdict(1, true));
        assertThat(verdict.corrections()).anyMatch(note -> note.contains("rebuilt from system-recognized markers"));
    }

    @Test
    void citationSupportCannotBeInventedForAnUnsupportedClaim() {
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Answer","supported":false,"citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"PARTIAL"}
                """);

        assertThatThrownBy(() -> client.judge(INPUT)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("supporting citation requires a supported claim");
    }

    @Test
    void globalCitationSupportIsRecomputedFromClaimLevelSupport() {
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Answer","supported":true,"citations":[{"marker":1,"supportsClaim":false}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"PARTIAL"}
                """);

        JudgeVerdict verdict = client.judge(INPUT);

        assertThat(verdict.citations()).containsExactly(new AnswerEvalData.CitationVerdict(1, false));
        assertThat(verdict.corrections()).anyMatch(note -> note.contains("recomputed from claim-level"));
    }

    @Test
    void contradictoryGroundedIsDowngradedAndRecorded() {
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Answer","supported":true,"citations":[]}],
                 "citations":[{"marker":1,"supportsClaim":false}],"grounding":"GROUNDED"}
                """);

        JudgeVerdict verdict = client.judge(INPUT);

        assertThat(verdict.grounding()).isEqualTo(Grounding.PARTIAL);
        assertThat(verdict.corrections()).anyMatch(note -> note.contains("GROUNDED downgraded to PARTIAL"));
    }

    @Test
    void nullClaimsAreRejectedInsteadOfBecomingAnEmptyRefusal() {
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":null,"citations":[],"grounding":"PARTIAL"}
                """);

        assertThatThrownBy(() -> client.judge(INPUT)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("claims and citations arrays are required");
    }

    @Test
    void inlineMarkerOutsideRecognizedCitationsCannotIncreaseRecall() {
        ReferenceAnswer phantomInline = new ReferenceAnswer(INPUT.id(), INPUT.question(), INPUT.categories(),
                "Answer [1] [2]", INPUT.systemGrounding(), INPUT.citations(), INPUT.passages(), INPUT.manual());
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Answer","supported":true,"citations":[
                    {"marker":1,"supportsClaim":true},{"marker":2,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"GROUNDED"}
                """);

        assertThatThrownBy(() -> client.judge(phantomInline)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("outside the system-recognized citations");
    }

    @Test
    void hiddenStructuredCitationsCannotIncreaseCitationRecall() {
        ReferenceAnswer noInlineMarker = new ReferenceAnswer(INPUT.id(), INPUT.question(), INPUT.categories(),
                "Answer without a marker", INPUT.systemGrounding(), INPUT.citations(), INPUT.passages(), INPUT.manual());
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> valid());

        assertThatThrownBy(() -> client.judge(noInlineMarker)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not attached inline");
    }

    private static String valid() {
        return """
                {"claims":[{"text":"Answer","supported":true,"citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"GROUNDED"}
                """;
    }
}
