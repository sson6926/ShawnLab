package com.infralab.service;

import static com.infralab.exception.LabProblem.conflict;
import static com.infralab.exception.LabProblem.missing;

import com.infralab.dto.LabAuthoring.*;
import com.infralab.dto.PageResponse;
import com.infralab.enums.LabDifficulty;
import com.infralab.enums.LabStatus;
import com.infralab.enums.LabVersionStatus;
import com.infralab.exception.LabProblem;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class LabAuthoringService {
    private static final String LAB_COLUMNS = """
            SELECT l.*,
              (SELECT id FROM lab_versions WHERE lab_id=l.id AND status='DRAFT') AS draft_id,
              (SELECT id FROM lab_versions WHERE lab_id=l.id AND status='PUBLISHED') AS published_id
            FROM labs l
            """;
    private static final Set<String> METADATA = Set.of("title", "slug", "difficulty", "description", "thumbnailUrl");
    private final JdbcClient jdbc;
    private final LabRuntimeProfiles profiles;
    private final LabDraftValidation validation;
    private final LabAudit audit;
    private final JsonMapper json = JsonMapper.builder().build();

    LabAuthoringService(JdbcClient jdbc, LabRuntimeProfiles profiles, LabDraftValidation validation, LabAudit audit) {
        this.jdbc = jdbc;
        this.profiles = profiles;
        this.validation = validation;
        this.audit = audit;
    }

    public RuntimeProfiles runtimeProfiles() { return new RuntimeProfiles(profiles.summaries()); }

    @Transactional(readOnly = true)
    public PageResponse<AdminLab> list(int page, int size, String query, LabStatus status, LabDifficulty difficulty) {
        String filter = """
                WHERE (:query='' OR strpos(lower(l.title),lower(:query))>0 OR strpos(lower(l.slug),lower(:query))>0)
                  AND l.status=COALESCE(:status,l.status) AND l.difficulty=COALESCE(:difficulty,l.difficulty)
                """;
        String search = query == null ? "" : query.trim();
        var content = labFilter(LAB_COLUMNS + filter + " ORDER BY l.updated_at DESC,l.id ASC LIMIT :size OFFSET :offset", search, status, difficulty)
                .param("size", size).param("offset", (long) page * size).query(LabAuthoringService::adminLab).list();
        long total = labFilter("SELECT count(*) FROM labs l " + filter, search, status, difficulty).query(Long.class).single();
        return page(content, page, size, total);
    }

    private JdbcClient.StatementSpec labFilter(String sql, String query, LabStatus status, LabDifficulty difficulty) {
        return jdbc.sql(sql).param("query", query).param("status", status == null ? null : status.name())
                .param("difficulty", difficulty == null ? null : difficulty.name());
    }

    public AdminLab detail(UUID id) { return lab(id, false); }

    @Transactional
    public AdminLab update(UUID id, JsonNode patch) {
        AdminLab current = lab(id, true);
        editable(current);
        if (!patch.isObject()) throw badMetadata();
        for (var field : patch.properties()) if (!METADATA.contains(field.getKey())) throw badMetadata();
        String slug = field(patch, "slug", current.slug(), false, 150);
        String title = field(patch, "title", current.title(), false, 255);
        String difficulty = field(patch, "difficulty", current.difficulty().name(), false, 20);
        if (!slug.matches("[a-z0-9]+(?:-[a-z0-9]+)*")) throw badMetadata();
        try { LabDifficulty.valueOf(difficulty); } catch (IllegalArgumentException ex) { throw badMetadata(); }
        if (!slug.equals(current.slug()) && jdbc.sql("SELECT EXISTS(SELECT 1 FROM lab_versions WHERE lab_id=:id AND published_at IS NOT NULL)")
                .param("id", id).query(Boolean.class).single()) throw conflict("LAB_SLUG_LOCKED", "The published slug is permanent.");
        jdbc.sql("""
                UPDATE labs SET slug=:slug,title=:title,description=:description,difficulty=:difficulty,
                    thumbnail_url=:thumbnail,updated_at=clock_timestamp() WHERE id=:id
                """).param("slug", slug).param("title", title).param("difficulty", difficulty)
                .param("description", field(patch, "description", current.description(), true, Integer.MAX_VALUE))
                .param("thumbnail", field(patch, "thumbnailUrl", current.thumbnailUrl(), true, Integer.MAX_VALUE))
                .param("id", id).update();
        return lab(id, false);
    }

    @Transactional(readOnly = true)
    public PageResponse<VersionSummary> versions(UUID labId, int page, int size) {
        lab(labId, false);
        var content = jdbc.sql("""
                SELECT * FROM lab_versions WHERE lab_id=:lab ORDER BY version_number DESC LIMIT :size OFFSET :offset
                """).param("lab", labId).param("size", size).param("offset", (long) page * size)
                .query(LabAuthoringService::summary).list();
        long total = jdbc.sql("SELECT count(*) FROM lab_versions WHERE lab_id=:lab")
                .param("lab", labId).query(Long.class).single();
        return page(content, page, size, total);
    }

    @Transactional(readOnly = true)
    public VersionRead version(UUID labId, UUID versionId) { return read(versionRow(labId, versionId, false)); }

    @Transactional
    public VersionRead cloneVersion(UUID labId, UUID sourceId, UUID actor) {
        AdminLab lab = lab(labId, true);
        editable(lab);
        if (lab.draftVersionId() != null) throw conflict("DRAFT_ALREADY_EXISTS", "This lab already has a draft.");
        VersionRow source = versionRow(labId, sourceId, false);
        if (source.summary.status() == LabVersionStatus.DRAFT) {
            throw conflict("VERSION_NOT_PUBLISHED", "Choose a published or archived version as the source.");
        }
        UUID id = jdbc.sql("""
                INSERT INTO lab_versions(lab_id,version_number,created_by)
                SELECT :lab,COALESCE(max(version_number),0)+1,:actor FROM lab_versions WHERE lab_id=:lab RETURNING id
                """).param("lab", labId).param("actor", actor).query(UUID.class).single();
        DraftContent content = read(source).detail().content();
        storeContent(id, content, null, false);
        touch(labId);
        return read(versionRow(labId, id, false));
    }

    @Transactional
    public VersionRead save(UUID labId, UUID versionId, String match, DraftContent content) {
        AdminLab lab = lab(labId, true);
        VersionRow version = versionRow(labId, versionId, true);
        requireDraft(lab, version, match);
        validation.validate(content, false);
        storeContent(versionId, content, null, true);
        touch(labId);
        return read(versionRow(labId, versionId, false));
    }

    @Transactional
    public VersionRead publish(UUID labId, UUID versionId, String match, UUID actor, String requestId) {
        AdminLab lab = lab(labId, true);
        VersionRow version = versionRow(labId, versionId, true);
        requireDraft(lab, version, match);
        DraftContent content = read(version).detail().content();
        String spec = validation.validate(content, true);
        storeContent(versionId, content, spec, false);
        jdbc.sql("""
                UPDATE lab_versions SET status='ARCHIVED',edit_revision=edit_revision+1,updated_at=clock_timestamp()
                WHERE lab_id=:lab AND status='PUBLISHED'
                """).param("lab", labId).update();
        jdbc.sql("""
                UPDATE lab_versions SET status='PUBLISHED',edit_revision=edit_revision+1,
                    published_at=clock_timestamp(),updated_at=clock_timestamp() WHERE id=:id
                """).param("id", versionId).update();
        jdbc.sql("UPDATE labs SET status='PUBLISHED',updated_at=clock_timestamp() WHERE id=:id").param("id", labId).update();
        audit.record(actor, "LAB_PUBLISHED", versionId.toString(), requestId);
        return read(versionRow(labId, versionId, false));
    }

    @Transactional
    public void archive(UUID id, UUID actor, String requestId) {
        if (lab(id, true).status() == LabStatus.ARCHIVED) return;
        jdbc.sql("""
                UPDATE lab_versions SET status='ARCHIVED',edit_revision=edit_revision+1,updated_at=clock_timestamp()
                  WHERE lab_id=:lab AND status IN ('DRAFT','PUBLISHED')
                """).param("lab", id).update();
        jdbc.sql("UPDATE labs SET status='ARCHIVED',updated_at=clock_timestamp() WHERE id=:id").param("id", id).update();
        audit.record(actor, "LAB_ARCHIVED", id.toString(), requestId);
    }

    private void storeContent(UUID versionId, DraftContent content, String spec, boolean revision) {
        jdbc.sql("""
                UPDATE lab_versions SET introduction=:intro,duration_seconds=:duration,environment_spec=CAST(:spec AS jsonb),
                    authoring_content=CAST(:content AS jsonb),updated_at=clock_timestamp(),edit_revision=edit_revision+:revision
                WHERE id=:id
                """).param("intro", content.introduction()).param("duration", content.durationSeconds()).param("spec", spec)
                .param("content", json.writeValueAsString(content)).param("revision", revision ? 1 : 0).param("id", versionId).update();
        jdbc.sql("DELETE FROM lab_steps WHERE lab_version_id=:id").param("id", versionId).update();
        int position = 0;
        for (Step step : content.steps()) {
            UUID stepId = jdbc.sql("""
                    INSERT INTO lab_steps(lab_version_id,step_key,title,instruction,hint,position,max_score)
                    VALUES (:version,:key,:title,:instruction,:hint,:position,:score) RETURNING id
                    """).param("version", versionId).param("key", step.key()).param("title", step.title())
                    .param("instruction", step.instruction()).param("hint", step.hint()).param("position", ++position)
                    .param("score", step.checks().size()).query(UUID.class).single();
            int checkPosition = 0;
            for (Check check : step.checks()) jdbc.sql("""
                    INSERT INTO lab_checks(lab_step_id,name,checker_type,configuration,weight,timeout_ms,position,failure_message)
                    VALUES (:step,:name,:type,CAST(:config AS jsonb),1,3000,:position,:message)
                    """).param("step", stepId).param("name", check.name()).param("type", check.type())
                    .param("config", validation.storedConfig(check, content)).param("position", ++checkPosition)
                    .param("message", check.failureMessage()).update();
        }
    }

    private DraftContent legacy(VersionRow version) {
        var steps = jdbc.sql("SELECT * FROM lab_steps WHERE lab_version_id=:version ORDER BY position")
                .param("version", version.summary.id()).query((r, n) -> new Step(r.getString("step_key"), r.getString("title"),
                        r.getString("instruction"), r.getString("hint"), legacyChecks(r.getObject("id", UUID.class)))).list();
        Environment environment = null;
        if (version.environment != null) {
            var nodes = new ArrayList<Node>();
            for (JsonNode raw : json.readTree(version.environment).path("nodes")) {
                Node node = new Node(raw.path("name").asText(), null, raw.path("cpuMillicores").asInt(),
                        raw.path("memoryMiB").asInt(), raw.path("terminalEnabled").asBoolean());
                nodes.add(new Node(node.name(), profiles.match(raw, node, json), node.cpuMillicores(), node.memoryMiB(), node.terminalEnabled()));
            }
            environment = new Environment(nodes);
        }
        return new DraftContent(version.intro, version.duration, environment, steps);
    }

    private java.util.List<Check> legacyChecks(UUID id) {
        return jdbc.sql("SELECT * FROM lab_checks WHERE lab_step_id=:id ORDER BY position").param("id", id)
                .query((r, n) -> new Check(r.getString("name"), r.getString("checker_type"),
                        json.readTree(r.getString("configuration")), r.getString("failure_message"))).list();
    }

    private VersionRead read(VersionRow row) {
        VersionSummary v = row.summary;
        DraftContent content = row.content == null ? legacy(row) : json.readValue(row.content, DraftContent.class);
        return new VersionRead(new VersionDetail(v.id(), v.labId(), v.versionNumber(), v.status(),
                v.createdAt(), v.updatedAt(), v.publishedAt(), content), row.revision);
    }

    private VersionRow versionRow(UUID lab, UUID id, boolean lock) {
        return jdbc.sql("SELECT * FROM lab_versions WHERE lab_id=:lab AND id=:id" + (lock ? " FOR UPDATE" : ""))
                .param("lab", lab).param("id", id).query((r, n) -> new VersionRow(summary(r, n), r.getLong("edit_revision"),
                        r.getString("authoring_content"), r.getString("environment_spec"), r.getString("introduction"),
                        r.getObject("duration_seconds", Integer.class))).optional()
                .orElseThrow(() -> missing("LAB_VERSION_NOT_FOUND", "Lab version was not found."));
    }

    private AdminLab lab(UUID id, boolean lock) {
        if (lock) jdbc.sql("SELECT id FROM labs WHERE id=:id FOR UPDATE").param("id", id).query(UUID.class).optional()
                .orElseThrow(() -> missing("LAB_NOT_FOUND", "Lab was not found."));
        return jdbc.sql(LAB_COLUMNS + " WHERE l.id=:id").param("id", id)
                .query(LabAuthoringService::adminLab).optional().orElseThrow(() -> missing("LAB_NOT_FOUND", "Lab was not found."));
    }

    private void touch(UUID lab) {
        jdbc.sql("UPDATE labs SET updated_at=clock_timestamp() WHERE id=:lab").param("lab", lab).update();
    }

    private void requireDraft(AdminLab lab, VersionRow version, String match) {
        if (match == null) throw new LabProblem(HttpStatus.PRECONDITION_REQUIRED, "IF_MATCH_REQUIRED", "Provide the current draft ETag.");
        if (!match.matches("\"[1-9][0-9]*\"")) throw new LabProblem(HttpStatus.BAD_REQUEST, "INVALID_ETAG", "Provide a single strong draft ETag.");
        if (!match.equals("\"" + version.revision + "\"")) {
            throw new LabProblem(HttpStatus.PRECONDITION_FAILED, "DRAFT_REVISION_MISMATCH", "The draft has changed.");
        }
        editable(lab);
        if (version.summary.status() != LabVersionStatus.DRAFT) throw conflict("VERSION_NOT_DRAFT", "Only a draft can be edited or published.");
    }

    private static void editable(AdminLab lab) {
        if (lab.status() == LabStatus.ARCHIVED) throw conflict("LAB_ARCHIVED", "This lab is archived.");
    }

    private static String field(JsonNode patch, String name, String current, boolean nullable, int max) {
        var node = patch.get(name);
        if (node == null) return current;
        if (nullable && node.isNull()) return null;
        if (!node.isString() || node.asText().length() > max || (!nullable && node.asText().isBlank())) throw badMetadata();
        return node.asText();
    }

    private static LabProblem badMetadata() { return new LabProblem(HttpStatus.BAD_REQUEST, "LAB_METADATA_INVALID", "Invalid lab metadata."); }

    private static <T> PageResponse<T> page(java.util.List<T> content, int page, int size, long total) {
        return new PageResponse<>(content, page, size, total, (int) Math.ceil((double) total / size));
    }

    private static AdminLab adminLab(ResultSet r, int row) throws SQLException {
        return new AdminLab(r.getObject("id", UUID.class), r.getString("slug"), r.getString("title"), r.getString("description"),
                r.getString("thumbnail_url"), LabDifficulty.valueOf(r.getString("difficulty")), LabStatus.valueOf(r.getString("status")),
                r.getObject("draft_id", UUID.class), r.getObject("published_id", UUID.class), r.getObject("created_at", OffsetDateTime.class),
                r.getObject("updated_at", OffsetDateTime.class));
    }

    private static VersionSummary summary(ResultSet r, int row) throws SQLException {
        return new VersionSummary(r.getObject("id", UUID.class), r.getObject("lab_id", UUID.class), r.getInt("version_number"),
                LabVersionStatus.valueOf(r.getString("status")), r.getObject("created_at", OffsetDateTime.class),
                r.getObject("updated_at", OffsetDateTime.class), r.getObject("published_at", OffsetDateTime.class));
    }

    private record VersionRow(VersionSummary summary, long revision, String content, String environment, String intro, Integer duration) {}
}
