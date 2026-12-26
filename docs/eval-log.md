# Retrieval evaluation log

Как измеряется: `./gradlew ragEval` (`src/test/java/com/personal/chatbot/eval/RagEvalTest.java`) индексирует
18 synthetic-документов из `src/test/resources/eval/docs` реальной моделью EmbeddingGemma (ONNX) и прогоняет
224 вопроса из `questions.json`: 200 позитивов и 24 негатива (18 near-topic и 6 общих). Корпус включает
RU/EN Markdown, два длинных PDF, таблицы и исходный код. Все 44 legacy-вопроса сохранены.

Каждый позитив размечает один или несколько обязательных фрагментов `document + mustContain`; сравнение
нечувствительно к регистру и пробелам. Метрики: Recall@5, MRR, multi-relevance nDCG@10 (каждый размеченный
фрагмент засчитывается не больше одного раза), fragment/full multi-chunk coverage@5, то же покрытие на
production top-k в пределах evidence budget, sufficiency для позитивов и негативов, latency p50/p95.
Ranking-метрики считаются по поиску top-10, top cosine и sufficiency — по поиску на production top-k (8).
Calibration/validation split фиксирован seed 20261123; отчёт содержит выбранный порог и отдельные validation
confusion counts. Отчёты: `build/reports/rag-eval/*.json`. Парное сравнение:
`uv run scripts/compare_rag_eval.py A.json B.json` (10 000 bootstrap resamples, 95% CI; sufficiency — только
validation split). Параметры: `-Peval.chunkSize`, `-Peval.overlap`,
`-Peval.sufficientCosine`, `-Peval.minRecall` (gate, по умолчанию 0.8), `-Peval.llm`, `-Peval.ollamaUrl`,
`-Peval.embedding` (`onnx` по умолчанию или `ollama:<model>`).

Для полного A/B-прогона ONNX v1 и Ollama v2 нужна одна команда.

```bash
uv run --no-project scripts/rag_eval_ab.py
```

Нужны локальные файлы ONNX v1 и запущенный Ollama с `embeddinggemma-2`. Команда пропускает сборку frontend.
Пороги соответствуют настройкам приложения: `0.2830873131752014` для A и `0.689956545829773` для B.
В обоих вариантах размер чанка и overlap равны `800/100`. Параметры каждого варианта можно менять независимо,
например для проверки chunking.

```bash
uv run --no-project scripts/rag_eval_ab.py --b-embedding onnx \
  --b-sufficient-cosine 0.2830873131752014 --b-chunk-size 600 --b-overlap 80
```

Каждый запуск сохраняет `a.json`, `b.json` и готовый для журнала `comparison.md` в отдельном каталоге
`build/reports/rag-eval/ab-*/`. В таблице приведены значения A и B и дельты B−A для HYBRID.
Bootstrap берёт пары с возвращением по ID вопроса. Recall@5, MRR и nDCG@10 используют позитивы,
доля sufficient-негативов использует негативы validation-сплита. Для последней метрики меньшее
значение B означает меньше ложных срабатываний. Интервалы отражают разброс на размеченных вопросах.
Обычный `ragEval` сохраняет свой Recall@5 gate. A/B-прогон измеряет и варианты с Recall@5 ниже этого gate.

Второй набор — `questions-hard.json` (10 позитивов + 4 негатива «около темы»): вопросы словами
пользователя, а не документации, включая русские к английскому корпусу. Он существует ради ветки
`expandSearch` (Phase 9a), которая на legacy golden-наборе не срабатывает вовсе; в gate по Recall он не входит.
Стратегии `REWRITE`/`HYDE` требуют работающей Ollama — без неё измеряются только остальные.

Пороги пересматривать при смене embedding-модели (fingerprint) или существенном росте корпуса.

## 2026-09-07 — baseline Phase 4

Embedding: `onnx/embeddinggemma-300m/ef835ae565d8/768/gemma-prefix-v1/l2`. Fusion: RRF k=60,
candidates = topK×3, vector floor cos ≥ 0.0, BM25 rank-only.

### Chunking (режим HYBRID, порог достаточности при измерении 0.5)

| chunkSize / overlap | чанков | Recall@5 | MRR | nDCG@10 | pos min cos | neg max cos | p50 / p95 |
|---|---|---|---|---|---|---|---|
| 1200 / 150 (гипотеза плана) | 17 | 1.000 | 0.943 | 0.967 | 0.321 | 0.221 | 27 / 36 ms |
| **800 / 100 (принято)** | 25 | 1.000 | **0.974** | **0.981** | **0.341** | **0.172** | 27 / 37 ms |
| 1600 / 200 | 12 | 1.000 | 0.934 | 0.951 | 0.278 | 0.196 | 26 / 31 ms |

Решение: `chatbot.index.max-chunk-size=800`, `overlap-size=100`. Меньшие чанки дают лучший ранг первой
релевантной цитаты и больший зазор между позитивами и негативами при той же латентности. Смена chunker
меняет manifest индекса: существующий индекс становится `INCOMPATIBLE` и требует
`POST /api/knowledge-base/reindex`.

### Режимы (800/100, порог 0.3)

| Режим | Recall@5 | MRR | nDCG@10 | sufficient (pos) | sufficient (neg) | p50 / p95 |
|---|---|---|---|---|---|---|
| HYBRID | 1.000 | 0.974 | 0.981 | 1.00 | 0.00 | 27 / 32 ms |
| VECTOR | 1.000 | 0.925 | 0.958 | 1.00 | 0.00 | 21 / 24 ms |
| TEXT | 1.000 | 0.936 | 0.952 | n/a | n/a | 2 / 3 ms |

HYBRID лучше каждого фасета по MRR/nDCG: BM25 вытягивает точные идентификаторы (`vault-rotator`,
`Idempotency-Key`), вектор — перефразированные вопросы.

### Калибровка `sufficient-cosine`

Cosine лучшего hit-а (HYBRID): позитивы min 0.341, p10 0.389, медиана 0.535; негативы 0.085–0.172
(в VECTOR-режиме max 0.272). Порог **0.3** отделяет все позитивы от всех негативов с запасом ~0.04
снизу и ~0.07 сверху. Старое значение 0.5 помечало «недостаточно» 42–53% верных ответов.
Напоминание: Lucene возвращает cosine как `(1+cos)/2`; в конфигурации и API используется обычный cosine.

### Промахи

После нормализации пробелов промахов нет (единственный промах первого прогона, `run-06`, был вызван
переносом строки внутри фразы `fourteen days` в тексте чанка).

### Что мерить дальше

- Расширить golden set до ≥ 100 вопросов с вопросами, требующими 2+ чанков (nDCG с несколькими релевантными).
- Добавить негативы «около темы» (вопросы про платежи, ответа на которые нет), чтобы проверить порог 0.3.
- q8-квантование модели (`model_quantized`) против fp32 по тем же метрикам.
- `expandNeighbours` и dedup перекрывающихся чанков (Phase 9).

## 2026-09-07 — Phase 5, e2e grounded answers (Ollama `qwen3:14b`, thinking off, temperature 0.1)

`./gradlew test -PincludeTags=e2e` (`ChatE2eTest`): 5 golden-вопросов на реальном стеке (ONNX embeddings,
Lucene in-memory, Ollama). Все 5 — `GROUNDED`, по одной проверенной цитате, ответы содержат ожидаемые
идентификаторы/команды дословно. Структурированный вывод (`GroundedAnswerDraft`) qwen3:14b вернул с первой
попытки во всех случаях.

| Вопрос | Grounding | Всего | Retrieval | LLM |
|---|---|---|---|---|
| How do I restart the payments service? | GROUNDED | 35.5 s | 68 ms | 35.5 s |
| Where are secrets stored and how often are they rotated? | GROUNDED | 17.8 s | 196 ms | 17.6 s |
| Which header prevents duplicate orders? | GROUNDED | 16.6 s | 32 ms | 16.6 s |
| How quickly must the primary on-call respond to a page? | GROUNDED | 14.4 s | 51 ms | 14.3 s |
| How do I declare an incident? | GROUNDED | 18.2 s | 46 ms | 18.1 s |

Латентность целиком определяется генерацией (14B на локальной машине, до ~8 passages ≈ 6k символов в
промпте). Первый вопрос дольше из-за прогрева модели. Направления: streaming (Phase 7) для воспринимаемой
скорости, меньший `evidence-char-budget` или `top-k` для коротких вопросов, квантование модели.

## 2026-09-07 — Phase 7, streaming (`POST /api/chat/stream`)

Тот же агент, draft генерируется через Embabel `generateStream()` и отдаётся SSE-дельтами; верификация
цитат выполняется по полному тексту после потока. Замеры на реальном стеке (`qwen3:14b`, 2 документа):

| Вопрос | До первой дельты | Дельт | Всего | Grounding |
|---|---|---|---|---|
| How do I declare an incident and who owns communication? (холодная модель) | 42.2 s | 84 | 49.1 s | GROUNDED |
| What are the SEV-1 time targets? (тёплая) | ~4 s | 26 | 13.3 s | GROUNDED |
| How do I retry a failed settlement batch? (UI) | ~7 s | — | 19.4 s | GROUNDED |

Время до первой дельты = prompt processing в Ollama (evidence ≈ 6k символов) плюс прогрев модели после
простоя; сама генерация идёт ~70–80 мс/токен. Воспринимаемая скорость в UI заметно лучше синхронного режима
при той же общей латентности.

## 2026-09-07 — Phase 9c, agentic RAG через Embabel `ToolishRag`

Режим `AGENTIC` (`chatbot.chat.mode` или `options.mode` в запросе): действие `researchIteratively` отдаёт
модели `ToolishRag` поверх того же Lucene-стора (`LockedSearchOperations`: тот же RW-lock, query-префикс
для embeddings). Инструменты, которые Embabel построил из capabilities стора: `knowledge_base_vectorSearch`,
`knowledge_base_textSearch`, `knowledge_base_broadenChunk`, `knowledge_base_zoomOut`. Всё, что модель увидела
через инструменты, собирает `EvidenceCollector` (`ResultsListener`) — это и есть evidence для верификации
цитат; retrieval-инфраструктура не менялась (INV-06/07), LLM не касается Lucene напрямую (INV-01).

Сравнение на 5 golden-вопросах (`ChatE2eTest`, `qwen3:14b`, thinking off):

| Вопрос | DETERMINISTIC | AGENTIC | Поисков (agentic) |
|---|---|---|---|
| How do I restart the payments service? | GROUNDED, 35.5 s | GROUNDED, 36.5 s | 1 |
| Where are secrets stored and how often are they rotated? | GROUNDED, 17.8 s | GROUNDED, 26.1 s | 1 |
| Which header prevents duplicate orders? | GROUNDED, 16.6 s | GROUNDED, 25.8 s | 1 |
| How quickly must the primary on-call respond to a page? | GROUNDED, 14.4 s | GROUNDED, 25.0 s | 1 |
| How do I declare an incident? | GROUNDED, 18.2 s | GROUNDED, 29.7 s | 1 |

Наблюдения:

- Качество одинаковое (5/5 GROUNDED, те же цитаты), латентность agentic-режима выше на 8–11 с: два вызова
  модели (решение о поиске + финальный ответ) вместо одного, плюс tool-loop overhead.
- qwen3:14b всегда делает ровно один `vectorSearch` с исходным вопросом и `topK=5`; `textSearch`,
  `broadenChunk`, повторные запросы не использовал ни разу — на простом корпусе агентность не даёт выигрыша.
- Модель надёжно воспроизводит содержание, но неохотно копирует chunk id в `citedChunkIds` (первый прогон:
  0 цитат при верном ответе). Введён детерминированный fallback `EvidenceAttributor`: чанк засчитывается,
  только если ответ дословно переиспользует ≥ 3 характерных токена (команды, идентификаторы, числа) из чанка,
  который модель реально видела. С ним 5/5.
- Trace agentic-запроса в `/api/diagnostics/retrieval/{id}` содержит все увиденные чанки и список запросов
  (`candidates` = число поисков).

Вывод: default остаётся `DETERMINISTIC`; `AGENTIC` — feature flag для сложных вопросов (multi-hop,
сравнение документов), где ожидается несколько поисков. Следующие измерения: вопросы, требующие 2+ поисков;
`agentic-max-searches`; более сильная модель для tool use.

## 2026-09-07 — Phase 9c follow-up: таймаут tool loop и «зависание» agentic + stream

Симптом: статья 21 KB (`GLM-5.3.md`), вопрос на русском, режим AGENTIC + stream. UI показывал
«BodyStreamBuffer was aborted», повтор висел на «Researching…» без единого события.

Причина (по логу Ollama и thread dump): Embabel оборачивает весь `createObject()` — а в agentic-режиме это
оба хода модели плюс tool calls — в `llm-operations.prompts.default-timeout` = 60 s. Реальная стоимость на
`qwen3:14b` (Apple Silicon, thinking off):

| Шаг | Токены | Время |
|---|---|---|
| ход 1: решение о поиске (prompt 1169) | prompt eval 117 tok/s, 42 tok ответа | ~13 s холодный, ~3 s с кэшем |
| `vectorSearch(topK=5)` | — | < 1 s |
| ход 2: ответ по 5 пассажам (prompt 2290) | prompt eval ~10 s + 629 tok ответа при 12 tok/s | ~61 s |

