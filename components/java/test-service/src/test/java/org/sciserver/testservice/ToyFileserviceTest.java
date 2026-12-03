package org.sciserver.testservice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;

/** Deployment ownership, readiness, reset detection and ordered teardown without a cluster. */
class ToyFileserviceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final Kubernetes kube = mock(Kubernetes.class);
    private final RacmProfiles profiles = mock(RacmProfiles.class);
    private final ToyFileserviceApi api = mock(ToyFileserviceApi.class);
    private final Map<String, ObjectNode> objects = new HashMap<>();
    private ObjectNode state;
    private ToyFileservice storage;
    private String serverEpoch = "initial-nfs-pod";
    private long registered;
    private boolean holdWeb;
    private boolean finalizer;

    @BeforeEach
    void prepare() throws Exception {
        Settings settings = new Settings(new MockEnvironment().withProperty("test.namespace", "test")
                .withProperty("test.ledger-image", "service:image")
                .withProperty("test.base-url", "http://example.test/test")
                .withProperty("test.racm-url", "http://racm/test/racm")
                .withProperty("test.broker-signing-key", "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=")
                .withProperty("test.toy-fileservice-image", "registry/fileservice:fixed")
                .withProperty("test.toy-log-host", "rabbitmq"));
        storage = new ToyFileservice(settings, kube, profiles, api, mapper);
        state = mapper.createObjectNode();
        state.putObject("users").putObject("alice").put("username", "test_user_example");
        when(kube.json(anyString(), anyString(), any())).thenAnswer(call -> {
            String method = call.getArgument(0);
            String path = call.getArgument(1);
            if (path.contains("/pods?")) {
                boolean nfs = path.contains("-toy-nfs");
                ObjectNode deployment = objects.values().stream().filter(value -> "Deployment".equals(value.path("kind")
                        .asText()) && value.at("/metadata/name").asText().endsWith(nfs ? "-toy-nfs" : "-toy-fs"))
                        .findFirst().orElse(null);
                ArrayNode pods = mapper.createArrayNode();
                if (deployment != null && !deployment.path("metadata").has("deletionTimestamp")
                        && (deployment.at("/spec/replicas").asInt() > 0 || (!nfs && holdWeb))) {
                    pods.add(mapper.valueToTree(Map.of("metadata", Map.of("name", nfs ? "nfs-pod" : "fs-pod",
                            "uid", nfs ? serverEpoch : "fs-pod-uid"), "status", Map.of("phase", "Running"))));
                }
                return mapper.createObjectNode().set("items", pods);
            }
            if ("GET".equals(method)) {
                if (!objects.containsKey(path)) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                }
                return objects.get(path).deepCopy();
            }
            JsonNode body = call.getArgument(2);
            if ("POST".equals(method)) {
                ObjectNode created = body.deepCopy();
                String name = created.at("/metadata/name").asText();
                ((ObjectNode) created.path("metadata")).put("uid", "uid-" + name)
                        .put("resourceVersion", "1").put("generation", 1);
                if ("Service".equals(created.path("kind").asText())) {
                    ((ObjectNode) created.path("spec")).put("clusterIP", "10.96.0.123");
                }
                if ("Deployment".equals(created.path("kind").asText())) {
                    created.set("status", mapper.valueToTree(Map.of("observedGeneration", 1, "availableReplicas", 1)));
                }
                objects.put(path + "/" + name, created);
                return created.deepCopy();
            }
            if ("PATCH".equals(method)) {
                ((ObjectNode) objects.get(path).path("spec")).put("replicas", body.at("/spec/replicas").asInt());
                return objects.get(path).deepCopy();
            }
            if ("DELETE".equals(method)) {
                assertEquals(objects.get(path).at("/metadata/uid").asText(), body.at("/preconditions/uid").asText());
                if (finalizer && path.endsWith("-toy-nfs") && path.contains("/deployments/")) {
                    ((ObjectNode) objects.get(path).path("metadata")).put("deletionTimestamp", "now");
                } else {
                    objects.remove(path);
                }
                return mapper.createObjectNode();
            }
            throw new AssertionError(path);
        });
        when(profiles.toyFileservice(anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(call -> registered);
        doAnswer(call -> {
            registered = 55;
            return null;
        }).when(api).register(any(), eq("admin-token"));
        doAnswer(call -> {
            registered = 0;
            return null;
        }).when(api)
                .registration(eq("DELETE"), anyString(), eq("admin-token"), any());
    }

    @Test
    void deployIsRepeatableAndConfigurationAndStatusDoNotLeakCapabilities() {
        assertEquals("ready", storage.deploy(state, "admin-token", ignored -> { }).path("state").asText());
        String capability = state.at("/storage/serviceToken").asText();
        assertEquals(5, objects.size());
        assertTrue(objects.values().stream().filter(value -> "Secret".equals(value.path("kind").asText()))
                .anyMatch(value -> value.at("/stringData/application.properties").asText().contains(capability)));
        storage.deploy(state, "admin-token", ignored -> { });
        verify(api, times(1)).register(any(), anyString());
        assertFalse(storage.inspect(state, ignored -> { }).toString().contains(capability));
        assertTrue(objects.values().stream().noneMatch(value -> value.toString().contains("admin-token")));
        assertTrue(objects.values().stream().noneMatch(value -> value.toString().contains("${")));
        assertTrue(objects.values().stream().filter(value -> "Deployment".equals(value.path("kind").asText()))
                .allMatch(value -> !value.at("/spec/template/spec/automountServiceAccountToken").asBoolean()));
    }

    @Test
    void teardownWaitsForRequestsToStopBeforeUnregisteringAndRetainsStateUntilResourcesAreGone() {
        storage.deploy(state, "admin-token", ignored -> { });
        holdWeb = true;
        assertEquals("removing", storage.remove(state, "admin-token", ignored -> { }).path("state").asText());
        verify(api, never()).registration(eq("DELETE"), anyString(), anyString(), any());
        assertTrue(state.has("storage"));
        holdWeb = false;
        finalizer = true;
        assertEquals("removing", storage.remove(state, "admin-token", ignored -> { }).path("state").asText());
        assertTrue(state.has("storage"), "A deployment finalizer must retain the ownership record");
        finalizer = false;
        assertEquals("absent", storage.remove(state, "admin-token", ignored -> { }).path("state").asText());
        assertFalse(state.has("storage"));
        assertTrue(objects.isEmpty());
        assertEquals(0, registered);
    }

    @Test
    void podReplacementRequiresExplicitResetAndForeignResourcesAreNotRemoved() {
        storage.deploy(state, "admin-token", ignored -> { });
        serverEpoch = "replacement-pod";
        assertEquals("reset-required", storage.inspect(state, ignored -> { }).path("state").asText());
        assertThrows(ResponseStatusException.class, () -> storage.deploy(state, "admin-token", ignored -> { }));
        ObjectNode config = objects.values().stream().filter(value -> "Secret".equals(value.path("kind").asText()))
                .findFirst().orElseThrow();
        ((ObjectNode) config.at("/metadata/labels")).put("sciserver-toy-storage", "another-dataset");
        assertThrows(ResponseStatusException.class, () -> storage.remove(state, "admin-token", ignored -> { }));
        assertTrue(state.has("storage"));
        assertTrue(objects.values().stream().anyMatch(value -> value == config));
    }

    @Test
    void changedRegistrationIdBlocksDeletion() {
        storage.deploy(state, "admin-token", ignored -> { });
        registered = 56;
        assertThrows(ResponseStatusException.class, () -> storage.remove(state, "admin-token", ignored -> { }));
        verify(api, never()).registration(eq("DELETE"), anyString(), anyString(), any());
        assertTrue(state.has("storage"));
    }
}
