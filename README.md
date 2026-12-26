# chatbot — local-first RAG / knowledge assistant

Local-first chat + knowledge-base assistant on **Java 25 · Spring Boot 4.1.4 · Embabel 1.5.6 · Ollama · Lucene**.
Operations and observability: [`docs/observability.md`](docs/observability.md); retrieval quality
measurements: [`docs/eval-log.md`](docs/eval-log.md).

Current state: **Phase 9a–9d** (search widening, conversation query rewriting, agentic RAG, question
decomposition and source comparison) — Chat (streamed, cited
answers; deterministic or ToolishRag-driven agentic mode), Knowledge Base (upload, live status, re-index, delete) and a Retrieval playground on top of the
Embabel agent, hybrid retrieval and the Lucene index, with health components, RAG metrics, request
correlation and optional tracing.

## Prerequisites

| Requirement | Notes |
|---|---|
| JDK 25 | e.g. `brew install openjdk@25` (Gradle toolchain resolves it) |
| Node.js 20+ with npm | builds the Vue frontend during `./gradlew build` (skip with `-PskipFrontend`) |
| Ollama ≥ 0.11 running on `http://localhost:11434` | `ollama pull gemma4:12b` (default LLM). `embeddinggemma:300m` is optional (fallback embedding provider, Phase 1) |
| EmbeddingGemma ONNX files | Required with the default provider: `model.onnx`, `model.onnx_data` (fp32, 1.2 GB) and `tokenizer.json` from [onnx-community/embeddinggemma-300m-ONNX](https://huggingface.co/onnx-community/embeddinggemma-300m-ONNX) under `~/.chatbot/models/embeddinggemma-300m/` (see below) |

Everything is stored under `~/.chatbot` (`chatbot.data-dir`): Lucene index, document registry, uploaded originals, model files.

## Embedding model files

```bash
D=~/.chatbot/models/embeddinggemma-300m; mkdir -p "$D"
B=https://huggingface.co/onnx-community/embeddinggemma-300m-ONNX/resolve/main
curl -L -o "$D/model.onnx"      "$B/onnx/model.onnx"
curl -L -o "$D/model.onnx_data" "$B/onnx/model.onnx_data"
curl -L -o "$D/tokenizer.json"  "$B/tokenizer.json"
```

Without these files the app refuses to start and prints the same instructions. Alternative: set
`chatbot.embedding.provider=ollama` to embed through Ollama (`ollama pull embeddinggemma:300m`);
note that the two providers produce different index fingerprints.

**EmbeddingGemma 2** (opt-in): `ollama pull embeddinggemma-2`, then run with
`SPRING_PROFILES_ACTIVE=embeddinggemma2`. The profile selects the Ollama model and retrieval
automatically looks up its calibration. The existing index becomes `INCOMPATIBLE` and needs
`POST /api/knowledge-base/reindex`. On Eval 2.0 (`docs/eval-log.md`, 2026-11-24) Recall@5, MRR and nDCG@10
are inconclusive between v1 and v2, while v2 separates answerable from unanswerable questions better
(it marks fewer near-topic negatives as sufficient at a cost of ~5 % of answerable ones). It needs Ollama,
so v1 stays the local default.

## Web UI

Open `http://127.0.0.1:8080/` after `./gradlew bootRun`: **Chat** (`/chat`) and **Knowledge Base** (`/knowledge`).
The UI lives in `frontend/` (Vue 3, Vite, TypeScript, Pinia) and is bundled into the jar under `static/`
by the `frontendBuild` Gradle task (`npm ci` + `vue-tsc` + `vite build`).

Frontend development with hot reload:

```bash
SPRING_PROFILES_ACTIVE=dev ./gradlew bootRun   # enables CORS for the Vite dev server
cd frontend && npm run dev                      # http://localhost:5173, proxies /api to :8080
```

## Run

```bash
./gradlew bootRun
```

The app binds to `127.0.0.1:8080` only. On startup Embabel logs the Ollama models it discovered
(`gemma4:12b` must be among them; it is the `embabel.models.default-llm`).

Health: `curl http://127.0.0.1:8080/actuator/health`

Running the packaged jar (JDK 24+ JNI native-access flag for ONNX Runtime / DJL tokenizers):

```bash
./gradlew bootJar
java --enable-native-access=ALL-UNNAMED -jar build/libs/chatbot-0.0.1-SNAPSHOT.jar
```

## Build and test

```bash
./gradlew clean build          # unit + Spring tests; needs neither Ollama nor model files
./gradlew test -PincludeTags=model   # tests that need the local ONNX model files
./gradlew test -PincludeTags=e2e     # tests that need a running Ollama
./gradlew answerEval                 # answer metrics + judge/manual agreement; needs Ollama
./gradlew answerCapture              # refresh 30 unlabeled answers; needs Ollama + ONNX
```

Test tiers are JUnit tags: `model`, `eval`, `answer-eval`, `answer-capture`, `e2e`, `ui` (excluded by default). The `hermetic` Spring
profile (`src/test/resources/application-hermetic.yaml`) disables Ollama discovery and mocks LLM calls
via Embabel's `EmbabelMockitoIntegrationTest` (the profile is deliberately not called `test`: Embabel
skips `@Agent` registration under that name).