Итого ~75 s > 60 s → `TimeoutException` → data-binding retry (`max-attempts` 10, backoff 30 ms) запускает
tool loop с нуля; Ollama при этом доделывает брошенные запросы (11 одинаковых циклов в логе). Один вопрос
= до 10 минут работы, второй запрос встаёт в очередь единственного слота Ollama.

Исправления:

- `embabel.agent.platform.llm-operations.prompts.default-timeout: 10m`, `data-binding.max-attempts: 2`;
  реальный ограничитель tool loop — `agentic-max-searches` и лимит итераций Embabel.
- SSE: keep-alive комментарий каждые 15 s; каждый tool call приходит как `status{stage=researching, detail}`
  (через callback `EvidenceCollector`), ответ agentic-режима — один `delta` с `[n]`-маркерами.
- Отмена: обрыв клиента замечается по неудачной записи heartbeat; деterministic stream закрывает Flux
  (и HTTP-стрим к Ollama), agentic loop прерывается перед следующим tool call (`CancellableTool`,
  `ChatCancelledException` как `ToolControlFlowSignal`, чтобы Embabel не делал retry). Текущую генерацию
  non-streaming `createObject` прервать нельзя — она дорабатывает до конца.

Вывод для eval: русскоязычные ответы примерно вдвое дороже английских по токенам; при `evidence-char-budget`
6000 и длинных статьях ход 2 упирается в скорость генерации, а не в retrieval.

## 2026-09-07 — `expand-neighbours`: соседние чанки как контекст

`chatbot.retrieval.expand-neighbours` (по умолчанию 0) добавляет к каждому хиту N чанков с каждой стороны
в порядке чтения. Расширение идёт **после** fusion и после `topK`: соседи не участвуют в ранжировании,
не имеют своих score, наследуют ранг своего хита и помечены `neighbourOf`. Тот же параметр уходит в
`SearchDefaults` агентной ветки, поэтому обе ветки читают корпус одинаково.

Замер на golden-наборе (19 позитивных вопросов, HYBRID, `topK` 10, chunk 800/overlap 100, бюджет
evidence 6000 символов — тот же, что в проде):

| expand | recall@5 | MRR | ответ найден | ответ в бюджете | пассажей | в бюджете | из них хитов | символов |
|---|---|---|---|---|---|---|---|---|
| 0 | 1.000 | 0.974 | 1.00 | 1.00 | 10.0 | 9.3 | 9.3 | 6064 |
| 1 | 1.000 | 0.974 | 1.00 | 1.00 | 16.4 | 9.4 | 6.2 | 9807 |
| 2 | 1.000 | 0.974 | 1.00 | 1.00 | 18.9 | 9.6 | 5.4 | 11207 |

Метрики ранжирования считаются только по сматчившимся чанкам, поэтому расширение не может их «улучшить»
искусственно; `ответ найден` — доля вопросов, где искомая фраза попала хоть в один показанный пассаж.

Вывод: на этом корпусе выигрыша нет и быть не может — `answerCoverage` уже 1.0 при `expand=0`, документы
короткие и самодостаточные (ровно случай, для которого Embabel держит дефолт 0). Цена видна в последней
колонке: при `expand=1` из ~9.4 пассажей в бюджете только 6.2 — сматчившиеся, то есть контекст вытесняет
три ранжированных хита; при `expand=2` — четыре. Латентность не меняется (расширение идёт по in-memory
storage чанков, +0 запросов к Lucene).

Дефолт остаётся 0. Параметр включать на корпусах связной прозы (длинные статьи, регламенты), где
провижн отрывается от управляющего предложения; тогда же поднимать `evidence-char-budget`, иначе
контекст покупается ценой хитов. Golden-набор этого случая не покрывает — для проверки нужен корпус
вроде 21 KB статьи из follow-up выше.

## 2026-09-08 — Phase 9a, `expandSearch`: второй проход retrieval по условию

`chatbot.chat.expand-search.strategy` (`NONE | NEIGHBOURS | REWRITE | HYDE`) включает ветку GOAP
`expandSearch`: она встаёт между `retrieveEvidence` и `draftAnswer`, только если первый проход не
дотянул до `sufficient-cosine`. Условие `evidenceReady` ложно → планировщик вставляет действие;
действие помечает результат `expansion`, условие становится истинным → повтор невозможен, вопрос
ищется максимум дважды. Проходы сливаются тем же RRF, что и фасеты; соседи остаются при своих хитах.
Ветка best-effort: сбой модели логируется и ответ пишется по первому проходу.

Замер: `./gradlew ragEval` (`expandSearchStrategies`), тот же корпус, `topK` 10, chunk 800/100,
`sufficient-cosine` 0.3. Queries для REWRITE/HYDE пишет `qwen3:14b` теми же промптами, что и прод
(`prompts/expand-search-*.jinja`), напрямую в Ollama. Кроме golden-набора добавлен набор
`questions-hard.json`: 10 позитивов «словами пользователя» (симптомы, перифразы, русские вопросы к
английскому корпусу) и 4 негатива «около темы» — golden-набор ветку не запускает вовсе.

| набор | стратегия | сработала | подняла выше порога | recall@5 | MRR | негативы «достаточно» | p50 модели |
|---|---|---|---|---|---|---|---|
| golden (38 поз.) | NONE | 0/38 | — | 1.000 | 0.974 | 0.00 | — |
| golden | NEIGHBOURS | 0/38 | — | 1.000 | 0.974 | 0.00 | — |
| golden | REWRITE | 0/38 | — | 1.000 | 0.974 | 0.00 | 2.7 s |
| golden | HYDE | 0/38 | — | 1.000 | 0.974 | 0.00 | 10.5 s |
| hard (10 поз.) | NONE | 0/10 | — | 1.000 | 0.725 | 0.75 | — |
| hard | NEIGHBOURS | 2/10 | 0 | 1.000 | 0.725 | 0.75 | — |
| hard | **REWRITE** | 2/10 | **1** | 1.000 | **0.817** | 0.75 | 2.6 s |
| hard | HYDE | 2/10 | 1 | 1.000 | 0.750 | 0.75 | 11.7 s |

Условие срабатывает редко, поэтому стратегии измерены ещё раз с принудительным вторым проходом на
каждом вопросе hard-набора — это качество самой стратегии, отдельно от того, права ли она условно:

| стратегия (forced) | recall@5 | MRR | p50 вопроса |
|---|---|---|---|
| baseline (NONE) | 1.000 | 0.725 | 27 ms |
| NEIGHBOURS | 1.000 | 0.725 | 53 ms |
| **REWRITE** | 1.000 | **0.875** | 3.1 s |
| HYDE | **0.900** | 0.694 | 10.9 s |

Наблюдения:

- **REWRITE — единственная стратегия, которая улучшает ранжирование.** Перефразировки словами
  документации поднимают правильный чанк выше (MRR 0.725 → 0.875 на forced-прогоне) и на hard-01/10
  вытаскивают вопрос из-под порога (`hard-10`: cosine 0.262 → 0.380). Recall не теряется ни разу.
- **HYDE вредит на этом корпусе**: выдуманный пассаж иногда вытесняет правильный чанк из топ-5
  (recall 1.000 → 0.900, MRR ниже baseline) и стоит вчетверо дороже — ~11 с на локальном 14B против
  ~2.6 с у REWRITE (пассаж длиннее списка запросов, и его надо целиком сгенерировать).
- **NEIGHBOURS как условная ветка бессмысленна**: соседи не участвуют в ранжировании и не имеют своих
  score, поэтому `maxVectorScore` не меняется — вопрос остаётся «недостаточным». Это настройка корпуса
  (`retrieval.expand-neighbours`, замер от 2026-09-07), а не способ спасти слабый retrieval.
- **Цена ветки платится на вопросах без ответа.** На golden-наборе она не сработала ни на одном
  позитиве (все 38 и так выше порога), но сработала на всех 6 негативах: вопрос, ответа на который нет,
  теперь стоит +1 вызов модели и +3 поиска перед «не нашёл». Перефразировки при этом не подняли ни один
  негатив выше порога (максимум 0.172 → 0.250).
- **Побочная находка про порог**: 3 из 4 негативов «около темы» (`Сколько стоит подписка на PagerDuty?`,
  `Which acquirer do we use in Brazil?`, `график отпусков команды платежей`) дают cosine 0.33–0.42, то
  есть проходят порог 0.3 и считаются «достаточной evidence». Порог калиброван на далёких от темы
  негативах и близкие не отделяет; от галлюцинаций здесь защищает только verifier и сам ответ модели
  («в переданных пассажах этого нет»). Это отдельная задача — калибровка на near-topic негативах.

Проверка на реальном стеке (`ChatE2eTest`, `qwen3:14b` + EmbeddingGemma + Lucene, вопрос
«How much of the real traffic sees a new version before it is everywhere?»):

```
executing action ...KnowledgeAssistantAgent.expandSearch
Expanded search [06c03cf6] REWRITE with 3 queries: 8 hits (+1 new), sufficient false -> true in 6221 ms
-> GROUNDED in 19 934 ms, widened with [canary deployment percentage configuration,
   traffic routing new version rollout, percentage of traffic exposed to new version]:
   "Five percent of production traffic is sent to the new version during the canary stage ... [2]"
```

План GOAP при этом сам вставил действие: `retrieveEvidence -> expandSearch -> draftAnswer -> verifyGrounding`,
а на вопросах, где первый проход достаточен, — прежний `retrieveEvidence -> draftAnswer -> verifyGrounding`.
Вызов переписывания через Embabel стоил ~6 с против ~2.6 с в eval: там прямой JSON-запрос к Ollama, здесь —
structured output Embabel (схема в промпте, tool loop) и холодная модель.

Решение: дефолт `strategy: REWRITE`, `queries: 3`. Он срабатывает редко (на этом корпусе — только на
вопросах ниже порога), помогает, когда срабатывает, и не портит ранжирование; `NONE` — для тех, кому
важнее не платить лишний вызов модели за вопрос без ответа. HYDE оставлен как опция: на корпусе связной
прозы с длинными статьями он может выглядеть иначе, чем на коротких runbook-ах.

## 2026-09-08 — Phase 9b, query rewriting с историей

Перед поиском короткий или анафоричный вопрос с историей преобразуется в самостоятельный запрос.
Подготовка обязательна для обеих веток агента, но LLM вызывается только при срабатывании дешёвого
RU/EN-фильтра (§6.2 плана). Исходный вопрос определяет ответ, его язык и запись в `ConversationStore`;
восстановленный запрос используется для retrieval, последующего `expandSearch` и как подсказка поиска
в agentic research. История и результат переписывания не становятся evidence.

**Парный eval:** `questions-conversation.json`, 11 случаев (10 позитивов и 1 негатив), 5 прежних документов,
25 чанков, chunk/overlap = 800/100, EmbeddingGemma ONNX, HYBRID topK=8, evidence budget=6000,
`qwen3:14b`, temperature=0. Сравнивается один поиск по исходному follow-up с одним поиском после
переписывания; `expandSearch` здесь не смешивается с эффектом истории. Контекст задан фиксированными
парами user/assistant: RU/EN-ссылки, смена темы, выбор последнего предмета разговора, отсутствие знания
и два одинаковых вопроса «How long does it take?» с разной историей.

В eval исполняются production-эвристика, валидация результата и fallback. Транспорт Embabel заменён
вызовом Ollama JSON mode через тестовый адаптер; standing instructions, user prompt и температура
совпадают с приложением. Реальный structured-output путь Embabel проверяется отдельно в e2e.

| Метрика | Исходный follow-up | После rewriting |
|---|---:|---:|
| Recall@5 | 0.800 | **1.000** |
| MRR | 0.800 | **0.933** |
| Релевантная evidence в бюджете | 0.800 | **1.000** |
| Негативы, признанные достаточными | 0/1 | 0/1 |

Медиана дополнительного LLM-вызова — **1.635 с**, максимум в этом запуске — **2.493 с**.
Все 9 вопросов с пропущенным предметом получили самостоятельный запрос; короткий вопрос со сменой
темы и далёкий от корпуса негатив остались неизменными. Примеры:

| История | Follow-up | Поисковый запрос | Ранг нужного пассажа до → после |
|---|---|---|---:|
| Payments rollback | How long does it take? | How long does a payments release rollback take? | нет в top-8 → 1 |
| Deployment pipeline | How long does it take? | How long does the deployment pipeline take to build, test and promote services through environments? | нет в top-8 → 3 |
| Сервис payments | А как его перезапустить? | Как перезапустить сервис payments? | 1 → 1 |
| Payments → новый вопрос об API | Which header prevents duplicate orders? | без изменения | 1 → 1 |

Первые 8 позитивов и до изменения находились на ранге 1; выигрыш дал именно неоднозначный вопрос о
длительности. Это небольшой regression-набор, а не оценка качества на произвольных диалогах.

**Регрессия без истории:** для всех 44 golden-вопросов подготовка возвращает исходный объект без
модельного вызова. Прежний golden gate: HYBRID Recall@5=1.000, MRR=0.974, nDCG@10=0.981;
38 позитивов, 6 негативов, ни один негатив не превысил sufficiency-порог. Полный `./gradlew ragEval`
(включая сравнения Phase 9a) прошёл. После расширения диалогового набора повторены целевые проверки:

```sh
./gradlew ragEval --tests '*conversationRewritingDoesNotDegradeRetrieval' --tests '*hybridRetrievalMeetsRecallTarget'
```

