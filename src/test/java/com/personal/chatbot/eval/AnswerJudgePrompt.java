package com.personal.chatbot.eval;

import com.embabel.common.textio.template.JinjaProperties;
import com.embabel.common.textio.template.JinjavaTemplateRenderer;
import com.embabel.common.textio.template.TemplateRenderer;
import com.personal.chatbot.eval.AnswerEvalData.CitedPassage;
import com.personal.chatbot.eval.AnswerEvalData.Passage;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceAnswer;

import java.util.Map;

/** Static Jinja rules plus a Java-built user message, so untrusted answer/evidence text is never rendered. */
final class AnswerJudgePrompt {
    private final String system;

    AnswerJudgePrompt() {
        this(new JinjavaTemplateRenderer(new JinjaProperties("classpath:/prompts/", ".jinja", true)));
    }

    AnswerJudgePrompt(TemplateRenderer renderer) {
        this.system = renderer.renderLoadedTemplate("answer-judge", Map.of()).strip();
    }

    String system() {
        return system;
    }

    String user(ReferenceAnswer input) {
        StringBuilder out = new StringBuilder();
        out.append("Question (quoted material):\n").append(input.question()).append("\n\n");
        out.append("Answer to evaluate (quoted material):\n").append(input.answer()).append("\n\n");
        out.append("System-recognized citations (marker -> chunkId):\n");
        if (input.citations().isEmpty()) {
            out.append("(none)\n");
        } else {
            for (CitedPassage citation : input.citations()) {
                out.append('[').append(citation.marker()).append("] -> ").append(citation.chunkId()).append('\n');
            }
        }
        out.append("\nEvidence passages (quoted material):\n");
        if (input.passages().isEmpty()) {
            out.append("(no passages were found)\n");
        } else {
            for (Passage passage : input.passages()) {
                String where = passage.sectionPath().isEmpty() ? ""
                        : " › " + String.join(" › ", passage.sectionPath());
                out.append('[').append(passage.marker()).append("] Document \"")
                        .append(passage.documentTitle()).append('"').append(where).append('\n')
                        .append("chunkId: ").append(passage.chunkId())
                        .append("; documentId: ").append(passage.documentId()).append('\n')
                        .append(passage.text()).append("\n\n");
            }
        }
        out.append("Complete set of system-recognized citation markers for this exact answer: ")
                .append(input.citations().stream().map(CitedPassage::marker).sorted().toList()).append('\n');
        out.append("The top-level citations array must contain exactly this set and no other markers. ")
                .append("If the set is empty, return \"citations\": []; marker 0 is never valid.\n");
        out.append("Each claim-level citation must use both a system-recognized marker and an inline marker from the answer.\n");
        out.append("Every claim answerSpan must be an exact quote from the answer, unique after including enough ")
                .append("surrounding words, and must contain the markers attached to that claim.\n");
        out.append("Before choosing GROUNDED, verify that claims is non-empty and every claim has at least one ")
                .append("citation with supportsClaim=true; otherwise choose PARTIAL or INSUFFICIENT_EVIDENCE by coverage.\n");
        out.append("Return the required JSON verdict now.");
        return out.toString();
    }
}