## Document API

| Endpoint | Purpose |
|---|---|
| `POST /api/documents` (multipart `file`, optional `title`) | Upload; `202` for a new document, `200` with `duplicate: true` if identical content exists |
| `GET /api/documents?status=&q=&page=&size=` | List, newest first |
| `GET /api/documents/{id}` / `GET /api/documents/{id}/status` | Document details / lightweight status |
| `PUT /api/documents/{id}/content` (multipart `file`) | Replace content as a new version |
| `DELETE /api/documents/{id}` | Remove document and its stored original |
| `GET /api/knowledge-base/status` | Counts by status and the active embedding fingerprint |

| `POST /api/documents/{id}/reindex` | Re-parse and re-index one document |
| `POST /api/knowledge-base/reindex` | Drop the index and re-ingest everything (also the fix for an `INCOMPATIBLE` index) |
| `GET /api/knowledge-base/events` | Server-sent `document-status` events for the admin UI |

Accepted types: md, markdown, txt, html, htm, pdf, docx; max 20 MB (`chatbot.knowledge.*`).
Errors are RFC 9457 problem details.

## Chat API

| Endpoint | Purpose |
|---|---|
| `POST /api/chat` `{conversationId?, message, options?:{topK?, documentIds?, includeDiagnostics?, mode?}}` | Grounded answer: `answer` (Markdown with `[n]` markers), `grounding` (`GROUNDED` / `PARTIAL` / `INSUFFICIENT_EVIDENCE`), `citations[]` with document, section, chunk id and quote, `timings`, `retrievalTraceId` |
| `POST /api/chat/stream` (same body) | Server-sent events: `status` (`{stage, detail?}`, stages `retrieving` / `expanding` / `researching` / `generating` / `verifying`), `delta` (`{text}`), `final` (`{response}` with the same shape as `POST /api/chat`), or `error` (`{message}`); a `:keep-alive` comment every 15 s while nothing else is sent |
| `GET /api/conversations/{id}` / `DELETE` | In-memory conversation history (last 10 turns, 24 h idle TTL) |

The flow is prepare query → retrieve → generate → verify (`agents/KnowledgeAssistantAgent`). Retrieval itself
is deterministic; the answer model sees numbered evidence passages, and `[n]` markers that do not point at
a shown passage are removed before the answer is returned. A question with no retrieved evidence skips
answer generation. Prompts: persona and grounding rules are Jinja templates under
`src/main/resources/prompts/` (`grounded-answer.jinja` for structured output, `grounded-answer-stream.jinja` for
streaming — a trailing `INSUFFICIENT: …` line marks missing evidence; both `{% include %}` the shared
`_grounding_rules.jinja`). They are rendered at startup and sent as Embabel prompt contributors, i.e. in the
system message; history, numbered evidence and the question are assembled in Java as the user message
(docs/system-plan.md D16). Tuning: `chatbot.chat.*`.

Streaming uses Embabel's streaming prompt runner when the model supports it and falls back to the
structured path (one `delta` with the whole answer) otherwise; verification is identical.

**Conversation query rewriting** (Phase 9b): before either answer mode, a question with recent history is
resolved into standalone search text if it is short (at most 120 characters and 12 words) or contains an
English/Russian reference such as “it”, “they” or “его”. First turns and long standalone questions cost no
rewrite call. The model uses the last `chatbot.chat.history-turns` messages (500 characters each), at
temperature 0; `history-turns: 0` disables this context. Invalid output or model failure falls back to the
original question. The original question still controls the answer language and is stored in history;
`topK` and document filters are preserved. The standalone query also feeds search widening and is supplied
as a context hint to agentic research. SSE reports stage `rewriting`; deterministic diagnostics show the
search text in `query`. See `docs/eval-log.md` for the paired retrieval comparison and real conversation tests.

