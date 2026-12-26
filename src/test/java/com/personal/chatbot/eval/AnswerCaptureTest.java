package com.personal.chatbot.eval;

import com.personal.chatbot.config.ChatbotProperties;
import com.personal.chatbot.eval.AnswerEvalData.CitedPassage;
import com.personal.chatbot.eval.AnswerEvalData.Passage;
import com.personal.chatbot.eval.AnswerEvalData.Question;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceAnswer;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceSet;
import com.personal.chatbot.models.chat.AnswerMode;
import com.personal.chatbot.models.chat.ChatRequest;
import com.personal.chatbot.models.chat.ChatResponse;
import com.personal.chatbot.models.knowledge.DocumentStatus;
import com.personal.chatbot.models.retrieval.RetrievedChunk;
import com.personal.chatbot.service.chat.ChatService;
import com.personal.chatbot.service.chat.GroundedAnswerPrompt;
import com.personal.chatbot.service.knowledge.DocumentRegistry;
import com.personal.chatbot.service.knowledge.DocumentService;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Refreshes an unlabeled 30-answer snapshot through the real chat pipeline. It never overwrites manual labels. */
@Tag("answer-capture")
@SpringBootTest
@Slf4j
class AnswerCaptureTest {

    @TempDir
    static Path dataDir;

    @DynamicPropertySource
    static void realStackInTempDir(DynamicPropertyRegistry registry) {
        registry.add("chatbot.data-dir", () -> dataDir.toString());
        registry.add("chatbot.index.in-memory", () -> "true");
        registry.add("chatbot.embedding.onnx.model-dir", () -> modelDir().toString());
        registry.add("embabel.models.default-llm", AnswerCaptureTest::llm);
        registry.add("embabel.agent.platform.models.ollama.base-url", OllamaJudgeTransport::baseUrl);
        registry.add("chatbot.chat.decompose.enabled", () -> "false");
        registry.add("chatbot.chat.compare-sources.enabled", () -> "false");
        registry.add("chatbot.cache.answer.enabled", () -> "false");
        registry.add("server.port", () -> "0");
    }

    static String llm() {
        return System.getProperty("answerEval.llm", "gemma4:12b");
    }

    static Path modelDir() {
        String override = System.getenv("CHATBOT_MODEL_DIR");
        return override != null ? Path.of(override)
                : Path.of(System.getProperty("user.home"), ".chatbot", "models", "embeddinggemma-300m");
    }

    @BeforeAll
    static void requireLocalStack() {
        assertThat(Files.isRegularFile(modelDir().resolve("model.onnx")))
                .as("answerCapture requires EmbeddingGemma ONNX files under " + modelDir()).isTrue();
        assertThat(OllamaJudgeTransport.modelAvailable(llm(), OllamaJudgeTransport.baseUrl()))
                .as("answerCapture requires Ollama with " + llm() + " at " + OllamaJudgeTransport.baseUrl())
                .isTrue();
    }

    @Autowired
    private DocumentService documents;
    @Autowired
    private DocumentRegistry registry;
    @Autowired
    private ChatService chat;
    @Autowired
    private ChatbotProperties properties;

    @Test
    void captureThirtyAnswersForIndependentManualAnnotation() throws IOException {
        seedDocuments();
        GroundedAnswerPrompt prompt = new GroundedAnswerPrompt(properties.chat().evidenceCharBudget(),
                properties.chat().historyTurns(), properties.chat().answerLanguage());
        List<ReferenceAnswer> captured = new ArrayList<>();
        for (Question question : AnswerEvalFixtures.questions().questions()) {
            ChatResponse response = chat.chat(new ChatRequest(null, question.question(),
                    new ChatRequest.Options(null, null, true, AnswerMode.DETERMINISTIC)));
            assertThat(response.diagnostics()).as("diagnostics for " + question.id()).isNotNull();
            List<RetrievedChunk> hits = response.diagnostics().hits();
            int included = prompt.includedHits(hits);
            List<Passage> passages = new ArrayList<>();
            for (int i = 0; i < included; i++) {
                RetrievedChunk hit = hits.get(i);
                passages.add(new Passage(i + 1, hit.chunkId(), hit.provenance().documentId(),
                        hit.provenance().documentTitle(), hit.provenance().sectionTitle(),
                        hit.provenance().sectionPath(), hit.text()));
            }
            List<CitedPassage> citations = response.citations().stream()
                    .map(citation -> new CitedPassage(citation.marker(), citation.chunkId())).toList();
            captured.add(new ReferenceAnswer(question.id(), question.question(), question.categories(),
                    response.answer(), response.grounding(), citations, passages, null));
            log.info("[answer-capture] {} -> {}, {} citations, {} shown passages", question.id(),
                    response.grounding(), citations.size(), passages.size());
        }
        ReferenceSet snapshot = new ReferenceSet(
                "Unlabeled MAX-6 answers captured through ChatService; copy to answer-reference.json only after independent manual annotation.",
                llm(), AnswerMode.DETERMINISTIC.name(), Instant.now().toString(), captured);
        List<Path> files = AnswerEvalFixtures.writeCapture(snapshot);
        log.info("Unlabeled answer snapshot written to {}", files.getFirst().toAbsolutePath());
        assertThat(captured).hasSize(AnswerReferenceValidator.EXPECTED_ANSWERS);
    }

    private void seedDocuments() throws IOException {
        for (Path file : EvalFixtures.documentPaths()) {
            String name = file.getFileName().toString();
            if (!name.endsWith(".md") && !name.endsWith(".pdf")) {
                continue;
            }
            try (InputStream input = Files.newInputStream(file)) {
                documents.upload(new DocumentService.Upload(name, EvalFixtures.mediaType(file), Files.size(file),
                        input, EvalFixtures.documentKey(file)));
            }
        }
        await().atMost(Duration.ofMinutes(3)).untilAsserted(() ->
                assertThat(registry.findAll()).isNotEmpty().allMatch(d -> d.status() == DocumentStatus.READY));
    }
}