Отчёты последнего запуска: `build/reports/rag-eval/conversation-rewrite.json`,
`build/reports/rag-eval/eval-20260908-181905-c800-o100.json`.

Hermetic gate `./gradlew clean build`: **213 backend-тестов и 14 frontend-тестов**, без ошибок/пропусков.
Покрыты обязательность подготовки в обеих GOAP-ветках, одинаковый результат sync/SSE, исходная история,
фильтры и topK, сохранение предмета в `expandSearch`, RU/EN-эвристика, отключённая/ограниченная история,
литеральные Jinja-фрагменты, неверный ответ/ошибка модели и отмена до/во время вызова.
INV-01/03/08: у подготовки нет search/write tools, поиск остаётся за прежним service boundary,
цитаты проверяются только по evidence, действие помечено read-only. Публичные DTO и версии зависимостей
сохранены.

Реальный gate `./gradlew test -PincludeTags=e2e`: **7 тестов прошли, без пропусков**, 7 мин 6 с.
Оба режима ответили на 5 golden-вопросов каждый; прежний weak-evidence сценарий сохранил `expandSearch`.
Новые сценарии используют настоящий `ConversationStore` и production Embabel:

- После «Where are service secrets stored?» вопрос «How often are they rotated?» превратился в
  «How often are service secrets rotated in HashiCorp Vault under `secret/<service>/<environment>`?»;
  ответ содержит ninety/90 days и цитату из deployment-guide. Следующий вопрос об `Idempotency-Key`
  остался новым предметом разговора и получил цитату из api-reference.
- После «Расскажи про сервис payments.» follow-up «А как его перезапустить?» в SSE превратился в
  «Как перезапустить сервис payments?». Финальный ответ на русском содержит `rollout restart` и
  цитаты из payments-runbook; в потоке присутствует стадия `rewriting`.

`./gradlew bootRun` проверен на порту 18080 с временным data-dir и in-memory индексом; модель читалась
из штатного каталога. Discovery нашёл `qwen3:14b`, `/actuator/health` вернул **UP** для приложения,
Ollama, embedding и Lucene. Проверочный процесс остановлен; пользовательское хранилище не менялось.

## 2026-09-08 — Phase 9d, `decomposeQuestion` и `compareSources`

Две ветки детерминированного пути: многосоставный вопрос ищется по частям, а сравнительный вопрос над
несколькими документами получает разбор источников перед составлением ответа. Обе управляются условиями
GOAP, обе best-effort и выполняются максимум один раз на вопрос.

**Набор:** `questions-multipart.json` — 12 вопросов, каждый размечен по частям (22 отвечаемых части и
2 части, на которые корпус ответа не даёт). Покрытие считается по частям: именно часть теряется, когда
подвопросы делят один запрос. Корпус прежний: 5 документов, 25 чанков, chunk/overlap = 800/100,
EmbeddingGemma ONNX, HYBRID, evidence budget = 6000, `qwen3:14b` при temperature = 0. В eval исполняется
production-код (эвристика, standing instructions, `SubQuestionSearch`, слияние RRF); заменён только
транспорт Embabel. Замер сделан при двух бюджетах: production `top-k=8` и намеренно тесный `top-k=3`,
чтобы части конкурировали за бюджет.

| Набор | top-k | Ветка | Сработала | Покрытие частей (в бюджете) | Recall@5 по частям | Вопросы покрыты целиком | p50 |
|---|---:|---|---:|---:|---:|---:|---:|
| multipart | 8 | baseline | 0/12 | 1.000 | 1.000 | 1.000 | 36 мс |
| multipart | 8 | decomposed | 12/12 | 1.000 | 1.000 | 1.000 | 2574 мс |
| multipart | 3 | baseline | 0/12 | 0.955 | 0.955 | 0.917 | 29 мс |
| multipart | 3 | decomposed | 12/12 | 0.955 | 0.955 | 0.917 | 76 мс |
| golden | 8 | baseline | 0/38 | 1.000 | 1.000 | 1.000 | 23 мс |
| golden | 8 | decomposed | 3/38 | 1.000 | 1.000 | 1.000 | 23 мс |

Вывод: на этом корпусе ветка не улучшила покрытие. При `top-k=8` одного запроса хватает для всех
отвечаемых частей. При `top-k=3` обе ветки одинаково покрывают 21 из 22 частей (95.5 %) и 11 из 12
вопросов целиком: decomposition не восстановил потерянную часть. Деградации нет ни на
multipart-, ни на golden-наборе (эвристика срабатывает на 3 из 38 golden-вопросов и не меняет их
результат), цена — один вызов модели ~2.5 с на сработавший вопрос. Механика при этом работает: в e2e
пассаж про canary поднялся с ранга 6 на ранг 4, потому что часть про canary получила собственный проход.

`compareSources` не меняет retrieval вовсе — он меняет prompt ответа, — поэтому в retrieval-метриках его
эффекта нет по построению. Он проверяется e2e-сравнением.

**A/B на реальном стеке** (`ChatE2eTest` с включёнными ветками против `ChatBranchesOffE2eTest` с
выключенными; одни и те же вопросы, `qwen3:14b`, EmbeddingGemma, 5 документов):

| Вопрос | Ветки выключены | Ветки включены |
|---|---|---|
| «How do I restart the payments service and how much traffic does the canary get?» | GROUNDED, 21.7 / 7.0 с, обе части отвечены, пассаж про canary — `[6]` | GROUNDED, 17.0 / 18.4 с, разбит на 2 подвопроса, обе части отвечены, пассаж про canary — `[4]` |
| «What is the difference between rolling back a payments release by hand and the rollback an aborted canary does?» | GROUNDED, 19.1 / 9.0 с: команда отката и «rolls back on its own … SEV-3» | GROUNDED, 77.3 / 59.8 с: та же пара плюс пороги прерывания canary (0.5 п.п. / +20 % p95), обратная совместимость миграций и требование записать релиз в `#payments-releases` |

(Два числа — два прогона, холодный и прогретый; полное время ответа между прогонами разбросано сильно,
поэтому сравнивать стоит порядок величины, а не десятые доли.)

Ответы по обеим частям совпадают по существу с базовыми: на этом корпусе разбор вопроса меняет только
порядок пассажей (canary поднялся с `[6]` на `[4]`) и добавляет ~2.5 с на вызов разбора. Сравнение
источников даёт заметно более подробный ответ с обеими сторонами, но стоит локальной 14B-модели в
несколько раз большего времени (вызов сравнения плюс более длинный ответ), а в этом корпусе нет двух
документов, которые действительно противоречат друг другу — ради чего ветка и нужна.

**Решение по дефолтам:** обе ветки выключены (`chatbot.chat.decompose.enabled: false`,
`chatbot.chat.compare-sources.enabled: false`) — тем же правилом, что и `expand-neighbours: 0`: реализовано,
измерено, включается там, где корпус даёт повод. `decompose` — для корпусов, где части вопроса вытесняют
друг друга из бюджета; `compare-sources` — для пересекающейся и противоречивой документации, где задержка
ответа не критична. Тесты включают обе ветки явно.

**Проверки.** `./gradlew ragEval --tests '*decompositionCoversMorePartsWithoutCostingTheGoldenSet'` —
отчёт `build/reports/rag-eval/decompose-question.json`. Hermetic gate `./gradlew clean build`:
**250 backend-тестов и 14 frontend-тестов**, без ошибок и пропусков; покрыты выбор ветки по условию,
слияние проходов, отбрасывание ссылок вне показанных пассажей, пустой/сломанный ответ модели, отказ
поиска, отмена в обеих ветках и отсутствие вызовов модели на обычном вопросе. Реальный gate
`./gradlew test -PincludeTags=e2e`: **11 тестов, 9 мин 45 с, без ошибок и пропусков** — прежние
сценарии Phase 5/9a/9b/9c, два новых сценария 9d и baseline-прогон с выключенными ветками.

INV-01/03/08: обе ветки ходят в индекс только через `Retriever`/`RetrievalService`, модель здесь пишет
поисковый текст и разбор уже показанных пассажей, а не evidence; ссылки разбора вне показанных пассажей
отбрасываются, цитаты по-прежнему проверяются только по evidence; write-tools и approval-границы не
затрагиваются, оба действия помечены read-only. Публичные DTO расширены одним необязательным полем
`RetrievalResult.decomposition` (diagnostics), версии зависимостей не менялись.

## 2026-09-09 — Phase 9c follow-up: инструменты уровня документа (listSections / readSection)

Модель в agentic-ветке получила два инструмента поверх прежних четырёх. Писать их не пришлось: Embabel
1.5.1 объявляет `SectionReader` и строит из него `SectionReadingTools`, если переданный `SearchOperations`
его реализует, а `LuceneSearchOperations` 1.5.1 — не реализует (проверено `javap`: только
`CoreSearchOperations, ResultExpander`). Оглавление собирает `SectionCatalog` из provenance-метаданных
чанков, `SectionReader` висит на per-request `ScopedSearchOperations` (она же применяет `documentIds`
запроса к секционным инструментам, которые Embabel строит без metadataFilter, и ведёт учёт того, какими
семействами инструментов модель реально пользовалась).

Что дал корпус при сборке оглавления: чанкер пакует несколько коротких заголовков в один чанк, и
`ProvenanceChunkTransformer` записывает их списком (`Restart, Rollback`), а не иерархией. Такой чанк
числится под каждым из заголовков — иначе оглавление показывало бы швы чанкера вместо разделов
документа, а `readSection("Rollback")` не находил бы ничего. Проверено и то, что после перезапуска
стора `chunk.structure.rootDocumentTitle` сохраняется: именно по нему Embabel замечает, что заголовок
встречается в двух документах, и просит уточнить документ (`SectionCatalogTest`).

Hermetic gate `./gradlew clean build` — зелёный. `./gradlew ragEval`: Recall@5 = 1.0, MRR = 0.974 на
golden-наборе, как и до изменения (детерминированный путь не тронут).

Реальный стек (`qwen3:14b`, Ollama, 2026-09-09) — **главный результат отрицательный, и он не про эти
инструменты**: модель отдаёт вызов инструмента текстом вместо tool-канала. Причина разобрана ниже.

| Проверка | Что сделала модель | Итог |
|---|---|---|
| e2e `agenticMode…`, ветка с изменением (2 прогона) | Q1 `vectorSearch` → 5 чанков, цитата; Q2 ответ по seed декомпозиции; Q3 выдала вызов `knowledge_base_textSearch` **текстом** | падение на Q3: `InvalidLlmReturnFormatException` (текст вызова биндится в `AgenticDraft`) |
| e2e `agenticMode…`, baseline `31a82c5` (2 прогона) | 0 вызовов инструментов на Q1 | падение на Q1: нет цитат |
| Живая сессия, «какие документы в базе» | не вызвала `listSections`, а **написала о нём в ответе** | `INSUFFICIENT_EVIDENCE`, ответ про «technical specifications, user manuals» не подтверждён — guard сработал |
| Живая сессия, «в каком документе про инциденты» | выдала вызов `knowledge_base_listSections` текстом | 500, тот же биндинг |
| Живая сессия, «перечисли severity levels с целевым временем» | `vectorSearch`, 5 чанков | `GROUNDED`, полный список SEV-1…SEV-4 с цитатой |

### Причина найдена 2026-09-09: конфликт structured output и tool-calling

Первая версия этой записи винила «окружение»; это оказалось неверно, и вот что показал перехват трафика
между приложением и Ollama (прокси на `embabel.agent.platform.models.ollama.base-url`).

Запрос приложения корректен: все шесть инструментов переданы, `format` не выставлен, `think: false`,
prompt_eval ≈ 1790 токенов при окне модели 40960. Ответ Ollama: `tool_calls = null`, а сам вызов лежит в
`content` строкой `{"name": "knowledge_base_listSections", "arguments": {…}}`. Значит вызов ломает не
наша обвязка и не размер контекста, а промпт.

Виновата строка, которую Spring AI добавляет к structured output: **«Do not include any explanations, only
provide a RFC8259 compliant JSON response following this format without deviation.»** Модель понимает её
буквально: раз отвечать можно только JSON-ом, то и вызов инструмента она пишет JSON-ом в ответ, вместо
того чтобы воспользоваться tool-каналом. Дальше Embabel биндит этот текст в `AgenticDraft`, получает
`MismatchedInputException` (`evidenceSufficient` = null), повторяет дважды и падает — 500 на `/api/chat`.

Бисекция на реальном захваченном запросе (temperature 0.1, повторяется устойчиво):

| Вариант запроса | Что вернула модель |
|---|---|
| ровно то, что шлёт приложение | вызов инструмента **текстом** |
| минус строка про RFC8259 и «no explanations» | обычный ответ, вызова нет |
| минус весь JSON-блок | **корректный `tool_calls`** |
| всё как есть, но только четыре прежних инструмента | инструменты не вызваны, ответ выдуман |

Последняя строка объясняет и поведение baseline-коммита: там та же причина, только модель не пыталась
позвать инструмент, а сразу сочиняла ответ. То есть секционные инструменты ничего не сломали — они лишь
сделали сбой заметнее, потому что на вопрос о составе базы у модели теперь есть точно подходящий
инструмент, и она за него хватается.

Почему у пользователя тот же вопрос отработал штатно: сбой зависит от формулировки, а не случаен. Там,
где модель уверенно выбирает инструмент, она использует tool-канал (так прошли `vectorSearch` в e2e Q1 и
`listSections` на живом корпусе из двух документов), а на пограничных формулировках срывается в текст.

