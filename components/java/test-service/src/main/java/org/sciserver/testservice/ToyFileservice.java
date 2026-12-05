package org.sciserver.testservice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** One dataset-owned NFS/fileservice pair; all names and images are deployment-controlled. */
@Component
public class ToyFileservice {
    private final Settings settings;
    private final Kubernetes kube;
    private final RacmProfiles profiles;
    private final ToyFileserviceApi api;
    private final ObjectMapper mapper;
    private final JsonNode templates;

    /** Load the resource configuration owned by tests/integration. */
    public ToyFileservice(Settings settings, Kubernetes kube, RacmProfiles profiles,
            ToyFileserviceApi api, ObjectMapper mapper) throws IOException {
        this.settings = settings;
        this.kube = kube;
        this.profiles = profiles;
        this.api = api;
        this.mapper = mapper;
        try (java.io.InputStream input = getClass().getResourceAsStream("/toy-fileservice.json")) {
            templates = mapper.readTree(input);
        }
    }

    JsonNode rootCreateCheck(ObjectNode state, String username, String token, String name) {
        return api.rootCreateCheck(state.path("storage"), username, token, name);
    }

    private ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private String path(String resource, String name) {
        String prefix = "deployments".equals(resource) ? "/apis/apps/v1" : "/api/v1";
        return prefix + "/namespaces/" + settings.namespace + "/" + resource + (name == null ? "" : "/" + name);
    }

    private String name(String suffix) {
        return settings.owner + "-toy-" + suffix;
    }

    private JsonNode get(String resource, String suffix, JsonNode storage) {
        JsonNode value;
        try {
            value = kube.json("GET", path(resource, name(suffix)), null);
        } catch (ResponseStatusException exception) {
            if (exception.getStatus() == HttpStatus.NOT_FOUND) {
                return mapper.missingNode();
            }
            throw exception;
        }
        if (!settings.owner.equals(value.at("/metadata/labels/sciserver-toy-owner").asText())
                || !storage.path("generation").asText()
                        .equals(value.at("/metadata/labels/sciserver-toy-storage").asText())
                || value.at("/metadata/uid").asText().isBlank()) {
            throw conflict("Storage resource ownership changed; refusing to adopt or remove it");
        }
        return value;
    }

    private JsonNode ensure(String resource, String suffix, ObjectNode desired, JsonNode storage) {
        JsonNode existing = get(resource, suffix, storage);
        if (!existing.isMissingNode()) {
            return existing;
        }
        ObjectNode metadata = desired.with("metadata");
        metadata.put("name", name(suffix)).put("namespace", settings.namespace);
        metadata.set("labels", mapper.valueToTree(Map.of("sciserver-toy-owner", settings.owner,
                "sciserver-toy-storage", storage.path("generation").asText())));
        return kube.json("POST", path(resource, null), desired);
    }

    private ObjectNode render(JsonNode template, Map<String, String> variables) {
        return (ObjectNode) substitute(template, variables);
    }

    private JsonNode substitute(JsonNode template, Map<String, String> variables) {
        if (template.isTextual()) {
            String text = template.asText();
            for (Map.Entry<String, String> entry : variables.entrySet()) {
                text = text.replace("${" + entry.getKey() + "}", entry.getValue());
            }
            return mapper.getNodeFactory().textNode(text);
        }
        if (template.isObject()) {
            ObjectNode copy = mapper.createObjectNode();
            template.fields().forEachRemaining(entry ->
                    copy.set(entry.getKey(), substitute(entry.getValue(), variables)));
            return copy;
        }
        if (template.isArray()) {
            com.fasterxml.jackson.databind.node.ArrayNode copy = mapper.createArrayNode();
            template.forEach(value -> copy.add(substitute(value, variables)));
            return copy;
        }
        return template.deepCopy();
    }

    private ObjectNode service(String suffix, int port, int target, JsonNode storage) {
        return mapper.valueToTree(Map.of("apiVersion", "v1", "kind", "Service", "metadata", Map.of(),
                "spec", Map.of("selector", Map.of("app", name(suffix), "sciserver-toy-storage",
                        storage.path("generation").asText()), "ports", List.of(Map.of("name", "web",
                                "port", port, "targetPort", target, "protocol", "TCP")))));
    }

    private long registration(JsonNode storage) {
        long id = profiles.toyFileservice(storage.path("identifier").asText(), storage.path("marker").asText(),
                storage.path("endpoint").asText(), storage.path("serviceToken").asText());
        if (id > 0 && storage.path("registrationId").asLong() > 0
                && storage.path("registrationId").asLong() != id) {
            throw conflict("Recorded toy fileservice registration changed");
        }
        return id;
    }

    private JsonNode pods(String suffix, JsonNode storage) {
        String selector = "app=" + name(suffix) + ",sciserver-toy-storage=" + storage.path("generation").asText();
        return kube.json("GET", path("pods", null) + "?labelSelector=" + selector, null).path("items");
    }

