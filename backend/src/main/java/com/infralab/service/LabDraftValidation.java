package com.infralab.service;

import static com.infralab.service.LabRuntimeProfiles.FILE_EQUALS;
import static com.infralab.service.LabRuntimeProfiles.LEGACY;

import com.infralab.dto.LabAuthoring.Check;
import com.infralab.dto.LabAuthoring.DraftContent;
import com.infralab.dto.LabAuthoring.Node;
import com.infralab.dto.LabAuthoring.Step;
import com.infralab.exception.LabProblem;
import com.infralab.exception.LabProblem.FieldError;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
class LabDraftValidation {
    private final LabRuntimeProfiles profiles;
    private final boolean fileChecksEnabled;
    private final JsonMapper json = JsonMapper.builder().build();

    LabDraftValidation(LabRuntimeProfiles profiles, @Value("${labs.file-checks-enabled:false}") boolean fileChecksEnabled) {
        this.profiles = profiles;
        this.fileChecksEnabled = fileChecksEnabled;
    }

    String validate(DraftContent content, boolean publishing) {
        var errors = new ArrayList<FieldError>();
        Integer duration = content.durationSeconds();
        if (duration == null ? publishing : duration < 1 || duration > 86400) {
            error(errors, "durationSeconds", "INVALID_DURATION", "Use a duration from 1 to 86400 seconds.");
        }
        List<Node> nodes = content.environment() == null ? List.of() : content.environment().nodes();
        if (nodes == null || nodes.size() > 32 || (publishing && nodes.isEmpty())) {
            error(errors, "environment.nodes", "INVALID_NODES", "Use an array of up to 32 nodes.");
        }
        var compiled = new ArrayList<Map<String, Object>>();
        var indexed = new HashMap<String, Node>();
        boolean terminal = false;
        if (nodes != null && nodes.size() <= 32) {
            for (int i = 0; i < nodes.size(); i++) {
                Node node = nodes.get(i);
                String path = "environment.nodes[" + i + "]";
                if (node == null || node.name() == null || !node.name().matches("[a-z0-9]([-a-z0-9]{0,30}[a-z0-9])?")
                        || indexed.putIfAbsent(node.name(), node) != null) {
                    error(errors, path + ".name", "INVALID_NODE_NAME", "Node names must be valid and unique.");
                    continue;
                }
                terminal |= Boolean.TRUE.equals(node.terminalEnabled());
                if (node.cpuMillicores() == null || node.memoryMiB() == null || node.terminalEnabled() == null
                        || node.cpuMillicores() < 1 || node.memoryMiB() < 16) {
                    error(errors, path, "INVALID_RESOURCES", "Provide valid CPU, memory and terminal settings.");
                    continue;
                }
                var profile = profiles.get(node.profile());
                if (profile == null) {
                    if (publishing) error(errors, path + ".profile", "UNKNOWN_PROFILE", "Select an available runtime profile.");
                    continue;
                }
                if (node.cpuMillicores() < profile.minCpuMillicores() || node.cpuMillicores() > profile.maxCpuMillicores()
                        || node.memoryMiB() < profile.minMemoryMiB() || node.memoryMiB() > profile.maxMemoryMiB()
                        || (node.terminalEnabled() && !profile.supportsTerminal())) {
                    error(errors, path, "INVALID_RESOURCES", "Node settings exceed the runtime profile limits.");
                } else compiled.add(profile.spec(node));
            }
        }
        if (publishing && !terminal) error(errors, "environment.nodes", "TERMINAL_REQUIRED", "Enable terminal on at least one node.");
        validateSteps(content.steps(), indexed, publishing, errors);
        String spec = json.writeValueAsString(Map.of("nodes", compiled));
        if (spec.getBytes(StandardCharsets.UTF_8).length > 127 * 1024) {
            error(errors, "environment", "ENVIRONMENT_TOO_LARGE", "The compiled environment is too large.");
        }
        if (!errors.isEmpty()) throw new LabProblem(publishing ? HttpStatus.UNPROCESSABLE_CONTENT : HttpStatus.BAD_REQUEST,
                publishing ? "LAB_PUBLISH_INVALID" : "LAB_DRAFT_INVALID", "The lab content has invalid fields.", errors);
        return spec;
    }