Проверенное лечение (прогнано на реальной модели с реальным промптом): развести шаги — ход исследования с
инструментами и **без** требования JSON, затем отдельный вызов за структурой **без** инструментов. Шаг 1
дал корректный `tool_calls`, шаг 2 после результата инструмента — текстовый ответ, шаг 3 — валидный
`AgenticDraft`. Цена — один дополнительный вызов модели на agentic-вопрос; детерминированная ветка живёт
в такой же форме (retrieve → draft). Пока не сделано.

Выводы: (1) падение e2e не вызвано этими инструментами; (2) замерить «четыре инструмента против шести»
корректно нельзя, пока держится этот конфликт, поэтому дефолт `chatbot.chat.section-tools.enabled: true`
остаётся предварительным; (3) проверка самих инструментов сделана на моках: `SectionToolsChatTest`
(оглавление, чтение раздела целиком с цитатой, scope запроса, узость правила корпусного ответа) и
`SectionCatalogTest`.

INV-01/02/03: инструменты read-only и идут через тот же read-lock стора; результаты `readSection`
попадают в `EvidenceCollector` штатным `ResultsListener` (score 1.0), поэтому цитаты проверяются как
раньше. Ответ о составе базы публикуется без цитат со статусом `PARTIAL` только если модель ничего, кроме
оглавления, не вызывала: поискать, ничего не найти и всё равно ответить — по-прежнему
`INSUFFICIENT_EVIDENCE`. Публичные DTO не менялись, новых значений `Grounding` нет.

## Gemma 4 12B против Qwen3 14B на живом стеке (2026-09-09)

Модель поставлена как `gemma4:12b` (Ollama 0.33.3, Q4_K_M, 11.9B, 7.6 GB, окно 262144, слой
`mmproj-gemma-4-12B-it-bf16.gguf` 175 MB). Ollama объявляет `completion, vision, audio, tools, thinking`
и собственные `renderer`/`parser` под gemma4, то есть tool-протокол и thinking разбирает сам рантайм.
Оба прогона — одна машина (M1 Pro 32 GB), один день, одни и те же e2e-вопросы; e2e-набор больше не прибит
к одной модели, её задаёт `-Pe2e.llm`, а `-Pe2e.verbose` печатает лог приложения во время прогона.

### Скорость и след в памяти

| | qwen3:14b | gemma4:12b |
|---|---:|---:|
| decode | 13.0 tok/s | **15.2 tok/s** |
| prefill | 97 tok/s | 104–111 tok/s |
| резидентно в Ollama | 14 GB | **8.4 GB** |

### e2e, 12 тестов

| Тест | qwen3:14b | gemma4:12b |
|---|---|---|
| `agenticModeAnswersGoldenQuestionsWithCitations` | **упал** (`AgenticDraft`: `Cannot map null into boolean`) | **прошёл** |
| `goldenQuestionsGetGroundedAnswersWithCitations` (DETERMINISTIC) | прошёл | **упал** (пустой `content`) |
| `followupsUseHistoryWithoutPullingANewTopicBackToTheOldOne` | прошёл | **упал** (пустой `content`) |
| `aQuestionThatComparesTwoDocumentsKeepsBothSidesInTheAnswer` | прошёл | упал: ответ верный и с двумя цитатами, но без команды `deploy.sh --rollback`, которую требует ассерт |
| `explicitDeveloperIsAnsweredAndCitedAlongsideTheContextLength` | прошёл | упал только на `decomposition() != null`: содержательные ассерты прошли, но модель не сочла вопрос составным |
| остальные семь | прошли | прошли |

Итог: gemma4 8/12, qwen3 11/12. Прогон qwen3 был убит нехваткой памяти на последнем тесте, поэтому его
цифра — по тем тестам, что успели отработать; ни один из них, кроме агентного, не упал.

Главное: **ветки поменялись местами**. Конфликт со строкой Spring AI про RFC8259, из-за которого qwen3
пишет вызов инструмента текстом, у gemma4 не воспроизводится — агентная ветка на ней впервые проходит
целиком, 5/5 GROUNDED с цитатами, 1–3 поиска на вопрос, 30–53 с. Зато детерминированная ветка на gemma4
стабильно ломается.

### Дефект: пустой ответ в детерминированной ветке — причина найдена 2026-09-10

Первая версия этой записи говорила, что модель «отвечает быстро и пусто» и причина не найдена. Пусто она
не отвечала ни разу: **`draftAnswer` получал полный корректный ответ в Markdown, а пустым его делал сам
Embabel.**

Что видно в логе прогона (`-Pe2e.verbose`) на каждой из шести попыток:

```
ERROR FilteringJacksonOutputConverter - Could not parse ...: "To restart the `payments-api` service,
  follow these steps: 1. **Check current health**: Run `kubectl get pods -n payments` [1]. ..."
ERROR FilteringJacksonOutputConverter - Could not parse ...: ""
WARN  ExceptionWrappingConverter - Error MismatchedInputException: No content to map due to end-of-input
```

Две попытки разбора подряд: первая — по настоящему ответу модели (856 символов, верные команды, маркер
`[1]`), вторая — по пустой строке. Между ними стоит `SuppressThinkingConverter`: он пробует разобрать
текст, а когда не выходит, ищет в нём блок рассуждений тремя предикатами. Один из них, `FindPrefixThinkBlock`,
— это регулярное выражение `[^{]*`, то есть «всё до первой `{`». В прозе фигурной скобки нет вообще, поэтому
под «блок рассуждений» подходит **весь ответ**, он вырезается целиком, и Jackson получает `""`. Сообщение
`No content to map due to end-of-input` описывает эту пустую строку, а не ответ модели — оно и увело
диагностику в сторону.

То есть настоящий дефект другой: **gemma4 на части вопросов пишет ответ прозой там, где structured output
просит JSON.** Прямые пробники по Ollama (23 прогона, таблица ниже) этого не ловили именно потому, что
разбирали ответ сами и не проходили через конвертеры Embabel; проверять надо было не «пусто ли», а
«JSON ли». Отвергнутые гипотезы остаются отвергнутыми и здесь приведены как есть:

| Гипотеза | Проверка | Итог |
|---|---|---|
| рассуждения съедают вывод | 9 прогонов: `think` unset / false / true | 9/9 валидный JSON |
| схема в системном сообщении (как склеивает `buildPromptWithSchema`) | 8 прогонов: схема в system против user | 8/8 валидный JSON |
| пустой список инструментов ломает рендерер gemma4 | 6 прогонов: без `tools` / `tools: []` / один инструмент | 6/6 валидный JSON |

Второй дефект, вскрывшийся на том же прогоне после исправления первого: на вопросе «How do I declare an
incident?» gemma4 отдаёт валидный JSON, но заворачивает каждый номер цитаты в собственный массив —
`"citedEvidence": [[1]]` вместо `[1]`. Jackson: `Cannot deserialize value of type Integer from Array value`.
45 таких попыток за прогон, ответ каждый раз содержательно верный.

**Исправления.** Оба — про чтение ответа, не про доверие к нему: `GroundingVerifier` по-прежнему сверяет
каждый маркер с показанными пассажами, так что ни один из них ничего не публикует на слово модели.