    private JsonNode serverPod(JsonNode storage) {
        for (JsonNode pod : pods("nfs", storage)) {
            if (!pod.path("metadata").has("deletionTimestamp") && "Running".equals(pod.at("/status/phase").asText())) {
                return pod;
            }
        }
        return mapper.missingNode();
    }

    private boolean ready(JsonNode deployment) {
        return deployment.at("/status/observedGeneration").asLong() >= deployment.at("/metadata/generation").asLong()
                && deployment.at("/status/availableReplicas").asInt() == 1
                && deployment.at("/spec/replicas").asInt() == 1;
    }

    /** Persist registration/configuration intent before creating any external resource. */
    public JsonNode deploy(ObjectNode state, String token, Consumer<ObjectNode> save) {
        if (settings.toyFileserviceImage.isBlank() || settings.toyLogHost.isBlank()) {
            throw conflict("Configure the toy fileservice image and logging endpoint through Helm");
        }
        ObjectNode storage;
        if (!state.path("storage").isObject()) {
            String generation = UUID.randomUUID().toString();
            storage = state.putObject("storage").put("generation", generation)
                    .put("identifier", UUID.randomUUID().toString())
                    .put("marker", "test-service toy fileservice " + generation)
                    .put("serviceToken", UUID.randomUUID().toString())
                    .put("endpoint", settings.baseUrl + "/toy-fileservice/").put("state", "creating");
            save.accept(state);
        } else {
            storage = (ObjectNode) state.path("storage");
            if ("deleting".equals(storage.path("state").asText())) {
                throw conflict("Finish removing toy storage before deploying it again");
            }
        }
        JsonNode observed = serverPod(storage);
        if (storage.has("serverPodUid") && !observed.isMissingNode()
                && !storage.path("serverPodUid").asText().equals(observed.at("/metadata/uid").asText())) {
            throw conflict("Ephemeral NFS pod was replaced; remove and redeploy toy storage to reset registrations");
        }
        Map<String, String> variables = new HashMap<>();
        variables.put("OWNER", settings.owner);
        variables.put("GENERATION", storage.path("generation").asText());
        variables.put("NFS_IMAGE", settings.toyNfsImage);
        variables.put("FILESERVICE_IMAGE", settings.toyFileserviceImage);
        variables.put("BASE_URL", settings.baseUrl);
        variables.put("RACM_URL", settings.racmUrl);
        variables.put("CONTEXT", URI.create(settings.baseUrl).getPath() + "/toy-fileservice");
        variables.put("IDENTIFIER", storage.path("identifier").asText());
        variables.put("SERVICE_TOKEN", storage.path("serviceToken").asText());
        variables.put("LOG_HOST", settings.toyLogHost);
        variables.put("LOG_EXCHANGE", settings.toyLogExchange);
        variables.put("LOG_QUEUE", settings.toyLogQueue);
        JsonNode nfsService = ensure("services", "nfs", service("nfs", 2049, 2049, storage), storage);
        variables.put("NFS_IP", nfsService.at("/spec/clusterIP").asText());
        if (variables.get("NFS_IP").isBlank()) {
            throw conflict("NFS Service has not acquired a cluster IP; retry deployment");
        }
        ObjectNode config = mapper.createObjectNode().put("apiVersion", "v1").put("kind", "Secret");
        config.putObject("metadata");
        config.set("stringData", mapper.valueToTree(Map.of("ganesha.conf", templates.path("ganesha").asText(),
                "application.properties", substitute(templates.path("properties"), variables).asText())));
        ensure("secrets", "config", config, storage);
        ensure("deployments", "nfs", render(templates.path("nfsDeployment"), variables), storage);
        ensure("services", "fs", service("fs", 80, 8080, storage), storage);
        long id = registration(storage);
        if (id == 0) {
            if (storage.has("registrationId")) {
                throw conflict("RACM registration disappeared; remove storage before recreating it");
            }
            api.register(storage, token);
            id = registration(storage);
            if (id == 0) {
                throw conflict("Toy fileservice registration could not be verified");
            }
        }
        storage.put("registrationId", id);
        save.accept(state);
        api.permissions(state, token);
        ObjectNode web = render(templates.path("fileserviceDeployment"), variables);
        if (!settings.harnessPullSecret.isBlank()) {
            ((ObjectNode) web.at("/spec/template/spec")).putArray("imagePullSecrets")
                    .addObject().put("name", settings.harnessPullSecret);
        }
        ensure("deployments", "fs", web, storage);
        storage.put("state", "active");
        save.accept(state);
        return inspect(state, save);
    }