    private void validateSteps(List<Step> steps, Map<String, Node> nodes, boolean publishing, List<FieldError> errors) {
        if (steps == null || steps.size() > 50 || (publishing && steps.isEmpty())) {
            error(errors, "steps", "INVALID_STEPS", "Use an array of up to 50 steps.");
            return;
        }
        int count = 0;
        var keys = new HashSet<String>();
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            String path = "steps[" + i + "]";
            if (step == null || !text(step.key(), 100) || !keys.add(step.key())
                    || !text(step.title(), 255) || !text(step.instruction(), Integer.MAX_VALUE) || step.checks() == null) {
                error(errors, path, "INVALID_STEP", "Provide a unique key, title, instruction and checks array.");
                continue;
            }
            count += step.checks().size();
            for (int j = 0; j < step.checks().size() && j < 10; j++) {
                validateCheck(step.checks().get(j), path + ".checks[" + j + "]", nodes, publishing, errors);
            }
        }
        if (count > 10 || (publishing && count == 0)) {
            error(errors, "steps", "INVALID_CHECK_COUNT", "A published lab needs one to ten checks.");
        }
    }

    private void validateCheck(Check check, String path, Map<String, Node> nodes, boolean publishing, List<FieldError> errors) {
        if (check == null || !text(check.name(), 255) || check.configuration() == null || !check.configuration().isObject()
                || !(FILE_EQUALS.equals(check.type()) || LEGACY.equals(check.type()))) {
            error(errors, path, "INVALID_CHECK", "Provide a check name, supported type and configuration.");
            return;
        }
        JsonNode config = check.configuration();
        String target = "workstation";
        if (FILE_EQUALS.equals(check.type())) {
            if (publishing && !fileChecksEnabled) {
                error(errors, path + ".type", "CHECKER_DISABLED", "File text checks are not enabled for publishing.");
            }
            if (config.size() != 3 || !config.path("node").isString() || !config.path("relativePath").isString()
                    || !config.path("expectedText").isString() || !validPath(config.path("relativePath").asText())
                    || config.path("expectedText").asText().getBytes(StandardCharsets.UTF_8).length > 4096) {
                error(errors, path + ".configuration", "INVALID_CHECK_CONFIG", "Use a node, relative path and UTF-8 text up to 4 KiB.");
                return;
            }
            target = config.path("node").asText();
        }
        Node node = nodes.get(target);
        var profile = node == null ? null : profiles.get(node.profile());
        if (publishing && (profile == null || !Boolean.TRUE.equals(node.terminalEnabled())
                || !profile.checkerTypes().contains(check.type()))) {
            error(errors, path + ".configuration.node", "CHECK_NODE_UNAVAILABLE", "Use a terminal node with a compatible profile.");
        }
    }

    String storedConfig(Check check, DraftContent content) {
        if (!FILE_EQUALS.equals(check.type()) || content.environment() == null) return check.configuration().toString();
        var node = content.environment().nodes().stream()
                .filter(value -> value.name().equals(check.configuration().path("node").asText())).findFirst();
        var profile = node.map(value -> profiles.get(value.profile())).orElse(null);
        var stored = new LinkedHashMap<String, String>();
        for (String key : List.of("node", "relativePath", "expectedText")) stored.put(key, check.configuration().path(key).asText());
        if (profile != null) stored.put("workspace", profile.workspace());
        return json.writeValueAsString(stored);
    }

    private boolean validPath(String path) {
        if (path.isBlank() || path.length() > 240 || path.indexOf('\\') >= 0 || path.chars().anyMatch(c -> c < 32 || c == 127)) return false;
        for (String part : path.split("/", -1)) if (part.isEmpty() || part.equals(".") || part.equals("..")) return false;
        return true;
    }

    private boolean text(String value, int max) { return value != null && !value.isBlank() && value.length() <= max; }

    private void error(List<FieldError> errors, String path, String code, String message) {
        errors.add(new FieldError(path, code, message));
    }
}
