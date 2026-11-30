package com.eduapp.backend.controller;

import jakarta.validation.Valid;

import com.eduapp.backend.dto.SchoolClassDto;
import com.eduapp.backend.service.SchoolClassService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * School-tier class management (WP-5). Tenant scoping is enforced entirely by
 * {@link SchoolClassService} via the request's {@code TenantContext} — no school id
 * is accepted from the client.
 */
@RestController
@RequestMapping("/api/school/classes")
@PreAuthorize("hasAnyRole('SCHOOL_ADMIN','TEACHER')")
public class SchoolClassController {

    private final SchoolClassService service;

    public SchoolClassController(SchoolClassService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<List<SchoolClassDto>> list() {
        List<SchoolClassDto> classes = service.listForCurrentTenant().stream()
                .map(SchoolClassDto::from)
                .toList();
        return ResponseEntity.ok(classes);
    }

    @GetMapping("/{id}")
    public ResponseEntity<SchoolClassDto> get(@PathVariable Long id) {
        return ResponseEntity.ok(SchoolClassDto.from(service.getForCurrentTenant(id)));
    }

    @PostMapping
    public ResponseEntity<SchoolClassDto> create(@Valid @RequestBody SchoolClassDto req,
            @org.springframework.security.core.annotation.AuthenticationPrincipal
            com.eduapp.backend.security.AuthenticatedUser caller) {
        // A teacher who creates a class teaches it (and a client-supplied teacherId is ignored for
        // teachers); a school admin may name the teacher. Without this the creator got 403 on their own class.
        Long teacherId = (caller != null && caller.getRole() == com.eduapp.backend.model.Role.TEACHER)
                ? caller.getUserId()
                : req.getTeacherId();
        return ResponseEntity.ok(SchoolClassDto.from(
                service.create(teacherId, req.getName(), req.getSubject(), req.getYearGroup())));
    }

    // BT-4.6: only a SCHOOL_ADMIN manages the teacher roster of a class.
    @PostMapping("/{id}/teachers/{teacherId}")
    @PreAuthorize("hasRole('SCHOOL_ADMIN')")
    public ResponseEntity<SchoolClassDto> assignTeacher(@PathVariable Long id, @PathVariable Long teacherId) {
        return ResponseEntity.ok(SchoolClassDto.from(service.assignTeacher(id, teacherId)));
    }

    @DeleteMapping("/{id}/teachers/{teacherId}")
    @PreAuthorize("hasRole('SCHOOL_ADMIN')")
    public ResponseEntity<SchoolClassDto> removeTeacher(@PathVariable Long id, @PathVariable Long teacherId) {
        return ResponseEntity.ok(SchoolClassDto.from(service.removeTeacher(id, teacherId)));
    }
}