- `ProseAnswerRecovery`: ответ прозой не выбрасывается, а разбирается тем же `StreamedDraftParser`, которым
  живёт streaming-ветка — форма ровно та же, Markdown с маркерами `[n]`. Текст берётся из
  `InvalidLlmReturnFormatException.llmReturn`, куда `ExceptionWrappingConverter` кладёт исходный ответ
  модели, поэтому лишнего вызова модели не нужно. Ответ, который всё-таки пытался быть JSON-ом
  (начинается с `{`, `[` или ```` ``` ````), не восстанавливается: недописанный JSON — не ответ.
- `CitationNumbers`: список цитат читается из любой формы, в которой его пишут модели (`[[1],[2]]`,
  `["1"]`, `1`), а нечисла пропускаются. Схема в промпте не меняется — она по-прежнему просит массив целых
  (проверено тестом), послабление только на чтении.

**Замер, тот же тест и та же модель** (`ChatE2eTest.goldenQuestionsGetGroundedAnswersWithCitations`,
`-Pe2e.llm=gemma4:12b`):

| | до | после |
|---|---|---|
| Итог | **FAILED** на первом же вопросе | **BUILD SUCCESSFUL**, 5/5 GROUNDED |
| Время | 6 мин 1 с | **1 мин 32 с** |
| Генераций на Q1 | 10 (2 биндинга × 3 действия × 2 конвертера), все выброшены | 1, ответ сохранён |
| Q1 «restart the payments service» | — | GROUNDED, 46.4 с, 1 цитата (ответ прозой, восстановлен) |
| Q2 «secrets ... rotated» | — | GROUNDED, 10.1 с, 1 цитата |
| Q3 «header prevents duplicate orders» | — | GROUNDED, 6.7 с, 1 цитата |
| Q4 «on-call respond to a page» | — | GROUNDED, 5.5 с, 1 цитата |
| Q5 «declare an incident» | — | GROUNDED, 11.8 с, 1 цитата (`[[1]]`, прочитан) |

Проза встречается не на всех вопросах: из пяти golden-вопросов сорвался один, а два вопроса того же дня на
живом стеке (RU и EN, non-streaming, корпус GLM/kimi) вернули JSON штатно. Похоже, срывает на вопросах,
просящих пошаговую инструкцию, — то есть там же, где модель охотнее всего уходит в «полезный ассистент с
Markdown». Отдельной калибровки это не требует: обе формы теперь читаются.

Почему дефект не виден из UI: галочка `stream` уводит детерминированную ветку в `generateStream()`, где
structured output не используется вовсе и конвертеров Embabel в цепочке нет (`draft-answer-stream` в
`chatbot.llm`). Ломается только non-streaming путь.

Остальные structured-вызовы детерминированной ветки (`decomposeQuestion`, `expandSearch`, `compareSources`,
переписывание с историей) не трогали: они best-effort, при сбое ветка просто пропускается, а проза вместо
структуры им бесполезна — им нужны поля, а не текст.

Побочно: `OllamaOptionsConverter.toThinkOption` шлёт `ThinkBoolean.DISABLED`, когда в `LlmOptions` нет
`Thinking` — а у нас везде `withDefaultLlm()`. То есть **thinking у gemma4 выключен**. Цена включения
измерена: 822–1014 токенов против 134–139 на одном промпте, ~7x.

### Мультимодальность: путь уже есть

Проверено по байткоду, а не по документации: `PromptRunner.withImage(AgentImage)` / `withImages(...)` есть
в Embabel 1.5.1 и вызываются из Java (`AgentImage.fromPath`, `AgentImage.fromBytes`);
`MessageConvertersKt.toSpringAiMessage` собирает из `MediaPart` спринговый `Media` на `UserMessage`;
`OllamaChatModel.ollamaChatRequest` кладёт его в поле `images` запроса Ollama base64-строками. Дыр в
цепочке нет. Аудио так не поедет: Spring AI Ollama маппит только изображения.

Зрение проверено на отрисованном скриншоте-дашборде 900×520: прочитаны все три строки инцидентов
(id, заголовок, severity, владелец, время), три числа с карточек и команда
`kubectl rollout undo deployment/payments -n prod` — дословно, без ошибок. 263 токена префилла, 11.8 с.

Отдельно tool-протокол, 9 прогонов на каждую модель (три вопроса × три формы промпта): gemma4 9/9
корректных `tool_calls`, включая форму со строкой RFC8259; qwen3 8/9 — на одном вопросе с этой строкой
ответила выдуманным JSON вообще без вызова инструментов.

## 2026-09-10 — Живой дефект: агентная ветка отвечает, ничего не искав

Воспроизведено на живом стеке (`gemma4:12b`, Ollama, корпус GLM-5.3 + kimi-k3, режим AGENTIC,
streaming). Сценарий из UI пользователя воспроизводится 2/2:

| Ход | Вопрос | Что сделала модель | Итог |
|---|---|---|---|
| 1 | «Какие документы у тебя в базе знаний?» | только `listSections` | `PARTIAL`, корректный перечень, 42 с |
| 2 | «Расскажи про GLM-5.3» | **ни одного вызова инструмента** | `INSUFFICIENT_EVIDENCE`, ответ заменён на «Не удалось подтвердить ответ ссылками…», 154 с |

Контроль, тот же вопрос в **новом** разговоре (истории нет): модель пошла в инструменты
(`search 1`, `search 2`, по 5 пассажей). Тот же вопрос в DETERMINISTIC-ветке: 8 пассажей,
maxCosine 0.607, `evidenceSufficient=true`, содержательный ответ с 7 цитатами. То есть корпус на
вопрос отвечает, а агентная ветка его теряет.

Диагностика — по `/api/diagnostics/retrieval` и `/actuator/metrics`, без чтения логов приложения:
у всех трёх живых запросов `candidates = 0`. Инструменты поиска Embabel зовут `ResultsListener`
**всегда**, в том числе на пустом результате (`VectorSearchTools.search`, `SectionReadingTools.readSection`
— проверено по декомпилированному 1.5.1), поэтому пустой `EvidenceCollector` при `candidates = 0`
означает ровно одно: инструменты не вызывались вовсе.

Механизм: на втором ходе модель читает в истории **собственный** предыдущий ответ — перечень
документов с разделами — и считает, что уже знает базу. Дальше срабатывает guard INV-03: цитировать
нечего, ответ снимается. Формально верно, по сути — запрос выброшен целиком, и сообщение врёт о
причине (дело не в цитатах, а в том, что поиска не было).

**Исправлено.**

- `AgenticResearcher`: если модель не тронула базу знаний ни одним инструментом
  (`ScopedSearchOperations.usedNothing()`, при выключенных section-tools — пустой список шагов
  коллектора) и это не корпусный ответ по оглавлению, вопрос ищется детерминированно через
  `Retriever` (INV-01), и ответ переписывается по найденным пассажам уже существующей repair-веткой.
  Поиск, вернувший пусто, — это результат, а не пропуск: он по-прежнему остаётся
  `INSUFFICIENT_EVIDENCE` и второго захода не получает.
- Сообщение при полном отсутствии пассажей — «В базе знаний нет ничего по этому вопросу»
  (`AnswerLanguages.noEvidenceAnswer`), как в детерминированной ветке, вместо жалобы на цитаты.
  Модель, которая сама честно сказала «не нашёл», сохраняет свою формулировку.
- `InvalidLlmReturnFormatException` на `creating(AgenticDraft.class)` больше не превращается в 500:
  проза вместо JSON здесь невосстановима (её ссылки на chunkId имеют смысл только рядом с выводом
  инструментов), но evidence tool-loop уже собран, поэтому черновик отбрасывается и ответ пишется по
  пассажам. Это та же болезнь gemma4, что закрыта в детерминированной ветке `ProseAnswerRecovery`.
- В `agentic-research.jinja` добавлена строка: история — не evidence, искать нужно на каждый вопрос.

Проверка: `./gradlew clean build` — 293 теста зелёные. Новые/изменённые тесты в
`AgenticChatControllerTest`: `aQuestionTheModelNeverSearchedForIsRetrievedDeterministicallyInstead`,
`searchingAndFindingNothingStaysInsufficientEvidence`,
`aDraftThatDoesNotBindIsAnsweredFromTheEvidenceItAlreadyCollected`; `aConfidentAnswerWithoutAnySearchIsNotPublished`
и `ConversationRewriteChatTest.agenticBranchReceivesPreparedHintButCannotCiteItAsEvidence` теперь
утверждают новый контракт: выдуманный ответ по-прежнему не публикуется, но запрос не теряется.

### Замечено на том же прогоне, не исправлено

(Исправлено 2026-09-10, см. запись ниже.)

- **10-минутный `STREAM_TIMEOUT` убивает агентный запрос молча.** Контрольный прогон (новый разговор,
  AGENTIC) шёл 10 мин 1 с и закрылся без события `final` и без `error`: клиент не получает ничего.
  Внутри — два хода модели по ~3 мин на поиск и повторный запуск действия `researchIteratively`
  после неудачного биндинга. Таймаут отменяет запрос тем же путём, что и обрыв клиента
  (`SseConnections.open(..., cancellation::cancel)`), а `ChatService.stream` на отмене сознательно
  молчит. Для обрыва это правильно, для серверного таймаута — нет: клиент ещё здесь и заслуживает
  `error`.
- **Переписывание вопроса с историей стоило 132 с** на трёхсловном «Расскажи про GLM-5.3»
  (`chatbot.llm{operation=conversation-query-rewrite}`), при 5 с на тех же вопросах раньше. Гейт
  `shouldRewrite` пускает в модель любой короткий вопрос при непустой истории.
- Модель дважды подряд выполнила один и тот же поиск `"GLM-5.3"` — `agentic-max-searches` живёт
  только в тексте промпта, жёсткого предела вызовов нет.

## 2026-09-10 — Живой дефект: «информации нет», когда она есть в базе

Воспроизведено на живом стеке (`gemma4:12b`, корпус GLM-5.3 + kimi-k3, 75 чанков, AGENTIC + stream).
Первый вопрос «Расскажи про GLM» — `GROUNDED`, ответ сам называет контекстное окно GLM-5.3.
Второй — «Какова длинна контекста у GLM и Kimi?» — `INSUFFICIENT_EVIDENCE`: «У модели Kimi K3 длина
контекста составляет 1 млн токенов [1][4][8]. Информация о длине контекста для модели GLM в
предоставленных документах отсутствует.»

Модель не соврала: **в evidence не было ни одного чанка GLM**. Trace живого запроса
(`/api/diagnostics/retrieval`, `a7d7eac1`): 8 хитов из 8 — документ kimi-k3, `maxCosine` 0.46.

### Причина: BM25 ранжирует документы, а не чанки

Замер на том же корпусе через `/api/retrieval/search`, вопрос
«Какова длина контекста у моделей GLM-5.3 и kimi-k3?» (top-20 на фасет):

| режим | что вернулось |
|---|---|
| VECTOR | ранг 1 — искомый чанк GLM (`1M-token context window`, cos 0.4988), в топ-8 обе модели |
| TEXT | **все 20 хитов — kimi-k3**, разброс score 0.278–0.309 |
| HYBRID | ранги 1–8 — kimi-k3; искомый чанк GLM — **ранг 11** |

Отдельный запрос `TEXT: "kimi-k3"` возвращает чанки этого документа подряд с тем же разбросом score,
включая чанк из одного `<img>`-тега: совпадает не содержание чанка, а имя документа, которое в статье
про один продукт встречается почти в каждом чанке. Значит на вопросе, называющем два документа, BM25
даёт не ранжирование чанков, а ранжирование документов — сначала весь kimi-k3, потом весь GLM-5.3.
RRF складывает ранги фасетов на равных, поэтому проигравший документ уезжает вниз на столько позиций,
сколько чанков у победившего, и вылетает за `topK` целиком. Порог достаточности при этом честно
показывает 0.46: evidence «достаточная», просто вся про одну модель из двух.

Это не дефект конкретного корпуса: тот же эффект даст любая пара длинных документов, каждый про свой
продукт, — то есть ровно то, для чего база знаний и нужна.

### Исправление: квота документа в fusion

`chatbot.retrieval.max-document-share` (по умолчанию **0.6**): один документ занимает не больше этой
доли выдачи, пока у других документов есть кандидаты. Всё сверх квоты **понижается, а не выбрасывается**
— если заполнить слоты некем (корпус из одного документа, фильтр `documentIds`, вопрос, на который
действительно отвечает один документ), понижённые хиты возвращаются на свои места и результат тот же,
что был. Порядок оставшихся не меняется: квота решает, что показать, а не в каком порядке читать.
Применяется и к слиянию нескольких проходов (`expandSearch`, `decomposeQuestion`), иначе второй поиск
отменял бы её действие на первом.

**Golden-набор, свип по доле** (`./gradlew ragEval --tests '*hybridRetrievalMeetsRecallTarget'
-Peval.maxDocumentShare=…`, topK 10, 44 вопроса × 3 режима = 132 выдачи):

| доля | квота из 10 | выдач изменилось | HYBRID recall@5 / MRR / nDCG@10 | VECTOR recall@5 / MRR |
|---|---:|---:|---|---|
| 1.0 (было) | 10 | 0 | 1.000 / 0.9737 / 0.9806 | 1.000 / 0.9254 |
| **0.6** | 6 | 0 | 1.000 / 0.9737 / 0.9806 | 1.000 / 0.9254 |
| 0.5 | 5 | 22 | 1.000 / 0.9737 / 0.9806 | 1.000 / 0.9254 |
| 0.4 | 4 | 41 | 1.000 / 0.9737 / 0.9806 | 1.000 / 0.9254 |
| 0.3 | 3 | 97 | 1.000 / 0.9737 / 0.9806 | 1.000 / 0.9254 |
| 0.2 | 2 | 123 | 1.000 / 0.9737 / 0.9806 | **0.947** / 0.9079 |

`answerCoverage` и `answerInBudget` (`neighbourExpansionTradeOff`) остаются 1.000 при 1.0, 0.6 и 0.5.
На этом корпусе квота начинает срабатывать с 0.5 и ничего не стоит вплоть до 0.3; ломается только
на 0.2, когда одному документу остаётся 2 слота из 10. Дефолт 0.6 при проде `top-k=8` — это 5 слотов
одному документу, ровно то, чего не хватало живому вопросу.

**Проверка на живом корпусе** (та же сборка, тот же индекс, порт 18080, `gemma4:12b`):

| | до | после |
|---|---|---|
| retrieval «…GLM-5.3 и kimi-k3?» | 8/8 kimi | 5 kimi + **3 GLM**, ранг 6 — искомый чанк |
| тот же вопрос словами пользователя («у GLM и Kimi?») | — | 5 kimi + 3 GLM, ранг 6 — искомый чанк |
| второй ход диалога, AGENTIC + stream | `INSUFFICIENT_EVIDENCE`, 48.3 с | **`GROUNDED`, 2 цитаты, 56.5 с** |

Ответ после исправления: «У обеих моделей длина контекста составляет 1 млн токенов… GLM-5.3 [6]…
Kimi K3 [7]» — цитаты из обоих документов.

### Закрыты замечания прошлого прогона

- **Молчаливый `STREAM_TIMEOUT`.** Дедлайн стал своим (`chatbot.chat.stream-timeout`, 10 m): по нему
  в поток уходит событие `error`, и только потом запрос отменяется; контейнеру эмиттер отдаётся на
  30 с длиннее, чтобы его собственный таймаут никогда не срабатывал первым. Обрыв клиента
  по-прежнему молчит — там некому отвечать. Тест `ChatStreamTimeoutTest` с дедлайном 1 с.
- **Цена переписывания вопроса с историей.** Гейт `shouldRewrite` пускал в модель любой короткий
  вопрос при непустой истории — включая «Расскажи про GLM-5.3», где разрешать нечего (132 с на
  занятой машине). Теперь вопрос уходит в модель только если он ссылается назад (анафора) или
  начинается как продолжение («А у Kimi?»); короткий вопрос, который сам называет предмет
  (токен с цифрой, внутренней заглавной или заглавное имя не в начале фразы), ищется как задан.
  Сам вызов ограничен `chatbot.chat.query-rewrite-timeout` (20 с; Embabel может повторить его один
  раз), после чего вопрос ищется в исходном виде — как при любой другой неудаче этой ветки.
  На живом прогоне второго хода вызова переписывания не было вовсе (`chatbot.llm` содержит только
  `research-agentic`), а вопрос всё равно нашёл оба документа.
- **`agentic-max-searches` только в промпте.** Число стало бюджетом на самих инструментах поиска
  (`SearchBudget`): исчерпанный бюджет отвечает моделью читаемой запиской вместо поиска, повтор
  того же запроса выполняется (пассажи нужны для проверки цитат), но тратит бюджет и помечается в
  ответе инструмента. `broadenChunk`, `zoomOut`, `listSections`, `readSection` не считаются — они
  ограничены тем, что модель уже видела. Метрика `chatbot.chat.agentic.search{outcome=ran|repeated|refused}`.

Гейты: `./gradlew clean build` — **313 backend-тестов и 14 frontend-тестов**, без ошибок и пропусков.
`./gradlew ragEval --tests '*hybridRetrievalMeetsRecallTarget'` и `--tests '*neighbourExpansionTradeOff'`
на дефолтной доле 0.6 — прежние цифры. INV-01/03: квота работает внутри fusion, до модели; бюджет
поиска ничего не добавляет в evidence и не меняет проверку цитат; событие таймаута — не ответ.

## 2026-09-11 — Baseline цен стадий перед кешированием (K01)

Первая задача плана кеширования (локальный `cache-plan.md`) K01: свежие цены стадий на текущем стеке, с которыми
будут сравниваться K02 (повтор вопроса из answer cache) и K05 (прирост miss-пути). Прогон:
`./gradlew test -PincludeTags=e2e -Pe2e.llm=gemma4:12b` на рабочем дереве K01, все слои кеша выключены.
Стек: `gemma4:12b` в Ollama, EmbeddingGemma ONNX, индекс in-memory во временном data-dir, M1 Pro 32 GB.

Цены взяты из собственных meters приложения, а не из `ChatTimings`. У агентной ветки `timings.retrievalMs`
в логе покрывает весь tool loop (например, «retrieval 41797 ms» при ответе за 41886 ms), поэтому стадии по
нему не разделить. После каждого теста e2e-класс пишет `build/reports/stage-costs/<class>.json`. Там
`chatbot.chat.request`, `chatbot.ai.operation{operation}` и `chatbot.retrieval.search`; percentiles и max
держатся за весь прогон, а не за двухминутное окно Micrometer. Выборки маленькие: p50 и p95 при n ≤ 8 —
по сути, медиана и максимум.

**Прогон неполный.** Около 17:45, на 14-м ответе, процесс тестов был снят по нехватке памяти на машине.
Прошли `AgenticDecompositionE2eTest` (2 теста), `ChatBranchesOffE2eTest` и 3 метода `ChatE2eTest`:
агентный golden-набор, follow-up с историей, сравнение двух документов. Не успели: детерминированный
golden-набор, `expandSearch`, вопрос из двух частей и русский follow-up по SSE. Поэтому здесь нет
цены `expand-rewrite` и детерминированного ответа по SSE — их даст повтор этих методов.

| Класс | Meter | Labels | n | mean | p50 | p95 | max |
|---|---|---|---:|---:|---:|---:|---:|
| ChatE2eTest | `chatbot.ai.operation` | operation=compare-sources, outcome=success | 1 | 32.2 s | 32.1 s | 32.1 s | 32.2 s |
| ChatE2eTest | `chatbot.ai.operation` | operation=conversation-query-rewrite, outcome=success | 2 | 5.4 s | 5.3 s | 5.6 s | 5.6 s |
| AgenticDecompositionE2eTest | `chatbot.ai.operation` | operation=decompose-question, outcome=fallback | 2 | 10.7 s | 8.1 s | 13.3 s | 13.3 s |
| ChatE2eTest | `chatbot.ai.operation` | operation=decompose-question, outcome=success | 2 | 6.6 s | 6.5 s | 6.7 s | 6.7 s |
| ChatE2eTest | `chatbot.ai.operation` | operation=draft-answer, outcome=fallback | 1 | 19.0 s | 19.0 s | 19.0 s | 19.0 s |
| ChatBranchesOffE2eTest | `chatbot.ai.operation` | operation=draft-answer, outcome=success | 2 | 29.0 s | 27.4 s | 30.7 s | 30.7 s |
| ChatE2eTest | `chatbot.ai.operation` | operation=draft-answer, outcome=success | 2 | 26.1 s | 21.4 s | 30.7 s | 30.7 s |
| AgenticDecompositionE2eTest | `chatbot.ai.operation` | operation=research-agentic, outcome=success | 2 | 35.6 s | 29.4 s | 41.8 s | 41.8 s |
| ChatE2eTest | `chatbot.ai.operation` | operation=research-agentic, outcome=success | 6 | 32.3 s | 27.8 s | 46.3 s | 46.2 s |
| AgenticDecompositionE2eTest | `chatbot.chat.request` | agentic, sync, grounded | 1 | 29.5 s | 29.5 s | 29.5 s | 29.5 s |
| ChatE2eTest | `chatbot.chat.request` | agentic, sync, grounded | 6 | 32.4 s | 27.8 s | 46.3 s | 46.3 s |
| AgenticDecompositionE2eTest | `chatbot.chat.request` | agentic, stream, insufficient_evidence | 1 | 41.9 s | 41.9 s | 41.9 s | 41.9 s |
| ChatBranchesOffE2eTest | `chatbot.chat.request` | deterministic, sync, grounded | 2 | 29.2 s | 27.6 s | 30.8 s | 30.8 s |
| ChatE2eTest | `chatbot.chat.request` | deterministic, sync, grounded | 3 | 40.5 s | 26.9 s | 69.8 s | 69.8 s |
| AgenticDecompositionE2eTest | `chatbot.retrieval.search` | hybrid, success | 2 | 94 ms | 92 ms | 95 ms | 95 ms |
| ChatBranchesOffE2eTest | `chatbot.retrieval.search` | hybrid, success | 2 | 104 ms | 41 ms | 166 ms | 166 ms |
| ChatE2eTest | `chatbot.retrieval.search` | hybrid, success | 8 | 122 ms | 107 ms | 154 ms | 154 ms |

Все `chatbot.chat.request` — `outcome=success`. p95 у `research-agentic` в `ChatE2eTest` на 0.1 s выше
max: это погрешность оценки percentile (3 значащих цифры), а не данные.

Сверка с §2.1 плана кеширования:

- **Retrieval** — 41–166 ms на проход, против p50 27 ms в Phase 4. Здесь meter включает ожидание read lock
  и query embedding на машине, где параллельно отвечает модель. Это 0.1–0.5 % времени ответа, так что
  вывод §2.1 не меняется: кешировать retrieval незачем.
- **Ответ целиком** — 25–46 s в агентной ветке (§2.1: 30–53 s на gemma4) и 25–31 s в детерминированной.
  70 s — ответ, к которому добавился `compare-sources` (32 s).
- **Шаги подготовки вопроса**: conversation rewrite — 5.3–5.6 s (§2.1: ~5 s live). `decompose-question` на
  gemma4 стоит 6.5–6.7 s, а не ~2.5 s, как на qwen3 в eval Phase 9d. Два неудачных разбора русского
  составного вопроса (`fallback`) стоили 8–13 s и ничего не дали. Для K03 это аргумент «за»:
  подготовка вопроса на gemma4 дороже, чем в оценке §2.1.

Упали два теста, оба уже известны по gemma4 (запись 2026-09-09) и с кешем не связаны:

- `explicitDeveloperIsAnsweredAndCitedAlongsideTheContextLength`: ответ GROUNDED с обеими цитатами, но
  `decomposition() == null` — `decompose-question` дважды закончился `fallback`.
- `aQuestionThatComparesTwoDocumentsKeepsBothSidesInTheAnswer`: ответ GROUNDED с двумя цитатами, но без
  `deploy.sh` / `--rollback` / `previous image tag`, которых требует ассерт.

## 2026-09-11 — Answer cache: повтор golden-вопроса (K02)

Gate K02 на реальном стеке: `./gradlew test -PincludeTags=e2e -Pe2e.llm=gemma4:12b --tests '*AnswerCacheE2eTest'`.
Answer cache включён, в индексе один документ eval-корпуса (`payments-runbook`), режим ответа — default
из `application.yaml` (agentic). Вопрос «How do I restart the payments service?» задан трижды в новых
разговорах: sync, sync, SSE. Перед прогоном модель не была загружена в Ollama. Цены — из
`build/reports/stage-costs/AnswerCacheE2eTest.json` и из часов теста.

| Запрос | Откуда ответ | Часы теста | `chatbot.chat.request` | Вызовы модели |
|---|---|---:|---:|---:|
| первый, sync | agent: `research-agentic` 136.3 s, внутри него `repair-agentic-answer` 27.3 s | 136.4 s | 136.4 s | 2 |
| повтор, sync | answer cache | 14 ms | 2.5 ms | 0 |
| повтор, SSE | answer cache | 2 ms | 0.9 ms | 0 |

Оба повтора вернули те же answer, grounding (`GROUNDED`), citations (1) и `retrievalTraceId`, новый
`messageId` и `timings` вида `(0, 0, total)`. Счётчик `chatbot.ai.operation` после первого ответа не
изменился, SSE-повтор — ровно одно событие `final`. Порог gate (быстрее 200 ms) выполнен с запасом на
порядок; разница между часами теста и meter-ом — вызов и маппинг ответа вокруг run.

Наблюдения:

- Первый ответ шёл 136 s против 25–46 s агентной ветки в baseline K01. Первый вызов пришёлся на
  незагруженную модель, и агент дополнительно чинил ответ (`repair-agentic-answer`). На кеш это не влияет:
  цена hit от цены вычисления не зависит, а экономия тем больше, чем дороже ответ.
- `timings.retrievalMs` агентного ответа (109 s) снова покрывает весь tool loop — как отмечено в K01.

**Решение: `chatbot.cache.answer.enabled: true` по умолчанию.** Hit заменяет run в десятки секунд
на миллисекунды. Корректность держат scope (KB revision + pipeline fingerprint) и stale-put guard, а
не TTL. Кешируется только первый ход, а сбой одной генерации (`INSUFFICIENT_EVIDENCE` при достаточной
evidence) не записывается. Цена решения: до K07 нет «сгенерировать заново», и повтор того же вопроса в
течение 24 h возвращает тот же ответ, пока KB не изменится или приложение не перезапустится. Откат —
`chatbot.cache.answer.enabled: false`. Обоснование полностью — в локальном `cache-plan.md`,
«Результат K02».

## 2026-09-17 — Derivation cache (K03)

**Решение: go для opt-in; default остаётся `enabled: false`, `shadow: false`.**
Повторяемые преобразования действительно встречаются даже при включённом answer cache, но текущий
замер подтверждает полезность в специально повторённых диалогах, а не частоту таких повторов в
обычной работе. Для включения по умолчанию данных недостаточно. Откат — оба флага `false`;
для дополнительного замера — только `shadow: true`.

### Shadow и живой стек

Стек: `gemma4:12b`, EmbeddingGemma ONNX, отдельные временные data-dir и in-memory Lucene.
Пользовательский `~/.chatbot` не изменялся. Answer cache включён, answer mode — `DETERMINISTIC`.
Shadow считает `lookup{layer=derivation,result=hit}` как would-hit, хранит только digest и marker,
никогда не выдаёт сохранённый результат. Все четыре операции охвачены parameterized-тестом;
живой сценарий ниже измеряет conversation rewrite, единственную включённую по умолчанию LLM-ветку
подготовки вопроса.

| Сценарий | Derivation miss | would-hit / hit | Вызовы rewrite |
|---|---:|---:|---:|
| E2e: два одинаковых диалога, shadow | 1 | 1 (50%) | 2 |
| Тот же E2e, serving | 1 | 1 (50%) | 1 |
| Ручная API-сессия: три диалога, shadow | 2 | 1 (33.3%) | 3 |

E2e загружает `payments-runbook`, дважды начинает разговор вопросом «How do I restart the payments
service?», затем в обоих разговорах спрашивает «And how do I check that it is healthy?». Первый ответ
второго разговора берётся из answer cache; поэтому текст истории для rewrite совпадает. Последний
follow-up идёт по SSE. В shadow модель вызывается снова; в serving отсутствуют rewrite-вызов и
SSE-стадия `rewriting`, retrieval и генерация нового ответа выполняются. По `chatbot.ai.operation`
rewrite в shadow: 2 вызова, mean 1759.6 ms; в serving: единственный холодный вызов 5063.4 ms.
Это разные прогоны с разной прогретостью модели: разность полных латентностей не используется как
оценка экономии. Дополнительный shadow smoke на `qwen3:14b` также дал 1 would-hit / 1 miss.

Ручной сценарий через `bootRun` на порту 18080, HTTP API и `/actuator/metrics`:

1. «Как перезапустить сервис payments?» → «Как проверить его состояние?».
2. Тот же первый вопрос в новом разговоре → тот же follow-up.
3. «Как откатить релиз payments?» → «Сколько времени это займёт?».

Всего 6 ответов, все `GROUNDED`, с 1–2 citations. Answer lookup: 1 hit, 2 miss, 3 bypass;
derivation: 1 would-hit, 2 miss. Повтор первого вопроса занял 3 ms; shadow-follow-up всё равно
прошёл через модель. `/actuator/health` — `UP`, лог старта обнаружил `gemma4:12b`.
Запущенный для проверки процесс остановлен после сессии.

**Ограничения решения:** выборка мала и намеренно содержит повторы; это не оценка реального hit-rate.
На неповторяющихся вопросах слой не экономит вызовы. Различная история даёт разные ключи, а первый
ход при прежней KB обычно перехватывает answer cache. Польза ожидается при воспроизведении диалогов,
повторных запросах с другими options и после изменений KB. Последний случай подтверждён integration
тестом: новый документ делает answer miss, derivation hit сохраняется, retrieval trace новый.

### Корректность и eval

- Ключи всех четырёх шагов включают точный готовый prompt, standing instructions, operation, LLM,
  temperature и pipeline fingerprint. История участвует через готовый prompt rewrite; KB revision
  отсутствует. Тексты не добавляются в telemetry.
- Repeat каждого шага даёт тот же провалидированный результат без `context.ai()`, новой
  `chatbot.ai.operation` и стадии подготовки; rewrite hit также не увеличивает счётчик попыток rewrite.
  `unchanged` кешируется, fallback, исключения и пустые/непригодные результаты — нет.
- Записи публикуются только после успешного ответа и проверки отмены. Integration-тест отдельно
  проверяет ошибку draft, disconnect и timeout после успешной decomposition; следующий запрос
  снова вызывает модель. Prepared-копия вопроса сохраняет ту же очередь отложенных записей.
- TTL не продлевается на hit, включены ограничения 5000 записей и 16 MB текста. Shadow и serving
  нельзя включить одновременно. Hermetic-профиль явно выключает оба режима.
- `questions-conversation.json`: baseline Recall@5 / MRR / evidence-in-budget = 0.8 / 0.8 / 0.8;
  после rewrite = 1.0 / 1.0 / 1.0; negative sufficiency = 0. На тёплом проходе совпадают effective query
  и все retrieval hits, повторного LLM-вызова нет.
- `questions-hard.json` и golden: REWRITE/HYDE проходят через production expansion service.
  Для каждого пригодного результата проверены тёплые queries, hits и sufficiency против холодного
  прохода, а также отсутствие обращения к модели. Значит, Recall/MRR/coverage и negative sufficiency
  совпадают у cold и warm для одного сэмпла. Пригодность результата не подменяется равенством двух
  независимых стохастических генераций.
- На финальном expansion-прогоне hard Recall@5 и evidence-in-budget = 1.0 у всех стратегий;
  MRR: baseline 0.725, gated REWRITE 0.817 / HYDE 0.767, forced REWRITE 0.9 / HYDE 0.825. Negative sufficiency = 0.75
  даже без expansion: этот известный предел near-topic набора кеш не исправляет и не ухудшает.
  Golden REWRITE дал 1/6 sufficient negatives, HYDE — 0/6. Слой не является фильтром качества поиска.

Команды проверки:

```bash
./gradlew clean build
./gradlew ragEval --tests '*RagEvalTest.conversationRewritingDoesNotDegradeRetrieval' \
  --tests '*RagEvalTest.expandSearchStrategies' -Peval.llm=gemma4:12b -PskipFrontend
./gradlew test -PincludeTags=e2e -Pe2e.llm=gemma4:12b \
  --tests '*DerivationShadowE2eTest' --tests '*DerivationCacheE2eTest' -PskipFrontend
```

Все gate прошли: `clean build` — 462 backend-теста и 14 frontend-тестов, без ошибок;
оба eval — без skips; оба e2e на Gemma — без ошибок. Build также включает architecture/metric-catalog
проверки. Eval-отчёты создаются в `build/reports/rag-eval/`, stage costs — в
`build/reports/stage-costs/Derivation{Shadow,Cache}E2eTest.json` (очищаются следующим `clean`).

## 2026-10-11 — EmbeddingGemma 2 против EmbeddingGemma 300m

Кандидат: Ollama `embeddinggemma-2:latest` (740m, text+vision, MLX runner, `nvfp4`, 768d, контекст 8K),
fingerprint `ollama/embeddinggemma-2/969600645b52/768/gemma-prefix-v1/l2`. Instruction prefixes по model card
те же, что у v1 (`task: search result | query: …` / `title: none | text: …`), `PREFIX_VERSION` не меняется.
Контроль: тот же v1 через Ollama (GGUF), чтобы отделить эффект модели от эффекта backend.
Запуск: `./gradlew ragEval -Peval.embedding=ollama:embeddinggemma-2 [-Peval.sufficientCosine=0.64]`.

### Golden set (800/100, 25 чанков)

| Embedding | HYBRID MRR / nDCG@10 | VECTOR MRR / nDCG@10 | pos min / p10 / медиана cos | neg max cos | зазор |
|---|---|---|---|---|---|
| ONNX `embeddinggemma-300m` | 0.974 / 0.981 | 0.925 / 0.958 | 0.341 / 0.389 / 0.533 | 0.172 | 0.170 |
| Ollama `embeddinggemma:300m` | 0.974 / 0.981 | 0.925 / 0.958 | 0.341 / 0.388 / 0.533 | 0.171 | 0.170 |
| Ollama `embeddinggemma-2` | 0.974 / 0.981 | 0.910 / 0.946 | 0.693 / 0.708 / 0.757 | 0.587 | 0.106 |

Recall@5 = 1.0 везде. GGUF-v1 совпадает с ONNX-v1 до третьего знака: backend на качество не влияет.

**Порог.** Шкала cosine у v2 сдвинута вверх и сжата: все шесть негативов лежат в 0.54–0.59. С порогом
v1 `0.3` все негативы получают `evidenceSufficient=true`, и ассистент перестаёт отвечать «в базе этого нет».
Для v2 принят порог **0.64** (середина зазора). Абсолютный запас ±0.05 против ±0.07/0.09 у v1.

### Hard set (Russian/paraphrased, 10 позитивов + 4 негатива «около темы»; LLM `gemma4:12b`)

| Embedding (порог) | NONE MRR | REWRITE MRR | HYDE MRR | neg sufficient | retrieval p50 |
|---|---|---|---|---|---|
| ONNX v1 (0.3) | 0.725 | 0.817 | 0.767 | 0.75 | 28 ms |
| Ollama v2 (0.64) | 0.720 | 0.800 | 0.800 | 0.75 | 37–42 ms |

Кросс-язычный поиск (RU → EN) у v2 не лучше. Негативы «около темы» пропускают обе модели: это
ограничение одного порога cosine, к модели оно не относится.

### Скорость

Ollama, батч 16 × ~800 символов, M-series GPU: v1 27 чанков/с, v2 19 чанков/с (~1.5× медленнее индексация).
Retrieval p50 на ~10–15 мс выше, чем у in-process ONNX, за счёт HTTP-вызова.

### Решение

Default остаётся ONNX v1. На текстовом английском корпусе v2 не даёт измеримого выигрыша, зато
медленнее, требует reindex и сужает зазор порога. Заявленные сильные стороны v2 (code retrieval +14%,
изображения/PDF-страницы, аудио) наш golden set не покрывает. v2 доступна как профиль
`embeddinggemma2` с откалиброванным порогом. Пересмотреть, когда в корпусе появятся код или
мультимодальные документы. Отдельно стоит померить text-only теги `270m`/`570m`: вероятно, та же
текстовая точность при меньших затратах.

Найденный дефект: `OllamaTextEmbedder` не находил модель, заданную без тега (`embeddinggemma-2`), потому что
Ollama перечисляет её как `embeddinggemma-2:latest`. Исправлено: имя без тега читается как `:latest`.

## 2026-11-24 — Eval 2.0, 18 документов и 224 вопроса (MAX-5)

Новый основной набор: 18 synthetic-документов (RU/EN, два длинных PDF, таблицы, Java/Python/SQL), 224 вопроса,
200 позитивов и 24 негатива. Квоты: 62 multi-chunk (27.7 %; все требуют разные чанки),
12 сравнений двух документов, 17 RU→EN и 12 EN→RU. Все 44 прежних вопроса сохранены как `legacy`.
Набор валидируется через production parser и реальный chunker без модели; отдельные unit-тесты покрывают
multi-relevance nDCG, однократный учёт чанка, split, калибровку и paired comparison.

Первые 160 вопросов (136 позитивов) дали inconclusive CI по ranking. Набор расширен 64 вопросами о ранее
не покрытых фактах, а не перефразировками; после изменения stratified split весь sweep повторён. Split seed
20261123, ranking ниже — полный набор, выбор chunking — только calibration-часть.

### Исправления после review

Независимый review нашёл ошибки, которые меняли выводы, поэтому все таблицы ниже пересняты на одном коммите:

- nDCG@10 мог превышать 1: каждый чанк с повторённой фразой цели (например, `HOLD-42` трижды в
  billing-operations) добавлял DCG, а ideal DCG учитывал цель один раз. Теперь каждый размеченный фрагмент
  засчитывается не больше одного раза. Прежний вывод «мелкие чанки дают более высокий nDCG» (0.907 у 500)
  был артефактом: исправленный nDCG у 500/800/1200 — 0.797 / 0.798 / 0.812.
- Порог sufficiency калибровался по top cosine поиска top-10, а production сравнивает порог с top-k 8; от top-k
  зависят кандидаты и fused hits. Теперь top cosine и sufficiency берутся из поиска на production top-k.
- Negative sufficiency в парном сравнении включала негативы calibration-части, на которых подобран порог.
  Теперь threshold-зависимые метрики сравниваются только на validation (12 негативов, 99 позитивов).
- Добавлены покрытие multi-chunk фрагментов на production top-k в пределах evidence budget (6000 символов),
  диагностика positive sufficiency и threshold-free AUC по top cosine; скрипт берёт полярность вопроса из флага
  `negative` отчёта, а не из категорий.

Прежние строки 500/800 не воспроизводятся текущими кодом и набором даже в метриках, которых исправления не
касаются; вероятно, они сняты до финальных правок набора. Повторный прогон 800 совпал с первым по каждому
вопросу и полю, так что eval детерминирован.

### Chunking, ONNX v1, overlap 100

Calibration-часть (101 позитив, 31 multi-chunk):

| chunk | чанков | multi fragment / full@5 | multi fragment / full в budget | Recall@5 / MRR / nDCG@10 |
|---:|---:|---:|---:|---:|
| 500 | 133 | 0.661 / 0.387 | 0.726 / 0.484 | 0.861 / 0.780 / 0.765 |
| **800** | **71** | 0.710 / 0.452 | **0.774 / 0.548** | 0.881 / 0.762 / 0.765 |
| 1200 | 49 | **0.726 / 0.484** | 0.726 / 0.484 | **0.921 / 0.778 / 0.781** |

Полный набор (200 позитивов, 62 multi-chunk):

| chunk | multi fragment / full@5 | multi fragment / full в budget | Recall@5 / MRR / nDCG@10 |
|---:|---:|---:|---:|
| 500 | 0.669 / 0.387 | 0.734 / 0.500 | 0.910 / 0.825 / 0.797 |
| **800** | 0.694 / 0.403 | **0.782 / 0.565** | 0.920 / 0.808 / 0.798 |
| 1200 | **0.750 / 0.516** | 0.750 / 0.516 | **0.945 / 0.820 / 0.812** |

По заранее заданному приоритету (multi-chunk fragment Recall@5) выигрывает 1200. Но в prompt идут hits
production top-k 8 в пределах budget 6000 символов: при 800 средний чанк около 640 символов и в budget
помещаются почти все hits, а более длинные чанки 1200 budget обрезает раньше. В пределах budget больше
фрагментов видит модель при 800. Разницы малы (3–7 фрагментов из 62–124) и указывают в разные стороны, поэтому maintainer
оставил действующий default **800/100**: изменение manifest и принудительный reindex такими данными не
оправданы. Это отклонение от критерия спецификации записано в ней же.

### Sufficiency threshold

Порог выбран по calibration midpoints с максимумом Youden J, затем применён к validation. Это не фильтр,
гарантирующий ноль ошибок: близкие негативы пересекаются с позитивами по cosine.

| Embedding | threshold | calibration TPR / FPR | validation TPR / FPR | validation TP / FP / FN / TN | полный sufficient pos / neg |
|---|---:|---:|---:|---:|---:|
| ONNX v1 | 0.2830873131752014 | 0.990 / 0.500 | 1.000 / 0.667 | 99 / 8 / 0 / 4 | 0.995 / 0.583 |
| Ollama v2, правило | 0.7258617877960205 | 0.713 / 0.083 | 0.707 / 0.000 | 70 / 0 / 29 / 12 | 0.710 / 0.042 |
| **Ollama v2, профиль** | **0.689956545829773** | 0.941 / 0.417 | 0.949 / 0.250 | 94 / 3 / 5 / 9 | 0.945 / 0.333 |

Порог v1 записан в `chatbot.retrieval.sufficient-cosine`. Для v2 правило дало 0.726, но при нём v2 отвечает
INSUFFICIENT_EVIDENCE примерно на 29 % отвечаемых вопросов. Выбор к тому же неустойчив: в calibration-части 12
негативов, и на validation порог 0.70 даёт больший J (0.753 против 0.707). Maintainer оставил в профиле
`embeddinggemma2` прежнее значение 0.69. У v1 нет FN, но высокий FPR на near-topic негативах; один cosine
threshold не является надёжным near-topic фильтром. Для production остаётся v1.

### Парное сравнение v1 и v2

Одинаковые 800/100, вопросы и retrieval; различаются embedding и порог (v1 0.283, v2 0.69). 10 000 paired
bootstrap resamples, seed 20261123, percentile 95% CI для `v2 - v1`. Границы эквивалентности ±0.02 заданы до
запуска. Sufficiency — только validation split.

| Метрика | N | Δ v2−v1 | 95% CI | Итог |
|---|---:|---:|---:|---|
| Recall@5 | 200 | +0.0100 | [-0.0150, +0.0350] | inconclusive |
| MRR | 200 | +0.0169 | [-0.0101, +0.0452] | inconclusive |
| nDCG@10 | 200 | +0.0099 | [-0.0089, +0.0297] | inconclusive |
| Negative sufficiency | 12 | -0.4167 | [-0.6667, -0.1667] | **different** |

Диагностики (не входят в verdict):

| Метрика | N | Δ v2−v1 | 95% CI | Итог |
|---|---:|---:|---:|---|
| Positive sufficiency | 99 | -0.0505 | [-0.1010, -0.0101] | different |
| AUC top cosine, позитивы против негативов | 224 | +0.0840 | [+0.0281, +0.1497] | different |

AUC: v1 0.840, v2 0.924.

Итог: модели **различимы по negative sufficiency**, ranking-метрики inconclusive. Threshold-free AUC тоже выше у
v2, то есть разница не сводится к выбору порогов: top cosine v2 лучше отделяет отвечаемые вопросы от
неотвечаемых. Цена при пороге 0.69 — около 5 % отвечаемых вопросов, помеченных недостаточными. Maintainer
подтвердил использование negative sufficiency из буквального acceptance MAX-5, без объявления общего
ranking-паритета.

Ограничения результата:

- Язык смешан с полярностью: 17 из 18 near-topic негативов русские, а среди позитивов русских 40 из 200.
  Negative sufficiency и AUC частично измеряют кросс-языковое поведение моделей; для чистого вывода нужны
  английские near-topic негативы.
- 12 validation-негативов дают широкий CI, а Youden J на 12 calibration-негативах неустойчив.
- Код-fixtures (`.java`, `.py`, `.sql`) индексируются как `text/plain`, хотя upload сейчас принимает только
  md/txt/html/pdf/docx; вопросы по коду описывают путь, недоступный пользователю без переименования файла.

Команды основных прогонов:

```bash
for c in 500 800 1200; do
  ./gradlew ragEval --tests '*RagEvalTest.hybridRetrievalMeetsRecallTarget' \
    -Peval.chunkSize=$c -Peval.overlap=100 -PskipFrontend
done
./gradlew ragEval --tests '*RagEvalTest.hybridRetrievalMeetsRecallTarget' \
  -Peval.chunkSize=800 -Peval.overlap=100 -Peval.sufficientCosine=0.2830873131752014 -PskipFrontend
./gradlew ragEval --tests '*RagEvalTest.hybridRetrievalMeetsRecallTarget' \
  -Peval.chunkSize=800 -Peval.overlap=100 -Peval.embedding=ollama:embeddinggemma-2 \
  -Peval.sufficientCosine=0.689956545829773 -PskipFrontend
uv run scripts/compare_rag_eval.py build/reports/rag-eval/eval-20261124-022028-c800-o100.json \
  build/reports/rag-eval/eval-20261124-023602-c800-o100.json
```

Внутренний `totalMs` округлён до целых миллисекунд и на этом локальном корпусе даёт p50/p95 = 0; эти значения
не используются для выбора конфигурации. Для latency нужен отдельный замер с более точным таймером.

В hermetic-профиле сохранена историческая геометрия 800/0.3: FakeTextEmbedder и маленькие fixtures не наследуют
model-specific production-калибровку. Набор валидируется в hermetic-тестах: каждому фрагменту multi-chunk вопроса
нужен собственный чанк, вопрос без evidence обязан быть помечен негативным, а 44 legacy-вопроса сверяются со
снимком `legacy-questions.json`.

Финальные gate: полный `./gradlew ragEval -PskipFrontend` прошёл все пять eval-тестов за 12 мин 27 с на defaults
800/100 и v1 threshold 0.2830873131752014; его отчёт совпал с отдельным прогоном v1 по каждому вопросу и полю.

## 2026-12-26 — Answer-level eval и согласие judge с ручной разметкой (MAX-6)

Добавлен отдельный контур `answerEval`: faithfulness по атомным material claims, semantic citation precision/recall,
точность grounding (`GROUNDED | PARTIAL | INSUFFICIENT_EVIDENCE`) и согласие локального Ollama judge с ручным
эталоном. Промпт находится в `src/main/resources/prompts/answer-judge.jinja`; непроверенные данные передаются только
Java-built user message. JSON verdict проверяется детерминированно: массив claims обязателен, claim–citation edges
вне recognized/inline set отклоняются, а citation set и глобальная поддержка пересчитываются из тех же edges.
Необоснованный `GROUNDED` безопасно понижается до `PARTIAL`; все такие нормализации видны в `corrections` и
`correctedVerdicts`, а не скрываются в оценке. Согласие ниже — **post-normalization agreement**, интерпретируемое
вместе с этим счётчиком. Для malformed/incomplete JSON есть до двух повторных попыток
(максимум три вызова), а prompt дополнительно содержит точный recognized-marker set конкретного ответа.
Одностороннее наличие claims (judge-only или manual-only) учитывается как `INCOMPLETE`, а не как faithful agreement;
число таких случаев записывается в `incompleteJudgments`, а κ при их наличии является nominal, не binary.

Эталон `src/test/resources/eval/answer-reference.json` содержит 30 реальных ответов `ChatService`, все показанные
модели passages, связь citations с chunkId, system grounding и ручные labels. Снимок получен на `gemma4:12b` в
`DETERMINISTIC`, ONNX v1, chunking 800/100, top-k 8, evidence budget 6000; `expandSearch` оставлен production-default,
`decompose` и `compareSources` выключены, answer cache отключён. Через public upload индексированы 15 md/pdf документов.
Выборка включает single-/multi-chunk, сравнения, RU/EN, hard positives и 8 general/near-topic negatives.
`./gradlew answerCapture -PanswerEval.verbose -PskipFrontend` завершился успешно за 13 мин 50 с и записал все 30 ответов;
unlabeled snapshot остаётся в `build/reports/answer-eval/`.

Ручная разметка выполнена до первого judge-вызова по полным cited passages. Для каждого ответа записаны количества
material/supported/citation-backed claims и supporting/total citations, grounding и краткое обоснование. Распределение:
21 `GROUNDED`, 1 `PARTIAL`, 8 `INSUFFICIENT_EVIDENCE`. `PARTIAL` в `sec-01` отражает конфликт 180 days после Sunset
и twelve months после announcement: оба утверждения faithful и процитированы, но единого срока evidence не даёт.
В этом снимке все 30 ответов faithful; поэтому binary faithfulness κ не определён при полном совпадении, а отсутствие
unfaithful примеров ограничивает вывод о скрытой self-preference. Это учитывается при интерпретации результатов ниже.

### Первый завершённый прогон (до PR review)

Первая успешная команда `./gradlew answerEval -PanswerEval.verbose -PskipFrontend` завершилась `BUILD SUCCESSFUL` за 18 мин 49 с.
Обработаны все 30 ответов на judge `gemma4:12b` (тот же model family, что и generator), `incompleteJudgments=0`.
Отчёты: `build/reports/answer-eval/answer-eval-20261226-002114.json` и `latest.json`; SHA-256 judge prompt начинается с
`bc3fdf05`. Согласие ниже — post-normalization: два verdict потребовали детерминированного downgrade `GROUNDED` →
`PARTIAL` (`correctedVerdicts=2`), причины сохранены в per-item `corrections`.

| Метрика | Judge / согласие | Ручной эталон / точность |
|---|---:|---:|
| Faithfulness, macro (N=25) | 1.000 | 1.000 |
| Citation precision, macro (N=25) | 1.000 | 1.000 |
| Citation recall, macro (N=25) | **0.960** | 1.000 |
| Faithfulness exact agreement | **1.000 (30/30)** | κ не определён: один класс |
| Claim-count agreement | 0.600 (18/30) | MAE 0.600; coverage 0.878 (N=25) |
| Grounding agreement | **0.8667 (26/30)** | Cohen κ = **0.6800** |
| System grounding accuracy | **0.9667 (29/30)** | система против ручного статуса |

MAE judge против ручной разметки: faithfulness 0.000 (N=25), citation precision 0.000 (N=25), citation recall
**0.040** (N=25). Нулевые знаменатели исключены из macro и MAE, поэтому для пяти чистых refusals ratio не вычисляется;
их vacuous-faithfulness совпадение всё же входит в exact agreement.

Grounding confusion (manual → judge): 21 `GROUNDED` распознаны верно; один ручной `PARTIAL` стал `GROUNDED`; среди 8
`INSUFFICIENT_EVIDENCE` пять верны, один стал `GROUNDED`, два — `PARTIAL`. У системы единственная ошибка та же, что у
judge на `sec-01`; все 8 insufficient система определила верно.

### Расхождения и ограничения результата

- `sec-01`: и judge, и система вернули `GROUNDED`, ручная метка `PARTIAL`. Обе версии deprecated API действительно
  подтверждены и процитированы, но конфликт сроков не разрешён. Это не faithfulness-ошибка, а ошибка grounding-статуса.
- `near-06`: judge ошибочно повысил статус до `GROUNDED`, хотя memory-threshold отсутствует; система верно ответила
  `INSUFFICIENT_EVIDENCE`. Это конкретный пример, почему нельзя заменять coverage-статус faithfulness отдельных claims.
- `hard-neg-01` и `hard-neg-03`: judge назвал утверждение об отсутствии информации отдельным material claim без citation,
  получил recall 0.5 и исходный `GROUNDED`; детерминированная нормализация понизила его до `PARTIAL`. Ручная разметка
  исключает refusal/meta-statement из material claims и оставляет `INSUFFICIENT_EVIDENCE`. Именно эти два случая дали
  macro recall 0.960 и MAE 0.040, а также обе corrections в отчёте.
- Claim-count agreement 0.600 не является per-claim matching: сегментация judge и ручной разметки различается. Поэтому наряду с
  exact faithfulness публикуются count MAE, coverage и `incompleteJudgments`; одних бинарных совпадений недостаточно для
  вывода о полноте judge.
- Эталон small, synthetic и содержит только faithful ответы. Поэтому 100% faithfulness agreement не доказывает отсутствие
  self-preference у `gemma4:12b`, а κ здесь неинформативен. Для следующей ревизии нужны независимый второй annotator,
  adversarial/unfaithful примеры и cross-model judge. Текущий результат измеряет реальное согласие на зафиксированном
  наборе, а не универсальное качество всех production-ответов.

### Усиление после PR review

- `answerCapture` теперь fail-closed: при отсутствии ONNX/Ollama explicit task падает с prerequisite error, а не
  завершается skipped/success рядом со stale snapshot. Проверка с несуществующим `CHATBOT_MODEL_DIR` дала exit 1.
- Frozen passages дополнены generator-visible `documentTitle`, `sectionTitle` и `sectionPath`. Для сохранения ответов
  provenance восстановлен сопоставлением нормализованного текста с production chunks; `AnswerReferenceTest` пишет
  enriched preview и требует точного совпадения с проверенным `answer-reference.json`. Например, у `cmp-02` marker 1
  теперь явно связан с `ru-security-policy › Ключи и секреты`, а не только с UUID.
- Каждый judge claim содержит unique `answerSpan`; он проверяется как exact quote либо после Markdown/whitespace
  или punctuation-insensitive lexical-нормализации, явно попадающей в `corrections`. Только non-semantic punctuation
  заменяется пробелами; signs/comparisons/operators сохраняются, decimal values не сливаются. Если unique span не
  подтверждён, claim нормализуется в unsupported, citations удаляются с correction, word-level mismatch не получает
  fuzzy credit. Citation credit разрешён только для marker внутри verified span; out-of-span attachments удаляются
  с correction, а phantom/unrecognized markers отклоняются.
  Так verdict не может привязать `[1]` из `A [1]. B.` к утверждению B. Типы JSON проверяются до Jackson binding:
  integer marker, boolean supported/supportsClaim, textual grounding/text/answerSpan; malformed values идут в retry.

### Финальный прогон после PR review

`./gradlew answerEval -PanswerEval.verbose -PskipFrontend` завершился `BUILD SUCCESSFUL` за 22 мин 12 с; все 30 ответов
обработаны. Отчёты: `build/reports/answer-eval/answer-eval-20261226-021601.json` и `latest.json`; SHA-256 judge prompt
начинается с `82bc077c`. В отчёте `incompleteJudgments=0`, `correctedVerdicts=9`; corrections видны per answer и не
скрыты в aggregate. Это post-normalization agreement на усиленном контракте, поэтому значения отличаются от baseline выше.

| Метрика | Judge / согласие | Ручной эталон / точность |
|---|---:|---:|
| Faithfulness, macro (N=25) | **0.9743** | 1.000 |
| Citation precision, macro (N=25) | **0.9600** | 1.000 |
| Citation recall, macro (N=25) | **0.8383** | 1.000 |
| Faithfulness exact agreement | **0.9333 (28/30)** | κ = 0.0 при одном manual class |
| Claim-count agreement | 0.5667 (17/30) | MAE 0.6667; coverage 0.8497 (N=25) |
| Grounding agreement | **0.6667 (20/30)** | Cohen κ = **0.4175** |
| System grounding accuracy | **0.9667 (29/30)** | система против ручного статуса |

MAE judge против ручной разметки: faithfulness 0.0257, citation precision 0.0400, citation recall 0.1617 (все N=25).
Grounding confusion (manual → judge): 15/21 `GROUNDED` совпали, шесть стали `PARTIAL`; один ручной `PARTIAL` стал
`GROUNDED`; среди 8 `INSUFFICIENT_EVIDENCE` пять совпали и три стали `PARTIAL`. Системный статус не изменился: всё
так же 21/21 grounded, 8/8 insufficient и одна ошибка на `sec-01`.

Два unverified claims получили conservative penalty, а не fuzzy credit:

- `hard-01`: judge написал `PaymentsSettlement1Failed` вместо `PaymentsSettlementFailed`. Claim сохранён как unsupported,
  citations удалены, faithfulness стала 6/7 вместо 7/7; исходный `GROUNDED` понижен до `PARTIAL`.
- `near-06`: judge написал `с стабильной версией` вместо `со стабильной версией`. Claim стал unsupported, оба citations
  потеряли support, faithfulness 1/2, итоговый статус `PARTIAL`. Это зафиксированное расхождение judge/эталона, а не
  скрытая порча production-ответа или смена его ручной метки.

Остальные corrections: Markdown/whitespace или punctuation-only span verification и удаление out-of-span attachments.
Именно строгая привязка marker к claim span снизила judge citation recall и grounding agreement по сравнению с baseline;
это ожидаемый эффект закрытия ложного citation credit, а не регресс production-контура. Ограничения small synthetic
all-faithful reference остаются: κ faithfulness неинформативен, а результаты не заменяют cross-model/adversarial eval.

## 2026-12-26 — ONNX v1 против Ollama v2 на расширенном golden set (MAX-7)

Замер выполнен командой `uv run --no-project scripts/rag_eval_ab.py` с настройками по умолчанию.
A — `onnx/embeddinggemma-300m/ef835ae565d8/768/gemma-prefix-v1/l2`, B —
`ollama/embeddinggemma-2/969600645b52/768/gemma-prefix-v1/l2`. В таблице HYBRID использованы
10 000 парных bootstrap-выборок с seed `20261123`.

| Метрика | N | A | B | B−A | 95% CI |
|---|---:|---:|---:|---:|---:|
| Recall@5 | 200 | 0.9200 | 0.9300 | +0.0100 | [−0.0150, +0.0350] |
| MRR | 200 | 0.8080 | 0.8256 | +0.0176 | [−0.0075, +0.0444] |
| nDCG@10 | 200 | 0.7976 | 0.8097 | +0.0121 | [−0.0056, +0.0311] |
| Доля sufficient-негативов | 12 | 0.6667 | 0.2500 | −0.4167 | [−0.6667, −0.1667] |

Все интервалы для ranking-метрик включают ноль. С порогом профиля `0.689956545829773` Ollama v2
пометила sufficient 3 из 12 validation-негативов, ONNX v1 — 8 из 12. Интервал дельты этой метрики
исключает ноль, поэтому итог сравнения — `distinguishable`. На validation-позитивах sufficient оказались
94 из 99 вопросов у v2 и 99 из 99 у v1.
