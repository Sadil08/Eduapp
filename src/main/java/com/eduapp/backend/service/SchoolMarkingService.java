package com.eduapp.backend.service;

import com.eduapp.backend.security.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * Asynchronously AI-marks the free-text answers of a submitted class-paper attempt. Not
 * {@code @Transactional}: model calls must never hold a DB connection (NFR-TXN-1); the short read/write
 * transactions live in {@link SchoolMarkingPersistenceService}. Runs on an async thread, so the tenant is
 * re-established from the attempt's own school id.
 *
 * <p>Guardrails: an atomic claim (no concurrent double-marking), a per-school daily run budget, bounded
 * batches, checkpoint-after-every-batch (resume without re-spending tokens), transient-fault back-off in
 * {@link AIAnalysisService}, and an attempt limit enforced by {@link SchoolMarkingSweeper}.
 */
@Service
public class SchoolMarkingService {

    private static final Logger logger = LoggerFactory.getLogger(SchoolMarkingService.class);

    private final SchoolMarkingPersistenceService persistence;
    private final AIAnalysisService aiAnalysisService;

    @Value("${marking.batch-size:10}")
    private int batchSize;

    @Value("${marking.school.daily-limit:5000}")
    private long dailyLimit;

    /** A RUNNING claim older than this is considered dead (JVM crash) and may be taken over. */
    @Value("${marking.school.stale-running-minutes:10}")
    private long staleRunningMinutes;

    public SchoolMarkingService(SchoolMarkingPersistenceService persistence, AIAnalysisService aiAnalysisService) {
        this.persistence = persistence;
        this.aiAnalysisService = aiAnalysisService;
    }

    @Async
    public void markAttempt(Long attemptId, Long schoolId) {
        TenantContext.setSchoolId(schoolId);
        try {
            if (!persistence.claim(attemptId, schoolId, LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(staleRunningMinutes))) {
                logger.info("School AI marking for attempt {} is already running or finished; skipping", attemptId);
                return;
            }
            if (persistence.runsToday(schoolId) > dailyLimit) {
                logger.error("School {} exceeded the daily AI marking limit ({}); attempt {} not marked", schoolId, dailyLimit, attemptId);
                persistence.recordError(attemptId, schoolId,
                        "Your school has reached today's AI marking limit. Marking will resume automatically tomorrow.");
                return;
            }
            logger.info("Starting school AI marking for attempt {}", attemptId);
            int guard = 0;
            while (guard++ < 50) {
                String prompt = persistence.buildPrompt(attemptId, schoolId, Math.max(1, batchSize));
                if (prompt == null) {
                    break; // everything (still) unmarked has been handled
                }
                MarkingResult result = aiAnalysisService.markPrompt(prompt);
                int before = persistence.unmarkedCount(attemptId, schoolId);
                int remaining = persistence.persistBatch(attemptId, schoolId, result); // checkpoint
                if (remaining >= before) {
                    throw new IllegalStateException("AI returned no usable marks for the remaining questions");
                }
            }
            int left = persistence.unmarkedCount(attemptId, schoolId);
            if (left > 0) {
                throw new IllegalStateException(left + " question(s) still unmarked — marking will resume from here");
            }
            String overall = null;
            try {
                overall = aiAnalysisService.overallFeedback(persistence.buildOverallPrompt(attemptId, schoolId));
            } catch (Exception e) {
                logger.warn("Overall feedback unavailable for attempt {} ({}); using a generated summary", attemptId, e.toString());
            }
            persistence.finalizeMarking(attemptId, schoolId, overall);
        } catch (Exception e) {
            logger.error("School AI marking failed for attempt {}", attemptId, e);
            try {
                persistence.recordError(attemptId, schoolId, AIAnalysisService.toUserFacingError(e));
            } catch (Exception inner) {
                logger.error("Could not record school marking error for attempt {}", attemptId, inner);
            }
        } finally {
            TenantContext.clear();
        }
    }
}
