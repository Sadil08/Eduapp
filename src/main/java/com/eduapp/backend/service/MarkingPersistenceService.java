package com.eduapp.backend.service;

import com.eduapp.backend.model.OverallPaperAnalysis;
import com.eduapp.backend.model.StudentAnswer;
import com.eduapp.backend.model.StudentPaperAttempt;
import com.eduapp.backend.repository.OverallPaperAnalysisRepository;
import com.eduapp.backend.repository.StudentAnswerRepository;
import com.eduapp.backend.repository.StudentPaperAttemptRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * NFR-TXN-1 / NFR-IDEM-1: the transactional half of AI marking, kept in a separate bean so the
 * short DB transactions here run via the Spring proxy and are NOT held open across the slow
 * external Gemini call (which {@link AIAnalysisService} performs between
 * {@link #buildPromptForAttempt} and {@link #persistMarking}).
 *
 * <ul>
 *   <li>{@link #buildPromptForAttempt} — read-only txn; loads the attempt + answers and renders
 *       the prompt while lazy associations are still attached.</li>
 *   <li>{@link #persistMarking} — write txn; <b>upserts</b> the {@link OverallPaperAnalysis} (so a
 *       re-run never creates a duplicate — NFR-IDEM-1), clamps marks, and flips the attempt's
 *       completion flag. Throws on incomplete coverage so a partial model response is retried
 *       rather than silently under-counted (NFR-PARTIAL-1).</li>
 *   <li>{@link #recordError} — write txn; records a failure state for the frontend/retry path.</li>
 * </ul>
 */
@Service
public class MarkingPersistenceService {

    private static final Logger logger = LoggerFactory.getLogger(MarkingPersistenceService.class);

    private final StudentPaperAttemptRepository attemptRepository;
    private final StudentAnswerRepository studentAnswerRepository;
    private final OverallPaperAnalysisRepository analysisRepository;

    public MarkingPersistenceService(StudentPaperAttemptRepository attemptRepository,
            StudentAnswerRepository studentAnswerRepository,
            OverallPaperAnalysisRepository analysisRepository) {
        this.attemptRepository = attemptRepository;
        this.studentAnswerRepository = studentAnswerRepository;
        this.analysisRepository = analysisRepository;
    }

    /** An answer still needs AI marking until it has feedback (the checkpoint marker). */
    private static boolean unmarked(StudentAnswer a) {
        return a.getAiFeedback() == null || a.getAiFeedback().isBlank();
    }

    /**
     * Read-only: render the prompt for the NEXT batch (at most {@code batchSize}) of still-unmarked answers,
     * or {@code null} when everything is already marked. Answers marked by an earlier (partly failed) run are
     * skipped — that is the resume-from-checkpoint behaviour that avoids paying for the same work twice.
     */
    @Transactional(readOnly = true)
    public String buildPromptForAttempt(Long attemptId, int batchSize) {
        StudentPaperAttempt attempt = attemptRepository.findByIdWithAnswers(attemptId)
                .orElseThrow(() -> new IllegalArgumentException("Attempt not found: " + attemptId));
        List<StudentAnswer> batch = attempt.getAnswers().stream().filter(MarkingPersistenceService::unmarked)
                .limit(batchSize).toList();
        if (batch.isEmpty()) {
            return null;
        }
        logger.info("Building AI prompt for attempt {}: {} of {} answers still unmarked (batch {})", attemptId,
                attempt.getAnswers().stream().filter(MarkingPersistenceService::unmarked).count(),
                attempt.getAnswers().size(), batch.size());
        return MarkingPromptBuilder.build(attempt, batch);
    }

    /** Whole-attempt prompt (all answers). Kept for callers/tests that mark in one shot. */
    @Transactional(readOnly = true)
    public String buildPromptForAttempt(Long attemptId) {
        return buildPromptForAttempt(attemptId, Integer.MAX_VALUE);
    }

    @Transactional(readOnly = true)
    public int unmarkedCount(Long attemptId) {
        StudentPaperAttempt attempt = attemptRepository.findByIdWithAnswers(attemptId)
                .orElseThrow(() -> new IllegalArgumentException("Attempt not found: " + attemptId));
        return (int) attempt.getAnswers().stream().filter(MarkingPersistenceService::unmarked).count();
    }

    /**
     * Checkpoint: save every valid mark the model returned (clamped, feedback sanitised) and return how many
     * answers are STILL unmarked. A partial model reply therefore keeps its good half instead of discarding it.
     * Does not finish the attempt — see {@link #finalizeMarking}.
     */
    @Transactional
    public int persistBatch(Long attemptId, MarkingResult result) {
        StudentPaperAttempt attempt = attemptRepository.findByIdWithAnswers(attemptId)
                .orElseThrow(() -> new IllegalArgumentException("Attempt not found: " + attemptId));
        int stillUnmarked = 0;
        for (StudentAnswer answer : attempt.getAnswers()) {
            MarkingResult.QuestionMark qm = result.byQuestionId().get(answer.getQuestion().getId());
            if (qm == null) {
                if (unmarked(answer)) {
                    stillUnmarked++;
                }
                continue;
            }
            if (!unmarked(answer)) {
                continue; // already checkpointed earlier: never overwrite (keeps retries idempotent)
            }
            int maxMarks = answer.getQuestion().getMarks() != null ? answer.getQuestion().getMarks() : 0;
            // SEC-3: never trust the model's number — clamp to [0, maxMarks].
            int marks = AIAnalysisService.clampMarks(qm.rawMarks(), maxMarks);
            if (marks != qm.rawMarks()) {
                logger.warn("SEC-3: AI returned out-of-range marks {} for question {} (max {}); clamped to {}",
                        qm.rawMarks(), answer.getQuestion().getId(), maxMarks, marks);
            }
            String feedback = AiInputGuard.cleanFeedback(qm.feedback());
            answer.setMarksAwarded(marks);
            answer.setAiFeedback(feedback == null || feedback.isBlank() ? "Marked." : feedback);
            studentAnswerRepository.save(answer);
        }
        return stillUnmarked;
    }

    /** Read-only: compact per-question summary (marks + short feedback, no student text) for the overall-feedback call. */
    @Transactional(readOnly = true)
    public String buildOverallPrompt(Long attemptId) {
        StudentPaperAttempt attempt = attemptRepository.findByIdWithAnswers(attemptId)
                .orElseThrow(() -> new IllegalArgumentException("Attempt not found: " + attemptId));
        List<String> lines = new java.util.ArrayList<>();
        int n = 0;
        for (StudentAnswer a : attempt.getAnswers()) {
            n++;
            String fb = a.getAiFeedback() == null ? "" : a.getAiFeedback().replaceAll("\\s+", " ");
            lines.add("Q" + n + ": " + (a.getMarksAwarded() == null ? 0 : a.getMarksAwarded()) + "/"
                    + (a.getQuestion().getMarks() == null ? 0 : a.getQuestion().getMarks())
                    + " — " + (fb.length() > 200 ? fb.substring(0, 200) + "…" : fb));
        }
        return MarkingPromptBuilder.buildOverall(attempt.getPaper().getName(), lines);
    }

    /**
     * Complete the attempt once every answer is marked. Upserts the {@link OverallPaperAnalysis} (re-runs
     * never duplicate it — NFR-IDEM-1). Refuses to finish with unmarked answers (NFR-PARTIAL-1).
     */
    @Transactional
    public void finalizeMarking(Long attemptId, String overallFeedback) {
        StudentPaperAttempt attempt = attemptRepository.findByIdWithAnswers(attemptId)
                .orElseThrow(() -> new IllegalArgumentException("Attempt not found: " + attemptId));
        int totalObtained = 0;
        int totalAllocated = 0;
        for (StudentAnswer answer : attempt.getAnswers()) {
            if (unmarked(answer)) {
                throw new IllegalStateException(String.format(
                        "Attempt %d still has unmarked answers; refusing to finish — will resume", attemptId));
            }
            totalAllocated += answer.getQuestion().getMarks() != null ? answer.getQuestion().getMarks() : 0;
            totalObtained += answer.getMarksAwarded() != null ? answer.getMarksAwarded() : 0;
        }

        OverallPaperAnalysis analysis = analysisRepository.findByAttemptId(attemptId)
                .orElseGet(OverallPaperAnalysis::new);
        analysis.setAttempt(attempt);
        String cleaned = AiInputGuard.cleanFeedback(overallFeedback, AiInputGuard.MAX_OVERALL_CHARS);
        if (cleaned != null && !cleaned.isBlank()) {
            analysis.setOverallFeedback(cleaned);
        } else if (analysis.getOverallFeedback() == null) {
            analysis.setOverallFeedback(String.format(
                    "You scored %d out of %d marks. Review the feedback on each question to see where marks were lost.",
                    totalObtained, totalAllocated));
        }

        Integer paperTotalMarks = attempt.getPaper().getTotalMarks();
        if (paperTotalMarks != null && totalAllocated > 0) {
            double fraction = (double) totalObtained / totalAllocated;
            analysis.setTotalMarks((int) Math.round(fraction * paperTotalMarks));
        } else {
            analysis.setTotalMarks(totalObtained);
        }
        analysisRepository.save(analysis);

        // NFR-FLAG-1: success is positively recorded.
        attempt.setAnalysisCompleted(true);
        attempt.setAnalysisAttempted(true);
        attempt.setAnalysisError(null);
        attemptRepository.save(attempt);
        logger.info("AI analysis persisted for attempt {} (obtained={}, allocated={})",
                attemptId, totalObtained, totalAllocated);
    }

    /**
     * One-shot apply (checkpoint + finish when complete). A partial result no longer discards its valid marks;
     * the attempt just isn't finished until the rest arrive.
     */
    @Transactional
    public void persistMarking(Long attemptId, MarkingResult result) {
        int remaining = persistBatch(attemptId, result);
        if (remaining == 0) {
            finalizeMarking(attemptId, result.overallFeedback());
        } else {
            logger.warn("Partial marking for attempt {}: {} answer(s) still unmarked — checkpoint saved, will resume",
                    attemptId, remaining);
        }
    }

    /** Record a failure so the frontend can show a retry and the sweeper can recover it. */
    @Transactional
    public void recordError(Long attemptId, String message) {
        attemptRepository.findById(attemptId).ifPresent(attempt -> {
            attempt.setAnalysisError(message);
            attempt.setAnalysisAttempted(true);
            attempt.setAnalysisCompleted(false);
            attemptRepository.save(attempt);
            logger.info("Recorded analysis error for attempt {}: {}", attemptId, message);
        });
    }
}
