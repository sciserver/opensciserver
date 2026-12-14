package org.sciserver.testservice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.sciserver.racm.client.RACMClient;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** One saved, isolated compute fixture; mutations are serialized by the toy-data ledger lock. */
@Component
public class ToyComputeFixture {
    private final Settings settings;
    private final Kubernetes kube;
    private final ObjectMapper mapper;
    private final ComputeRegistrations sql;
    private final RacmCompute racmSql;
    private final AccountProvider accounts;
    private final RACMClient racm;
    private final RemoteHttp http;

    /** Use scoped Kubernetes credentials and existing compute/RACM APIs; SQL only inspects and unwinds. */
    @org.springframework.beans.factory.annotation.Autowired
    public ToyComputeFixture(Settings settings, Kubernetes kube, ObjectMapper mapper, ComputeRegistrations sql,
            RacmCompute racmSql, AccountProvider accounts) {
        this(settings, kube, mapper, sql, racmSql, accounts, new ServiceRacmClient(settings.racmUrl + "/"),
                new RemoteHttp(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()));
    }

    ToyComputeFixture(Settings settings, Kubernetes kube, ObjectMapper mapper, ComputeRegistrations sql,
            RacmCompute racmSql, AccountProvider accounts, RACMClient racm, RemoteHttp http) {
        this.settings = settings;
        this.kube = kube;
        this.mapper = mapper;
        this.sql = sql;
        this.racmSql = racmSql;
        this.accounts = accounts;
        this.racm = racm;
        this.http = http;
    }

    private ResponseStatusException conflict(String text) {
        return new ResponseStatusException(HttpStatus.CONFLICT, text);
    }

    private String name(JsonNode record) {
        return "test_compute_" + record.path("generation").asText().replace("-", "");
    }

    private String marker(JsonNode record) {
        return "test-service toy compute " + settings.owner + " " + record.path("generation").asText();
    }

    private ComputeRegistrations.Owned owned(JsonNode record) {
        return new ComputeRegistrations.Owned(record.path("generation").asText(), record.path("domainId").asLong(),
                record.path("imageId").asLong(), record.path("clusterId").asLong());
    }

    private void reconcile(ObjectNode record, Consumer<ObjectNode> save, ObjectNode state) {
        ComputeRegistrations.Owned found = sql.discover(record.path("generation").asText());
        String[] keys = {"domainId", "imageId", "clusterId", "nodeId"};
        long[] ids = {found.domainId(), found.imageId(), found.clusterId(), sql.node(found.generation())};
        for (int i = 0; i < keys.length; i++) {
            if (record.path(keys[i]).asLong() > 0 && record.path(keys[i]).asLong() != ids[i]) {
                throw conflict("Recorded compute registration disappeared or changed; remove fixture before retrying");
            }
            record.put(keys[i], ids[i]);
        }
        save.accept(state);
    }

