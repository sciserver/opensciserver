package org.sciserver.testservice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.sciserver.racm.client.RACMClient;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Existing RACM APIs; only the fixture fileservice is registered/unregistered. */
@Component
public class ToyFileserviceApi {
    private final Settings settings;
    private final ObjectMapper mapper;
    private final RACMClient racm;
    private final RemoteHttp http;

    /** Reuse the service-local configuration of the shared Java RACM client. */
    @org.springframework.beans.factory.annotation.Autowired
    public ToyFileserviceApi(Settings settings, ObjectMapper mapper) {
        this(settings, mapper, new ServiceRacmClient(settings.racmUrl + "/"),
                new RemoteHttp(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()));
    }

    ToyFileserviceApi(Settings settings, ObjectMapper mapper, RACMClient racm, RemoteHttp http) {
        this.settings = settings;
        this.mapper = mapper;
        this.racm = racm;
        this.http = http;
    }

    private void registration(String method, String path, String token, JsonNode body) {
        operation(method, "/storem/" + path, token, body);
    }

    void unregister(JsonNode storage, String token) {
        operation("DELETE", "/storem/fileservice/" + storage.path("identifier").asText(), token, null,
                storage.path("serviceToken").asText());
    }

    private void operation(String method, String path, String token, JsonNode body) {
        operation(method, path, token, body, null);
    }

    private void operation(String method, String path, String token, JsonNode body, String serviceToken) {
        try {
            String content = body == null ? null : mapper.writeValueAsString(body);
            RemoteHttp.Reply result = serviceToken == null
                    ? http.call(URI.create(settings.racmUrl + path), method, "X-Auth-Token", token, content)
                    : http.call(URI.create(settings.racmUrl + path), method, "X-Auth-Token", token, content,
                            null, serviceToken);
            if (result.status < 200 || result.status >= 300) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "Toy fileservice RACM operation failed (HTTP " + result.status + "); state retained for retry");
            }
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Toy fileservice registration operation failed; state retained for retry");
        }
    }

    void register(JsonNode storage, String token) {
        registration("POST", "fileservices", token, mapper.valueToTree(Map.of(
                "name", "ToyFileService", "description", storage.path("marker").asText(),
                "apiEndpoint", storage.path("endpoint").asText(), "serviceToken", storage.path("serviceToken").asText(),
                "identifier", storage.path("identifier").asText(), "rootVolumes", List.of(
                        Map.of("name", "Storage", "description", "Toy storage", "pathOnFileSystem", "/srv/Storage/",
                                "containsSharedVolumes", true),
                        Map.of("name", "Temporary", "description", "Toy scratch", "pathOnFileSystem", "/srv/Temporary/",
                                "containsSharedVolumes", true)))));
    }

    /** Probe exactly one run-owned registration; never hand the fileservice capability to a runner. */
    JsonNode rootCreateCheck(JsonNode storage, String username, String userToken, String name) {
        String root = settings.racmUrl + "/storem/fileservice/" + storage.path("identifier").asText()
                + "/rootVolume/Storage/";
        String resource = root + "userVolume/" + username + "/" + name;
        String serviceToken = storage.path("serviceToken").asText();
        try {
            RemoteHttp.Reply result;
            try {
                result = http.call(URI.create(root + "userVolumes"), "POST", "X-Auth-Token", userToken,
                        mapper.writeValueAsString(Map.of("name", name, "description", "Run-owned permission probe",
                                "owner", username, "relativePath", name + "/")), null, serviceToken);
            } finally {
                // Also unwind an unexpected success or a lost POST response. No disk paths are created here.
                RemoteHttp.Reply removed = http.call(URI.create(resource), "DELETE", "X-Auth-Token", userToken,
                        null, null, serviceToken);
                if (removed.status != 204 && removed.status != 200 && removed.status != 404) {
                    throw new IllegalStateException("Probe cleanup failed");
                }
                RemoteHttp.Reply actions = http.call(URI.create(resource + "/allowedActions"), "GET",
                        "X-Auth-Token", userToken, null, null, serviceToken);
                if (actions.status != 200 || !mapper.readTree(actions.body).path("rows").isArray()
                        || !mapper.readTree(actions.body).path("rows").isEmpty()) {
                    throw new IllegalStateException("Probe registration remains");
                }
            }
            boolean denied = result.status == 403 && "User is not allowed to create a user volume."
                    .equals(mapper.readTree(result.body).path("error").asText());
            return mapper.createObjectNode().put("denied", denied).put("httpStatus", result.status)
                    .put("registrationAbsent", true);
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Toy root-create probe or cleanup failed; inspect the broker account before retry");
        }
    }

    private int column(JsonNode table, String name) {
        for (int index = 0; index < table.path("columns").size(); index++) {
            if (name.equals(table.path("columns").get(index).asText())) {
                return index;
            }
        }
        throw new IllegalStateException("Missing resource column");
    }

    private void grant(ObjectNode resource, String array, Map<String, String> grant) {
        JsonNode desired = mapper.valueToTree(grant);
        ArrayNode entries = (ArrayNode) resource.path(array);
        for (JsonNode current : entries) {
            boolean match = grant.entrySet().stream().allMatch(entry -> entry.getValue()
                    .equals(current.path(entry.getKey()).asText()));
            if (match) {
                return;
            }
        }
        entries.add(desired);
    }

    /** No public-group grants: only the dataset users may create volumes on the toy roots. */
    void permissions(ObjectNode state, String token) {
        try {
            JsonNode table = mapper.valueToTree(racm.queryUserResources(token));
            int context = column(table, "resourceContextUUID");
            int uuid = column(table, "resourceuuid");
            int type = column(table, "resourceType");
            java.util.Set<String> resources = new java.util.HashSet<>();
            int roots = 0;
            boolean rootContext = false;
            for (JsonNode row : table.path("rows")) {
                if (!state.path("storage").path("identifier").asText().equals(row.get(context).asText())
                        || !resources.add(row.get(uuid).asText())) {
                    continue;
                }
                String resourceType = row.get(type).asText();
                if (!List.of("__rootcontext__", "FileService.RootVolume").contains(resourceType)) {
                    continue;
                }
                ObjectNode resource = (ObjectNode) racm.getPrivileges(row.get(uuid).asText(), token);
                if ("__rootcontext__".equals(resourceType)) {
                    grant(resource, "roles", Map.of("roleName", "fs_admin", "scisName", "admin", "scisType", "G"));
                    rootContext = true;
                } else {
                    roots++;
                    grant(resource, "privileges", Map.of("actionName", "grant", "scisName", "admin", "scisType", "G"));
                    for (JsonNode user : state.path("users")) {
                        grant(resource, "privileges", Map.of("actionName", "create",
                                "scisName", user.path("username").asText(), "scisType", "U"));
                    }
                }
                // The shared client's grant POST uses absolute /resources, losing the RACM context.
                // Keep that workaround here rather than changing clients/racm.
                operation("POST", "/rest/resources", token, resource);
            }
            if (roots != 2 || !rootContext) {
                throw new IllegalStateException();
            }
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (Exception exception) {
            String status = exception instanceof org.sciserver.clientutils.SciServerClientException
                    ? " (RACM HTTP " + ((org.sciserver.clientutils.SciServerClientException) exception).httpCode() + ")"
                    : "";
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Toy fileservice permission setup failed" + status + "; state retained for retry");
        }
    }
}
