package com.personal.chatbot.service.retrieval;

import com.personal.chatbot.config.ChatbotProperties;
import com.personal.chatbot.models.embedding.EmbeddingCalibration;
import com.personal.chatbot.models.retrieval.QuestionDecomposition;
import com.personal.chatbot.models.retrieval.RetrievalQuery;
import com.personal.chatbot.models.retrieval.RetrievalResult;
import com.personal.chatbot.models.retrieval.RetrievedChunk;
import com.personal.chatbot.observability.RetrievalWorkflow;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/**
 * The retrieval half of {@code decomposeQuestion} (docs/system-plan.md Phase 9d): searches for the
 * question as a whole and for each part the model split it into, then merges the passes into one
 * evidence list. Which parts to search for is decided above this class; everything here is
 * deterministic and goes through {@link Retriever} like any other search (INV-01).
 *
 * <p>A question that asks for several things retrieves badly as one query: the parts share the
 * candidate budget, and the weaker one is pushed out of the evidence by the stronger one. Searching
 * per part and merging by reciprocal rank ({@link PassFusion}) gives every part its own ranking, so
 * each contributes its best passages to the answer.
 *
 * <p>The passes are run by the caller, which is what lets them run in parallel (Embabel's
 * {@code parallelMap}) while this class stays free of the agent platform.
 */
@Slf4j
public class SubQuestionSearch {

    private final RetrievalTraceStore traces;
    private final ChatbotProperties.Retrieval settings;
    private final EmbeddingCalibration calibration;
    private final DocumentSpread spread;

    public SubQuestionSearch(RetrievalTraceStore traces, ChatbotProperties.Retrieval settings,
                             EmbeddingCalibration calibration) {
        this.traces = traces;
        this.settings = settings;
        this.calibration = calibration;
        this.spread = new DocumentSpread(settings.maxDocumentShare());
    }

    /**
     * @param parts    the parts of the question; blanks, duplicates and repetitions of the whole
     *                 question are dropped, and an empty result means one plain search
     * @param workflow the measurement of the whole branch, opened by the caller before it asked the
     *                 model to split the question. This class marks where the merge starts and reads
     *                 the duration the v1 diagnostics report from it; it neither times anything itself
     *                 nor receives durations to add up (docs/observability-plan.md §4.2)
     * @param passes   runs the searches, in whatever order and concurrency the caller chooses, and
     *                 returns their results in the order the queries were given
     * @return the merged result, recorded as its own trace and carrying a {@link QuestionDecomposition}
     * marker; an undecomposed question comes back as the plain single-pass result, unmarked, so that
     * the widening branch of Phase 9a can still do its own work on it
     */
    public RetrievalResult search(RetrievalQuery whole, List<String> parts, RetrievalWorkflow workflow,
                                  Function<List<RetrievalQuery>, List<RetrievalResult>> passes) {
        List<String> subQuestions = parts.stream().map(String::strip).filter(part -> !part.isBlank())
                .filter(part -> !part.equalsIgnoreCase(whole.query().strip())).distinct().toList();
        List<RetrievalQuery> queries = new ArrayList<>(subQuestions.size() + 1);
        queries.add(whole);
        subQuestions.forEach(part -> queries.add(whole.withQuery(part)));

        List<RetrievalResult> results = passes.apply(List.copyOf(queries));
        if (results.size() != queries.size()) {
            throw new IllegalStateException("Expected " + queries.size() + " retrieval passes, got " + results.size());
        }
        if (subQuestions.isEmpty()) {
            return results.getFirst();
        }
        workflow.merging();
        long tookMs = workflow.tookMs();
        RetrievalResult merged = merge(results, subQuestions, whole, tookMs);
        traces.record(merged);
        log.info("Decomposed search [{}] into {} parts: {} hits (+{} new), sufficient {} -> {} in {} ms",
                merged.traceId(), subQuestions.size(), merged.hits().size(), Objects.requireNonNull(merged.decomposition()).addedHits(),
                results.getFirst().evidenceSufficient(), merged.evidenceSufficient(), tookMs);
        return merged;
    }

    private RetrievalResult merge(List<RetrievalResult> passes, List<String> subQuestions, RetrievalQuery whole,
                                  long tookMs) {
        RetrievalResult first = passes.getFirst();
        int topK = first.topK();
        PassFusion.Merged merged = PassFusion.merge(passes, topK, settings.rrfK(), spread);
        List<RetrievedChunk> hits = merged.hits();
        double maxVector = RetrievalService.maxVectorScore(hits);
        return new RetrievalResult(UUID.randomUUID().toString(),
                PassFusion.query(whole.query().strip(), subQuestions), first.mode(), topK,
                passes.stream().mapToInt(RetrievalResult::candidates).sum(), hits,
                RetrievalService.sufficient(hits, maxVector, calibration), maxVector,
                PassDiagnostics.timings(passes, tookMs), Instant.now(), null,
                new QuestionDecomposition(subQuestions, merged.addedHits(), tookMs));
    }
}
