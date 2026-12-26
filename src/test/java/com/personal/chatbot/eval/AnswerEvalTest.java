package com.personal.chatbot.eval;

import com.personal.chatbot.eval.AnswerEvalData.Agreement;
import com.personal.chatbot.eval.AnswerEvalData.Item;
import com.personal.chatbot.eval.AnswerEvalData.JudgeVerdict;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceAnswer;
import com.personal.chatbot.eval.AnswerEvalData.ReferenceSet;
import com.personal.chatbot.eval.AnswerEvalData.Report;
import com.personal.chatbot.eval.AnswerEvalData.Score;
import com.personal.chatbot.utils.Hashes;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** MAX-6: judge quality and judge/manual agreement on one frozen set of real system answers. */
@Tag("answer-eval")
class AnswerEvalTest {
    private static final Logger log = LoggerFactory.getLogger(AnswerEvalTest.class);

    @Test
    void judgeAgreementAndAnswerQualityAreMeasuredOnTheManualReference() {
        ReferenceSet reference = AnswerEvalFixtures.reference();
        AnswerReferenceValidator.validate(reference);
        AnswerReferenceValidator.questionsMatch(reference, AnswerEvalFixtures.questions());
        String judgeModel = OllamaJudgeTransport.model();
        assertThat(OllamaJudgeTransport.modelAvailable(judgeModel, OllamaJudgeTransport.baseUrl()))
                .as("answerEval requires Ollama with " + judgeModel + " at " + OllamaJudgeTransport.baseUrl())
                .isTrue();

        List<Item> items = new ArrayList<>();
        AnswerJudgePrompt prompt = new AnswerJudgePrompt();
        String promptDigest = Hashes.sha256(prompt.system());
        try (OllamaJudgeTransport transport = new OllamaJudgeTransport(judgeModel, OllamaJudgeTransport.baseUrl())) {
            AnswerJudgeClient judge = new AnswerJudgeClient(transport, prompt);
            for (ReferenceAnswer answer : reference.answers()) {
                JudgeVerdict verdict = judge.judge(answer);
                Score judged = AnswerEvalMetrics.score(verdict);
                Score manual = AnswerEvalMetrics.score(answer.manual());
                items.add(new Item(answer.id(), judged, manual, answer.systemGrounding(), verdict));
                log.info("[answer-eval] {} -> judge {}, manual {}, faithfulness {}/{}",
                        answer.id(), judged.grounding(), manual.grounding(), judged.supportedClaims(),
                        judged.materialClaims());
            }
        }
        List<Score> judgeScores = items.stream().map(Item::judge).toList();
        List<Score> manualScores = items.stream().map(Item::manual).toList();
        Agreement agreement = AnswerEvalMetrics.agreement(items);
        Report report = new Report(Instant.now().toString(), judgeModel, promptDigest, reference.generatorModel(),
                reference.answerMode(), reference.capturedAt(), items.size(), AnswerEvalMetrics.quality(judgeScores),
                AnswerEvalMetrics.quality(manualScores), agreement, items);
        List<Path> files = AnswerEvalFixtures.writeReport(report);
        log.info(
                "[answer-eval] faithfulness agreement={} kappa={}; incomplete={}; corrected={}; claim count agreement={} coverage={}; grounding agreement={} kappa={}; system grounding accuracy={}; report={}",
                agreement.faithfulnessAgreement(), agreement.faithfulnessKappa(), agreement.incompleteJudgments(),
                agreement.correctedVerdicts(), agreement.claimCountAgreement(),
                agreement.claimCoverage().value(), agreement.groundingAgreement(), agreement.groundingKappa(),
                agreement.systemGroundingAccuracy(), files.getFirst().toAbsolutePath());
        assertThat(items).hasSize(AnswerReferenceValidator.EXPECTED_ANSWERS);
        assertThat(agreement.claimCountMae().n()).isEqualTo(items.size());
        assertThat(agreement.incompleteJudgments()).isEqualTo(items.stream()
                .filter(item -> (item.judge().materialClaims() == 0) != (item.manual().materialClaims() == 0)).count());
        assertThat(agreement.correctedVerdicts()).isEqualTo(items.stream()
                .filter(item -> !item.verdict().corrections().isEmpty()).count());
        assertThat(agreement.claimCoverage().n()).isEqualTo(items.stream()
                .filter(item -> item.manual().materialClaims() > 0).count());
        assertThat(report.judgeQuality().faithfulness().n()).isEqualTo(items.stream()
                .filter(item -> item.judge().materialClaims() > 0).count());
        assertThat(files).allMatch(java.nio.file.Files::isRegularFile);
    }
}
