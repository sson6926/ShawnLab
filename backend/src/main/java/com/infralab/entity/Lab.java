package com.infralab.entity;

import com.infralab.enums.LabDifficulty;
import com.infralab.enums.LabStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "labs")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Lab extends BaseEntity {
    @Column(nullable = false, unique = true, length = 150)
    private String slug;

    @Column(nullable = false, length = 255)
    private String title;

    @Column(columnDefinition = "text")
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private LabDifficulty difficulty;

    @Column(columnDefinition = "text")
    private String thumbnailUrl;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private LabStatus status;

    @Column(nullable = false, updatable = false)
    private UUID createdBy;

    public Lab(String slug, String title, String description, LabDifficulty difficulty, String thumbnailUrl,
            UUID createdBy) {
        this.slug = slug;
        this.title = title;
        this.description = description;
        this.difficulty = difficulty;
        this.thumbnailUrl = thumbnailUrl;
        this.status = LabStatus.DRAFT;
        this.createdBy = createdBy;
    }
}
