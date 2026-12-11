package org.sciserver.testservice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** One small declarative dataset. The managed Secret is also its durable operation journal. */
@RestController
@RequestMapping("/api/test-data")
public class ToyData {
    private final Settings settings;
    private final Kubernetes kube;
    private final AdminAccess access;
    private final AccountProvider accounts;
    private final ToyDataApi api;
    private final RacmProfiles profiles;
    private final ObjectMapper mapper;
    private final ToyFileservice fileservice;

    /** Share existing ownership, authorization and bounded API adapters. */
    public ToyData(Settings settings, Kubernetes kube, AdminAccess access,
            AccountProvider accounts, ToyDataApi api, RacmProfiles profiles, ObjectMapper mapper,
            ToyFileservice fileservice) {
        this.settings = settings;
        this.kube = kube;
        this.access = access;
        this.accounts = accounts;
        this.api = api;
        this.profiles = profiles;
        this.mapper = mapper;
        this.fileservice = fileservice;
    }

    /** Match the broker's password construction and the unchanged login portal's policy. */
    static String newPassword() {
        return "_#Aa1." + (UUID.randomUUID().toString() + UUID.randomUUID()).replaceAll("(.{3})", "$1.");
    }

    private String root() {
        return "/api/v1/namespaces/" + settings.namespace + "/secrets";
    }

    private String name() {
        return settings.owner + "-toy-data";
    }

