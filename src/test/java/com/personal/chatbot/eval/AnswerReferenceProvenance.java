package com.personal.chatbot.eval;

import com.embabel.agent.rag.model.Chunk;
import com.personal.chatbot.eval.AnswerEvalData.Passage;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceAnswer;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceSet;
import com.personal.chatbot.models.index.IndexManifest;
import com.personal.chatbot.models.knowledge.Document;
import com.personal.chatbot.models.knowledge.DocumentStatus;
import com.personal.chatbot.models.retrieval.Provenance;
import com.personal.chatbot.service.index.LuceneIndexStore;
import com.personal.chatbot.service.parsing.DocumentParser;
import com.personal.chatbot.service.parsing.ProvenanceChunkTransformer;
import com.personal.chatbot.service.retrieval.ChunkMapper;
import com.personal.chatbot.support.FakeTextEmbedder;
import com.personal.chatbot.support.IndexStores;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Recovers the exact generator-visible provenance of frozen passages by matching production chunks. */
final class AnswerReferenceProvenance {
    private AnswerReferenceProvenance() {
    }

    static ReferenceSet enrich(ReferenceSet reference, Path indexDir) {
        IndexManifest.Chunker chunker = new IndexManifest.Chunker(800, 100, ProvenanceChunkTransformer.TRANSFORMER_VERSION);
        DocumentParser parser = new DocumentParser();
        try (LuceneIndexStore store = IndexStores.store(indexDir, new FakeTextEmbedder(16), chunker).open()) {
            for (Path file : EvalFixtures.documentPaths()) {
                String name = file.getFileName().toString();
                if (name.endsWith(".md") || name.endsWith(".pdf")) {
                    store.writeDocument(parser.parse(document(file), file));
                }
            }
            return enrich(reference, store.allChunks());
        }
    }

    static ReferenceSet enrich(ReferenceSet reference, List<Chunk> chunks) {
        Map<String, List<Provenance>> byText = new HashMap<>();
        for (Chunk chunk : chunks) {
            byText.computeIfAbsent(normalize(ChunkMapper.originalText(chunk)), ignored -> new ArrayList<>())
                    .add(ChunkMapper.provenanceOf(chunk));
        }
        List<ReferenceAnswer> answers = new ArrayList<>();
        for (ReferenceAnswer answer : reference.answers()) {
            List<Passage> passages = new ArrayList<>();
            for (Passage passage : answer.passages()) {
                List<Provenance> matches = byText.getOrDefault(normalize(passage.text()), List.of());
                if (matches.isEmpty()) {
                    throw new IllegalArgumentException("No production chunk matches " + answer.id() + " passage "
                            + passage.marker());
                }
                Provenance provenance = matches.getFirst();
                for (Provenance candidate : matches) {
                    if (!sameHeader(provenance, candidate)) {
                        throw new IllegalArgumentException("Ambiguous production chunk for " + answer.id()
                                + " passage " + passage.marker());
                    }
                }
                passages.add(new Passage(passage.marker(), passage.chunkId(), passage.documentId(),
                        provenance.documentTitle(), provenance.sectionTitle(), provenance.sectionPath(), passage.text()));
            }
            answers.add(new ReferenceAnswer(answer.id(), answer.question(), answer.categories(), answer.answer(),
                    answer.systemGrounding(), answer.citations(), passages, answer.manual()));
        }
        return new ReferenceSet(reference.description(), reference.generatorModel(), reference.answerMode(),
                reference.capturedAt(), answers);
    }

    private static boolean sameHeader(Provenance first, Provenance other) {
        return first.documentTitle().equals(other.documentTitle())
                && first.sectionTitle().equals(other.sectionTitle())
                && first.sectionPath().equals(other.sectionPath());
    }

    private static String normalize(String text) {
        return text.replaceAll("\\s+", " ").strip();
    }

    private static Document document(Path path) {
        String key = EvalFixtures.documentKey(path);
        return new Document(key, key, path.getFileName().toString(), EvalFixtures.mediaType(path),
                path.toFile().length(), "eval-" + key, 1, Instant.EPOCH, Instant.EPOCH, DocumentStatus.READY,
                null, null, null, null, null);
    }
}
