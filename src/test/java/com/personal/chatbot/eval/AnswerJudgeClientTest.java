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
    void promptPreservesGeneratorVisibleDocumentProvenance() {
        AnswerJudgePrompt prompt = new AnswerJudgePrompt();
        ReferenceAnswer withProvenance = new ReferenceAnswer(INPUT.id(), INPUT.question(), INPUT.categories(),
                INPUT.answer(), INPUT.systemGrounding(), INPUT.citations(),
                List.of(new Passage(1, "chunk-1", "doc-uuid", "ru-security-policy", "Ключи и секреты",
                        List.of("Ключи и секреты"), "Evidence")), INPUT.manual());

        String user = prompt.user(withProvenance);

        assertThat(user).contains("[1] Document \"ru-security-policy\" › Ключи и секреты")
                .contains("chunkId: chunk-1; documentId: doc-uuid");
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
                {"claims":[{"text":"Answer","answerSpan":"Answer [1]","supported":true,"citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[],"grounding":"GROUNDED"}
                """);

        JudgeVerdict verdict = client.judge(INPUT);

        assertThat(verdict.citations()).containsExactly(new AnswerEvalData.CitationVerdict(1, true));
        assertThat(verdict.corrections()).anyMatch(note -> note.contains("rebuilt from system-recognized markers"));
    }

    @Test
    void citationSupportCannotBeInventedForAnUnsupportedClaim() {
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Answer","answerSpan":"Answer [1]","supported":false,"citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"PARTIAL"}
                """);

        assertThatThrownBy(() -> client.judge(INPUT)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("supporting citation requires a supported claim");
    }

    @Test
    void globalCitationSupportIsRecomputedFromClaimLevelSupport() {
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Answer","answerSpan":"Answer [1]","supported":true,"citations":[{"marker":1,"supportsClaim":false}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"PARTIAL"}
                """);

        JudgeVerdict verdict = client.judge(INPUT);

        assertThat(verdict.citations()).containsExactly(new AnswerEvalData.CitationVerdict(1, false));
        assertThat(verdict.corrections()).anyMatch(note -> note.contains("recomputed from claim-level"));
    }

    @Test
    void contradictoryGroundedIsDowngradedAndRecorded() {
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Answer","answerSpan":"Answer [1]","supported":true,"citations":[]}],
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
                .hasMessageContaining("claims must be an array");
    }

    @Test
    void inlineMarkerOutsideRecognizedCitationsCannotIncreaseRecall() {
        ReferenceAnswer phantomInline = new ReferenceAnswer(INPUT.id(), INPUT.question(), INPUT.categories(),
                "Answer [1] [2]", INPUT.systemGrounding(), INPUT.citations(), INPUT.passages(), INPUT.manual());
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Answer","answerSpan":"Answer [1]","supported":true,"citations":[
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
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Answer","answerSpan":"Answer without a marker","supported":true,
                    "citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"PARTIAL"}
                """);

        assertThatThrownBy(() -> client.judge(noInlineMarker)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not attached inline");
    }

    @Test
    void markdownOnlySpanDifferenceIsVerifiedAndRecorded() {
        ReferenceAnswer formatted = new ReferenceAnswer(INPUT.id(), INPUT.question(), INPUT.categories(),
                "1. **Check health**: Run `kubectl get pods` [1].", INPUT.systemGrounding(), INPUT.citations(),
                INPUT.passages(), INPUT.manual());
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Check health","answerSpan":"Check health: Run kubectl get pods [1]",
                    "supported":true,"citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"GROUNDED"}
                """);

        JudgeVerdict verdict = client.judge(formatted);

        assertThat(verdict.grounding()).isEqualTo(Grounding.GROUNDED);
        assertThat(verdict.corrections()).contains("Claim answerSpan verified after Markdown/whitespace normalization");
    }

    @Test
    void punctuationOnlySpanDifferenceIsVerifiedAndRecorded() {
        ReferenceAnswer formatted = new ReferenceAnswer(INPUT.id(), INPUT.question(), INPUT.categories(),
                "Use `./deploy.sh payments-api` [1].", INPUT.systemGrounding(), INPUT.citations(),
                INPUT.passages(), INPUT.manual());
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Deploy","answerSpan":"Use ._deploy.sh payments-api [1]",
                    "supported":true,"citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"GROUNDED"}
                """);

        JudgeVerdict verdict = client.judge(formatted);

        assertThat(verdict.grounding()).isEqualTo(Grounding.GROUNDED);
        assertThat(verdict.corrections()).contains("Claim answerSpan verified after punctuation-insensitive normalization");
    }

    @Test
    void punctuationNormalizationDoesNotConflateNumericValues() {
        ReferenceAnswer formatted = new ReferenceAnswer(INPUT.id(), INPUT.question(), INPUT.categories(),
                "Value 99.5 [1].", INPUT.systemGrounding(), INPUT.citations(), INPUT.passages(), INPUT.manual());
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Value","answerSpan":"Value 995 [1]",
                    "supported":true,"citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"GROUNDED"}
                """);

        assertUnverifiedSpan(client, formatted);
    }

    @Test
    void punctuationNormalizationPreservesNumericSign() {
        ReferenceAnswer signed = new ReferenceAnswer(INPUT.id(), INPUT.question(), INPUT.categories(),
                "Value -5 [1].", INPUT.systemGrounding(), INPUT.citations(), INPUT.passages(), INPUT.manual());
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Value","answerSpan":"Value 5 [1]",
                    "supported":true,"citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"GROUNDED"}
                """);

        assertUnverifiedSpan(client, signed);
    }

    @Test
    void punctuationNormalizationPreservesComparisonsAndPercent() {
        ReferenceAnswer comparison = new ReferenceAnswer(INPUT.id(), INPUT.question(), INPUT.categories(),
                "Threshold > 8% [1].", INPUT.systemGrounding(), INPUT.citations(), INPUT.passages(), INPUT.manual());
        AnswerJudgeClient reversedOperator = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Threshold","answerSpan":"Threshold < 8% [1]",
                    "supported":true,"citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"GROUNDED"}
                """);
        AnswerJudgeClient missingPercent = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Threshold","answerSpan":"Threshold > 8 [1]",
                    "supported":true,"citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"GROUNDED"}
                """);

        assertUnverifiedSpan(reversedOperator, comparison);
        assertUnverifiedSpan(missingPercent, comparison);
    }

    @Test
    void wordLevelSpanMismatchIsUnsupportedInsteadOfFuzzyMatched() {
        ReferenceAnswer input = new ReferenceAnswer(INPUT.id(), INPUT.question(), INPUT.categories(),
                "Ошибки со стабильной версией [1].", INPUT.systemGrounding(), INPUT.citations(), INPUT.passages(),
                INPUT.manual());
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Ошибки","answerSpan":"Ошибки с стабильной версией [1]",
                    "supported":true,"citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"GROUNDED"}
                """);

        assertUnverifiedSpan(client, input);
    }

    @Test
    void citationMustBelongToTheClaimAnswerSpan() {
        ReferenceAnswer twoClaims = new ReferenceAnswer("two", "Question", List.of(), "A [1]. B.",
                Grounding.PARTIAL, List.of(new CitedPassage(1, "chunk-1")), INPUT.passages(),
                new ManualLabel(2, 2, 1, 1, 1, Grounding.PARTIAL, ""));
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"B.","answerSpan":"B.","supported":true,
                    "citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"PARTIAL"}
                """);

        JudgeVerdict verdict = client.judge(twoClaims);

        assertThat(verdict.claims().getFirst().citations()).isEmpty();
        assertThat(verdict.citations()).containsExactly(new AnswerEvalData.CitationVerdict(1, false));
        assertThat(verdict.corrections()).contains("Removed citation 1 outside claim answerSpan");
    }

    @Test
    void outOfSpanRemovalKeepsOnlyTheValidClaimSupport() {
        ReferenceAnswer twoClaims = new ReferenceAnswer("two", "Question", List.of(), "A [1]. B.",
                Grounding.PARTIAL, List.of(new CitedPassage(1, "chunk-1")), INPUT.passages(),
                new ManualLabel(2, 2, 1, 1, 1, Grounding.PARTIAL, ""));
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[
                    {"text":"A","answerSpan":"A [1].","supported":true,
                        "citations":[{"marker":1,"supportsClaim":true}]},
                    {"text":"B","answerSpan":"B.","supported":true,
                        "citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"GROUNDED"}
                """);

        JudgeVerdict verdict = client.judge(twoClaims);

        assertThat(verdict.claims().get(0).citations()).hasSize(1);
        assertThat(verdict.claims().get(1).citations()).isEmpty();
        assertThat(verdict.citations()).containsExactly(new AnswerEvalData.CitationVerdict(1, true));
        assertThat(verdict.grounding()).isEqualTo(Grounding.PARTIAL);
        assertThat(verdict.corrections()).contains("Removed citation 1 outside claim answerSpan");
    }

    @Test
    void fractionalMarkerIsRejectedBeforeBinding() {
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Answer","answerSpan":"Answer [1]","supported":true,
                    "citations":[{"marker":1.9,"supportsClaim":true}]}],
                 "citations":[{"marker":1.9,"supportsClaim":true}],"grounding":"PARTIAL"}
                """);

        assertThatThrownBy(() -> client.judge(INPUT)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("marker must be an integer");
    }

    @Test
    void numericSupportedFlagIsRejectedBeforeBinding() {
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Answer","answerSpan":"Answer [1]","supported":1,
                    "citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"PARTIAL"}
                """);

        assertThatThrownBy(() -> client.judge(INPUT)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("supported must be a boolean");
    }

    @Test
    void numericGroundingIsRejectedBeforeBinding() {
        AnswerJudgeClient client = new AnswerJudgeClient((system, user) -> """
                {"claims":[{"text":"Answer","answerSpan":"Answer [1]","supported":true,
                    "citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":1}
                """);

        assertThatThrownBy(() -> client.judge(INPUT)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("grounding must be a string");
    }

    private static void assertUnverifiedSpan(AnswerJudgeClient client, ReferenceAnswer input) {
        JudgeVerdict verdict = client.judge(input);

        assertThat(verdict.claims()).hasSize(1);
        assertThat(verdict.claims().getFirst().supported()).isFalse();
        assertThat(verdict.claims().getFirst().citations()).isEmpty();
        assertThat(verdict.citations()).containsExactly(new AnswerEvalData.CitationVerdict(1, false));
        assertThat(verdict.grounding()).isEqualTo(Grounding.PARTIAL);
        assertThat(verdict.corrections()).contains(
                "Claim answerSpan could not be verified; claim marked unsupported and citations removed");
    }

    private static String valid() {
        return """
                {"claims":[{"text":"Answer","answerSpan":"Answer [1]","supported":true,"citations":[{"marker":1,"supportsClaim":true}]}],
                 "citations":[{"marker":1,"supportsClaim":true}],"grounding":"GROUNDED"}
                """;
    }
}
