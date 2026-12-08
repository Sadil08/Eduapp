package com.eduapp.backend.service;

import com.eduapp.backend.model.*;
import com.eduapp.backend.repository.QuestionRepository;
import com.eduapp.backend.repository.SchoolPaperAttemptRepository;
import com.eduapp.backend.repository.SchoolPaperRepository;
import com.eduapp.backend.repository.SchoolStudentAnswerRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Transactional half of class-paper AI marking: short DB transactions here, the slow model calls in
 * {@link SchoolMarkingService} between them. Only non-MCQ questions go to the AI; MCQ marks were set
 * deterministically at submit and are kept.
 *
 * <p><b>Checkpointing.</b> Every batch of marks is committed as soon as it returns ({@link #persistBatch},
 * stamping {@code ai_marked_at}). A run that fails part-way, or a JVM restart, therefore loses nothing: the
 * next run asks the model only about the still-unmarked questions, so tokens are never spent twice for the
 * same answer. The attempt is finished ({@link #finalizeMarking}) only when every question is marked.
 */
@Service
public class SchoolMarkingPersistenceService {

    private static final Logger logger = LoggerFactory.getLogger(SchoolMarkingPersistenceService.class);

    public static final String PENDING = "PENDING";
    public static final String RUNNING = "RUNNING";
    public static final String COMPLETED = "COMPLETED";
    public static final String FAILED = "FAILED";

    private final SchoolPaperAttemptRepository attemptRepository;
    private final SchoolStudentAnswerRepository answerRepository;
    private final SchoolPaperRepository paperRepository;
    private final QuestionRepository questionRepository;

    public SchoolMarkingPersistenceService(SchoolPaperAttemptRepository attemptRepository,
            SchoolStudentAnswerRepository answerRepository, SchoolPaperRepository paperRepository,
            QuestionRepository questionRepository) {
        this.attemptRepository = attemptRepository;
        this.answerRepository = answerRepository;
        this.paperRepository = paperRepository;
        this.questionRepository = questionRepository;
    }

    private List<Question> freeTextQuestions(Long schoolPaperId) {
        return questionRepository.findBySchoolPaperId(schoolPaperId).stream()
                .filter(q -> q.getType() != QuestionType.MCQ).toList();
    }

    /** True when the paper has at least one question that needs AI (non-MCQ) marking. */
    @Transactional(readOnly = true)
    public boolean needsAiMarking(Long schoolPaperId) {
        return !freeTextQuestions(schoolPaperId).isEmpty();
    }

    private SchoolPaperAttempt attempt(Long attemptId, Long schoolId) {
        return attemptRepository.findByIdAndSchoolId(attemptId, schoolId)
                .orElseThrow(() -> new IllegalArgumentException("Attempt not found: " + attemptId));
    }

    /** Free-text questions whose AI mark has not been checkpointed yet. */
    private List<Question> unmarkedQuestions(SchoolPaperAttempt attempt, Map<Long, SchoolStudentAnswer> byQ) {
        return freeTextQuestions(attempt.getSchoolPaperId()).stream().filter(q -> {
            SchoolStudentAnswer a = byQ.get(q.getId());
            return a == null || a.getAiMarkedAt() == null;
        }).toList();
    }

    private Map<Long, SchoolStudentAnswer> answersByQuestion(Long attemptId) {
        Map<Long, SchoolStudentAnswer> byQ = new HashMap<>();
        answerRepository.findByAttemptId(attemptId).forEach(a -> byQ.put(a.getQuestionId(), a));
        return byQ;
    }

    @Transactional(readOnly = true)
    public int unmarkedCount(Long attemptId, Long schoolId) {
        SchoolPaperAttempt a = attempt(attemptId, schoolId);
        return unmarkedQuestions(a, answersByQuestion(attemptId)).size();
    }

    /** Read-only: prompt for the next batch (≤ batchSize) of unmarked free-text questions, or null if none left. */
    @Transactional(readOnly = true)
    public String buildPrompt(Long attemptId, Long schoolId, int batchSize) {
        SchoolPaperAttempt a = attempt(attemptId, schoolId);
        Map<Long, SchoolStudentAnswer> byQ = answersByQuestion(attemptId);
        List<Question> unmarked = unmarkedQuestions(a, byQ);
        // Blast-radius control: if any remaining answer reads like an instruction to the marker, mark ONE question
        // per call so the injected text cannot influence the marks of its neighbours (seen against a real model).
        boolean hostile = unmarked.stream().anyMatch(q -> byQ.get(q.getId()) != null
                && AiInputGuard.looksLikeInjection(byQ.get(q.getId()).getAnswerText()));
        List<Question> todo = unmarked.stream().limit(hostile ? 1 : batchSize).toList();
        if (todo.isEmpty()) {
            return null;
        }
        SchoolPaper paper = paperRepository.findByIdAndSchoolId(a.getSchoolPaperId(), schoolId)
                .orElseThrow(() -> new IllegalArgumentException("Paper not found"));
        List<MarkingPromptBuilder.SchoolItem> items = todo.stream()
                .map(q -> new MarkingPromptBuilder.SchoolItem(q, byQ.get(q.getId()))).toList();
        return MarkingPromptBuilder.buildForSchool(paper.getName(), paper.getDescription(), items);
    }

    /**
     * Checkpoint: save every valid mark the model returned for questions that are still unmarked, then commit.
     * Marks are clamped to [0, max]; feedback is sanitised (no links/images/HTML); an answer that reads like an
     * instruction to the marker flags the attempt for teacher review. Unknown question ids in the reply are
     * ignored. Returns how many free-text questions are still unmarked.
     */
    @Transactional
    public int persistBatch(Long attemptId, Long schoolId, MarkingResult result) {
        SchoolPaperAttempt a = attempt(attemptId, schoolId);
        Map<Long, SchoolStudentAnswer> byQ = answersByQuestion(attemptId);
        LocalDateTime now = LocalDateTime.now(java.time.ZoneOffset.UTC);
        for (Question q : unmarkedQuestions(a, byQ)) {
            MarkingResult.QuestionMark qm = result.byQuestionId().get(q.getId());
            if (qm == null) {
                continue;
            }
            int max = q.getMarks() != null ? q.getMarks() : 0;
            int marks = AIAnalysisService.clampMarks(qm.rawMarks(), max); // SEC-3: never trust the model's number
            if (marks != qm.rawMarks()) {
                logger.warn("SEC-3: AI returned out-of-range marks {} for question {} (max {}); clamped to {}",
                        qm.rawMarks(), q.getId(), max, marks);
            }
            SchoolStudentAnswer ans = byQ.get(q.getId());
            if (ans == null) {
                ans = new SchoolStudentAnswer(attemptId, q.getId(), null); // unanswered: still gets a row + teaching note
                byQ.put(q.getId(), ans);
            }
            String fb = AiInputGuard.cleanFeedback(qm.feedback());
            ans.setMarksAwarded(marks);
            ans.setAiFeedback(fb == null || fb.isBlank() ? "Marked." : fb);
            ans.setAiMarkedAt(now);
            answerRepository.save(ans);
            if (AiInputGuard.looksLikeInjection(ans.getAnswerText())) {
                a.setAiFlagged(true);
            }
        }
        attemptRepository.save(a);
        return unmarkedQuestions(a, byQ).size();
    }

    /** Read-only: marks + short feedback per free-text question (no student text) for the overall-feedback call. */
    @Transactional(readOnly = true)
    public String buildOverallPrompt(Long attemptId, Long schoolId) {
        SchoolPaperAttempt a = attempt(attemptId, schoolId);
        SchoolPaper paper = paperRepository.findByIdAndSchoolId(a.getSchoolPaperId(), schoolId)
                .orElseThrow(() -> new IllegalArgumentException("Paper not found"));
        Map<Long, SchoolStudentAnswer> byQ = answersByQuestion(attemptId);
        List<String> lines = new ArrayList<>();
        int n = 0;
        for (Question q : questionRepository.findBySchoolPaperId(a.getSchoolPaperId())) {
            n++;
            SchoolStudentAnswer ans = byQ.get(q.getId());
            String fb = ans != null && ans.getAiFeedback() != null ? ans.getAiFeedback().replaceAll("\\s+", " ") : "";
            lines.add("Q" + n + ": " + (ans != null && ans.getMarksAwarded() != null ? ans.getMarksAwarded() : 0) + "/"
                    + (q.getMarks() != null ? q.getMarks() : 0) + (fb.isEmpty() ? "" : " — " + (fb.length() > 200 ? fb.substring(0, 200) + "…" : fb)));
        }
        return MarkingPromptBuilder.buildOverall(paper.getName(), lines);
    }

    /** All free-text questions are marked: total the attempt and complete it. Refuses if anything is unmarked. */
    @Transactional
    public void finalizeMarking(Long attemptId, Long schoolId, String overallFeedback) {
        SchoolPaperAttempt a = attempt(attemptId, schoolId);
        Map<Long, SchoolStudentAnswer> byQ = answersByQuestion(attemptId);
        if (!unmarkedQuestions(a, byQ).isEmpty()) {
            throw new IllegalStateException("Attempt " + attemptId + " still has unmarked questions — will resume");
        }
        int total = byQ.values().stream().map(SchoolStudentAnswer::getMarksAwarded)
                .filter(m -> m != null).mapToInt(Integer::intValue).sum();
        String cleaned = AiInputGuard.cleanFeedback(overallFeedback, AiInputGuard.MAX_OVERALL_CHARS);
        a.setAiMark(total);
        a.setAiOverallFeedback(cleaned != null && !cleaned.isBlank() ? cleaned
                : "Your written answers have been marked. Review the feedback on each question to see where marks were lost.");
        a.setAiMarkingStatus(COMPLETED);
        a.setAiMarkingError(null);
        attemptRepository.save(a); // attempt status (SUBMITTED/GRADED) and any teacher override are untouched
        logger.info("School AI marking completed for attempt {} (total={})", attemptId, total);
    }

    /** Queue (or re-queue) an attempt. {@code full} discards checkpoints so everything is marked again. */
    @Transactional
    public void markPending(Long attemptId, Long schoolId, boolean full) {
        SchoolPaperAttempt a = attempt(attemptId, schoolId);
        if (full) {
            for (SchoolStudentAnswer ans : answerRepository.findByAttemptId(attemptId)) {
                ans.setAiMarkedAt(null);
                answerRepository.save(ans);
            }
        }
        a.setAiMarkingStatus(PENDING);
        a.setAiMarkingError(null);
        // Stamp the request time now (not only when the async worker claims it) so the retry cooldown and the
        // daily budget see this run immediately and a second click in the same instant cannot slip through.
        a.setAiMarkingLastAt(LocalDateTime.now(java.time.ZoneOffset.UTC));
        attemptRepository.save(a);
    }

    /** Compare-and-set claim; false means another runner already owns this attempt. */
    @Transactional
    public boolean claim(Long attemptId, Long schoolId, LocalDateTime staleBefore) {
        return attemptRepository.claimForMarking(attemptId, schoolId, LocalDateTime.now(java.time.ZoneOffset.UTC), staleBefore) == 1;
    }

    @Transactional(readOnly = true)
    public long runsToday(Long schoolId) {
        return attemptRepository.countBySchoolIdAndAiMarkingLastAtAfter(schoolId,
                java.time.LocalDate.now(java.time.ZoneOffset.UTC).atStartOfDay());
    }

    /** Record a failure. Checkpointed marks are kept; the next run resumes from them. */
    @Transactional
    public void recordError(Long attemptId, Long schoolId, String message) {
        attemptRepository.findByIdAndSchoolId(attemptId, schoolId).ifPresent(a -> {
            a.setAiMarkingStatus(FAILED);
            a.setAiMarkingError(message);
            attemptRepository.save(a);
        });
    }
}
