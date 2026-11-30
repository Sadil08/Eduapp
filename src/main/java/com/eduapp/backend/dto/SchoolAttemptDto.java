package com.eduapp.backend.dto;

import com.eduapp.backend.model.SchoolPaperAttempt;
import com.eduapp.backend.model.User;

import java.time.Instant;
import java.time.LocalDateTime;

/** Teacher-facing view of an attempt (shows AI mark, override and the effective mark). */
public class SchoolAttemptDto {
    private Long id;
    private Long studentId;
    private String studentName;  // for the teacher review screen
    private String studentEmail;
    private Long schoolPaperId;
    private String status;
    private Integer aiMark;
    private Integer teacherOverrideMark;
    private String teacherOverrideNote;
    private Integer effectiveMark;
    private LocalDateTime teacherReviewedAt;
    private Integer timeTakenMinutes;
    private Instant startedAt;
    private String aiMarkingStatus;
    private String aiMarkingError;
    private String aiOverallFeedback;
    private boolean aiFlagged;

    public static SchoolAttemptDto from(SchoolPaperAttempt a) {
        SchoolAttemptDto d = new SchoolAttemptDto();
        d.id = a.getId();
        d.studentId = a.getStudentId();
        d.schoolPaperId = a.getSchoolPaperId();
        d.status = a.getStatus().name();
        d.startedAt = a.getStartedAt();
        d.aiMark = a.getAiMark();
        d.teacherOverrideMark = a.getTeacherOverrideMark();
        d.teacherOverrideNote = a.getTeacherOverrideNote();
        d.effectiveMark = a.getEffectiveMark();
        d.teacherReviewedAt = a.getTeacherReviewedAt();
        d.timeTakenMinutes = a.getTimeTakenMinutes();
        d.aiMarkingStatus = a.getAiMarkingStatus();
        d.aiMarkingError = a.getAiMarkingError();
        d.aiOverallFeedback = a.getAiOverallFeedback();
        d.aiFlagged = a.isAiFlagged();
        return d;
    }

    /** Enriched with the student's identity for teacher review screens. */
    public static SchoolAttemptDto from(SchoolPaperAttempt a, User student) {
        SchoolAttemptDto d = from(a);
        if (student != null) {
            d.studentName = student.getUsername();
            d.studentEmail = student.getEmail();
        }
        return d;
    }

    public Long getId() { return id; }
    public Long getStudentId() { return studentId; }
    public String getStudentName() { return studentName; }
    public String getStudentEmail() { return studentEmail; }
    public Long getSchoolPaperId() { return schoolPaperId; }
    public String getStatus() { return status; }
    public Integer getAiMark() { return aiMark; }
    public Integer getTeacherOverrideMark() { return teacherOverrideMark; }
    public String getTeacherOverrideNote() { return teacherOverrideNote; }
    public Integer getEffectiveMark() { return effectiveMark; }
    public LocalDateTime getTeacherReviewedAt() { return teacherReviewedAt; }
    public Integer getTimeTakenMinutes() { return timeTakenMinutes; }
    public Instant getStartedAt() { return startedAt; }
    public String getAiMarkingStatus() { return aiMarkingStatus; }
    public String getAiMarkingError() { return aiMarkingError; }
    public String getAiOverallFeedback() { return aiOverallFeedback; }
    public boolean isAiFlagged() { return aiFlagged; }
}
