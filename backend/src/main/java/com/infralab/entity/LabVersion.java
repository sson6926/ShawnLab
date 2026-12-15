package com.infralab.entity;

import com.infralab.enums.LabVersionStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "lab_versions")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class LabVersion extends BaseEntity {
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "lab_id", nullable = false, updatable = false)
    private Lab lab;

    @Column(nullable = false, updatable = false)
    private int versionNumber;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private LabVersionStatus status;

    @Column(columnDefinition = "text")
    private String introduction;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    private Map<String, Object> environmentSpec;

    private Integer durationSeconds;
    private Integer idleTimeoutSeconds;

    @Column(nullable = false, updatable = false)
    private UUID createdBy;

    private Instant publishedAt;

    private LabVersion(Lab lab, int versionNumber, UUID createdBy) {
        this.lab = lab;
        this.versionNumber = versionNumber;
        this.status = LabVersionStatus.DRAFT;
        this.createdBy = createdBy;
    }

    public static LabVersion initialDraft(Lab lab) {
        return new LabVersion(lab, 1, lab.getCreatedBy());
    }
}
