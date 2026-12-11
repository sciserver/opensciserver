package org.sciserver.testservice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.function.UnaryOperator;

/** Best-effort, bounded diagnostic logs; no caller-controlled pod or container selection. */
final class RunLogs {
    private final Settings settings;
    private final Kubernetes kube;
    private final ObjectMapper mapper;

    RunLogs(Settings settings, Kubernetes kube, ObjectMapper mapper) {
        this.settings = settings;
        this.kube = kube;
        this.mapper = mapper;
    }

    static String redactValues(String text, JsonNode node) {
        if (node == null) {
            return text;
        }
        if (node.isObject()) {
            var fields = node.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                if (field.getKey().toLowerCase().matches(".*(password|token|secret|signingkey).*")) {
                    if (field.getValue().isTextual() && !field.getValue().asText().isBlank()) {
                        text = text.replace(field.getValue().asText(), "[REDACTED]");
                    }
                } else {
                    text = redactValues(text, field.getValue());
                }
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                text = redactValues(text, child);
            }
        }
        return text;
    }

    private String redact(String text, UnaryOperator<String> secrets) {
        for (String value : List.of(settings.accountAdminPassword, settings.racmJdbcPassword,
                settings.computeJdbcPassword,
                java.util.Base64.getEncoder().encodeToString(settings.signingKey))) {
            if (!value.isBlank()) {
                text = text.replace(value, "[REDACTED]");
            }
        }
        return secrets.apply(text).replaceAll("gAAAA[A-Za-z0-9_-]{40,}={0,2}", "[REDACTED]")
                .replaceAll("(?i)(Bearer\\s+)[^\\s\\\"<>]+", "$1[REDACTED]")
                .replaceAll("(?i)((?:[a-z-]*token|password|secret|authorization)"
                        + "[\\\"']?\\s*[:=]\\s*[\\\"']?)[^\\s\\\"'&,<>]+", "$1[REDACTED]");
    }

    JsonNode collect(JsonNode job, List<JsonNode> runners, UnaryOperator<String> secrets) {
        String start = job.at("/status/startTime").asText(job.at("/metadata/creationTimestamp").asText());
        Instant since = Instant.parse(start).minusSeconds(30);
        Instant until = job.at("/status/completionTime").isTextual()
                ? Instant.parse(job.at("/status/completionTime").asText()).plusSeconds(30) : Instant.now();
        for (JsonNode condition : job.path("status").path("conditions")) {
            if ("True".equals(condition.path("status").asText())
                    && List.of("Complete", "Failed").contains(condition.path("type").asText())
                    && condition.path("lastTransitionTime").isTextual()) {
                until = Instant.parse(condition.path("lastTransitionTime").asText()).plusSeconds(30);
            }
        }
        ObjectNode result = mapper.createObjectNode().put("since", since.toString()).put("until", until.toString())
                .put("note", "Live excerpts, not archived logs. Up to 4 pods per service, 2 containers per pod, "
                        + "300 lines / 64 KiB per container. Logs may include concurrent requests; "
                        + "deleted pods and rotated logs are unavailable. Commands return raw, unredacted logs.");
        ArrayNode sources = result.putArray("sources");
        append(sources, "Runner", runners, since, until, secrets);
        for (String service : List.of("Toy fileservice", "RACM")) {
            String selector = service.equals("RACM") ? "app.kubernetes.io/component=racm"
                    : "app=" + settings.owner + "-toy-fs";
            try {
                JsonNode pods = kube.json("GET", "/api/v1/namespaces/" + settings.namespace
                        + "/pods?labelSelector=" + URLEncoder.encode(selector, StandardCharsets.UTF_8), null);
                append(sources, service, java.util.stream.StreamSupport.stream(
                                pods.path("items").spliterator(), false).toList(),
                        since, until, secrets);
            } catch (Exception exception) {
                sources.addObject().put("service", service).put("error", "Pod discovery unavailable; retry later");
            }
        }
        return result;
    }

    private void append(ArrayNode sources, String service, List<JsonNode> pods, Instant since, Instant until,
            UnaryOperator<String> secrets) {
        if (pods.isEmpty()) {
            sources.addObject().put("service", service).put("error", "No current pods found; logs may be gone");
        }
        for (JsonNode pod : pods.stream().limit(4).toList()) {
            String name = pod.at("/metadata/name").asText();
            if (!name.matches("[a-z0-9-]{1,253}")) {
                continue;
            }
            int count = 0;
            for (JsonNode container : pod.at("/spec/containers")) {
                String c = container.path("name").asText();
                if (++count > 2 || !c.matches("[a-z0-9-]{1,63}")) {
                    continue;
                }
                ObjectNode source = sources.addObject().put("service", service).put("pod", name).put("container", c);
                source.put("command", "kubectl -n " + settings.namespace + " logs " + name + " -c " + c
                        + " --timestamps --since-time=" + since + " --tail=300 --limit-bytes=65536");
                try {
                    String text = kube.text("GET", "/api/v1/namespaces/" + settings.namespace + "/pods/" + name
                            + "/log?container=" + c + "&timestamps=true&tailLines=300&limitBytes=65536&sinceTime="
                            + URLEncoder.encode(since.toString(), StandardCharsets.UTF_8), null);
                    String bounded = text.lines().filter(line -> {
                        try {
                            return !Instant.parse(line.split(" ", 2)[0]).isAfter(until);
                        } catch (Exception exception) {
                            return false;
                        }
                    }).collect(java.util.stream.Collectors.joining("\n"));
                    source.put("logs", redact(bounded, secrets));
                } catch (Exception exception) {
                    source.put("error", "Logs unavailable (pod pending, deleted, or API access denied)");
                }
            }
        }
    }
}
