package org.sciserver.testservice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Administrator controls for read-only discovery and the dataset-owned compute fixture. */
@RestController
public class ToyCompute {
    private final Settings settings;
    private final AdminAccess access;
    private final ObjectMapper mapper;
    private final RemoteHttp http;
    private ToyData toy;
    private ToyComputeFixture fixture;

    /** Use deployment configuration and the same administrator authorization as toy data. */
    @org.springframework.beans.factory.annotation.Autowired
    public ToyCompute(Settings settings, AdminAccess access, ObjectMapper mapper, ToyData toy,
            ToyComputeFixture fixture) {
        this(settings, access, mapper, new RemoteHttp(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build()));
        this.toy = toy;
        this.fixture = fixture;
    }

    ToyCompute(Settings settings, AdminAccess access, ObjectMapper mapper, RemoteHttp http) {
        this.settings = settings;
        this.access = access;
        this.mapper = mapper;
        this.http = http;
    }

    /** Inspect only this dataset's compute fixture, without returning credentials. */
    @GetMapping("/api/test-data/compute")
    public ResponseEntity<JsonNode> inspect(@RequestHeader(value = "X-Auth-Token", required = false) String token) {
        access.require(token);
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(toy.computeOperation("inspect", (state, save) -> fixture.inspect(state)));
    }

    /** Resume idempotent registration from saved intent and exact ownership. */
    @org.springframework.web.bind.annotation.PostMapping("/api/test-data/compute")
    public ResponseEntity<JsonNode> deploy(@RequestHeader(value = "X-Auth-Token", required = false) String token) {
        access.require(token);
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(toy.computeOperation("deploy", (state, save) -> fixture.deploy(state, token, save)));
    }

    /** Remove workloads before RACM and compute registration rows. Namespace infrastructure remains in Helm. */
    @org.springframework.web.bind.annotation.DeleteMapping("/api/test-data/compute")
    public ResponseEntity<JsonNode> remove(@RequestHeader(value = "X-Auth-Token", required = false) String token) {
        access.require(token);
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(toy.computeOperation("remove", (state, save) -> fixture.remove(state, token, save)));
    }

    /** Advance the fixed ordinary-user create/execute/delete check, with durable progress. */
    @org.springframework.web.bind.annotation.PostMapping("/api/test-data/compute/probe")
    public ResponseEntity<JsonNode> probe(@RequestHeader(value = "X-Auth-Token", required = false) String token) {
        access.require(token);
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(toy.computeOperation("probe", (state, save) -> fixture.probe(state,
                        state.path("compute").path("probe").path("runId").asText().startsWith("manual-")
                        && !"finished".equals(state.path("compute").path("probe").path("state").asText())
                                ? state.path("compute").path("probe").path("runId").asText()
                                : "manual-" + java.util.UUID.randomUUID(), save)));
    }

    /** Bound the lifetime of a probe even if its runner/browser disappears. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 30000)
    public void expire() {
        try {
            toy.computeOperation("reconcile", (state, save) -> fixture.expire(state, save));
        } catch (ResponseStatusException exception) {
            // Saved state/journal retains cleanup blockers; never discard ownership to silence an error.
        }
    }

    JsonNode runnerProbe(String generation, String runId) {
        toy.runnerComputeFixture(generation);
        return toy.computeOperation("probe", (state, save) -> {
            if (!generation.equals(state.path("compute").path("generation").asText())) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.CONFLICT, "Toy compute generation changed");
            }
            return fixture.probe(state, runId, save);
        });
    }

    /** Inspect APIs without exposing cluster API tokens, certificates or upstream error bodies. */
    @GetMapping("/api/test-data/compute/preflight")
    public ResponseEntity<JsonNode> preflight(
            @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        access.require(token);
        ObjectNode result = mapper.createObjectNode().put("state", "preflight")
                .put("message", "Read-only discovery; no compute resources or registrations have been created");
        ArrayNode checks = result.putArray("checks");
        for (String resource : List.of("domain", "image", "k8s_cluster")) {
            ObjectNode check = checks.addObject().put("name", "Compute admin " + resource + " API");
            try {
                RemoteHttp.Reply reply = http.call(URI.create(settings.baseUrl + "/compute/admin/" + resource),
                        "GET", "X-Auth-Token", token, null);
                if (reply.status != 200) {
                    check.put("status", "blocked").put("detail", "HTTP " + reply.status
                            + "; verify compute is deployed and this account has compute administrator access");
                    break;
                }
                JsonNode records = mapper.readTree(reply.body);
                if (records == null || !records.isArray()) {
                    check.put("status", "blocked").put("detail", "Expected a JSON array from compute");
                    continue;
                }
                check.put("status", "passed").put("records", records.size());
                // Deliberately return counts only: cluster records contain API credentials.
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                check.put("status", "blocked").put("detail", "Compute discovery interrupted; retry");
                break;
            } catch (Exception exception) {
                check.put("status", "blocked").put("detail", "Compute unavailable or invalid JSON response");
                break;
            }
        }
        checks.addObject().put("name", "Fixture teardown")
                .put("status", settings.computeCleanupEnabled ? "unverified" : "blocked")
                .put("detail", settings.computeCleanupEnabled
                        ? "Guarded SQL cleanup configured; live access/permissions are verified during deployment"
                        : "Enable testService.computeCleanup.enabled to configure guarded compute SQL cleanup; "
                                + "deployment also requires racmCleanup and testService.toyCompute.enabled");
        checks.addObject().put("name", "Runtime prerequisites").put("status", "unverified")
                .put("detail", "Still required: scoped workload credentials/RBAC, namespace, image startup contract, "
                        + "etc-sciserver-config-files ConfigMap, ingress handling, NFS mounts "
                        + "and an actual launch/delete probe");
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(result);
    }
}
