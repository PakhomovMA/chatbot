package com.personal.chatbot.eval;

import com.personal.chatbot.eval.AnswerEvalData.ManualLabel;
import com.personal.chatbot.eval.AnswerEvalData.QuestionSet;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceAnswer;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceSet;
import com.personal.chatbot.models.chat.Grounding;
import com.personal.chatbot.utils.CitationMarkers;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Fail-fast checks for the frozen manual reference, independent of Ollama and model files. */
final class AnswerReferenceValidator {
    static final int EXPECTED_ANSWERS = 30;

    private AnswerReferenceValidator() {
    }

    static void validate(ReferenceSet reference) {
        require(reference.answers().size() == EXPECTED_ANSWERS,
                "expected " + EXPECTED_ANSWERS + " reference answers, got " + reference.answers().size());
        require(!blank(reference.generatorModel()), "generator model is required");
        require(!blank(reference.answerMode()), "answer mode is required");
        require(!blank(reference.capturedAt()), "capture timestamp is required");
        Set<String> ids = new HashSet<>();
        for (ReferenceAnswer answer : reference.answers()) {
            validate(answer);
            require(ids.add(answer.id()), "duplicate answer id " + answer.id());
        }
        Set<Grounding> labels = reference.answers().stream().map(a -> a.manual().grounding()).collect(Collectors.toSet());
        require(labels.equals(Set.of(Grounding.values())), "manual labels must cover every grounding status");
    }

    static void questionsMatch(ReferenceSet reference, QuestionSet questions) {
        var expected = questions.questions().stream().collect(Collectors.toMap(AnswerEvalData.Question::id,
                Function.identity()));
        require(expected.size() == EXPECTED_ANSWERS, "capture question ids must be unique and contain 30 rows");
        require(reference.answers().size() == expected.size(), "reference and capture question sets differ in size");
        for (ReferenceAnswer answer : reference.answers()) {
            var question = expected.get(answer.id());
            require(question != null, "reference id is absent from capture questions: " + answer.id());
            require(answer.question().equals(question.question()), "question text changed for " + answer.id());
            require(answer.categories().equals(question.categories()), "categories changed for " + answer.id());
        }
    }

    private static void validate(ReferenceAnswer answer) {
        String prefix = "answer " + answer.id() + ": ";
        require(!blank(answer.id()) && !blank(answer.question()) && !blank(answer.answer()), prefix + "text is required");
        require(answer.systemGrounding() != null, prefix + "system grounding is required");
        require(answer.manual() != null, prefix + "manual label is required");
        for (int i = 0; i < answer.passages().size(); i++) {
            var passage = answer.passages().get(i);
            require(passage.marker() == i + 1, prefix + "passage markers must be contiguous");
            require(!blank(passage.chunkId()) && !blank(passage.documentId()) && !blank(passage.documentTitle())
                            && !blank(passage.text()),
                    prefix + "passage identity, document title and full text are required");
        }
        Set<Integer> citationMarkers = new HashSet<>();
        answer.citations().forEach(citation -> {
            require(citationMarkers.add(citation.marker()), prefix + "duplicate citation marker");
            require(answer.passages().stream().anyMatch(p -> p.marker() == citation.marker()
                            && p.chunkId().equals(citation.chunkId())),
                    prefix + "citation does not resolve to its recorded passage: " + citation.marker());
        });
        Set<Integer> inlineCitations = Set.copyOf(CitationMarkers.collect(answer.answer()));
        require(citationMarkers.containsAll(inlineCitations), prefix + "inline marker is absent from recognized citations");
        ManualLabel label = answer.manual();
        require(label.grounding() != null, prefix + "manual grounding is required");
        require(label.totalCitations() == answer.citations().size(), prefix + "not every citation is manually labelled");
        require(label.materialClaims() >= 0, prefix + "negative material claim count");
        require(label.supportedClaims() >= 0 && label.supportedClaims() <= label.materialClaims(),
                prefix + "invalid supported claim count");
        require(label.citationBackedClaims() >= 0 && label.citationBackedClaims() <= label.supportedClaims(),
                prefix + "invalid citation-backed claim count");
        require(label.supportingCitations() >= 0 && label.supportingCitations() <= label.totalCitations(),
                prefix + "invalid supporting citation count");
        require((label.citationBackedClaims() == 0) == (label.supportingCitations() == 0),
                prefix + "citation-backed claims and supporting citations must have the same presence: "
                        + "a citation-backed claim requires a supporting citation");
        require(label.supportingCitations() <= inlineCitations.size(),
                prefix + "supporting citations exceed distinct inline markers");
        require(label.supportedClaims() == 0 || !answer.passages().isEmpty(),
                prefix + "supported claims require recorded evidence");
        require(label.grounding() != Grounding.GROUNDED || (label.materialClaims() > 0
                        && label.supportedClaims() == label.materialClaims()
                        && label.citationBackedClaims() == label.materialClaims()
                        && label.supportingCitations() > 0),
                prefix + "GROUNDED requires non-empty, supported and citation-backed claims");
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
