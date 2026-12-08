package com.eduapp.backend.service;

import com.eduapp.backend.exception.BadRequestException;
import com.eduapp.backend.dto.StudentAnswerResultDto;
import com.eduapp.backend.dto.StudentAttemptResultDto;
import com.eduapp.backend.dto.StudentResultOptionDto;
import com.eduapp.backend.model.*;
import com.eduapp.backend.repository.*;
import com.eduapp.backend.security.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * School exam sitting + marking + teacher override (WP-7). Marking reuses the platform
 * approach: MCQ is rule-based (deterministic) here; extended answers are scored by the AI
 * pipeline (same {@code aiMark}/{@code aiFeedback} fields). A teacher can override any AI
 * mark with a mandatory justification note — the override supersedes the AI mark in the
 * gradebook (PRODUCT_BUSINESS_PLAN.md §5.3).
 */
@Service
public class SchoolAttemptService {

    private final SchoolPaperRepository paperRepository;
    private final SchoolPaperAttemptRepository attemptRepository;
    private final SchoolStudentAnswerRepository answerRepository;
    private final SchoolEnrolmentRepository enrolmentRepository;
    private final QuestionRepository questionRepository;
    private final com.eduapp.backend.repository.QuestionOptionRepository optionRepository;
    private final FileStorageService fileStorageService;
    private final AIService aiService;
    private final SchoolMarkingPersistenceService markingPersistence;
    private final SchoolMarkingService markingService;

    public SchoolAttemptService(SchoolPaperRepository paperRepository,
            SchoolPaperAttemptRepository attemptRepository,
            SchoolStudentAnswerRepository answerRepository,
            SchoolEnrolmentRepository enrolmentRepository,
            QuestionRepository questionRepository,
            com.eduapp.backend.repository.QuestionOptionRepository optionRepository,
            FileStorageService fileStorageService,
            AIService aiService,
            SchoolMarkingPersistenceService markingPersistence,
            SchoolMarkingService markingService) {
        this.paperRepository = paperRepository;
        this.attemptRepository = attemptRepository;
        this.answerRepository = answerRepository;
        this.enrolmentRepository = enrolmentRepository;
        this.questionRepository = questionRepository;
        this.optionRepository = optionRepository;
        this.fileStorageService = fileStorageService;
        this.aiService = aiService;
        this.markingPersistence = markingPersistence;
        this.markingService = markingService;
    }

    private Long requireTenant() {
        Long schoolId = TenantContext.getSchoolId();
        if (schoolId == null) {
            throw new IllegalStateException("No tenant in context — school-tier user required");
        }
        return schoolId;
    }

    private SchoolPaperAttempt requireOwnAttempt(Long attemptId, Long studentId) {
        SchoolPaperAttempt attempt = attemptRepository.findByIdAndSchoolId(attemptId, requireTenant())
                .orElseThrow(() -> new IllegalArgumentException("Attempt not found"));
        if (!attempt.getStudentId().equals(studentId)) {
            throw new org.springframework.security.access.AccessDeniedException("Not your attempt");
        }
        return attempt;
    }

