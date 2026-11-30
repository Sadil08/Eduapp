package com.eduapp.backend.dto;

import com.eduapp.backend.model.PaperType;
import jakarta.validation.constraints.NotBlank;
import java.math.BigDecimal;
import java.util.List;

public class PaperBundleDto {
    private Long id;
    // N-S9: create/update are full-replace, so a bundle always needs a name.
    @NotBlank(message = "Bundle name is required")
    private String name;
    private String description;
    @jakarta.validation.constraints.DecimalMin(value = "0.00", message = "Price cannot be negative")
    @jakarta.validation.constraints.Digits(integer = 8, fraction = 2, message = "Price must have at most 2 decimals")
    private BigDecimal price;
    private PaperType type;
    private Long examTypeId;
    private String examTypeName;
    private Long subjectId;
    private Long lessonId;
    private Boolean isPastPaper;
    private List<PaperDto> papers;

    public PaperBundleDto() {
    }

    public PaperBundleDto(Long id, String name, String description, BigDecimal price, PaperType type,
            Long examTypeId, String examTypeName,
            Long subjectId, Long lessonId, Boolean isPastPaper, List<PaperDto> papers) {
        this.id = id;
        this.name = name;
        this.description = description;
        this.price = price;
        this.type = type;
        this.examTypeId = examTypeId;
        this.examTypeName = examTypeName;
        this.subjectId = subjectId;
        this.lessonId = lessonId;
        this.isPastPaper = isPastPaper;
        this.papers = papers;
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public BigDecimal getPrice() {
        return price;
    }

    public void setPrice(BigDecimal price) {
        this.price = price;
    }

    public PaperType getType() {
        return type;
    }

    public void setType(PaperType type) {
        this.type = type;
    }

    public Long getExamTypeId() {
        return examTypeId;
    }

    public void setExamTypeId(Long examTypeId) {
        this.examTypeId = examTypeId;
    }

    public String getExamTypeName() {
        return examTypeName;
    }

    public void setExamTypeName(String examTypeName) {
        this.examTypeName = examTypeName;
    }

    public Long getSubjectId() {
        return subjectId;
    }

    public void setSubjectId(Long subjectId) {
        this.subjectId = subjectId;
    }

    public Long getLessonId() {
        return lessonId;
    }

    public void setLessonId(Long lessonId) {
        this.lessonId = lessonId;
    }

    public Boolean getIsPastPaper() {
        return isPastPaper;
    }

    public void setIsPastPaper(Boolean isPastPaper) {
        this.isPastPaper = isPastPaper;
    }

    public List<PaperDto> getPapers() {
        return papers;
    }

    public void setPapers(List<PaperDto> papers) {
        this.papers = papers;
    }
}
