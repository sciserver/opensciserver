package org.sciserver.testservice;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Narrow runner capabilities, independent of administrator sessions. */
@RestController

public class AccountBrokerController {
    private final AccountBroker broker;
    private final AdminAccess access;
    private final ToyData toy;

    /** Share administrator checks, run capabilities and the managed toy fixture. */
    public AccountBrokerController(AccountBroker broker, AdminAccess access, ToyData toy) {
        this.broker = broker;
        this.access = access;
        this.toy = toy;
    }

    @PostMapping("/account-broker/{id}/accounts/{scope}")
    public ResponseEntity<JsonNode> reserve(@PathVariable String id,
            @PathVariable String scope,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return ResponseEntity.status(201).header("Cache-Control", "no-store")
                .body(broker.reserve(id, scope, authorization));
    }

    @PostMapping("/account-broker/{id}/accounts/{scope}/registered")
    public ResponseEntity<JsonNode> registered(@PathVariable String id,
            @PathVariable String scope,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(broker.registered(id, scope, authorization));
    }

    @DeleteMapping("/account-broker/{id}")
    public ResponseEntity<JsonNode> release(@PathVariable String id,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(broker.release(id, authorization));
    }

    @DeleteMapping("/account-broker/{id}/accounts/{scope}")
    public ResponseEntity<JsonNode> releaseAccount(@PathVariable String id, @PathVariable String scope,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(broker.releaseAccount(id, scope, authorization));
    }

    @org.springframework.web.bind.annotation.GetMapping("/account-broker/{id}/accounts/{scope}/state")
    public ResponseEntity<JsonNode> accountState(@PathVariable String id, @PathVariable String scope,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(broker.accountState(id, scope, authorization));
    }

    /** Explicit administrator opt-in to shared toy-user credentials for CLI execution. */
    @PostMapping("/api/broker/toy-runs")
    public ResponseEntity<JsonNode> createToy(@RequestHeader(value = "X-Auth-Token", required = false) String token) {
        String requester = access.require(token);
        JsonNode fixture = toy.runnerFixture(null);
        JsonNode reservation = broker.create(requester);
        broker.grantToy(reservation.path("runId").asText(), fixture.path("generation").asText());
        return ResponseEntity.status(201).header("Cache-Control", "no-store").body(reservation);
    }

    @org.springframework.web.bind.annotation.GetMapping("/account-broker/{id}/toy-fileservice")
    public ResponseEntity<JsonNode> toyFixture(@PathVariable String id,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(toy.runnerFixture(broker.toyGeneration(id, authorization)));
    }

    /** Only the leased account and one fixed registration can be used by this probe. */
    @PostMapping("/account-broker/{id}/toy-root-create-check")
    public ResponseEntity<JsonNode> rootCreateCheck(@PathVariable String id,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        String generation = broker.toyGeneration(id, authorization);
        broker.accountState(id, "session", authorization);
        JsonNode lease = broker.reserve(id, "session", authorization);
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(toy.rootCreateCheck(generation, lease, id));
    }

    @PostMapping("/api/broker/runs")
    public ResponseEntity<JsonNode> create(@RequestHeader(value = "X-Auth-Token", required = false) String token) {
        return ResponseEntity.status(201).header("Cache-Control", "no-store")
                .body(broker.create(access.require(token)));
    }

    @org.springframework.web.bind.annotation.GetMapping("/api/broker/runs/{id}/accounts/{scope}/racm-deletion")
    public ResponseEntity<JsonNode> inspectRacm(@PathVariable String id, @PathVariable String scope,
            @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        access.require(token);
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(broker.inspectRacm(id, scope));
    }

    @org.springframework.web.bind.annotation.GetMapping("/account-broker/{id}")
    public ResponseEntity<JsonNode> context(@PathVariable String id,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(broker.context(id, authorization));
    }

}
