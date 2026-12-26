package com.personal.chatbot.eval;

import com.personal.chatbot.models.chat.Grounding;
import org.jspecify.annotations.Nullable;

import java.util.List;

/** JSON fixtures and report rows for MAX-6. Test-scoped: none of these types is an application API. */
final class AnswerEvalData {
    private AnswerEvalData() {
    }

    record QuestionSet(String description, List<Question> questions) {
        QuestionSet {
            questions = questions == null ? List.of() : List.copyOf(questions);
        }
    }

    record Question(String id, String question, List<String> categories) {
        Question {
            categories = categories == null ? List.of() : List.copyOf(categories);
        }
    }

    record ReferenceSet(String description, String generatorModel, String answerMode, String capturedAt,
                        List<ReferenceAnswer> answers) {
        ReferenceSet {
            answers = answers == null ? List.of() : List.copyOf(answers);
        }
    }

    record ReferenceAnswer(String id, String question, List<String> categories, String answer,
                           Grounding systemGrounding, List<CitedPassage> citations, List<Passage> passages,
                           @Nullable ManualLabel manual) {
        ReferenceAnswer {
            categories = categories == null ? List.of() : List.copyOf(categories);
            citations = citations == null ? List.of() : List.copyOf(citations);
            passages = passages == null ? List.of() : List.copyOf(passages);
        }
    }

    /** A passage exactly as it was shown to the answer model, with its stable citation identity and provenance. */
    record Passage(int marker, String chunkId, String documentId, String documentTitle, String sectionTitle,
                   List<String> sectionPath, String text) {
        Passage {
            sectionPath = sectionPath == null ? List.of() : List.copyOf(sectionPath);
        }

        Passage(int marker, String chunkId, String documentId, String text) {
            this(marker, chunkId, documentId, "", "", List.of(), text);
        }
    }

    /** The answer's citation marker and the passage it resolved to after deterministic verification. */
    record CitedPassage(int marker, String chunkId) {
    }

    /**
     * Independent manual annotation, kept as counts so every derived score is auditable.
     * citationBackedClaims counts only supported claims with at least one supporting citation.
     */
    record ManualLabel(int materialClaims, int supportedClaims, int citationBackedClaims,
                       int supportingCitations, int totalCitations, Grounding grounding, String notes) {
    }

    record JudgeVerdict(List<ClaimVerdict> claims, List<CitationVerdict> citations, Grounding grounding,
                        List<String> corrections) {
        JudgeVerdict {
            corrections = corrections == null ? List.of() : List.copyOf(corrections);
        }

        JudgeVerdict(List<ClaimVerdict> claims, List<CitationVerdict> citations, Grounding grounding) {
            this(claims, citations, grounding, List.of());
        }
    }

    record ClaimVerdict(String text, String answerSpan, boolean supported, List<ClaimCitation> citations) {
        ClaimVerdict(String text, boolean supported, List<ClaimCitation> citations) {
            this(text, "", supported, citations);
        }
    }

    /** Semantic support of one particular claim by one inline citation. */
    record ClaimCitation(int marker, boolean supportsClaim) {
    }

    /** Global citation validity: true exactly when at least one claim attachment is supporting. */
    record CitationVerdict(int marker, boolean supportsClaim) {
    }

    /** One answer's scores; null ratios mean that their denominator does not apply, never zero. */
    record Score(boolean faithful, int materialClaims, int supportedClaims, int citationBackedClaims,
                 int supportingCitations, int totalCitations, @Nullable Double faithfulness,
                 @Nullable Double citationPrecision, @Nullable Double citationRecall, Grounding grounding) {
    }

    record Metric(int n, @Nullable Double value) {
    }

    record Quality(Metric faithfulness, Metric citationPrecision, Metric citationRecall) {
    }

    /** Claim-count metrics are completeness diagnostics, not fuzzy per-claim matching. */
    record Agreement(int answers, int incompleteJudgments, int correctedVerdicts, double faithfulnessAgreement,
                     @Nullable Double faithfulnessKappa,
                     double claimCountAgreement, Metric claimCountMae, Metric claimCoverage,
                     double groundingAgreement, @Nullable Double groundingKappa,
                     double systemGroundingAccuracy, Metric faithfulnessMae, Metric citationPrecisionMae,
                     Metric citationRecallMae, List<ConfusionCell> groundingConfusion,
                     List<ConfusionCell> systemGroundingConfusion) {
    }

    record ConfusionCell(String expected, String actual, int count) {
    }

    record Item(String id, Score judge, Score manual, Grounding systemGrounding,
                JudgeVerdict verdict) {
    }

    record Report(String generatedAt, String judgeModel, String judgePromptSha256, String generatorModel,
                  String answerMode, String referenceCapturedAt, int answerCount, Quality judgeQuality,
                  Quality manualQuality, Agreement agreement, List<Item> items) {
    }
}
