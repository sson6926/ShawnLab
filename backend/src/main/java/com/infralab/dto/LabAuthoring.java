package com.infralab.dto;

import com.infralab.enums.LabDifficulty;
import com.infralab.enums.LabStatus;
import com.infralab.enums.LabVersionStatus;
import jakarta.validation.constraints.NotNull;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public final class LabAuthoring {
    private LabAuthoring() {}

    public record AdminLab(UUID id, String slug, String title, String description, String thumbnailUrl,
            LabDifficulty difficulty, LabStatus status, UUID draftVersionId, UUID publishedVersionId,
            OffsetDateTime createdAt, OffsetDateTime updatedAt) {}

    public record VersionSummary(UUID id, UUID labId, int versionNumber, LabVersionStatus status,
            OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime publishedAt) {}

    public record VersionDetail(UUID id, UUID labId, int versionNumber, LabVersionStatus status,
            OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime publishedAt, DraftContent content) {}

    public record VersionRead(VersionDetail detail, long revision) {}

    public record CloneVersion(@NotNull UUID sourceVersionId) {}

    public record DraftContent(String introduction, Integer durationSeconds, Environment environment, List<Step> steps) {}
    public record Environment(List<Node> nodes) {}
    public record Node(String name, String profile, Integer cpuMillicores, Integer memoryMiB, Boolean terminalEnabled) {}
    public record Step(String key, String title, String instruction, String hint, List<Check> checks) {}
    public record Check(String name, String type, JsonNode configuration, String failureMessage) {}

    public record RuntimeProfile(String key, String label, int minCpuMillicores, int maxCpuMillicores,
            int minMemoryMiB, int maxMemoryMiB, boolean supportsTerminal, List<String> checkerTypes) {}
    public record RuntimeProfiles(List<RuntimeProfile> items) {}
}
