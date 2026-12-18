package com.infralab.service;

import com.infralab.dto.LabAuthoring.Node;
import com.infralab.dto.LabAuthoring.RuntimeProfile;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
class LabRuntimeProfiles {
    static final String FILE_EQUALS = "FILE_TEXT_EQUALS";
    static final String LEGACY = "MVP_ANSWER_FILE";

    record Settings(String key, String label, String image, List<String> command, List<String> shell,
            int minCpuMillicores, int maxCpuMillicores, int minMemoryMiB, int maxMemoryMiB, String workspace,
            List<String> checkerTypes) {
        boolean supportsTerminal() { return shell != null && !shell.isEmpty(); }

        RuntimeProfile summary() {
            return new RuntimeProfile(key, label, minCpuMillicores, maxCpuMillicores,
                    minMemoryMiB, maxMemoryMiB, supportsTerminal(), checkerTypes);
        }

        Map<String, Object> spec(Node node) {
            var value = new LinkedHashMap<String, Object>();
            value.put("name", node.name());
            value.put("image", image);
            value.put("cpuMillicores", node.cpuMillicores());
            value.put("memoryMiB", node.memoryMiB());
            value.put("terminalEnabled", node.terminalEnabled());
            if (command != null && !command.isEmpty()) value.put("command", command);
            if (Boolean.TRUE.equals(node.terminalEnabled())) value.put("shell", shell);
            return value;
        }
    }

    private final Map<String, Settings> configured = new LinkedHashMap<>();

    LabRuntimeProfiles(@Value("${labs.runtime-profiles:}") String definition) {
        List<Settings> values = definition.isBlank()
                ? List.of(new Settings("busybox-basic", "BusyBox", "shawnlab-lab-runner:v1", List.of("sleep", "7200"),
                        List.of("/bin/sh"), 1, 1000, 16, 512, "/tmp", List.of(FILE_EQUALS)),
                        new Settings("busybox-legacy", "BusyBox (MVP)", "busybox:1.37", List.of("sleep", "7200"),
                                List.of("/bin/sh"), 1, 1000, 16, 512, "/tmp", List.of(LEGACY)))
                : JsonMapper.builder().build().readValue(definition, new TypeReference<List<Settings>>() {});
        for (Settings value : values) {
            if (value.key() == null || value.key().isBlank() || value.label() == null || value.image() == null
                    || !value.image().matches("[^\\s]{1,512}") || value.minCpuMillicores() < 1
                    || value.maxCpuMillicores() > 64000 || value.minCpuMillicores() > value.maxCpuMillicores()
                    || value.minMemoryMiB() < 16 || value.maxMemoryMiB() > 131072
                    || value.minMemoryMiB() > value.maxMemoryMiB() || value.checkerTypes() == null
                    || value.checkerTypes().stream().anyMatch(type -> !List.of(FILE_EQUALS, LEGACY).contains(type))
                    || value.workspace() == null || !value.workspace().matches("/[a-zA-Z0-9_-]+(?:/[a-zA-Z0-9_-]+)*")
                    || !validArgs(value.command()) || !validArgs(value.shell())
                    || (value.supportsTerminal() && !value.shell().get(0).startsWith("/"))
                    || configured.putIfAbsent(value.key(), value) != null) {
                throw new IllegalArgumentException("Invalid or duplicate lab runtime profile: " + value.key());
            }
        }
    }

    private boolean validArgs(List<String> args) {
        return args == null || (args.size() <= 32 && args.stream().allMatch(arg ->
                arg != null && arg.length() <= 2048 && arg.indexOf(0) < 0));
    }

    List<RuntimeProfile> summaries() { return configured.values().stream().map(Settings::summary).toList(); }

    Settings get(String key) { return configured.get(key); }

    String match(JsonNode raw, Node node, JsonMapper json) {
        var matches = configured.values().stream().filter(profile -> {
            if (Boolean.TRUE.equals(node.terminalEnabled()) && !profile.supportsTerminal()) return false;
            JsonNode candidate = json.valueToTree(profile.spec(node));
            return Objects.equals(raw, candidate);
        }).map(Settings::key).toList();
        return matches.size() == 1 ? matches.get(0) : null;
    }
}
