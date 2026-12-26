package com.personal.chatbot.eval;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** Minimal direct Ollama JSON-mode transport; unlike Embabel data binding it cannot strip prose before JSON. */
final class OllamaJudgeTransport implements AnswerJudgeClient.Transport, AutoCloseable {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final URI generate;
    private final String model;

    OllamaJudgeTransport(String model, String baseUrl) {
        this.model = model;
        this.generate = URI.create(baseUrl.replaceAll("/+$", "") + "/api/generate");
    }

    static String baseUrl() {
        return System.getProperty("answerEval.ollamaUrl", "http://localhost:11434");
    }

    static String model() {
        return System.getProperty("answerEval.judgeLlm", "gemma4:12b");
    }

    static boolean modelAvailable(String model, String baseUrl) {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                            URI.create(baseUrl.replaceAll("/+$", "") + "/api/tags"))
                    .timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return false;
            }
            for (JsonNode candidate : MAPPER.readTree(response.body()).path("models")) {
                String name = candidate.path("name").asString();
                if (name.equals(model) || name.equals(model + ":latest") || (name + ":latest").equals(model)) {
                    return true;
                }
            }
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public String generate(String system, String user) {
        String body = MAPPER.writeValueAsString(Map.of(
                "model", model, "system", system, "prompt", user, "stream", false, "think", false,
                "format", "json", "options", Map.of("temperature", 0.0)));
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(generate)
                            .timeout(Duration.ofMinutes(5)).header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("Ollama answered " + response.statusCode() + ": " + response.body());
            }
            return MAPPER.readTree(response.body()).path("response").asString();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ollama judge call interrupted", e);
        } catch (Exception e) {
            throw new IllegalStateException("Ollama judge call failed: " + e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        http.close();
    }
}
