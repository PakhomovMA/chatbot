# Eval fixtures

All documents are synthetic and authored specifically for this retrieval evaluation. No external text or network source is required. Document keys are filenames without their extensions.

The two PDF fixtures are generated from the editable UTF-8 text files in `pdf-sources/` with macOS `cupsfilter`:

```bash
cupsfilter -m application/pdf src/test/resources/eval/pdf-sources/observability-handbook.txt \
  > src/test/resources/eval/docs/observability-handbook.pdf
cupsfilter -m application/pdf src/test/resources/eval/pdf-sources/billing-operations.txt \
  > src/test/resources/eval/docs/billing-operations.pdf
```

After regenerating either PDF, run `./gradlew test --tests '*EvalFixtureTest'` to verify extraction, expected phrases and multi-chunk relevance through the production parser.

`legacy-questions.json` is a frozen copy of the 44 golden questions that predate Eval 2.0. `EvalFixtureTest`
checks that `questions.json` keeps each of them, tagged `legacy`, with the same text and relevance; the specialised
evals (`expandSearch`, decomposition) run on that subset.

## Answer reference (MAX-6)

`answer-capture-questions.json` selects 30 questions across single-/multi-chunk, comparisons, RU/EN, hard
positives and eight general/near-topic negatives. Capture indexes the 15 md/pdf documents accepted by the public
upload API. `answer-reference.json` freezes the corresponding real `ChatService` answers, the full passages shown
to the answer model, verified citation-to-chunk mappings, system grounding and independent manual labels.
Freezing answers separates judge agreement from stochastic generation.

Each manual label records counts rather than only derived floats: material claims, evidence-supported claims,
supported claims with a supporting citation, semantically supporting citations and total citations. Faithfulness
is `supported / material`; citation precision is `supporting / total`; citation recall is
`citation-backed / material`. A zero denominator is `null` in reports and is excluded from macro averages.
Supporting citations and citation-backed claims must be present together or absent together, and supporting
citations cannot exceed the distinct system-recognized inline markers. Grounding is independently labelled
`GROUNDED`, `PARTIAL` or `INSUFFICIENT_EVIDENCE` using the judge rubric in
`src/main/resources/prompts/answer-judge.jinja`.

To refresh an unlabeled snapshot with local Ollama and ONNX models:

```bash
./gradlew answerCapture -PanswerEval.llm=gemma4:12b
```

The snapshot goes to `build/reports/answer-eval/latest-captured-unlabeled.json`; the task never overwrites the
manual reference. After independent annotation, promote a reviewed snapshot deliberately, then run the hermetic
`AnswerReferenceTest` and the model-backed `./gradlew answerEval`. The latter writes timestamped and `latest.json`
reports with judge metrics, judge/manual agreement (including Cohen's kappa where defined), numeric MAE,
claim-count agreement/MAE/coverage, system grounding accuracy and confusion matrices. Judge claim–citation edges
are the single source for both global citation validity and per-claim recall. The top-level citation set/support is
rebuilt deterministically from those edges; an unjustified GROUNDED is downgraded to PARTIAL. Every such correction
is visible in the verdict and counted in `correctedVerdicts`; invalid claim edges are still rejected. Agreement is
therefore reported post-normalization, alongside that correction count.
One-sided claim presence (judge-only or manual-only) is incomplete, not faithful agreement; the report counts these
cases explicitly, and faithfulness kappa is then a nominal kappa over faithful/unfaithful/incomplete rather than a
binary metric. The explicit task fails when its required Ollama judge is unavailable instead of silently succeeding
without a report.
