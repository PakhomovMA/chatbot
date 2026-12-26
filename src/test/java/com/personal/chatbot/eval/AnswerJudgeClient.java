package com.personal.chatbot.eval;

import com.personal.chatbot.eval.AnswerEvalData.ClaimCitation;
import com.personal.chatbot.eval.AnswerEvalData.ClaimVerdict;
import com.personal.chatbot.eval.AnswerEvalData.CitationVerdict;
import com.personal.chatbot.eval.AnswerEvalData.JudgeVerdict;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceAnswer;
import com.personal.chatbot.models.chat.Grounding;
import com.personal.chatbot.utils.CitationMarkers;
import tools.jackson.databind.JsonNode;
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

    private enum SpanMatch {
        EXACT, MARKDOWN, LEXICAL, UNVERIFIED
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
        String lastRaw = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            String raw = transport.generate(prompt.system(), user);
            lastRaw = raw;
            try {
                requireJsonTypes(MAPPER.readTree(raw));
                JudgeVerdict verdict = MAPPER.readValue(raw, JudgeVerdict.class);
                return normalize(verdict, expectedCitations, inlineCitations, input.answer());
            } catch (Exception e) {
                lastError = e.getMessage();
                if (attempt < MAX_ATTEMPTS) {
                    user = prompt.user(input) + "\n\nThe previous response was invalid: " + lastError
                            + "\nPrevious response (quoted material):\n" + raw
                            + "\nReturn one corrected JSON object that follows the original contract exactly.";
                }
            }
        }
        String diagnostic = lastRaw == null ? "" : lastRaw.length() > 4000 ? lastRaw.substring(0, 4000) + "…" : lastRaw;
        throw new IllegalStateException("Judge returned an invalid verdict for " + input.id() + ": " + lastError
                + "\nLast judge response:\n" + diagnostic);
    }

    private static void requireJsonTypes(JsonNode root) {
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("verdict must be a JSON object");
        }
        requireArray(root, "claims");
        requireArray(root, "citations");
        requireText(root, "grounding");
        for (JsonNode claim : root.get("claims")) {
            requireObject(claim);
            requireText(claim, "text");
            requireText(claim, "answerSpan");
            requireBoolean(claim, "supported");
            requireArray(claim, "citations");
            for (JsonNode citation : claim.get("citations")) {
                requireObject(citation);
                requireMarker(citation);
                requireBoolean(citation, "supportsClaim");
            }
        }
        for (JsonNode citation : root.get("citations")) {
            requireObject(citation);
            requireMarker(citation);
            requireBoolean(citation, "supportsClaim");
        }
    }

    private static void requireObject(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("claim and citation entries must be JSON objects");
        }
    }

    private static void requireArray(JsonNode parent, String field) {
        if (!parent.has(field) || !parent.get(field).isArray()) {
            throw new IllegalArgumentException(field + " must be an array, including when empty");
        }
    }

    private static void requireText(JsonNode parent, String field) {
        if (!parent.has(field) || !parent.get(field).isTextual()) {
            throw new IllegalArgumentException(field + " must be a string");
        }
    }

    private static void requireBoolean(JsonNode parent, String field) {
        if (!parent.has(field) || !parent.get(field).isBoolean()) {
            throw new IllegalArgumentException(field + " must be a boolean");
        }
    }

    private static void requireMarker(JsonNode citation) {
        if (!citation.has("marker") || !citation.get("marker").isInt()) {
            throw new IllegalArgumentException("marker must be an integer");
        }
    }

    private static SpanMatch matchSpan(String answer, String answerSpan) {
        int exact = answer.indexOf(answerSpan);
        if (exact >= 0 && exact == answer.lastIndexOf(answerSpan)) {
            return SpanMatch.EXACT;
        }
        String normalizedAnswer = normalizeSpan(answer);
        String normalizedSpan = normalizeSpan(answerSpan);
        if (!normalizedSpan.isBlank()) {
            int start = normalizedAnswer.indexOf(normalizedSpan);
            if (start >= 0) {
                return start == normalizedAnswer.lastIndexOf(normalizedSpan) ? SpanMatch.MARKDOWN : SpanMatch.UNVERIFIED;
            }
        }
        normalizedAnswer = normalizeLexicalSpan(answer);
        normalizedSpan = normalizeLexicalSpan(answerSpan);
        if (normalizedSpan.isBlank()) {
            return SpanMatch.UNVERIFIED;
        }
        int lexical = normalizedAnswer.indexOf(normalizedSpan);
        return lexical >= 0 && lexical == normalizedAnswer.lastIndexOf(normalizedSpan)
                ? SpanMatch.LEXICAL : SpanMatch.UNVERIFIED;
    }

    private static String normalizeSpan(String text) {
        return text.replace("**", "").replace("__", "").replace("`", "")
                .replaceAll("\\s+", " ").strip();
    }

    private static String normalizeLexicalSpan(String text) {
        StringBuilder normalized = new StringBuilder(text.length());
        for (int offset = 0; offset < text.length();) {
            int codePoint = text.codePointAt(offset);
            offset += Character.charCount(codePoint);
            boolean significant = Character.isLetterOrDigit(codePoint)
                    || "+-−–—=<>≤≥≠!%&|".indexOf(codePoint) >= 0;
            normalized.appendCodePoint(significant ? codePoint : ' ');
        }
        return normalized.toString().replaceAll("\\s+", " ").strip();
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
                                          Set<Integer> inlineCitations, String answer) {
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
        List<ClaimVerdict> normalizedClaims = new ArrayList<>();
        for (ClaimVerdict claim : verdict.claims()) {
            if (claim == null || claim.text() == null || claim.text().isBlank()) {
                throw new IllegalArgumentException("claim text must not be blank");
            }
            String answerSpan = claim.answerSpan();
            if (answerSpan == null || answerSpan.isBlank()) {
                throw new IllegalArgumentException("claim answerSpan must be a non-empty exact quote");
            }
            SpanMatch spanMatch = matchSpan(answer, answerSpan);
            boolean claimSupported = claim.supported() && spanMatch != SpanMatch.UNVERIFIED;
            Set<Integer> spanCitations = spanMatch == SpanMatch.UNVERIFIED ? Set.of()
                    : Set.copyOf(CitationMarkers.collect(answerSpan));
            switch (spanMatch) {
                case MARKDOWN -> corrections.add("Claim answerSpan verified after Markdown/whitespace normalization");
                case LEXICAL -> corrections.add("Claim answerSpan verified after punctuation-insensitive normalization");
                case UNVERIFIED -> corrections.add("Claim answerSpan could not be verified; claim marked unsupported "
                        + "and citations removed");
                default -> { }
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
            List<ClaimCitation> normalizedAttachments = new ArrayList<>();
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
                if (!spanCitations.contains(attachment.marker())) {
                    if (spanMatch != SpanMatch.UNVERIFIED) {
                        corrections.add("Removed citation " + attachment.marker() + " outside claim answerSpan");
                    }
                    continue;
                }
                if (attachment.supportsClaim() && !claimSupported) {
                    throw new IllegalArgumentException("a supporting citation requires a supported claim");
                }
                if (attachment.supportsClaim()) {
                    supportingAttachments.add(attachment.marker());
                }
                normalizedAttachments.add(attachment);
            }
            normalizedClaims.add(new ClaimVerdict(claim.text(), claim.answerSpan(), claimSupported,
                    normalizedAttachments));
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
            if (normalizedClaims.isEmpty()) {
                grounding = Grounding.PARTIAL;
                corrections.add("GROUNDED downgraded to PARTIAL because the material-claim list is empty");
            } else if (normalizedClaims.stream().anyMatch(claim -> !claim.supported()
                    || claim.citations().stream().noneMatch(ClaimCitation::supportsClaim))) {
                grounding = Grounding.PARTIAL;
                corrections.add("GROUNDED downgraded to PARTIAL because not every material claim is supported "
                        + "by an inline citation");
            }
        }
        return new JudgeVerdict(normalizedClaims, normalizedCitations, grounding, corrections);
    }
}
