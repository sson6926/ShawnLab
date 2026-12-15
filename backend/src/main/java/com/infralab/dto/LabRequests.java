package com.infralab.dto;

import com.infralab.enums.LabDifficulty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public final class LabRequests {
    private LabRequests() {}

    public record Create(
            @NotBlank @Size(max = 255) String title,
            @NotBlank @Size(max = 150) @Pattern(regexp = "[a-z0-9]+(?:-[a-z0-9]+)*") String slug,
            String description,
            @NotNull LabDifficulty difficulty,
            String thumbnailUrl) {}
}
