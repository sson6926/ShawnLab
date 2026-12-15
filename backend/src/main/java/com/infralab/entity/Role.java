package com.infralab.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "roles")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Role {
    @Id
    @Getter
    private UUID id;

    @Column(nullable = false, unique = true, length = 50)
    @Getter
    private String name;

    @Column(length = 255)
    private String description;

    @Column(nullable = false)
    private Instant createdAt;
}