    @Transactional
    public SchoolPaperAttempt start(Long studentId, Long paperId) {
        Long schoolId = requireTenant();
        SchoolPaper paper = paperRepository.findByIdAndSchoolId(paperId, schoolId)
                .orElseThrow(() -> new IllegalArgumentException("Paper not found"));

        // BT-9.5: attempts require an ACTIVE (teacher-approved) enrolment.
        if (paper.getClassId() == null
                || !enrolmentRepository.existsByClassIdAndStudentIdAndStatus(
                        paper.getClassId(), studentId, com.eduapp.backend.model.SchoolEnrolmentStatus.ACTIVE)) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "Your enrolment in this class is not active yet");
        }

        var existing = attemptRepository.findBySchoolPaperIdAndStudentId(paperId, studentId);
        // An already-submitted attempt is returned as-is (status SUBMITTED), even after the exam window
        // has closed, so the student can see "submitted" / their released results. answer() and submit()
        // still refuse to change anything once the attempt is no longer IN_PROGRESS.
        if (existing.isPresent() && existing.get().getStatus() != AttemptStatus.IN_PROGRESS) {
            return existing.get();
        }
        if (!paper.isOpenForAttempts(java.time.Instant.now())) {
            // Covers: not ASSIGNED, before the window opens, or after it closes.
            throw new BadRequestException("This paper is not open for attempts right now");
        }
        return existing.orElseGet(() -> attemptRepository.save(
                new SchoolPaperAttempt(schoolId, studentId, paperId, paper.getClassId())));
    }

    @Transactional
    public SchoolStudentAnswer answer(Long studentId, Long attemptId, Long questionId,
            String answerText, Long selectedOptionId) {
        SchoolPaperAttempt attempt = requireOwnAttempt(attemptId, studentId);
        if (attempt.getStatus() != AttemptStatus.IN_PROGRESS) {
            throw new BadRequestException("Attempt is no longer in progress");
        }
        Question q = questionRepository.findById(questionId)
                .orElseThrow(() -> new IllegalArgumentException("Question not found"));
        if (!attempt.getSchoolPaperId().equals(q.getSchoolPaperId())) {
            throw new IllegalArgumentException("Question does not belong to this paper");
        }
        SchoolStudentAnswer ans = answerRepository.findByAttemptIdAndQuestionId(attemptId, questionId)
                .orElseGet(() -> new SchoolStudentAnswer(attemptId, questionId, null));

        if (q.getType() == QuestionType.MCQ && selectedOptionId != null) {
            // Option-based MCQ. IDOR guard: the selected option must belong to THIS question.
            QuestionOption opt = optionRepository.findById(selectedOptionId)
                    .orElseThrow(() -> new IllegalArgumentException("Option not found"));
            if (opt.getQuestion() == null || !opt.getQuestion().getId().equals(questionId)) {
                throw new IllegalArgumentException("Option does not belong to this question");
            }
            ans.setSelectedOptionId(opt.getId());
            // Store a readable label so the teacher review screen shows the chosen option.
            ans.setAnswerText(opt.getKeyLabel() != null ? opt.getKeyLabel() + ". " + opt.getText() : opt.getText());
        } else {
            // Essay, legacy text-MCQ (no options), or an MCQ with no selection yet.
            ans.setAnswerText(answerText);
            ans.setSelectedOptionId(null);
        }
        return answerRepository.save(ans);
    }

    /**
     * Image-answer for a handwritten response: store the image, AI-extract its text, and use the
     * extracted text as the answer (the student can still edit it before submitting). Returns the
     * saved answer (incl. imageUrl + extractedText).
     */
    @Transactional
    public SchoolStudentAnswer answerWithImage(Long studentId, Long attemptId, Long questionId,
            org.springframework.web.multipart.MultipartFile file) {
        SchoolPaperAttempt attempt = requireOwnAttempt(attemptId, studentId);
        if (attempt.getStatus() != AttemptStatus.IN_PROGRESS) {
            throw new BadRequestException("Attempt is no longer in progress");
        }
        Question q = questionRepository.findById(questionId)
                .orElseThrow(() -> new IllegalArgumentException("Question not found"));
        if (!attempt.getSchoolPaperId().equals(q.getSchoolPaperId())) {
            throw new IllegalArgumentException("Question does not belong to this paper");
        }
        String imageUrl;
        String extracted;
        try {
            imageUrl = fileStorageService.storeFile(file, "school-answers");
            extracted = aiService.extractTextFromImage(file, null, null, "answer");
        } catch (Exception e) {
            throw new IllegalStateException("Could not process the image: " + e.getMessage(), e);
        }
        SchoolStudentAnswer ans = answerRepository.findByAttemptIdAndQuestionId(attemptId, questionId)
                .orElseGet(() -> new SchoolStudentAnswer(attemptId, questionId, null));
        ans.setImageUrl(imageUrl);
        ans.setExtractedText(extracted);
        ans.setAnswerText(extracted); // marked text = extracted; student may overwrite before submit
        return answerRepository.save(ans);
    }

    @Transactional
    public SchoolPaperAttempt submit(Long studentId, Long attemptId) {
        SchoolPaperAttempt attempt = requireOwnAttempt(attemptId, studentId);
        if (attempt.getStatus() != AttemptStatus.IN_PROGRESS) {
            throw new BadRequestException("Attempt already submitted");
        }
        int aiTotal = 0;
        for (SchoolStudentAnswer ans : answerRepository.findByAttemptId(attemptId)) {
            Question q = questionRepository.findById(ans.getQuestionId()).orElse(null);
            Integer awarded = markAnswer(q, ans);
            ans.setMarksAwarded(awarded);
            answerRepository.save(ans);
            if (awarded != null) {
                aiTotal += awarded;
            }
        }
        Instant now = Instant.now();
        attempt.setAiMark(aiTotal);
        attempt.setCompletedAt(now);
        attempt.setTimeTakenMinutes((int) Duration.between(attempt.getStartedAt(), now).toMinutes());
        attempt.setStatus(AttemptStatus.SUBMITTED);
        // Free-text answers are marked by the AI after this transaction commits (never inside it).
        boolean needsAi = markingPersistence.needsAiMarking(attempt.getSchoolPaperId());
        attempt.setAiMarkingStatus(needsAi ? SchoolMarkingPersistenceService.PENDING
                : SchoolMarkingPersistenceService.COMPLETED);
        SchoolPaperAttempt saved = attemptRepository.save(attempt);
        if (needsAi) {
            dispatchAiMarkingAfterCommit(saved.getId(), saved.getSchoolId());
        }
        return saved;
    }

    private void dispatchAiMarkingAfterCommit(Long attemptId, Long schoolId) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            markingService.markAttempt(attemptId, schoolId);
                        }
                    });
        } else {
            markingService.markAttempt(attemptId, schoolId);
        }
    }

    /** Hard cap on teacher-triggered AI runs per attempt (automatic retries have their own, lower cap). */
    private static final int MAX_TOTAL_AI_RUNS = 10;
    private static final long RETRY_COOLDOWN_SECONDS = 30;

    /**
     * Teacher: re-run AI marking. By default it RESUMES from the saved checkpoints (only unmarked questions
     * cost tokens); {@code full=true} discards them and re-marks everything. Bounded: not while a run is
     * active, not within the cooldown after a successful run, and never beyond {@link #MAX_TOTAL_AI_RUNS} runs per attempt.
     */
    @Transactional
    public SchoolPaperAttempt retryAiMarking(Long attemptId, boolean full) {
        SchoolPaperAttempt attempt = attemptRepository.findByIdAndSchoolId(attemptId, requireTenant())
                .orElseThrow(() -> new IllegalArgumentException("Attempt not found in this school"));
        if (attempt.getStatus() == AttemptStatus.IN_PROGRESS) {
            throw new BadRequestException("The student has not submitted this attempt yet");
        }
        if (!markingPersistence.needsAiMarking(attempt.getSchoolPaperId())) {
            throw new BadRequestException("This paper has no free-text questions to mark");
        }
        LocalDateTime last = attempt.getAiMarkingLastAt();
        boolean active = SchoolMarkingPersistenceService.RUNNING.equals(attempt.getAiMarkingStatus())
                && last != null && last.isAfter(LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(10));
        if (active) {
            throw new BadRequestException("AI marking is already running for this attempt");
        }
        if (!SchoolMarkingPersistenceService.FAILED.equals(attempt.getAiMarkingStatus())
                && last != null && last.isAfter(LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(RETRY_COOLDOWN_SECONDS))) {
            throw new BadRequestException("Please wait a moment before retrying AI marking");
        }
        if (attempt.getAiMarkingTries() >= MAX_TOTAL_AI_RUNS) {
            throw new BadRequestException("AI marking has been run too many times for this attempt; mark it manually with an override");
        }
        markingPersistence.markPending(attemptId, attempt.getSchoolId(), full);
        dispatchAiMarkingAfterCommit(attempt.getId(), attempt.getSchoolId());
        return attemptRepository.findByIdAndSchoolId(attemptId, attempt.getSchoolId()).orElse(attempt);
    }

    /** Rule-based MCQ marking (deterministic). Extended answers are AI-marked after commit (see submit). */
    private Integer markAnswer(Question q, SchoolStudentAnswer ans) {
        if (q == null) {
            return null;
        }
        if (q.getType() == QuestionType.MCQ) {
            int max = q.getMarks() != null ? q.getMarks() : 1;
            List<QuestionOption> opts = optionRepository.findByQuestionIdOrderByOrderIndexAsc(q.getId());
            if (!opts.isEmpty()) {
                // Mark by option identity: full marks iff the selected option is the correct one.
                Long correctId = opts.stream().filter(o -> Boolean.TRUE.equals(o.getIsCorrect()))
                        .map(QuestionOption::getId).findFirst().orElse(null);
                return correctId != null && correctId.equals(ans.getSelectedOptionId()) ? max : 0;
            }
            // Legacy text-MCQ (no options authored): fall back to a case-insensitive text compare.
            boolean correct = q.getCorrectAnswerText() != null && ans.getAnswerText() != null
                    && q.getCorrectAnswerText().trim().equalsIgnoreCase(ans.getAnswerText().trim());
            return correct ? max : 0;
        }
        return null; // essay/extended: scored by AI pipeline / teacher
    }

    // ---------- Teacher review ----------

    @Transactional(readOnly = true)
    public List<SchoolPaperAttempt> listForPaper(Long paperId) {
        return attemptRepository.findBySchoolPaperIdAndSchoolId(paperId, requireTenant());
    }

    /** Per-question answers + AI mark/feedback + marking scheme for a teacher to review one attempt. */
    @Transactional(readOnly = true)
    public List<com.eduapp.backend.dto.AttemptAnswerReviewDto> listAnswersForReview(Long attemptId) {
        // Tenant guard: the attempt must belong to the caller's school.
        attemptRepository.findByIdAndSchoolId(attemptId, requireTenant())
                .orElseThrow(() -> new IllegalArgumentException("Attempt not found in this school"));
        return answerRepository.findByAttemptId(attemptId).stream().map(ans -> {
            Question q = questionRepository.findById(ans.getQuestionId()).orElse(null);
            return new com.eduapp.backend.dto.AttemptAnswerReviewDto(
                    ans.getQuestionId(),
                    q != null ? q.getText() : null,
                    q != null ? q.getMarks() : null,
                    q != null ? q.getCorrectAnswerText() : null,
                    ans.getAnswerText(),
                    ans.getImageUrl(),
                    ans.getMarksAwarded(),
                    ans.getAiFeedback());
        }).toList();
    }

    @Transactional
    public SchoolPaperAttempt teacherOverride(Long attemptId, Integer overrideMark, String note) {
        if (note == null || note.isBlank()) {
            throw new BadRequestException("A justification note is required to override a mark");
        }
        SchoolPaperAttempt attempt = attemptRepository.findByIdAndSchoolId(attemptId, requireTenant())
                .orElseThrow(() -> new IllegalArgumentException("Attempt not found in this school"));
        attempt.setTeacherOverrideMark(overrideMark);
        attempt.setTeacherOverrideNote(note);
        attempt.setTeacherReviewedAt(LocalDateTime.now());
        attempt.setStatus(AttemptStatus.GRADED);
        return attemptRepository.save(attempt);
    }

    // ---------- Student result (gated by results_released) ----------

    @Transactional(readOnly = true)
    public SchoolPaperAttempt getOwnAttempt(Long studentId, Long attemptId) {
        return requireOwnAttempt(attemptId, studentId);
    }

    @Transactional(readOnly = true)
    public boolean areResultsReleased(Long schoolPaperId) {
        return paperRepository.findByIdAndSchoolId(schoolPaperId, requireTenant())
                .map(SchoolPaper::isResultsReleased)
                .orElse(false);
    }

    /**
     * The student's own result with a per-question breakdown. Total marks are always returned;
     * the breakdown (and anything that reveals the marking scheme — correct options, model answers,
     * feedback) is included ONLY once the teacher has released results.
     */
    @Transactional(readOnly = true)
    public StudentAttemptResultDto buildResult(Long studentId, Long attemptId) {
        SchoolPaperAttempt attempt = requireOwnAttempt(attemptId, studentId);
        boolean released = areResultsReleased(attempt.getSchoolPaperId());
        StudentAttemptResultDto dto = StudentAttemptResultDto.of(attempt, released);

        List<Question> questions = questionRepository.findBySchoolPaperId(attempt.getSchoolPaperId());
        dto.setTotalMarks(questions.stream().mapToInt(q -> q.getMarks() != null ? q.getMarks() : 0).sum());

        boolean markingDone = attempt.getTeacherOverrideMark() != null || attempt.getAiMarkingStatus() == null
                || (SchoolMarkingPersistenceService.COMPLETED.equals(attempt.getAiMarkingStatus()) && !attempt.isAiFlagged());
        if (!released || !markingDone) {
            return dto; // withhold the breakdown (and marking scheme) until released AND fully marked (no partial scores)
        }

        Map<Long, SchoolStudentAnswer> ansByQ = answerRepository.findByAttemptId(attemptId).stream()
                .collect(Collectors.toMap(SchoolStudentAnswer::getQuestionId, a -> a, (a, b) -> a));
        List<Long> mcqIds = questions.stream()
                .filter(q -> q.getType() == QuestionType.MCQ).map(Question::getId).toList();
        Map<Long, List<QuestionOption>> optsByQ = mcqIds.isEmpty() ? Map.of()
                : optionRepository.findByQuestionIdInOrderByOrderIndexAsc(mcqIds).stream()
                        .collect(Collectors.groupingBy(o -> o.getQuestion().getId()));

        List<StudentAnswerResultDto> rows = new ArrayList<>();
        for (Question q : questions) {
            SchoolStudentAnswer a = ansByQ.get(q.getId());
            StudentAnswerResultDto r = new StudentAnswerResultDto();
            r.setQuestionId(q.getId());
            r.setQuestionText(q.getText());
            r.setType(q.getType() != null ? q.getType().name() : null);
            r.setMaxMarks(q.getMarks());
            r.setMarksAwarded(a != null ? a.getMarksAwarded() : null);
            r.setAnswerText(a != null ? a.getAnswerText() : null);
            r.setImageUrl(a != null ? a.getImageUrl() : null);
            r.setAiFeedback(a != null ? a.getAiFeedback() : null);
            r.setCorrectAnswerText(q.getCorrectAnswerText());
            r.setModelAnswerImageUrl(q.getModelAnswerImageUrl());
            Long selectedOptionId = a != null ? a.getSelectedOptionId() : null;
            r.setSelectedOptionId(selectedOptionId);
            if (q.getType() == QuestionType.MCQ) {
                r.setOptions(optsByQ.getOrDefault(q.getId(), List.of()).stream()
                        .map(o -> StudentResultOptionDto.from(o, selectedOptionId)).toList());
            }
            rows.add(r);
        }
        dto.setAnswers(rows);
        return dto;
    }
}
