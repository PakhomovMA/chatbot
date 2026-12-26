package com.personal.chatbot.eval;

import com.personal.chatbot.eval.AnswerEvalData.QuestionSet;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceSet;
import com.personal.chatbot.eval.AnswerEvalData.Report;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

final class AnswerEvalFixtures {
    private static final Path ROOT = Path.of("src/test/resources/eval");
    private static final Path REPORTS = Path.of("build/reports/answer-eval");
    private static final JsonMapper MAPPER = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);

    private AnswerEvalFixtures() {
    }

    static QuestionSet questions() {
        return read(ROOT.resolve("answer-capture-questions.json"), QuestionSet.class);
    }

    static ReferenceSet reference() {
        return read(ROOT.resolve("answer-reference.json"), ReferenceSet.class);
    }

    static List<Path> writeReport(Report report) {
        String stamp = STAMP.format(Instant.now());
        Path timestamped = REPORTS.resolve("answer-eval-" + stamp + ".json");
        Path latest = REPORTS.resolve("latest.json");
        write(timestamped, report);
        write(latest, report);
        return List.of(timestamped, latest);
    }

    static Path writeProvenancePreview(ReferenceSet capture) {
        Path preview = REPORTS.resolve("provenance-enriched.json");
        write(preview, capture);
        return preview;
    }

    static List<Path> writeCapture(ReferenceSet capture) {
        String stamp = STAMP.format(Instant.now());
        Path timestamped = REPORTS.resolve("captured-unlabeled-" + stamp + ".json");
        Path latest = REPORTS.resolve("latest-captured-unlabeled.json");
        write(timestamped, capture);
        write(latest, capture);
        return List.of(timestamped, latest);
    }

    private static <T> T read(Path path, Class<T> type) {
        try {
            return MAPPER.readValue(Files.readString(path), type);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Path path, Object value) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, MAPPER.writeValueAsString(value));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