    private ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    /** Validate the intentionally small v1 declaration before storing any credentials. */
    static void validate(JsonNode spec) {
        if (!spec.isObject() || spec.size() != 3 || !spec.path("name").asText().matches("[a-z][a-z0-9-]{0,31}")
                || !spec.path("users").isArray() || spec.path("users").size() < 1 || spec.path("users").size() > 6
                || !spec.path("groups").isArray() || spec.path("groups").size() > 4) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected name, 1-6 users and 0-4 groups");
        }
        Set<String> users = new HashSet<>();
        for (JsonNode user : spec.path("users")) {
            if (!user.isTextual() || !user.asText().matches("[a-z][a-z0-9-]{0,31}") || !users.add(user.asText())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid or duplicate logical user");
            }
        }
        Set<String> groups = new HashSet<>();
        for (JsonNode group : spec.path("groups")) {
            Set<String> members = new HashSet<>();
            if (!group.isObject() || group.size() != 3 || !group.path("name").asText().matches("[a-z][a-z0-9-]{0,31}")
                    || !groups.add(group.path("name").asText()) || !users.contains(group.path("owner").asText())
                    || !group.path("members").isArray()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid group name, owner or members");
            }
            for (JsonNode member : group.path("members")) {
                if (!member.isTextual() || !users.contains(member.asText()) || !members.add(member.asText())
                        || member.asText().equals(group.path("owner").asText())) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "Members must be distinct declared non-owner users");
                }
            }
        }
    }

    private ObjectNode load() {
        JsonNode secret;
        try {
            secret = kube.json("GET", root() + "/" + name(), null);
        } catch (ResponseStatusException exception) {
            if (exception.getStatus() == HttpStatus.NOT_FOUND) {
                return null;
            }
            throw exception;
        }
        if (!settings.owner.equals(secret.at("/metadata/labels/sciserver-toy-data").asText())) {
            throw conflict("Dataset Secret is not owned by this service");
        }
        try {
            ObjectNode state = (ObjectNode) mapper.readTree(Base64.getDecoder()
                    .decode(secret.at("/data/state.json").asText()));
            validate(state.path("spec"));
            state.put("resourceVersion", secret.at("/metadata/resourceVersion").asText());
            return state;
        } catch (Exception exception) {
            throw conflict("Dataset ownership record is unreadable; retain Secret for review");
        }
    }

    private void save(ObjectNode state) {
        String version = state.path("resourceVersion").asText();
        ObjectNode persisted = state.deepCopy();
        persisted.remove("resourceVersion");
        ObjectNode metadata = mapper.createObjectNode().put("name", name());
        metadata.set("labels", mapper.valueToTree(Map.of("sciserver-toy-data", settings.owner)));
        if (!version.isBlank()) {
            metadata.put("resourceVersion", version);
        }
        ObjectNode secret = mapper.createObjectNode().put("apiVersion", "v1").put("kind", "Secret")
                .put("type", "Opaque");
        secret.set("metadata", metadata);
        secret.set("data", mapper.valueToTree(Map.of("state.json", Base64.getEncoder()
                .encodeToString(persisted.toString().getBytes(StandardCharsets.UTF_8)))));
        JsonNode saved = kube.json(version.isBlank() ? "POST" : "PUT",
                version.isBlank() ? root() : root() + "/" + name(), secret);
        state.put("resourceVersion", saved.at("/metadata/resourceVersion").asText());
    }

    private void journal(ObjectNode state, String operation, String logical, String status) {
        ArrayNode entries = (ArrayNode) state.path("operations");
        if (entries.size() >= 200) {
            entries.remove(0);
        }
        entries.addObject().put("at", Instant.now().toString()).put("operation", operation)
                .put("resource", logical).put("status", status);
        save(state);
    }

    private ResponseEntity<JsonNode> reply(JsonNode body) {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(body);
    }

    /** Expose only deliberate safe status reasons, never upstream payloads or raw exception text. */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<JsonNode> error(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatus()).header("Cache-Control", "no-store")
                .body(mapper.createObjectNode().put("message", exception.getReason()));
    }

    private void configured() {
        if (!settings.accountBrokerEnabled || !settings.racmCleanupEnabled) {
            throw conflict("Configure account broker and RACM cleanup before populating toy data");
        }
    }

    /** Return the checked-in starter declaration, shared by CLI and dashboard. */
    @GetMapping("/definition")
    public ResponseEntity<JsonNode> definition(
            @RequestHeader(value = "X-Auth-Token", required = false) String token) throws java.io.IOException {
        access.require(token);
        try (java.io.InputStream input = getClass().getResourceAsStream("/dataset.json")) {
            return reply(mapper.readTree(input));
        }
    }

    /** Inspect without logging in as toy users, which could recreate deleted RACM profiles. */
    @GetMapping
    public synchronized ResponseEntity<JsonNode> inspect(
            @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        access.require(token);
        ObjectNode state = load();
        if (state == null) {
            return reply(mapper.createObjectNode().put("state", "absent"));
        }
        ObjectNode result = mapper.createObjectNode().put("state", state.path("state").asText());
        try {
            result.set("storage", fileservice.inspect(state, this::save));
        } catch (ResponseStatusException exception) {
            result.set("storage", mapper.createObjectNode().put("state", "blocked")
                    .put("message", exception.getReason()));
        }
        result.set("spec", state.path("spec"));
        result.set("operations", state.path("operations"));
        ArrayNode users = result.putArray("users");
        state.path("users").fields().forEachRemaining(entry -> {
            JsonNode user = entry.getValue();
            ObjectNode summary = users.addObject().put("name", entry.getKey())
                    .put("username", user.path("username").asText()).put("state", user.path("state").asText());
            if (user.path("identity").isObject()) {
                try {
                    summary.set("observed", mapper.valueToTree(accounts.state(user.path("username").asText(),
                            user.path("identity"))));
                } catch (Exception exception) {
                    summary.put("error", "Account inspection unavailable");
                }
            }
        });
        // SQL inspection avoids creating toy-user sessions or profiles.
        ArrayNode groups = result.putArray("groups");
        state.path("groups").fields().forEachRemaining(entry -> {
            ObjectNode summary = groups.addObject().put("name", entry.getKey())
                    .put("groupName", entry.getValue().path("groupName").asText())
                    .put("state", entry.getValue().path("state").asText());
            if (entry.getValue().path("id").asLong() > 0) {
                try {
                    Map<String, Object> observed = profiles.toyGroup(entry.getValue().path("groupName").asText(),
                            entry.getValue().path("id").asLong());
                    summary.set("observed", mapper.valueToTree(observed));
                    summary.put("markerMatches", "present".equals(observed.get("state"))
                            && entry.getValue().path("marker").asText().equals(observed.get("description")));

                } catch (Exception exception) {
                    summary.put("error", "Group inspection unavailable");
                }
            }
        });
        return reply(result);
    }

    /** Create if missing. An existing dataset's declaration cannot change before complete teardown. */
    @PostMapping("/populate")
    public synchronized ResponseEntity<JsonNode> populate(
            @RequestHeader(value = "X-Auth-Token", required = false) String token, @RequestBody JsonNode spec) {
        access.require(token);
        configured();
        validate(spec);
        ObjectNode state = load();
        if (state == null) {
            state = mapper.createObjectNode().put("state", "populating");
            state.set("spec", spec.deepCopy());
            state.putArray("operations");
            ObjectNode users = state.putObject("users");
            for (JsonNode logical : spec.path("users")) {
                users.putObject(logical.asText())
                        .put("username", AccountBroker.newUsername())
                        .put("password", newPassword()).put("state", "reserved");
            }
            ObjectNode groups = state.putObject("groups");
            for (JsonNode group : spec.path("groups")) {
                String id = UUID.randomUUID().toString();
                groups.putObject(group.path("name").asText()).put("groupName", "test_group_" + id.replace("-", ""))
                        .put("marker", "test-service dataset " + id).put("state", "reserved");
            }
            save(state);
        } else if (!state.path("spec").equals(spec) || "depopulating".equals(state.path("state").asText())) {
            throw conflict("Finish teardown before changing the dataset declaration");
        }
        try {
            for (JsonNode logical : spec.path("users")) {
                populateUser(state, logical.asText());
            }
            for (JsonNode group : spec.path("groups")) {
                populateGroup(state, group);
            }
            state.put("state", "ready");
            save(state);
        } catch (Exception exception) {
            state.put("state", "blocked");
            String reason = exception instanceof ResponseStatusException
                    ? ((ResponseStatusException) exception).getReason() : "Operation unavailable";
            journal(state, "populate", spec.path("name").asText(), "blocked: " + reason);
            throw conflict("Population incomplete; ownership and credentials retained. Inspect and retry.");
        }
        return reply(mapper.createObjectNode().put("state", "ready"));
    }

    /** Poll storage without repeatedly inspecting every account. */
    @GetMapping("/storage")
    public synchronized ResponseEntity<JsonNode> inspectStorage(
            @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        access.require(token);
        ObjectNode state = load();
        return reply(state == null ? mapper.createObjectNode().put("state", "absent")
                : fileservice.inspect(state, this::save));
    }

    /** Deploy only this dataset's fileservice/NFS resources; callers cannot choose images or namespace. */
    @PostMapping("/storage")
    public synchronized ResponseEntity<JsonNode> deployStorage(
            @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        access.require(token);
        configured();
        ObjectNode state = load();
        if (state == null || !"ready".equals(state.path("state").asText())) {
            throw conflict("Populate the identity dataset before deploying toy fileservice");
        }
        try {
            journal(state, "fileservice", state.path("spec").path("name").asText(),
                    "deploy intent; unwind=removeStorage");
            JsonNode result = fileservice.deploy(state, token, this::save);
            journal(state, "fileservice", state.path("spec").path("name").asText(), "deployment requested");
            return reply(result);
        } catch (ResponseStatusException exception) {
            journal(state, "fileservice", state.path("spec").path("name").asText(),
                    "blocked: " + exception.getReason());
            throw exception;
        }
    }

    /** Resumable removal; the UI retries until pods stop, registration is gone and resources are absent. */
    @DeleteMapping("/storage")
    public synchronized ResponseEntity<JsonNode> removeStorage(
            @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        access.require(token);
        configured();
        ObjectNode state = load();
        if (state == null) {
            return reply(mapper.createObjectNode().put("state", "absent"));
        }
        if (state.path("compute").isObject()) {
            throw conflict("Remove toy compute before removing toy fileservice/storage");
        }
        try {
            JsonNode result = fileservice.remove(state, token, this::save);
            journal(state, "fileservice", state.path("spec").path("name").asText(), result.path("state").asText());
            return reply(result);
        } catch (ResponseStatusException exception) {
            journal(state, "fileservice", state.path("spec").path("name").asText(),
                    "blocked: " + exception.getReason());
            throw exception;
        }
    }

    private void populateUser(ObjectNode state, String logical) {
        ObjectNode user = (ObjectNode) state.path("users").path(logical);
        String username = user.path("username").asText();
        if ("reserved".equals(user.path("state").asText())) {
            accounts.assertAbsent(username);
            user.put("state", "creating");
            journal(state, "account", logical, "intent; unwind=deleteAccount");
        }
        ObjectNode identity = accounts.identify(username, user.path("password").asText());
        if (identity == null) {
            if (user.has("identity")) {
                Map<String, Object> observed = accounts.state(username, user.path("identity"));
                if (!Boolean.TRUE.equals(observed.get("keystoneUserAbsent"))
                        || !Boolean.TRUE.equals(observed.get("keystoneProjectAbsent"))
                        || !"absent".equals(((Map<?, ?>) observed.get("racm")).get("state"))) {
                    throw conflict("Old account has remaining state; teardown required");
                }
                user.remove(List.of("identity", "racmId"));
                save(state);
            }
            accounts.assertAbsent(username);
            // Repair only unused legacy credentials, after proving both user and project absent.
            if (!user.path("password").asText().startsWith("_#Aa1.")) {
                user.put("password", newPassword());
                journal(state, "account", logical, "unused credentials upgraded; unwind=deleteAccount");
            }
            api.register(user);
            identity = accounts.identify(username, user.path("password").asText());
        }
        if (identity == null) {
            throw conflict("Registration returned without a verifiable account; check registration policy or approval");
        }
        if (user.has("identity") && !user.path("identity").equals(identity)) {
            throw conflict("Account ownership changed");
        }
        user.set("identity", identity);
        save(state);
        JsonNode profile = api.racm(api.session(user), "GET", "/user", null);
        if (!username.equals(profile.path("username").asText()) || profile.path("id").asLong() <= 0) {
            throw conflict("Unexpected RACM user identity");
        }
        user.put("racmId", profile.path("id").asLong()).put("state", "present");
        journal(state, "account", logical, "present");
    }

    private JsonNode checkedGroup(ObjectNode record, String session, JsonNode owner) {
        Map<String, Object> observed = profiles.toyGroup(record.path("groupName").asText(), record.path("id").asLong());
        if ("absent".equals(observed.get("state"))) {
            return mapper.missingNode();
        }
        if (!record.path("marker").asText().equals(observed.get("description"))
                || !Long.valueOf(owner.path("racmId").asLong()).equals(observed.get("ownerId"))) {
            throw conflict("Group SQL ownership changed");
        }
        JsonNode group = mapper.missingNode();
        JsonNode candidates = api.racm(session, "GET", "/mygroups", null);
        if (!candidates.isArray()) {
            throw conflict("Invalid group inventory");
        }
        for (JsonNode candidate : candidates) {
            if (record.path("id").asLong() > 0
                    ? record.path("id").asLong() == candidate.path("id").asLong()
                    : record.path("groupName").asText().equals(candidate.path("groupName").asText())) {
                group = candidate;
                break;
            }
        }
        if (group.isMissingNode()) {
            throw conflict("Owned group exists but is not accessible to its recorded owner");
        }
        if (!group.isMissingNode() && (!record.path("groupName").asText().equals(group.path("groupName").asText())
                || !record.path("marker").asText().equals(group.path("description").asText())
                || owner.path("racmId").asLong() != group.path("owner").path("id").asLong()
                || !(group.path("owningResource").isNull() || group.path("owningResource").isMissingNode()))) {
            throw conflict("Group ownership changed");
        }
        return group;
    }

    private void populateGroup(ObjectNode state, JsonNode spec) {
        String logical = spec.path("name").asText();
        ObjectNode record = (ObjectNode) state.path("groups").path(logical);
        JsonNode owner = state.path("users").path(spec.path("owner").asText());
        String session = api.session(owner);
        JsonNode group = checkedGroup(record, session, owner);
        if (group.isMissingNode()) {
            record.put("state", "creating");
            journal(state, "group", logical, "intent; unwind=deleteGroup");
            ObjectNode desired = mapper.createObjectNode().put("groupName", record.path("groupName").asText())
                    .put("description", record.path("marker").asText());
            ArrayNode members = desired.putArray("memberUsers");
            for (JsonNode member : spec.path("members")) {
                members.addObject().put("role", "MEMBER").put("status", "INVITED").set("user",
                        mapper.createObjectNode().put("username", state.path("users").path(member.asText())
                                .path("username").asText()));
            }
            group = api.racm(session, "POST", "/groups", desired);
            if (group.path("id").asLong() <= 0) {
                throw conflict("Missing group ID");
            }
            record.put("id", group.path("id").asLong());
            save(state);
            group = checkedGroup(record, session, owner);
        }
        record.put("id", group.path("id").asLong());
        save(state);
        for (JsonNode member : spec.path("members")) {
            JsonNode user = state.path("users").path(member.asText());
            JsonNode membership = membership(group, user.path("username").asText());
            if (membership.isMissingNode()) {
                ObjectNode desired = (ObjectNode) group.deepCopy();
                ((ArrayNode) desired.path("memberUsers")).addObject().put("role", "MEMBER")
                        .put("status", "INVITED").set("user", mapper.createObjectNode()
                                .put("username", user.path("username").asText()));
                journal(state, "membership", logical + "/" + member.asText(), "intent; unwind=deleteGroup");
                api.racm(session, "POST", "/groups", desired);
                group = checkedGroup(record, session, owner);
                membership = membership(group, user.path("username").asText());
            }
            if ("INVITED".equals(membership.path("status").asText())) {
                journal(state, "membership", logical + "/" + member.asText(), "intent; unwind=deleteGroup");
                api.racm(api.session(user), "POST", "/groups/accept?groupId=" + record.path("id").asLong(), null);
            } else if (!"ACCEPTED".equals(membership.path("status").asText())) {
                throw conflict("Membership missing or changed; refusing to overwrite drift");
            }
        }
        group = checkedGroup(record, session, owner);
        JsonNode ownerMember = membership(group, owner.path("username").asText());
        if (!"OWNER".equals(ownerMember.path("role").asText())
                || !List.of("OWNER", "ACCEPTED").contains(ownerMember.path("status").asText())
                || !"PRIVATE".equals(group.path("accessibility").asText())) {
            throw conflict("Group owner membership or accessibility changed");
        }
        if (group.path("memberUsers").size() != spec.path("members").size() + 1
                || group.path("memberGroups").size() != 0) {
            throw conflict("Unexpected group membership");
        }
        for (JsonNode member : spec.path("members")) {
            JsonNode actual = membership(group, state.path("users").path(member.asText()).path("username").asText());
            if (!"ACCEPTED".equals(actual.path("status").asText()) || !"MEMBER".equals(actual.path("role").asText())) {
                throw conflict("Membership not accepted with expected role");
            }
        }
        record.put("state", "present");
        journal(state, "group", logical, "present; memberships verified");
    }

    private JsonNode membership(JsonNode group, String username) {
        for (JsonNode member : group.path("memberUsers")) {
            if (username.equals(member.path("user").path("username").asText())) {
                return member;
            }
        }
        return mapper.missingNode();
    }

    /** Remove groups/memberships first, then exact owned accounts; retain credentials on any blocker. */
    @DeleteMapping
    public synchronized ResponseEntity<JsonNode> depopulate(
            @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        access.require(token);
        configured();
        ObjectNode state = load();
        if (state == null) {
            return reply(mapper.createObjectNode().put("state", "absent"));
        }
        if (state.path("compute").isObject()) {
            throw conflict("Remove toy compute before depopulating accounts");
        }
        if (state.path("storage").isObject()) {
            throw conflict("Remove toy fileservice and storage before depopulating accounts");
        }
        state.put("state", "depopulating");
        save(state);
        for (JsonNode spec : state.path("spec").path("groups")) {
            deleteGroup(state, spec);
        }
        for (JsonNode logical : state.path("spec").path("users")) {
            deleteAccount(state, logical.asText());
        }
        ObjectNode preconditions = mapper.createObjectNode();
        preconditions.set("preconditions", mapper.createObjectNode()
                .put("resourceVersion", state.path("resourceVersion").asText()));
        kube.json("DELETE", root() + "/" + name(), preconditions);
        return reply(mapper.createObjectNode().put("state", "absent"));
    }

    private void deleteGroup(ObjectNode state, JsonNode spec) {
        String logical = spec.path("name").asText();
        ObjectNode record = (ObjectNode) state.path("groups").path(logical);
        if (List.of("reserved", "deleted").contains(record.path("state").asText())) {
            return;
        }
        JsonNode owner = state.path("users").path(spec.path("owner").asText());
        String session = api.session(owner);
        JsonNode group = checkedGroup(record, session, owner);
        if (!group.isMissingNode()) {
            record.put("id", group.path("id").asLong());
            journal(state, "group", logical, "deleting; unwind=deleteGroup");
            api.racm(session, "DELETE", "/groups/" + record.path("id").asLong(), null);
            if (!checkedGroup(record, session, owner).isMissingNode()) {
                throw conflict("Group remains after deletion");
            }
        }
        record.put("state", "deleted");
        journal(state, "group", logical, "deleted");
    }

    private void deleteAccount(ObjectNode state, String logical) {
        ObjectNode user = (ObjectNode) state.path("users").path(logical);
        if ("deleted".equals(user.path("state").asText())) {
            return;
        }
        String username = user.path("username").asText();
        if ("reserved".equals(user.path("state").asText())) {
            accounts.assertAbsent(username);
            user.put("state", "deleted");
            journal(state, "account", logical, "never created");
            return;
        }
        if (!user.path("identity").isObject()) {
            ObjectNode identity = accounts.identify(username, user.path("password").asText());
            if (identity == null) {
                user.put("state", "deleted");
                journal(state, "account", logical, "absent");
                return;
            }
            user.set("identity", identity);
        }
        journal(state, "account", logical, "deleting; unwind=deleteAccount");
        accounts.delete(username, user.path("identity"));
        Map<String, Object> observed = accounts.state(username, user.path("identity"));
        if (!Boolean.TRUE.equals(observed.get("keystoneUserAbsent"))
                || !Boolean.TRUE.equals(observed.get("keystoneProjectAbsent"))
                || !"absent".equals(((Map<?, ?>) observed.get("racm")).get("state"))) {
            throw conflict("Account remains after deletion");
        }
        user.put("state", "deleted");
        journal(state, "account", logical, "deleted");
    }

    /** Fixed root-permission probe for a verified broker-owned ordinary account. */
    synchronized JsonNode rootCreateCheck(String generation, JsonNode lease, String runId) {
        runnerFixture(generation);
        String session = api.session(lease);
        try {
            return fileservice.rootCreateCheck(load(), lease.path("username").asText(), session,
                    "test_volume_probe_" + runId.replace("-", ""));
        } finally {
            api.logout(session);
        }
    }

    /** Snapshot only ordinary fixture credentials; never expose service or administrator credentials. */
    synchronized JsonNode runnerComputeFixture(String generation) {
        ObjectNode state = load();
        if (state == null || !"ready".equals(state.path("state").asText())
                || !"active".equals(state.path("compute").path("state").asText())) {
            throw conflict("Populate toy identities and deploy toy compute before running its suite");
        }
        JsonNode r = state.path("compute");
        if (generation != null && !generation.equals(r.path("generation").asText())) {
            throw conflict("Toy compute was replaced; authorize a new test run");
        }
        return mapper.createObjectNode().put("generation", r.path("generation").asText())
                .put("domainId", r.path("domainId").asLong());
    }

    synchronized JsonNode computeOperation(String operation,
            java.util.function.BiFunction<ObjectNode, java.util.function.Consumer<ObjectNode>, JsonNode> action) {
        ObjectNode state = load();
        if (state == null) {
            throw conflict("Populate the toy identity dataset before managing compute");
        }
        try {
            JsonNode result = action.apply(state, this::save);
            if (!List.of("inspect", "reconcile").contains(operation)) {
                journal(state, "compute", state.path("spec").path("name").asText(), operation + ": "
                        + result.path("state").asText());
            }
            return result;
        } catch (ResponseStatusException exception) {
            if (state.path("compute").isObject()) {
                ((ObjectNode) state.path("compute")).put("lastError", exception.getReason());
            }
            journal(state, "compute", state.path("spec").path("name").asText(), "blocked: " + exception.getReason());
            throw exception;
        }
    }

    synchronized String redactLogs(String text) {
        ObjectNode state = load();
        return RunLogs.redactValues(text, state);
    }

    synchronized JsonNode runnerFixture(String generation) {
        ObjectNode state = load();
        if (!settings.racmCleanupEnabled) {
            throw conflict("RACM cleanup is disabled. Enable testService.racmCleanup.enabled in Helm values");
        }
        if (state == null) {
            throw conflict("Toy identities are not populated. Open Test Data and select Populate");
        }
        if (!"ready".equals(state.path("state").asText())) {
            throw conflict("Toy identities are " + state.path("state").asText()
                    + ". Open Test Data and inspect the operation journal before retrying Populate");
        }
        if (!state.path("storage").isObject()) {
            throw conflict("Toy fileservice is not deployed. Open Test Data and deploy toy fileservice/storage");
        }
        if (!"active".equals(state.at("/storage/state").asText())) {
            throw conflict("Toy storage is " + state.at("/storage/state").asText()
                    + ". Finish its deployment or removal in Test Data before running tests");
        }
        if (generation != null && !generation.equals(state.at("/storage/generation").asText())) {
            throw conflict("Toy storage was replaced since this run was authorized. Start a new run");
        }
        JsonNode observed = fileservice.inspect(state, this::save);
        if (!"ready".equals(observed.path("state").asText())) {
            throw conflict("Toy fileservice is " + observed.path("state").asText()
                    + " (NFS ready: " + observed.path("nfsReady").asBoolean()
                    + ", fileservice ready: " + observed.path("fileserviceReady").asBoolean()
                    + "). Open Test Data and inspect storage status and pod events");
        }
        ObjectNode result = mapper.createObjectNode();
        result.put("generation", state.at("/storage/generation").asText());
        result.put("endpoint", state.at("/storage/endpoint").asText());
        result.put("identifier", state.at("/storage/identifier").asText());
        ObjectNode users = result.putObject("users");
        state.path("users").fields().forEachRemaining(entry -> {
            JsonNode user = entry.getValue();
            users.putObject(entry.getKey()).put("username", user.path("username").asText())
                    .put("password", user.path("password").asText());
        });
        ObjectNode groups = result.putObject("groups");
        state.path("groups").fields().forEachRemaining(entry -> groups.putObject(entry.getKey())
                .put("name", entry.getValue().path("groupName").asText()));
        result.set("spec", state.path("spec").deepCopy());
        return result;
    }

    /** Explicit administrator-only reveal; credentials never appear in ordinary inspection or reports. */
    @GetMapping("/credentials")
    public synchronized ResponseEntity<JsonNode> credentials(
            @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        access.require(token);
        ObjectNode state = load();
        ArrayNode result = mapper.createArrayNode();
        if (state != null) {
            state.path("users").fields().forEachRemaining(entry -> {
                JsonNode user = entry.getValue();
                result.addObject().put("name", entry.getKey()).put("username", user.path("username").asText())
                        .put("password", user.path("password").asText());
            });
        }
        return reply(result);
    }
}
