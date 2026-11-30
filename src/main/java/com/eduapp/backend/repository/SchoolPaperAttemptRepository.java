package com.eduapp.backend.repository;

import com.eduapp.backend.model.SchoolPaperAttempt;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Pageable;
import java.time.LocalDateTime;

import java.util.List;
import java.util.Optional;

/** Tenant-scoped (ArchUnit forbids raw {@code findAll()}). */
@TenantScoped
public interface SchoolPaperAttemptRepository extends JpaRepository<SchoolPaperAttempt, Long> {

    Optional<SchoolPaperAttempt> findByIdAndSchoolId(Long id, Long schoolId);

    Optional<SchoolPaperAttempt> findBySchoolPaperIdAndStudentId(Long schoolPaperId, Long studentId);

    List<SchoolPaperAttempt> findBySchoolPaperIdAndSchoolId(Long schoolPaperId, Long schoolId);

    /**
     * Atomically take the right to run AI marking for an attempt (compare-and-set), so a live run, the sweeper
     * and a teacher's retry can never mark the same attempt concurrently (no double token spend). Succeeds
     * (returns 1) only if the attempt is queued/failed, or a previous RUNNING claim has gone stale.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE SchoolPaperAttempt a SET a.aiMarkingStatus = 'RUNNING', a.aiMarkingLastAt = :now, "
            + "a.aiMarkingTries = a.aiMarkingTries + 1 "
            + "WHERE a.id = :id AND a.schoolId = :schoolId AND a.status <> com.eduapp.backend.model.AttemptStatus.IN_PROGRESS "
            + "AND (a.aiMarkingStatus IN ('PENDING', 'FAILED') OR a.aiMarkingStatus IS NULL "
            + "OR (a.aiMarkingStatus = 'RUNNING' AND a.aiMarkingLastAt < :staleBefore))")
    int claimForMarking(@Param("id") Long id, @Param("schoolId") Long schoolId,
            @Param("now") LocalDateTime now, @Param("staleBefore") LocalDateTime staleBefore);

    /** AI-marking runs started for a school since {@code since} — the per-school daily spend guard. */
    long countBySchoolIdAndAiMarkingLastAtAfter(Long schoolId, LocalDateTime since);

    /** Sweeper: queued/stuck/failed attempts that are due another go (cross-tenant on purpose; no tenant data returned to users). */
    @Query("SELECT a FROM SchoolPaperAttempt a WHERE a.status <> com.eduapp.backend.model.AttemptStatus.IN_PROGRESS "
            + "AND a.aiMarkingTries < :maxTries AND a.completedAt > :notOlderThan "
            + "AND ((a.aiMarkingStatus = 'PENDING' AND (a.aiMarkingLastAt IS NULL OR a.aiMarkingLastAt < :stalePending)) "
            + "  OR (a.aiMarkingStatus = 'RUNNING' AND a.aiMarkingLastAt < :staleRunning) "
            + "  OR (a.aiMarkingStatus = 'FAILED' AND a.aiMarkingLastAt < :failedBefore)) "
            + "ORDER BY a.completedAt ASC")
    List<SchoolPaperAttempt> findDueForMarking(@Param("maxTries") int maxTries,
            @Param("notOlderThan") java.time.Instant notOlderThan,
            @Param("stalePending") LocalDateTime stalePending, @Param("staleRunning") LocalDateTime staleRunning,
            @Param("failedBefore") LocalDateTime failedBefore, Pageable pageable);
}
