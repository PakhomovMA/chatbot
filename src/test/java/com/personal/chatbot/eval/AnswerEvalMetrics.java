package com.personal.chatbot.eval;

import com.personal.chatbot.eval.AnswerEvalData.Agreement;
import com.personal.chatbot.eval.AnswerEvalData.ClaimVerdict;
import com.personal.chatbot.eval.AnswerEvalData.ConfusionCell;
import com.personal.chatbot.eval.AnswerEvalData.Item;
import com.personal.chatbot.eval.AnswerEvalData.JudgeVerdict;
import com.personal.chatbot.eval.AnswerEvalData.ManualLabel;
import com.personal.chatbot.eval.AnswerEvalData.Metric;
import com.personal.chatbot.eval.AnswerEvalData.Quality;
import com.personal.chatbot.eval.AnswerEvalData.Score;
import com.personal.chatbot.models.chat.Grounding;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** Pure, deterministic MAX-6 aggregations. Model calls and report I/O deliberately live elsewhere. */
final class AnswerEvalMetrics {
    private static final String INCOMPLETE = "INCOMPLETE";

    private AnswerEvalMetrics() {
    }

    static Score score(JudgeVerdict verdict) {
        int supported = (int) verdict.claims().stream().filter(ClaimVerdict::supported).count();
        int cited = (int) verdict.claims().stream()
                .filter(claim -> claim.supported() && claim.citations().stream()
                        .anyMatch(AnswerEvalData.ClaimCitation::supportsClaim))
                .count();
        int supportingCitations = (int) verdict.citations().stream()
                .filter(AnswerEvalData.CitationVerdict::supportsClaim).count();
        return score(verdict.claims().size(), supported, cited, supportingCitations,
                verdict.citations().size(), verdict.grounding());
    }

    static Score score(ManualLabel label) {
        return score(label.materialClaims(), label.supportedClaims(), label.citationBackedClaims(),
                label.supportingCitations(), label.totalCitations(), label.grounding());
    }

    private static Score score(int claims, int supported, int cited, int supportingCitations,
                               int citations, Grounding grounding) {
        if ((cited > 0) != (supportingCitations > 0)) {
            throw new IllegalArgumentException("Citation-backed claims and supporting citations must either both be present "
                    + "or both be absent; a citation-backed claim requires a supporting citation");
        }
        if (grounding == Grounding.GROUNDED
                && (claims == 0 || supported != claims || cited != claims || supportingCitations == 0)) {
            throw new IllegalArgumentException("GROUNDED requires non-empty, supported and citation-backed claims");
        }
        return new Score(supported == claims, claims, supported, cited, supportingCitations, citations,
                ratio(supported, claims), ratio(supportingCitations, citations), ratio(cited, claims), grounding);
    }

    static Quality quality(List<Score> scores) {
        return new Quality(mean(scores, Score::faithfulness), mean(scores, Score::citationPrecision),
                mean(scores, Score::citationRecall));
    }

    static Agreement agreement(List<Item> items) {
        if (items.isEmpty()) {
            throw new IllegalArgumentException("At least one answer is required");
        }
        int incomplete = (int) items.stream().filter(AnswerEvalMetrics::incompleteClaims).count();
        int corrected = (int) items.stream().filter(item -> !item.verdict().corrections().isEmpty()).count();
        List<String> judgeFaithful = items.stream().map(AnswerEvalMetrics::judgeFaithfulnessLabel).toList();
        List<String> manualFaithful = items.stream().map(item -> Boolean.toString(item.manual().faithful())).toList();
        List<String> judgeGrounding = items.stream().map(item -> item.judge().grounding().name()).toList();
        List<String> manualGrounding = items.stream().map(item -> item.manual().grounding().name()).toList();
        List<String> systemGrounding = items.stream().map(item -> item.systemGrounding().name()).toList();
        long sameClaimCount = items.stream().filter(item -> item.judge().materialClaims() == item.manual().materialClaims())
                .count();
        List<Double> countErrors = items.stream()
                .map(item -> Math.abs(item.judge().materialClaims() - item.manual().materialClaims()) / 1.0)
                .toList();
        List<Double> coverage = items.stream().filter(item -> item.manual().materialClaims() > 0)
                .map(item -> Math.min(item.judge().materialClaims(), item.manual().materialClaims())
                        / (double) item.manual().materialClaims())
                .toList();
        return new Agreement(items.size(), incomplete, corrected,
                exact(judgeFaithful, manualFaithful), kappa(judgeFaithful, manualFaithful),
                sameClaimCount / (double) items.size(), metric(countErrors), metric(coverage),
                exact(judgeGrounding, manualGrounding), kappa(judgeGrounding, manualGrounding),
                exact(systemGrounding, manualGrounding),
                mae(items, Score::faithfulness), mae(items, Score::citationPrecision),
                mae(items, Score::citationRecall), confusion(manualGrounding, judgeGrounding),
                confusion(manualGrounding, systemGrounding));
    }

