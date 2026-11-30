package com.eduapp.backend.service;

import com.eduapp.backend.model.SchoolPaperAttempt;
import com.eduapp.backend.repository.SchoolPaperAttemptRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Self-healing for class-paper AI marking (the school-tier twin of {@link MarkingSweeper}). Re-dispatches
 * attempts that are queued but never started (e.g. the JVM died between commit and dispatch), stuck RUNNING
 * (crashed mid-batch) or FAILED — with exponential back-off, a hard cap on automatic tries, and a max age.
 * Re-dispatch resumes from the checkpoints, so only unmarked questions cost tokens. Attempts that exhaust the
 * automatic tries stay FAILED with a clear message and a teacher can still retry manually.
 */
@Component
public class SchoolMarkingSweeper {

    private static final Logger logger = LoggerFactory.getLogger(SchoolMarkingSweeper.class);
    private static final long SWEEP_LOCK_KEY = 4_270_010_002L; // distinct from MarkingSweeper's lock
    private static final int BATCH = 20;

    private final SchoolPaperAttemptRepository attemptRepository;
    private final SchoolMarkingService markingService;

    @PersistenceContext
    private EntityManager entityManager;

    @Value("${marking.max-auto-tries:5}")
    private int maxAutoTries;

    @Value("${marking.sweeper.backoff-base-seconds:60}")
    private long backoffBaseSeconds;

    public SchoolMarkingSweeper(SchoolPaperAttemptRepository attemptRepository, SchoolMarkingService markingService) {
        this.attemptRepository = attemptRepository;
        this.markingService = markingService;
    }

    @Scheduled(fixedDelayString = "${marking.school-sweeper.fixed-delay-ms:120000}",
            initialDelayString = "${marking.school-sweeper.initial-delay-ms:90000}")
    public void scheduledSweep() {
        int n = sweepOnce();
        if (n > 0) {
            logger.info("SchoolMarkingSweeper re-dispatched {} attempt(s)", n);
        }
    }

    @Transactional
    public int sweepOnce() {
        Boolean gotLock = (Boolean) entityManager.createNativeQuery("SELECT pg_try_advisory_xact_lock(:k)")
                .setParameter("k", SWEEP_LOCK_KEY).getSingleResult();
        if (!Boolean.TRUE.equals(gotLock)) {
            return 0; // another instance is sweeping
        }
        LocalDateTime now = LocalDateTime.now(java.time.ZoneOffset.UTC);
        List<SchoolPaperAttempt> due = attemptRepository.findDueForMarking(maxAutoTries,
                Instant.now().minus(Duration.ofHours(24)),
                now.minusMinutes(2),                // queued but never started
                now.minusMinutes(10),               // RUNNING but silent
                now.minusSeconds(backoffBaseSeconds), // FAILED: base gap; exponential part checked below
                PageRequest.of(0, BATCH));
        int dispatched = 0;
        for (SchoolPaperAttempt a : due) {
            if ("FAILED".equals(a.getAiMarkingStatus())) {
                long wait = backoffBaseSeconds * (1L << Math.min(a.getAiMarkingTries(), 6));
                if (a.getAiMarkingLastAt() != null && a.getAiMarkingLastAt().isAfter(now.minusSeconds(wait))) {
                    continue; // not due yet (exponential back-off)
                }
            }
            markingService.markAttempt(a.getId(), a.getSchoolId()); // @Async via proxy
            dispatched++;
        }
        return dispatched;
    }
}
