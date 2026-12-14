package org.sciserver.testservice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.sciserver.racm.client.RACMClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;

/** Reconciliation, safe views and non-destructive removal gates with fake external APIs. */
class ToyComputeFixtureTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final Kubernetes kube = mock(Kubernetes.class);
    private final ComputeRegistrations sql = mock(ComputeRegistrations.class);
    private final RacmCompute racmSql = mock(RacmCompute.class);
    private final AccountProvider accounts = mock(AccountProvider.class);
    private final RACMClient racm = mock(RACMClient.class);
    private final RemoteHttp http = mock(RemoteHttp.class);
    private final String generation = "12345678-1234-1234-1234-123456789012";
    private final ComputeRegistrations.Owned owned = new ComputeRegistrations.Owned(generation, 1, 2, 3);
    private ToyComputeFixture fixture;
    private ObjectNode state;
    private ObjectNode record;

    @BeforeEach
    void prepare() throws Exception {
        Settings settings = new Settings(new MockEnvironment().withProperty("test.namespace", "platform")
                .withProperty("test.ledger-image", "image").withProperty("test.base-url", "http://example.test")
                .withProperty("test.racm-url", "http://racm")
                .withProperty("test.broker-signing-key", "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=")
                .withProperty("test.compute-cleanup-enabled", "true")
                .withProperty("test.compute-jdbc-url", "jdbc:mysql://unused/compute")
                .withProperty("test.compute-jdbc-user", "cleanup").withProperty("test.compute-jdbc-password", "secret")
                .withProperty("test.racm-cleanup-enabled", "true")
                .withProperty("test.racm-jdbc-url", "jdbc:sqlserver://unused")
                .withProperty("test.racm-jdbc-user", "cleanup").withProperty("test.racm-jdbc-password", "secret")
                .withProperty("test.toy-compute-image", "toy:fixed")
                .withProperty("test.toy-compute-namespace", "toy-compute"));
        fixture = new ToyComputeFixture(settings, kube, mapper, sql, racmSql, accounts, racm, http);
        state = mapper.createObjectNode().put("state", "ready");
        state.set("spec", mapper.valueToTree(Map.of("users", List.of("alice"))));
        state.set("users", mapper.valueToTree(Map.of("alice", Map.of("username", "test_user_example",
                "password", "keep-private", "identity", Map.of("userId", "user-id")))));
        record = state.putObject("compute").put("generation", generation).put("state", "creating")
                .put("namespace", "toy-compute").put("image", "toy:fixed")
                .put("publicUrl", "http://example.test/toy-compute/");
        when(sql.discover(generation)).thenReturn(owned);
        when(sql.node(generation)).thenReturn(4L);
        when(sql.slots(owned, 4)).thenReturn(java.util.Set.of(18001, 18002, 18003, 18004));
        when(sql.containers(owned)).thenReturn(List.of());
        when(kube.json(eq("GET"), anyString(), any())).thenReturn(mapper.createObjectNode()
                .set("items", mapper.createArrayNode()));
    }

    @Test
    void domainCreationUsesCoresForLegacyAdminCpuField() throws Exception {
        when(sql.discover(generation)).thenReturn(new ComputeRegistrations.Owned(generation, 0, 0, 0));
        when(sql.node(generation)).thenReturn(0L);
        when(kube.json(eq("GET"), eq("/api/v1/namespaces/toy-compute/secrets/toy-compute-api"), any()))
                .thenReturn(mapper.readTree("{\"data\":{\"token\":\"bmFycm93LWNyZWRlbnRpYWw=\"}}"));
        when(kube.json(eq("GET"), eq("/api/v1/namespaces/toy-compute/serviceaccounts/default"), any()))
                .thenReturn(mapper.createObjectNode().put("automountServiceAccountToken", false));
        when(http.call(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            assertEquals("/compute/admin/domain", ((java.net.URI) call.getArgument(0)).getPath());
            var body = mapper.readTree((String) call.getArgument(4));
            // RegistryImpl inserts this field directly into DECIMAL(4,1), then
            // multiplies by 1e9 on read. Sending nanocpus would overflow the column.
            assertEquals(1, body.path("nanoCpus").asLong());
            return new RemoteHttp.Reply(503, "stop after inspecting domain request");
        });
        assertThrows(ResponseStatusException.class, () -> fixture.deploy(state, "admin", ignored -> { }));
        verify(http).call(any(), eq("POST"), any(), any(), any(), any(), any(), any());
    }

    @Test
    void lifecycleUsesOrdinaryCredentialsAndVerifiesCleanupBeforePassing() throws Exception {
        record.put("state", "active").put("domainId", 1).put("imageId", 2).put("clusterId", 3);
        var created = new java.util.concurrent.atomic.AtomicBoolean();
        var deleted = new java.util.concurrent.atomic.AtomicBoolean();
        String ref = "11111111-1111-1111-1111-111111111111";
        when(accounts.login("test_user_example", "keep-private")).thenReturn("ordinary-session");
        when(sql.containers(owned)).thenAnswer(call -> created.get() ? List.of(Map.of("id", 6L,
                "externalRef", ref, "userId", "user-id", "status", deleted.get() ? "DELETED" : "CREATED")) : List.of());
        when(http.call(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            java.net.URI uri = call.getArgument(0);
            if (uri.getPath().endsWith("/containers")) {
                assertEquals("ordinary-session", call.getArgument(3));
                assertEquals("NOTEBOOK", call.getArgument(7));
                created.set(true);
                return new RemoteHttp.Reply(200, "6");
            }
            return new RemoteHttp.Reply(200,
                    "{\"contract\":\"toy-compute-v1\",\"result\":55,\"username\":\"test_user_example\"}");
        });
        when(http.call(any(), any(), any(), any(), any())).thenAnswer(call -> {
            if (((java.net.URI) call.getArgument(0)).getPath().endsWith("/delete")) {
                assertEquals("ordinary-session", call.getArgument(3));
                deleted.set(true);
            }
            return new RemoteHttp.Reply(302, "");
        });
        when(kube.json(eq("GET"), eq("/api/v1/namespaces/toy-compute/pods"), any())).thenAnswer(call -> {
            if (deleted.get()) {
                return mapper.readTree("{\"items\":[]}");
            }
            return mapper.readTree("{\"items\":[{\"metadata\":{\"labels\":{\"externalref\":\"" + ref
                    + "\"}},\"status\":{\"conditions\":[{\"type\":\"Ready\",\"status\":\"True\"}]}}]}");
        });
        when(kube.json(eq("GET"), eq("/api/v1/namespaces/toy-compute/services/svc-" + ref), any()))
                .thenReturn(mapper.readTree("{\"spec\":{\"clusterIP\":\"10.0.0.1\"}}"));
        org.mockito.Mockito.doAnswer(call -> {
            created.set(false);
            return null;
        })
                .when(sql).purgeContainer(owned, 6, "user-id", ref);
        var result = fixture.probe(state, "run-id", ignored -> { });
        assertEquals("finished", result.path("probe").path("state").asText());
        assertEquals("passed", result.path("probe").path("outcome").asText());
        verify(sql).purgeContainer(owned, 6, "user-id", ref);
        assertFalse(created.get());
        assertFalse(result.toString().contains("ordinary-session"));
    }

    @Test
    void resumesOwnedRegistrationsWithoutDuplicateInsertsOrCredentialExposure() throws Exception {
        record.put("domainId", 1).put("imageId", 2).put("clusterId", 3).put("nodeId", 4);
        String n = "test_compute_" + generation.replace("-", "");
        String m = "test-service toy compute sciserver-tests " + generation;
        when(kube.json(eq("GET"), eq("/api/v1/namespaces/toy-compute/secrets/toy-compute-api"), any()))
                .thenReturn(mapper.readTree("{\"data\":{\"token\":\"bmFycm93LWNyZWRlbnRpYWw=\"}}"));
        when(kube.json(eq("GET"), eq("/api/v1/namespaces/toy-compute/serviceaccounts/default"), any()))
                .thenReturn(mapper.createObjectNode().put("automountServiceAccountToken", false));
        var model = mapper.valueToTree(Map.of("name", n, "description", m,
                "publisherDID", "1", "racmUUID", "context-id",
                "apiEndpoint", "http://example.test/compute/api/domains/1",
                "images", List.of(Map.of("name", n, "description", m, "publisherDID", "2", "racmUUID", "image-id")),
                "volumes", List.of(), "rootVolumes", List.of()));
        when(http.call(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            String path = ((java.net.URI) call.getArgument(0)).getPath();
            if (path.endsWith("/slots")) {
                return new RemoteHttp.Reply(200, "[{\"node_id\":4,\"port_numbers\":[18001,18002,18003,18004]}]");
            }
            if (path.endsWith("/dockercomputedomains")) {
                return new RemoteHttp.Reply(200, "[" + model + "]");
            }
            if (path.endsWith("/rest/resources")) {
                assertFalse(((String) call.getArgument(4)).contains("keep-private"));
                return new RemoteHttp.Reply(200, "{}");
            }
            throw new AssertionError("Unexpected duplicate registration: " + path);
        });
        when(racm.queryUserResources("admin")).thenReturn(new org.sciserver.racm.utils.model.NativeQueryResult(
                "resourceContextUUID,resourceuuid,resourceType,action", List.<Object[]>of(
                        new Object[] {"context-id", "image-id", "DockerImage", "grant"},
                        new Object[] {"context-id", "image-id", "DockerImage", "createContainer"},
                        new Object[] {"other-context", "other-image", "DockerImage", "grant"})));
        when(racm.getPrivileges("image-id", "admin"))
                .thenReturn(mapper.readTree("{\"roles\":[],\"privileges\":[]}"));
        var view = fixture.deploy(state, "admin", ignored -> { });
        assertEquals("active", view.path("state").asText());
        assertFalse(view.toString().contains("narrow-credential"));
        assertFalse(state.toString().contains("narrow-credential"));
        verify(racm).getPrivileges("image-id", "admin");
        verify(racm, never()).getPrivileges("other-image", "admin");
        verify(http).call(any(), eq("POST"), any(), any(), any(), any(), any(), any());
    }

    @Test
    void changedRegistrationIdIsNotAdoptedOrRecreated() throws Exception {
        record.put("domainId", 99);
        when(kube.json(eq("GET"), eq("/api/v1/namespaces/toy-compute/serviceaccounts/default"), any()))
                .thenReturn(mapper.createObjectNode().put("automountServiceAccountToken", false));
        when(kube.json(eq("GET"), eq("/api/v1/namespaces/toy-compute/secrets/toy-compute-api"), any()))
                .thenReturn(mapper.readTree("{\"data\":{\"token\":\"bmFycm93LWNyZWRlbnRpYWw=\"}}"));
        assertThrows(ResponseStatusException.class, () -> fixture.deploy(state, "admin", ignored -> { }));
        verify(http, never()).call(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void namespaceDriftCannotRedirectCleanupIntoAnotherNamespace() {
        record.put("namespace", "previous-namespace");
        assertThrows(ResponseStatusException.class, () -> fixture.remove(state, "admin", ignored -> { }));
        verify(sql, never()).containers(any());
        verify(kube, never()).json(eq("DELETE"), any(), any());
        assertEquals("creating", record.path("state").asText());
    }

    @Test
    void viewsNeverReturnStoredImageCredentialsOrUnrelatedIdentityPasswords() {
        record.put("apiToken", "never-return-this");
        record.putObject("probe").put("state", "starting").put("token", "also-private");
        String view = fixture.inspect(state).toString();
        assertFalse(view.contains("never-return-this"));
        assertFalse(view.contains("also-private"));
        assertFalse(view.contains("keep-private"));
        assertEquals("starting", fixture.inspect(state).path("probe").path("state").asText());
    }

    @Test
    void untrackedContainersBlockAllRegistrationDeletion() {
        when(sql.containers(owned)).thenReturn(List.of(Map.of("id", 6L)));
        assertThrows(ResponseStatusException.class, () -> fixture.remove(state, "admin", ignored -> { }));
        verify(racmSql, never()).remove(any(), any(), any(), eq(1L), any(), eq(true));
        verify(sql, never()).unwind(any(), eq(4L), eq(true));
        assertEquals("deleting", record.path("state").asText());
    }

    @Test
    void unrelatedNamespaceWorkloadsAreNeverDeletedToMakeTeardownPass() {
        when(kube.json(eq("GET"), eq("/apis/apps/v1/namespaces/toy-compute/deployments"), any()))
                .thenReturn(mapper.createObjectNode().set("items", mapper.createArrayNode()
                        .add(mapper.createObjectNode().putObject("metadata").put("name", "unrelated"))));
        assertThrows(ResponseStatusException.class, () -> fixture.remove(state, "admin", ignored -> { }));
        verify(kube, never()).json(eq("DELETE"), any(), any());
        verify(sql, never()).unwind(any(), eq(4L), eq(true));
    }

    @Test
    void removalChecksWorkloadsBeforeUnwindingBothDatabases() {
        record.put("racmUUID", "racm-id");
        assertEquals("absent", fixture.remove(state, "admin", ignored -> { }).path("state").asText());
        verify(racmSql).remove("test_compute_" + generation.replace("-", ""),
                "test-service toy compute sciserver-tests " + generation,
                "http://example.test/compute/api/domains/1", 1, "racm-id", true);
        verify(sql).unwind(owned, 4, true);
        assertFalse(state.has("compute"));
    }
}
