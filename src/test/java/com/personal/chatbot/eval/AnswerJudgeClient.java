package com.personal.chatbot.eval;

import com.personal.chatbot.eval.AnswerEvalData.ClaimCitation;
import com.personal.chatbot.eval.AnswerEvalData.ClaimVerdict;
import com.personal.chatbot.eval.AnswerEvalData.CitationVerdict;
import com.personal.chatbot.eval.AnswerEvalData.JudgeVerdict;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceAnswer;
import com.personal.chatbot.models.chat.Grounding;
import com.personal.chatbot.utils.CitationMarkers;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Parses, verifies and deterministically normalizes judge output; every correction is reported. */
final class AnswerJudgeClient {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final int MAX_ATTEMPTS = 3;

    @FunctionalInterface
    interface Transport {
        String generate(String system, String user);
    }

    private final Transport transport;
    private final AnswerJudgePrompt prompt;

    AnswerJudgeClient(Transport transport) {
        this(transport, new AnswerJudgePrompt());
    }

    AnswerJudgeClient(Transport transport, AnswerJudgePrompt prompt) {
        this.transport = transport;
        this.prompt = prompt;
    }

    JudgeVerdict judge(ReferenceAnswer input) {
        Set<Integer> expectedCitations = expectedCitations(input);
        Set<Integer> inlineCitations = Set.copyOf(CitationMarkers.collect(input.answer()));
        String user = prompt.user(input);
        String lastError = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            String raw = transport.generate(prompt.system(), user);
            try {
                JudgeVerdict verdict = MAPPER.readValue(raw, JudgeVerdict.class);
                return normalize(verdict, expectedCitations, inlineCitations);
            } catch (Exception e) {
                lastError = e.getMessage();
                if (attempt < MAX_ATTEMPTS) {
                    user = prompt.user(input) + "\n\nThe previous response was invalid: " + lastError
                            + "\nPrevious response (quoted material):\n" + raw
                            + "\nReturn one corrected JSON object that follows the original contract exactly.";
                }
            }
        }
        throw new IllegalStateException("Judge returned an invalid verdict for " + input.id() + ": " + lastError);
    }

    private static Set<Integer> expectedCitations(ReferenceAnswer input) {
        Set<Integer> markers = new HashSet<>();
        input.citations().forEach(citation -> {
            if (!markers.add(citation.marker())) {
                throw new IllegalArgumentException("Duplicate citation marker " + citation.marker());
            }
        });
        return markers;
    }

    private static JudgeVerdict normalize(JudgeVerdict verdict, Set<Integer> expectedCitations,
                                          Set<Integer> inlineCitations) {
        if (verdict == null) {
            throw new IllegalArgumentException("verdict must be a JSON object");
        }
        if (verdict.grounding() == null) {
            throw new IllegalArgumentException("grounding is missing");
        }
        if (verdict.claims() == null || verdict.citations() == null) {
            throw new IllegalArgumentException("claims and citations arrays are required, even when empty");
        }
        Map<Integer, Boolean> globalSupport = new HashMap<>();
        verdict.citations().forEach(citation -> {
            if (citation == null || globalSupport.put(citation.marker(), citation.supportsClaim()) != null) {
                throw new IllegalArgumentException("duplicate or null citation verdict");
            }
        });
        List<String> corrections = new ArrayList<>();
        if (!globalSupport.keySet().equals(expectedCitations)) {
            corrections.add("Citation verdict set rebuilt from system-recognized markers; model supplied "
                    + globalSupport.keySet().stream().sorted().toList() + " instead of "
                    + expectedCitations.stream().sorted().toList());
        }

        Set<Integer> supportingAttachments = new HashSet<>();
        Set<String> claimTexts = new HashSet<>();
        for (ClaimVerdict claim : verdict.claims()) {
            if (claim == null || claim.text() == null || claim.text().isBlank()) {
                throw new IllegalArgumentException("claim text must not be blank");
            }
            String normalizedText = claim.text().strip().replaceAll("\\s+", " ")
                    .toLowerCase(java.util.Locale.ROOT);
            if (!claimTexts.add(normalizedText)) {
                throw new IllegalArgumentException("duplicate claim: " + normalizedText);
            }
            if (claim.citations() == null) {
                throw new IllegalArgumentException("claim citations array is required, even when empty");
            }
            Set<Integer> markers = new HashSet<>();
            for (ClaimCitation attachment : claim.citations()) {
                if (attachment == null || !markers.add(attachment.marker())) {
                    throw new IllegalArgumentException("duplicate or null claim citation");
                }
                if (!expectedCitations.contains(attachment.marker())) {
                    throw new IllegalArgumentException("claim cites marker outside the system-recognized citations: "
                            + attachment.marker());
                }
                if (!inlineCitations.contains(attachment.marker())) {
                    throw new IllegalArgumentException("claim cites marker not attached inline in the answer: "
                            + attachment.marker());
                }
                if (attachment.supportsClaim() && !claim.supported()) {
                    throw new IllegalArgumentException("a supporting citation requires a supported claim");
                }
                if (attachment.supportsClaim()) {
                    supportingAttachments.add(attachment.marker());
                }
            }
        }
        boolean supportMismatch = globalSupport.entrySet().stream()
                .anyMatch(entry -> entry.getValue() != supportingAttachments.contains(entry.getKey()));
        if (supportMismatch) {
            corrections.add("Top-level citation support recomputed from claim-level supporting edges");
        }
        List<CitationVerdict> normalizedCitations = expectedCitations.stream().sorted()
                .map(marker -> new CitationVerdict(marker, supportingAttachments.contains(marker))).toList();

        Grounding grounding = verdict.grounding();
        if (grounding == Grounding.GROUNDED) {
            if (verdict.claims().isEmpty()) {
                grounding = Grounding.PARTIAL;
                corrections.add("GROUNDED downgraded to PARTIAL because the material-claim list is empty");
            } else if (verdict.claims().stream().anyMatch(claim -> !claim.supported()
                    || claim.citations().stream().noneMatch(ClaimCitation::supportsClaim))) {
                grounding = Grounding.PARTIAL;
                corrections.add("GROUNDED downgraded to PARTIAL because not every material claim is supported "
                        + "by an inline citation");
            }
        }
        return new JudgeVerdict(verdict.claims(), normalizedCitations, grounding, corrections);
    }
}