    @Nullable
    static Double kappa(List<?> first, List<?> second) {
        if (first.size() != second.size()) {
            throw new IllegalArgumentException("Agreement inputs must have the same size");
        }
        if (first.isEmpty()) {
            return null;
        }
        List<Object> categories = new ArrayList<>(first.stream().filter(Objects::nonNull).distinct().toList());
        second.stream().filter(Objects::nonNull).distinct().filter(c -> !categories.contains(c)).forEach(categories::add);
        double n = first.size();
        double expected = 0;
        for (Object category : categories) {
            long inFirst = first.stream().filter(category::equals).count();
            long inSecond = second.stream().filter(category::equals).count();
            expected += (inFirst / n) * (inSecond / n);
        }
        return expected == 1.0 ? null : (exact(first, second) - expected) / (1.0 - expected);
    }

    private static boolean incompleteClaims(Item item) {
        // One-sided claim presence is incomplete in either direction: omission or invention.
        return (item.judge().materialClaims() == 0) != (item.manual().materialClaims() == 0);
    }

    private static String judgeFaithfulnessLabel(Item item) {
        if (incompleteClaims(item)) {
            return INCOMPLETE;
        }
        return Boolean.toString(item.judge().faithful());
    }

    private static Metric mean(List<Score> scores, Function<Score, Double> value) {
        return metric(scores.stream().map(value).filter(Objects::nonNull).toList());
    }

    private static Metric metric(List<Double> values) {
        return new Metric(values.size(), values.isEmpty() ? null
                : values.stream().mapToDouble(Double::doubleValue).average().orElseThrow());
    }

    private static Metric mae(List<Item> items, Function<Score, Double> value) {
        List<Double> errors = items.stream()
                .map(item -> {
                    Double judge = value.apply(item.judge());
                    Double manual = value.apply(item.manual());
                    return judge == null || manual == null ? null : Math.abs(judge - manual);
                })
                .filter(Objects::nonNull).toList();
        return metric(errors);
    }

    private static double exact(List<?> first, List<?> second) {
        if (first.size() != second.size()) {
            throw new IllegalArgumentException("Agreement inputs must have the same size");
        }
        int matches = 0;
        for (int i = 0; i < first.size(); i++) {
            if (Objects.equals(first.get(i), second.get(i))) {
                matches++;
            }
        }
        return first.isEmpty() ? 0 : matches / (double) first.size();
    }

    private static List<ConfusionCell> confusion(List<String> expected, List<String> actual) {
        List<ConfusionCell> cells = new ArrayList<>();
        for (Grounding wanted : Grounding.values()) {
            for (Grounding predicted : Grounding.values()) {
                int count = 0;
                for (int i = 0; i < expected.size(); i++) {
                    if (expected.get(i).equals(wanted.name()) && actual.get(i).equals(predicted.name())) {
                        count++;
                    }
                }
                cells.add(new ConfusionCell(wanted.name(), predicted.name(), count));
            }
        }
        return cells;
    }

    @Nullable
    private static Double ratio(int numerator, int denominator) {
        if (numerator < 0 || denominator < 0 || numerator > denominator) {
            throw new IllegalArgumentException("Invalid ratio %d/%d".formatted(numerator, denominator));
        }
        return denominator == 0 ? null : numerator / (double) denominator;
    }
}
