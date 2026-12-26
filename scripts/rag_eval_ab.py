#!/usr/bin/env python3
import argparse
import hashlib
import json
import subprocess
import tempfile
from pathlib import Path

from compare_rag_eval import compare_reports, render_markdown

ROOT = Path(__file__).resolve().parents[1]
QUESTIONS = ROOT / "src/test/resources/eval/questions.json"
REPORTS = ROOT / "build/reports/rag-eval"


def run_eval(config, report_file):
    subprocess.run(
        ["./gradlew", "ragEval", "-PskipFrontend", "--tests", "*RagEvalTest.hybridRetrievalMeetsRecallTarget",
         "-Peval.minRecall=0", f"-Peval.reportFile={report_file}",
         *(f"-Peval.{key}={value}" for key, value in config.items())],
        cwd=ROOT, check=True,
    )
    if not report_file.is_file():
        raise ValueError(f"ragEval produced no {report_file.name}. Check the model prerequisites and skipped tests.")
    return json.loads(report_file.read_text(encoding="utf-8"))


def main():
    parser = argparse.ArgumentParser(description="Run two retrieval configurations and report paired 95% bootstrap CIs")
    # Match the thresholds in application.yaml and application-embeddinggemma2.yaml.
    defaults = (("a", "onnx", 0.2830873131752014), ("b", "ollama:embeddinggemma-2", 0.689956545829773))
    for arm, embedding, threshold in defaults:
        parser.add_argument(f"--{arm}-embedding", default=embedding, help="onnx or ollama:<model> (default: %(default)s)")
        parser.add_argument(f"--{arm}-sufficient-cosine", type=float, default=threshold, help="default: %(default)s")
        parser.add_argument(f"--{arm}-chunk-size", type=int, default=800, help="default: %(default)s")
        parser.add_argument(f"--{arm}-overlap", type=int, default=100, help="default: %(default)s")
    parser.add_argument("--ollama-url", default="http://localhost:11434", help="default: %(default)s")
    args = parser.parse_args()
    configs = {}
    for arm in ("a", "b"):
        embedding = getattr(args, f"{arm}_embedding")
        threshold = getattr(args, f"{arm}_sufficient_cosine")
        chunk_size = getattr(args, f"{arm}_chunk_size")
        overlap = getattr(args, f"{arm}_overlap")
        if embedding != "onnx" and not (embedding.startswith("ollama:") and embedding.removeprefix("ollama:").strip()):
            parser.error(f"--{arm}-embedding must be onnx or ollama:<model>")
        if not -1 <= threshold <= 1:
            parser.error(f"--{arm}-sufficient-cosine must be between -1 and 1")
        if not 0 <= overlap < chunk_size:
            parser.error(f"--{arm}-overlap must be non-negative and smaller than --{arm}-chunk-size")
        configs[arm] = {"embedding": embedding, "sufficientCosine": threshold, "chunkSize": chunk_size,
                        "overlap": overlap, "maxDocumentShare": 0.6, "ollamaUrl": args.ollama_url}

    REPORTS.mkdir(parents=True, exist_ok=True)
    directory = Path(tempfile.mkdtemp(prefix="ab-", dir=REPORTS))
    try:
        question_digest = hashlib.sha256(QUESTIONS.read_bytes()).hexdigest()
        reports = {}
        for arm, config in configs.items():
            print(f"Running {arm.upper()} ({config['embedding']}) → {directory / (arm + '.json')}", flush=True)
            reports[arm] = run_eval(config, directory / f"{arm}.json")
            if hashlib.sha256(QUESTIONS.read_bytes()).hexdigest() != question_digest:
                raise ValueError("Golden question set changed during the comparison. Rerun with stable fixtures.")
        result = compare_reports(reports["a"], reports["b"], allow_different_chunking=True)
        if any(metric["samples"] == 0 for metric in result["metrics"].values()):
            raise ValueError("The comparison requires positive questions and validation negatives.")
        settings = "\n".join(
            f"- **{arm.upper()}** `{config['embedding']}`, sufficient-cosine `{config['sufficientCosine']}`"
            for arm, config in configs.items()
        )
        markdown = ("## Retrieval eval — A vs B\n\n" + settings + "\n\n"
                    f"Golden questions SHA-256 `{question_digest}`. HYBRID, max-document-share `0.6`.\n\n"
                    + render_markdown(result))
        output = directory / "comparison.md"
        output.write_text(markdown, encoding="utf-8")
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"A/B evaluation failed. Run artifacts: {directory}\n{error}\n")
    print(f"\n{markdown}\nMarkdown: {output}")


if __name__ == "__main__":
    main()