    /** Status contains no service tokens, properties, admin sessions or passwords. */
    public JsonNode inspect(ObjectNode state, Consumer<ObjectNode> save) {
        if (!state.path("storage").isObject()) {
            return mapper.createObjectNode().put("state", "absent");
        }
        ObjectNode storage = (ObjectNode) state.path("storage");
        ObjectNode result = mapper.createObjectNode().put("state", "provisioning")
                .put("operation", "deleting".equals(storage.path("state").asText()) ? "removing" : "deploying")
                .put("endpoint", storage.path("endpoint").asText())
                .put("identifier", storage.path("identifier").asText());
        JsonNode nfs = get("deployments", "nfs", storage);
        JsonNode web = get("deployments", "fs", storage);
        result.put("nfsReady", ready(nfs)).put("fileserviceReady", ready(web));
        result.set("nfsConditions", nfs.path("status").path("conditions"));
        result.set("fileserviceConditions", web.path("status").path("conditions"));
        for (String suffix : List.of("nfs", "fs")) {
            com.fasterxml.jackson.databind.node.ArrayNode statuses = result.putArray(suffix + "Pods");
            for (JsonNode pod : pods(suffix, storage)) {
                ObjectNode summary = statuses.addObject().put("name", pod.at("/metadata/name").asText());
                summary.set("status", pod.path("status"));
                try {
                    JsonNode events = kube.json("GET", path("events", null)
                            + "?fieldSelector=involvedObject.uid=" + pod.at("/metadata/uid").asText(), null);
                    com.fasterxml.jackson.databind.node.ArrayNode messages = summary.putArray("events");
                    int count = 0;
                    for (JsonNode event : events.path("items")) {
                        if (++count > 20) {
                            break;
                        }
                        String message = event.path("message").asText();
                        messages.addObject().put("reason", event.path("reason").asText())
                                .put("message", message.substring(0, Math.min(message.length(), 2000)))
                                .put("lastTimestamp", event.path("lastTimestamp").asText());
                    }
                } catch (ResponseStatusException exception) {
                    summary.put("eventsUnavailable", true);
                }
            }
        }
        JsonNode current = serverPod(storage);
        if (!current.isMissingNode() && ready(nfs)) {
            if (!storage.has("serverPodUid")) {
                storage.put("serverPodUid", current.at("/metadata/uid").asText());
                save.accept(state);
            } else if (!storage.path("serverPodUid").asText().equals(current.at("/metadata/uid").asText())) {
                result.put("state", "reset-required");
                return result;
            }
        }
        if ("deleting".equals(storage.path("state").asText())) {
            result.put("state", "removing");
        } else if (ready(nfs) && ready(web) && "active".equals(storage.path("state").asText())) {
            result.put("state", "ready").put("operation", "none");
        }
        return result;
    }

    private void deleteResource(String resource, String suffix, JsonNode storage) {
        JsonNode current = get(resource, suffix, storage);
        if (!current.isMissingNode()) {
            kube.json("DELETE", path(resource, name(suffix)), mapper.valueToTree(Map.of(
                    "propagationPolicy", "Foreground", "preconditions",
                    Map.of("uid", current.at("/metadata/uid").asText()))));
        }
    }

    private boolean running(String suffix, JsonNode storage) {
        for (JsonNode pod : pods(suffix, storage)) {
            if (!List.of("Failed", "Succeeded").contains(pod.at("/status/phase").asText())) {
                return true;
            }
        }
        return false;
    }

    /** Stop requests before unregistering; keep NFS and its ownership record if RACM rejects cleanup. */
    public JsonNode remove(ObjectNode state, String token, Consumer<ObjectNode> save) {
        if (!state.path("storage").isObject()) {
            return mapper.createObjectNode().put("state", "absent");
        }
        ObjectNode storage = (ObjectNode) state.path("storage");
        for (String resource : List.of("deployments", "services")) {
            for (String suffix : List.of("fs", "nfs")) {
                get(resource, suffix, storage);
            }
        }
        get("secrets", "config", storage);
        storage.put("state", "deleting");
        save.accept(state);
        JsonNode web = get("deployments", "fs", storage);
        if (!web.isMissingNode() && web.at("/spec/replicas").asInt() != 0) {
            kube.json("PATCH", path("deployments", name("fs")), mapper.valueToTree(Map.of("metadata", Map.of(
                    "resourceVersion", web.at("/metadata/resourceVersion").asText()), "spec", Map.of("replicas", 0))));
        }
        if (running("fs", storage)) {
            return mapper.createObjectNode().put("state", "removing");
        }
        if (registration(storage) > 0) {
            api.registration("DELETE", "fileservice/" + storage.path("identifier").asText(), token, null);
            if (registration(storage) > 0) {
                throw conflict("Toy fileservice registration remains after deletion");
            }
        }
        deleteResource("deployments", "fs", storage);
        deleteResource("deployments", "nfs", storage);
        if (running("nfs", storage)) {
            return mapper.createObjectNode().put("state", "removing");
        }
        deleteResource("services", "fs", storage);
        deleteResource("services", "nfs", storage);
        deleteResource("secrets", "config", storage);
        for (String resource : List.of("deployments", "services")) {
            for (String suffix : List.of("fs", "nfs")) {
                if (!get(resource, suffix, storage).isMissingNode()) {
                    return mapper.createObjectNode().put("state", "removing");
                }
            }
        }
        if (!get("secrets", "config", storage).isMissingNode()) {
            return mapper.createObjectNode().put("state", "removing");
        }
        state.remove("storage");
        save.accept(state);
        return mapper.createObjectNode().put("state", "absent");
    }
}