**Widening a weak search** (`chatbot.chat.expand-search.strategy`, default `REWRITE`): when the first retrieval
finds insufficient evidence, the planner inserts a second pass before drafting
(`expandSearch`, stage `expanding`). `REWRITE` asks the model for other ways to ask the question, `HYDE` for the
passage it would expect to find, `NEIGHBOURS` re-reads with a wider window, `NONE` switches the branch off. The
passes are merged by reciprocal rank and answered as one evidence list; the merged search is its own retrieval
trace, tagged with the strategy and the queries it used. It runs at most once per question, never for a question
that retrieved nothing, and a failed model call simply leaves the first pass in place. What each strategy is
worth, and what it costs on questions the corpus cannot answer: `docs/eval-log.md`.

**Splitting a multi-part question** (`chatbot.chat.decompose.enabled`, **off by default**, Phase 9d): a question whose wording asks for
several things — two question marks, or eight words and a joining word such as “and”, “и” or “difference” —
is split by the model into at most `max-sub-questions` standalone search questions (stage `decomposing`,
prompt `prompts/decompose-question.jinja`). The whole question and every part are searched in parallel and
merged by reciprocal rank, so a part the other one would have crowded out of the evidence keeps its own best
passages; the merged search is its own retrieval trace, carrying the parts it used. A split the model declines
to make leaves the plain single search, and search widening then works as before. It ships off because on this
corpus a single query already returns every part inside the evidence budget — switch it on for a corpus where
the parts of one question crowd each other out (`docs/eval-log.md`).
The same switch also applies to AGENTIC: the merged passages that fit the evidence budget seed the research
prompt, and the model can use tools to fill remaining gaps. Diagnostics retain the decomposition and count
both the initial retrieval passes and subsequent tool searches.

**Comparing the sources** (`chatbot.chat.compare-sources.enabled`, **off by default**, Phase 9d): when the question asks how things
relate (“difference”, “versus”, “отличается”) and the passages that fit the prompt budget come from at least
`min-documents` documents, one model call relates them per aspect before the answer is drafted (stage
`comparing`, prompt `prompts/compare-sources.jinja`). The result — aspect, finding, passage numbers, whether
the sources disagree — goes into the answer prompt between the evidence and the question, so the answer keeps
the second document instead of following the strongest passage. References outside the numbered passages are
dropped, the comparison adds no facts of its own, and the citations are verified against the evidence as
always. Both branches run at most once per question and fall back to the plain answer when the model call fails.
Comparison ships off too: it makes the answer name both sides in detail, but it costs a local 14B model several
times the answer latency, and this corpus holds no two documents that contradict each other (`docs/eval-log.md`).

**Agentic mode** (`options.mode: "AGENTIC"`, or `chatbot.chat.mode`; UI selector "agentic (tools)"): instead of
one deterministic retrieval, the model researches the question itself through Embabel `ToolishRag` tools built
from the Lucene store (`knowledge_base_vectorSearch`, `knowledge_base_textSearch`, `knowledge_base_broadenChunk`,
`knowledge_base_zoomOut`, prompt `prompts/agentic-research.jinja`). Every passage the tools return is recorded and
becomes the evidence the citations are verified against, so grounding rules are the same. Agentic mode does not
stream tokens: the stream narrates each tool call as a `status` detail and then delivers the answer as one
`delta`. Budget: the whole tool loop is one Embabel LLM operation, bounded by
`embabel.agent.platform.llm-operations.prompts.default-timeout` (10 min here; the 60 s default made a local
14B model time out and retry the loop from scratch) and by `chatbot.chat.agentic-max-searches`. A client that
disconnects (Stop, closed tab) is noticed at the next heartbeat and the run is abandoned at the next model or
tool boundary; the model call already in flight runs to completion. Comparison and caveats: `docs/eval-log.md`.
An answer with retrieved evidence but no citations is regenerated once from a bounded, numbered evidence
prompt before anything is streamed. If it still claims sufficiency without valid citations, the service reports insufficient
evidence. Citation verification checks passage references, not semantic entailment: a brand name or API URL
alone does not establish a developer.

## Retrieval and diagnostics