    private JsonNode api(String base, String method, String path, String token, JsonNode body, String description) {
        try {
            // X-Description is needed for ordinary-user API creation; no service/admin token is sent.
            RemoteHttp.Reply reply = http.call(URI.create(base + path), method, "X-Auth-Token", token,
                    body == null ? null : mapper.writeValueAsString(body), null, null, description);
            if (reply.status < 200 || reply.status >= 300) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "Toy compute " + method + " " + path + " failed (HTTP " + reply.status
                                + "); ownership retained for retry");
            }
            return reply.body == null || reply.body.isBlank() ? mapper.nullNode() : mapper.readTree(reply.body);
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Toy compute operation interrupted");
        } catch (Exception exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Toy compute API unavailable");
        }
    }

    private JsonNode compute(String method, String path, String token, JsonNode body) {
        return api(settings.baseUrl + "/compute", method, path, token, body, null);
    }

    private String namespaceRoot() {
        if (!settings.toyComputeNamespace.matches("[a-z0-9][a-z0-9-]{0,62}")
                || settings.toyComputeNamespace.equals(settings.namespace)) {
            throw conflict("Configure a separate toy compute namespace through testService.toyCompute.enabled");
        }
        return "/api/v1/namespaces/" + settings.toyComputeNamespace;
    }

    private void scope(JsonNode record) {
        namespaceRoot();
        if (!settings.toyComputeNamespace.equals(record.path("namespace").asText())) {
            throw conflict("Restore the saved toy compute namespace setting before removal or probe cleanup");
        }
    }

    private String credential() {
        JsonNode secret = kube.json("GET", namespaceRoot() + "/secrets/toy-compute-api", null);
        try {
            String token = new String(Base64.getDecoder().decode(secret.at("/data/token").asText()),
                    java.nio.charset.StandardCharsets.UTF_8);
            if (token.isBlank()) {
                throw new IllegalStateException();
            }
            return token;
        } catch (Exception exception) {
            throw conflict("Toy compute API credential is not populated; verify the namespace ServiceAccount Secret");
        }
    }

    JsonNode inspect(ObjectNode state) {
        JsonNode r = state.path("compute");
        ObjectNode result = mapper.createObjectNode().put("state", r.path("state").asText("absent"));
        for (String key : List.of("domainId", "generation", "imageId", "namespace", "publicUrl", "lastError")) {
            if (r.has(key)) {
                result.set(key, r.path(key));
            }
        }
        if (r.path("probe").isObject()) {
            ObjectNode probe = result.putObject("probe");
            for (String key : List.of("state", "outcome", "detail", "containerId", "externalRef", "startedAt")) {
                if (r.path("probe").has(key)) {
                    probe.set(key, r.path("probe").path(key));
                }
            }
        }
        if (r.path("probe").has("externalRef")
                && !"finished".equals(r.path("probe").path("state").asText())) {
            var pods = result.putArray("pods");
            try {
                String ref = reference(r.path("probe"));
                for (JsonNode pod : workloads("pods").path("items")) {
                    if (ref.equals(pod.at("/metadata/labels/externalref").asText()) && pods.size() < 4) {
                        ObjectNode view = pods.addObject().put("name", pod.at("/metadata/name").asText())
                                .put("phase", pod.at("/status/phase").asText())
                                .put("node", pod.at("/spec/nodeName").asText());
                        var waiting = view.putArray("waitingReasons");
                        for (JsonNode container : pod.at("/status/containerStatuses")) {
                            String reason = container.at("/state/waiting/reason").asText();
                            if (!reason.isBlank()) {
                                waiting.add(reason);
                            }
                        }
                    }
                }
            } catch (ResponseStatusException exception) {
                result.put("diagnosticsError", "Compute pod status unavailable; check namespace permissions/events");
            }
        }
        return result;
    }

    JsonNode deploy(ObjectNode state, String token, Consumer<ObjectNode> save) {
        if (!settings.computeCleanupEnabled || !settings.racmCleanupEnabled || settings.toyComputeImage.isBlank()) {
            throw conflict("Enable computeCleanup and racmCleanup, and configure testService.toyCompute.image");
        }
        if (!"ready".equals(state.path("state").asText())) {
            throw conflict("Populate toy identities before deploying compute");
        }
        ObjectNode r;
        if (!state.path("compute").isObject()) {
            r = state.putObject("compute").put("generation", UUID.randomUUID().toString())
                    .put("state", "creating").put("namespace", settings.toyComputeNamespace)
                    .put("image", settings.toyComputeImage).put("publicUrl", settings.toyComputePublicUrl);
            save.accept(state); // Intent precedes all registration calls.
        } else {
            r = (ObjectNode) state.path("compute");
            if ("deleting".equals(r.path("state").asText())) {
                throw conflict("Finish compute removal before deploying again");
            }
            if (!settings.toyComputeImage.equals(r.path("image").asText())
                    || !settings.toyComputeNamespace.equals(r.path("namespace").asText())
                    || !settings.toyComputePublicUrl.equals(r.path("publicUrl").asText())) {
                throw conflict("Compute fixture configuration changed; remove the saved fixture before redeploying");
            }
        }
        String apiToken = credential();
        JsonNode workloadAccount = kube.json("GET", namespaceRoot() + "/serviceaccounts/default", null);
        if (!workloadAccount.has("automountServiceAccountToken")
                || workloadAccount.path("automountServiceAccountToken").asBoolean()) {
            String version = workloadAccount.at("/metadata/resourceVersion").asText();
            if (version.isBlank()) {
                throw conflict("Toy namespace default ServiceAccount is not initialized; retry deployment");
            }
            kube.json("PATCH", namespaceRoot() + "/serviceaccounts/default", mapper.valueToTree(Map.of(
                    "metadata", Map.of("resourceVersion", version), "automountServiceAccountToken", false)));
        }
        kube.json("GET", namespaceRoot() + "/configmaps/etc-sciserver-config-files", null);
        reconcile(r, save, state);
        String name = name(r);
        String marker = marker(r);
        if (r.path("domainId").asLong() == 0) {
            // The admin API writes nanoCpus directly to max_cpus (DECIMAL cores),
            // while registry reads convert cores to nanocpus. Send one core here.
            compute("POST", "/admin/domain", token, mapper.valueToTree(Map.of("name", name, "description", marker,
                    "max_memory", 134217728, "nanoCpus", 1, "maxSessionSecs", 600)));
            reconcile(r, save, state);
        }
        long domain = r.path("domainId").asLong();
        if (domain == 0) {
            throw conflict("Compute domain creation could not be reconciled");
        }
        if (r.path("nodeId").asLong() == 0) {
            compute("POST", "/admin/node", token, mapper.valueToTree(Map.of("name", name, "description", marker,
                    "domain_id", domain, "docker_api_url", "",
                    "proxy_api_url", "", "proxy_base_url", "")));
            reconcile(r, save, state);
        }
        ensureSlots(r, token);
        if (r.path("imageId").asLong() == 0) {
            compute("POST", "/admin/image", token, mapper.valueToTree(Map.of("name", name, "description", marker,
                    "domain_id", domain, "docker_ref", settings.toyComputeImage, "container_manager_class",
                    "org.sciserver.compute.core.container.KubernetesExecutableManager2")));
            reconcile(r, save, state);
        }
        if (r.path("clusterId").asLong() == 0) {
            compute("POST", "/admin/k8s_cluster", token, mapper.valueToTree(Map.of("name", name,
                    "description", marker, "domainId", domain, "namespace", settings.toyComputeNamespace,
                    "apiUrl", settings.kubernetes.toString(), "apiToken", apiToken,
                    "publicUrl", settings.toyComputePublicUrl, "enabled", true,
                    "memOvercommit", 1, "cpuOvercommit", 1)));
            reconcile(r, save, state);
        }
        if (r.path("imageId").asLong() <= 0 || r.path("clusterId").asLong() <= 0
                || r.path("nodeId").asLong() <= 0) {
            throw conflict("Compute registration creation could not be reconciled; intent retained");
        }
        racmRegistration(r, token, state, save);
        r.put("state", "active");
        r.remove("lastError");
        save.accept(state);
        return inspect(state);
    }

    private void ensureSlots(ObjectNode r, String token) {
        java.util.Set<Integer> present = new java.util.HashSet<>();
        for (JsonNode slot : compute("GET", "/admin/slots", token, null)) {
            if (slot.path("node_id").asLong() == r.path("nodeId").asLong()) {
                for (JsonNode value : slot.path("port_numbers")) {
                    int port = value.asInt();
                    if (port < 18001 || port > 18004 || !present.add(port)) {
                        throw conflict("Unexpected compute bookkeeping slots");
                    }
                }
            }
        }
        java.util.List<Integer> missing = List.of(18001, 18002, 18003, 18004).stream()
                .filter(port -> !present.contains(port)).toList();
        if (!missing.isEmpty()) {
            compute("POST", "/admin/slots", token,
                    mapper.valueToTree(Map.of("node_id", r.path("nodeId").asLong(), "port_numbers", missing)));
        }
    }

    private void racmRegistration(ObjectNode r, String token, ObjectNode state, Consumer<ObjectNode> save) {
        JsonNode model = null;
        for (JsonNode candidate : api(settings.racmUrl, "GET", "/jobm/rest/dockercomputedomains", token, null, null)) {
            if (name(r).equals(candidate.path("name").asText())) {
                if (model != null || !marker(r).equals(candidate.path("description").asText())
                        || !Long.toString(r.path("domainId").asLong())
                                .equals(candidate.path("publisherDID").asText())) {
                    throw conflict("Ambiguous or changed RACM compute registration");
                }
                model = candidate;
            }
        }
        String endpoint = settings.baseUrl + "/compute/api/domains/" + r.path("domainId").asLong();
        if (model == null) {
            if (r.has("racmUUID")) {
                throw conflict("Recorded RACM compute registration disappeared");
            }
            model = api(settings.racmUrl, "POST", "/jobm/rest/computedomains/docker", token,
                    mapper.valueToTree(Map.of("name", name(r), "description", marker(r), "apiEndpoint", endpoint,
                    "publisherDID", Long.toString(r.path("domainId").asLong()), "images", List.of(Map.of(
                            "name", name(r), "description", marker(r),
                            "publisherDID", Long.toString(r.path("imageId").asLong()))),
                    "volumes", List.of(), "rootVolumes", List.of())), null);
        }
        if (!endpoint.equals(model.path("apiEndpoint").asText()) || model.path("racmUUID").asText().isBlank()
                || r.has("racmUUID") && !r.path("racmUUID").asText().equals(model.path("racmUUID").asText())) {
            throw conflict("RACM compute registration identity changed");
        }
        JsonNode image = model.path("images").path(0);
        if (model.path("images").size() != 1 || !name(r).equals(image.path("name").asText())
                || !marker(r).equals(image.path("description").asText())
                || !Long.toString(r.path("imageId").asLong()).equals(image.path("publisherDID").asText())
                || !model.path("volumes").isEmpty() || !model.path("rootVolumes").isEmpty()) {
            throw conflict("RACM compute image or volume configuration changed; refusing adoption");
        }
        r.put("imageUUID", image.path("racmUUID").asText());
        r.put("racmUUID", model.path("racmUUID").asText());
        save.accept(state);
        grantImage(r, token, state);
    }

    private void grantImage(ObjectNode r, String token, ObjectNode state) {
        try {
            JsonNode table = mapper.valueToTree(racm.queryUserResources(token));
            List<String> columns = mapper.convertValue(table.path("columns"),
                    new com.fasterxml.jackson.core.type.TypeReference<List<String>>() { });
            int context = columns.indexOf("resourceContextUUID");
            int type = columns.indexOf("resourceType");
            int uuid = columns.indexOf("resourceuuid");
            java.util.Set<String> found = new java.util.HashSet<>();
            if (context < 0 || type < 0 || uuid < 0) {
                throw new IllegalStateException();
            }
            for (JsonNode row : table.path("rows")) {
                if (r.path("racmUUID").asText().equals(row.get(context).asText())
                        && "DockerImage".equals(row.get(type).asText())
                        && r.path("imageUUID").asText().equals(row.get(uuid).asText())
                        // userActions returns a row per action, not per resource.
                        && found.add(row.get(uuid).asText())) {
                    ObjectNode privileges = (ObjectNode) racm.getPrivileges(row.get(uuid).asText(), token);
                    for (JsonNode user : state.path("users")) {
                        ObjectNode grant = mapper.createObjectNode().put("actionName", "createContainer")
                                .put("scisName", user.path("username").asText()).put("scisType", "U");
                        boolean exists = false;
                        for (JsonNode p : privileges.path("privileges")) {
                            exists |= "createContainer".equals(p.path("actionName").asText())
                                    && user.path("username").asText().equals(p.path("scisName").asText())
                                    && "U".equals(p.path("scisType").asText());
                        }
                        if (!exists) {
                            ((com.fasterxml.jackson.databind.node.ArrayNode) privileges.path("privileges")).add(grant);
                        }
                    }
                    api(settings.racmUrl, "POST", "/rest/resources", token, privileges, null);
                }
            }
            if (found.size() != 1) {
                throw new IllegalStateException();
            }
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (Exception exception) {
            throw conflict("Could not verify the toy image resource and grants");
        }
    }

    JsonNode remove(ObjectNode state, String token, Consumer<ObjectNode> save) {
        if (!state.path("compute").isObject()) {
            return inspect(state);
        }
        ObjectNode r = (ObjectNode) state.path("compute");
        scope(r);
        r.put("state", "deleting");
        save.accept(state);
        if (r.path("probe").isObject() && !"finished".equals(r.path("probe").path("state").asText())) {
            cleanupProbe(state, save);
        }
        ComputeRegistrations.Owned record = sql.discover(r.path("generation").asText());
        String[] idKeys = {"domainId", "imageId", "clusterId", "nodeId"};
        long node = sql.node(record.generation());
        long[] foundIds = {record.domainId(), record.imageId(), record.clusterId(), node};
        for (int i = 0; i < idKeys.length; i++) {
            long saved = r.path(idKeys[i]).asLong();
            if (saved > 0 && foundIds[i] > 0 && saved != foundIds[i]) {
                throw conflict("Compute registration identity changed before removal");
            }
        }
        long domain = r.path("domainId").asLong(record.domainId());
        if (!sql.containers(record).isEmpty()) {
            throw conflict("Untracked compute containers remain; inspect before deleting the fixture");
        }
        for (String resource : List.of("deployments", "replicasets", "services", "ingresses", "jobs", "pods")) {
            if (!workloads(resource).path("items").isEmpty()) {
                throw conflict("Toy compute namespace still has " + resource + "; inspect before fixture removal");
            }
        }
        if (r.has("racmUUID")) {
            racmSql.remove(name(r), marker(r), settings.baseUrl + "/compute/api/domains/" + domain,
                    domain, r.path("racmUUID").asText(), true);
        } else if (record.domainId() > 0) {
            // Reconcile ambiguous RACM create without silently creating anything during removal.
            JsonNode candidates = api(settings.racmUrl, "GET", "/jobm/rest/dockercomputedomains", token, null, null);
            for (JsonNode candidate : candidates) {
                if (name(r).equals(candidate.path("name").asText())) {
                    r.put("racmUUID", candidate.path("racmUUID").asText());
                    save.accept(state);
                    return remove(state, token, save);
                }
            }
        }
        if (record.domainId() > 0) {
            sql.unwind(record, node, true);
        }
        state.remove("compute");
        save.accept(state);
        return inspect(state);
    }

    private String workloadRoot(String resource) {
        String prefix = switch (resource) {
            case "deployments", "replicasets" -> "/apis/apps/v1";
            case "ingresses" -> "/apis/networking.k8s.io/v1";
            case "jobs" -> "/apis/batch/v1";
            default -> "/api/v1";
        };
        return prefix + "/namespaces/" + settings.toyComputeNamespace + "/" + resource;
    }

    private JsonNode workloads(String resource) {
        return kube.json("GET", workloadRoot(resource), null);
    }

    // Probe state survives HTTP timeouts and service restarts. Each POST advances one bounded step.
    JsonNode probe(ObjectNode state, String runId, Consumer<ObjectNode> save) {
        if (!state.path("compute").isObject()
                || !"active".equals(state.path("compute").path("state").asText())) {
            throw conflict("Deploy toy compute before running its lifecycle check");
        }
        ObjectNode r = (ObjectNode) state.path("compute");
        scope(r);
        if (!settings.toyComputePublicUrl.equals(r.path("publicUrl").asText())) {
            throw conflict("Toy compute public URL changed; remove and redeploy the fixture");
        }
        if (r.path("probe").isObject() && !runId.equals(r.path("probe").path("runId").asText())) {
            if (!"finished".equals(r.path("probe").path("state").asText())) {
                throw conflict("Another compute lifecycle check is active; inspect its saved state");
            }
            r.remove("probe");
            save.accept(state);
        }
        ObjectNode p;
        if (!r.path("probe").isObject()) {
            String logical = state.path("spec").path("users").get(0).asText();
            p = r.putObject("probe").put("state", "creating").put("logical", logical).put("runId", runId)
                    .put("startedAt", Instant.now().toString()).put("outcome", "running");
            save.accept(state);
        } else {
            p = (ObjectNode) r.path("probe");
        }
        JsonNode user = state.path("users").path(p.path("logical").asText());
        var containers = sql.containers(owned(r));
        if (containers.size() > 1) {
            throw conflict("More than one toy compute container found; refusing ambiguous probe ownership");
        }
        if (p.has("containerId")) {
            if (!containers.isEmpty() && ((Number) containers.get(0).get("id")).longValue()
                    != p.path("containerId").asLong()) {
                throw conflict("Toy compute probe identity changed");
            }
        } else if (!containers.isEmpty()) {
            Map<String, Object> c = containers.get(0);
            if (!user.path("identity").path("userId").asText().equals(c.get("userId"))) {
                throw conflict("Toy compute probe user identity changed");
            }
            p.put("containerId", ((Number) c.get("id")).longValue()).put("externalRef", c.get("externalRef").toString())
                    .put("state", "starting");
            save.accept(state);
        } else if ("creating".equals(p.path("state").asText())) {
            if (p.path("createAttempted").asBoolean()) {
                throw conflict("Prior compute creation is ambiguous and has no visible DB row; "
                        + "inspect logs and remove the fixture before retrying");
            }
            p.put("createAttempted", true);
            save.accept(state);
            String session = accounts.login(user.path("username").asText(), user.path("password").asText());
            try {
                api(settings.baseUrl + "/compute", "POST", "/api/domains/" + r.path("domainId").asLong()
                        + "/containers", session, mapper.valueToTree(Map.of("dockerImageName", name(r),
                        "volumeContainers", List.of(), "userVolumes", List.of())), "NOTEBOOK");
            } finally {
                logout(session);
            }
            return probe(state, runId, save);
        }
        if ("finished".equals(p.path("state").asText())) {
            return inspect(state);
        }
        if ("cleaning".equals(p.path("state").asText())) {
            cleanupProbe(state, save);
            return inspect(state);
        }
        try {
            String ref = reference(p);
            JsonNode pods = workloads("pods");
            boolean ready = false;
            for (JsonNode pod : pods.path("items")) {
                if (ref.equals(pod.at("/metadata/labels/externalref").asText())) {
                    for (JsonNode condition : pod.path("status").path("conditions")) {
                        ready |= "Ready".equals(condition.path("type").asText())
                                && "True".equals(condition.path("status").asText());
                    }
                }
            }
            if (!ready) {
                if (Instant.parse(p.path("startedAt").asText()).plusSeconds(180).isBefore(Instant.now())) {
                    p.put("outcome", "failed").put("detail", "Compute pod did not become ready in 180 seconds")
                            .put("state", "cleaning");
                    save.accept(state);
                }
                return inspect(state);
            }
            JsonNode svc = kube.json("GET", workloadRoot("services") + "/svc-" + ref, null);
            String ip = svc.at("/spec/clusterIP").asText();
            if (!ip.matches("[0-9.]+")) {
                throw conflict("Toy compute probe currently requires an IPv4 Service ClusterIP");
            }
            // Direct in-cluster HTTP verifies execution without pretending to test ingress/cookie authentication.
            JsonNode output = api("http://" + ip + ":8888", "GET",
                    URI.create(settings.toyComputePublicUrl).getPath() + ref, null, null, null);
            boolean passed = "toy-compute-v1".equals(output.path("contract").asText())
                    && output.path("result").asInt() == 55
                    && user.path("username").asText().equals(output.path("username").asText());
            p.put("outcome", passed ? "passed" : "failed").put("detail", passed
                    ? "Ordinary-user creation, ready workload and fixed result/username verified; cleanup pending"
                    : "Unexpected compute workload result").put("state", "cleaning");
            save.accept(state);
            cleanupProbe(state, save);
            return inspect(state);
        } catch (ResponseStatusException exception) {
            if (exception.getStatus() == HttpStatus.SERVICE_UNAVAILABLE
                    && Instant.parse(p.path("startedAt").asText()).plusSeconds(180).isAfter(Instant.now())) {
                p.put("detail", "Waiting for the compute HTTP workload to become reachable");
                save.accept(state);
                return inspect(state);
            }
            p.put("outcome", "failed").put("detail", exception.getReason()).put("state", "cleaning");
            save.accept(state);
            cleanupProbe(state, save);
            return inspect(state);
        }
    }

    JsonNode expire(ObjectNode state, Consumer<ObjectNode> save) {
        JsonNode probe = state.path("compute").path("probe");
        if (probe.isObject() && !"finished".equals(probe.path("state").asText())
                && Instant.parse(probe.path("startedAt").asText()).plusSeconds(180).isBefore(Instant.now())) {
            ((ObjectNode) probe).put("outcome", "failed").put("detail", "Lifecycle check expired; cleanup requested")
                    .put("state", "cleaning");
            save.accept(state);
            cleanupProbe(state, save);
        }
        return inspect(state);
    }

    private void logout(String session) {
        try {
            RemoteHttp.Reply reply = http.call(URI.create(settings.baseUrl + "/login-portal/logout"), "GET", "Cookie",
                    "portalCookie=" + session, null);
            if (reply.status != 302) {
                throw new IllegalStateException();
            }
        } catch (Exception exception) {
            throw conflict("Toy compute session logout failed; inspect before retrying");
        }
    }

    private String reference(JsonNode p) {
        String ref = p.path("externalRef").asText();
        if (!ref.matches("[a-f0-9-]{36}")) {
            throw conflict("Invalid saved compute external reference");
        }
        return ref;
    }

    private void cleanupProbe(ObjectNode state, Consumer<ObjectNode> save) {
        ObjectNode r = (ObjectNode) state.path("compute");
        scope(r);
        ObjectNode p = (ObjectNode) r.path("probe");
        if (!p.has("containerId")) {
            var found = sql.containers(owned(r));
            if (!found.isEmpty()) {
                JsonNode identity = state.path("users").path(p.path("logical").asText()).path("identity");
                if (found.size() != 1 || !identity.path("userId").asText().equals(found.get(0).get("userId"))) {
                    throw conflict("Ambiguous compute creation; inspect before cleanup");
                }
                p.put("containerId", ((Number) found.get(0).get("id")).longValue())
                        .put("externalRef", found.get(0).get("externalRef").toString());
                save.accept(state);
            } else {
                for (String resource : List.of("deployments", "replicasets", "services", "ingresses", "jobs", "pods")) {
                    if (!workloads(resource).path("items").isEmpty()) {
                        throw conflict("Unidentified compute workloads remain after ambiguous creation");
                    }
                }
                p.put("state", "finished").put("outcome", "failed")
                        .put("detail", "Creation did not produce a registered container; namespace verified empty");
                save.accept(state);
                return;
            }
        }
        String ref = reference(p);
        JsonNode user = state.path("users").path(p.path("logical").asText());
        var rows = sql.containers(owned(r));
        if (!rows.isEmpty()) {
            if (rows.size() != 1 || ((Number) rows.get(0).get("id")).longValue() != p.path("containerId").asLong()
                    || !ref.equals(rows.get(0).get("externalRef"))
                    || !user.path("identity").path("userId").asText().equals(rows.get(0).get("userId"))) {
                throw conflict("Compute probe ownership changed before cleanup");
            }
            if (!"DELETED".equals(rows.get(0).get("status"))) {
                String session = accounts.login(user.path("username").asText(), user.path("password").asText());
                try {
                    RemoteHttp.Reply reply = http.call(URI.create(settings.baseUrl + "/compute/delete?id="
                            + p.path("containerId").asLong()), "GET", "X-Auth-Token", session, null);
                    if (reply.status != 302) {
                        throw conflict("Ordinary-user compute deletion did not return its expected redirect");
                    }
                } catch (ResponseStatusException exception) {
                    throw exception;
                } catch (Exception exception) {
                    throw conflict("Ordinary-user compute deletion unavailable; retry cleanup");
                } finally {
                    logout(session);
                }
            }
        }
        boolean remaining = false;
        for (String resource : List.of("deployments", "replicasets", "services", "ingresses", "jobs", "pods")) {
            String expected = "services".equals(resource) ? "svc-" + ref : ref;
            for (JsonNode item : workloads(resource).path("items")) {
                String n = item.at("/metadata/name").asText();
                boolean match = resource.equals("pods") ? ref.equals(item.at("/metadata/labels/externalref").asText())
                        : resource.equals("replicasets")
                                ? ref.equals(item.at("/spec/template/metadata/labels/externalref").asText())
                                : expected.equals(n);
                if (match) {
                    if (!n.matches("[a-z0-9-]{1,253}")) {
                        throw conflict("Invalid compute workload name");
                    }
                    try {
                        kube.json("DELETE", workloadRoot(resource) + "/" + n, mapper.valueToTree(Map.of(
                                "preconditions", Map.of("uid", item.at("/metadata/uid").asText()))));
                        remaining = true;
                    } catch (ResponseStatusException exception) {
                        if (exception.getStatus() != HttpStatus.NOT_FOUND) {
                            throw exception;
                        }
                    }
                }
            }
        }
        p.put("state", remaining ? "cleaning" : "finished");
        if (!remaining) {
            sql.purgeContainer(owned(r), p.path("containerId").asLong(),
                    user.path("identity").path("userId").asText(), ref);
            p.put("detail", p.path("detail").asText().replace("; cleanup pending", "")
                    + "; Kubernetes workloads and test container history removed");
        }
        save.accept(state);
        if (remaining && "deleting".equals(r.path("state").asText())) {
            throw conflict("Compute workload deletion is pending; retry removal after pods terminate");
        }
    }
}