| Endpoint | Purpose |
|---|---|
| `POST /api/retrieval/search` `{query, topK?, mode?, documentIds?, expandNeighbours?}` | Hybrid (default), `VECTOR` or `TEXT` search; hits carry provenance, cosine, BM25 and fused scores |
| `GET /api/diagnostics/retrieval?limit=` / `GET /api/diagnostics/retrieval/{traceId}` | Recent retrieval traces (bounded ring buffer) |

The **Retrieval** tab of the UI (`/playground`) runs the same search interactively. Health components
(`embedding`, `luceneIndex`, `ollama`), `chatbot.*` and `embabel.*` metrics, log correlation via `X-Request-Id`,
the optional `observability` profile (Embabel spans exported to the log), the `metrics` profile
(separate management listener on 8081, provisioned Prometheus/Grafana stack) and the `observability-otlp`
profile (traces via local OpenTelemetry Collector to Langfuse, compose profile `llm`) are described in
[`docs/observability.md`](docs/observability.md).

Retrieval is deterministic: vector k-NN and BM25 candidates are fused with reciprocal rank fusion
(`chatbot.retrieval.*`). `evidenceSufficient` is true when the best cosine clears the calibrated
floor for the active embedding fingerprint (0.283 for ONNX v1, 0.690 for Ollama v2).
The legacy `chatbot.retrieval.sufficient-cosine` setting can be removed. Check
`GET /actuator/health/embedding` for the effective `sufficientCosine`. An uncalibrated fingerprint
(including Ollama v1) reports `DEGRADED` and retrieval continues to return hits with
`evidenceSufficient: false`. Use `-Peval.sufficientCosine` to evaluate an experimental threshold
before adding calibration for a new fingerprint.

Retrieval quality is measured with `./gradlew ragEval` against
`src/test/resources/eval` (needs the ONNX model files). Run `uv run --no-project scripts/rag_eval_ab.py` to
compare ONNX v1 with Ollama `embeddinggemma-2` on those questions. Both models must be available locally.
The command saves the per-question JSON and a Markdown table with paired 95% bootstrap intervals under
`build/reports/rag-eval/ab-*/`. Use `--help` for per-arm embedding, threshold and chunking overrides.

`./gradlew answerEval` additionally measures answer
faithfulness, semantic citation precision/recall and grounding accuracy on 30 frozen system answers, together
with local Ollama judge/manual agreement; it needs only the judge model and writes
`build/reports/answer-eval/latest.json`. Override it with `-PanswerEval.judgeLlm=<model>` or
`-PanswerEval.ollamaUrl=<url>`. `./gradlew answerCapture` refreshes an unlabeled snapshot through the real
chat pipeline without overwriting manual labels. Results and calibration history live in
[`docs/eval-log.md`](docs/eval-log.md).

## Ingestion and index

Upload → `PARSING` → `INDEXING` → `READY` (or `FAILED` with the failing stage) is driven by a single
background worker; every document is indexed all-or-nothing. Data under `~/.chatbot`:

| Path | Content |
|---|---|
| `documents/registry.json` | Document metadata and statuses (atomic writes, `.bak` fallback) |
| `blobs/<documentId>/v<n>/original.<ext>` | Uploaded originals |
| `index/lucene/` | Lucene index (BM25 + HNSW vectors) |
| `index/manifest.json` | Embedding fingerprint and chunker settings the index was built with |

If the embedding model or chunking settings change, the index becomes `INCOMPATIBLE`: nothing is
searched or ingested until `POST /api/knowledge-base/reindex`. A corrupt index directory is moved
aside as `lucene.corrupt-<timestamp>` at startup and documents are re-queued automatically.
Chunk ids are `<documentId>:<version>:<sequence>`; chunk text carries `Document: <title> › <section>`.

## Key configuration (`src/main/resources/application.yaml`)

| Property | Default | Meaning |
|---|---|---|
| `chatbot.data-dir` | `~/.chatbot` | Root for all persistent local state |
| `embabel.models.default-llm` | `gemma4:12b` | Ollama model used by agents |
| `embabel.agent.platform.models.ollama.base-url` | `http://localhost:11434` | Ollama endpoint |
| `server.address` | `127.0.0.1` | Loopback-only binding |
| `chatbot.embedding.provider` | `onnx` | `onnx` (in-process EmbeddingGemma) or `ollama` (fallback) |
| `chatbot.embedding.onnx.model-dir` | `~/.chatbot/models/embeddinggemma-300m` | Location of the ONNX files |
| `chatbot.embedding.batch-size` / `max-concurrent-batches` | `16` / `2` | Batching and CPU protection for embedding calls |
