package org.sciserver.testservice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;

/** Durable desired state and safe retries, without contacting a deployment. */
class ToyDataTest {
    private final ToyFileservice fileservice = mock(ToyFileservice.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final Kubernetes kube = mock(Kubernetes.class);
    private final AdminAccess access = mock(AdminAccess.class);
    private final AccountProvider accounts = mock(AccountProvider.class);
    private final ToyDataApi api = mock(ToyDataApi.class);
    private final RacmProfiles profiles = mock(RacmProfiles.class);
    private final Map<String, ObjectNode> identities = new HashMap<>();
    private final Map<String, String> sessions = new HashMap<>();
    private ObjectNode secret;
    private ObjectNode group;
    private int version;
    private ToyData data;
    private JsonNode spec;
    private Settings settings;

    @BeforeEach
    void setup() throws Exception {
        settings = new Settings(new MockEnvironment().withProperty("test.namespace", "test")
                .withProperty("test.ledger-image", "image").withProperty("test.base-url", "http://example.test")
                .withProperty("test.racm-url", "http://racm")
                .withProperty("test.broker-signing-key", "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=")
                .withProperty("test.account-broker-enabled", "true").withProperty("test.account-admin-user", "admin")
                .withProperty("test.account-admin-password", "secret")
                .withProperty("test.account-keystone-url", "http://keystone/v3")
                .withProperty("test.racm-cleanup-enabled", "true")
                .withProperty("test.racm-jdbc-url", "jdbc:sqlserver://unused")
                .withProperty("test.racm-jdbc-user", "admin").withProperty("test.racm-jdbc-password", "secret"));
        data = new ToyData(settings, kube, access, accounts, api, profiles, mapper, fileservice);
        spec = mapper.readTree("{\"name\":\"basic\",\"users\":[\"alice\",\"bob\"],"
                + "\"groups\":[{\"name\":\"team\",\"owner\":\"alice\",\"members\":[\"bob\"]}]}");
        when(access.require("admin")).thenReturn("administrator");
        when(kube.json(anyString(), anyString(), any())).thenAnswer(call -> {
            String method = call.getArgument(0);
            if ("GET".equals(method)) {
                if (secret == null) {
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                }
                return secret.deepCopy();
            }
            if ("DELETE".equals(method)) {
                secret = null;
                return mapper.createObjectNode();
            }
            secret = ((ObjectNode) call.getArgument(2)).deepCopy();
            ((ObjectNode) secret.path("metadata")).put("resourceVersion", Integer.toString(++version));
            return secret.deepCopy();
        });
        when(accounts.identify(anyString(), anyString())).thenAnswer(call -> identities.get(call.getArgument(0)));
        doAnswer(call -> {
            JsonNode user = call.getArgument(0);
            String username = user.path("username").asText();
            identities.put(username, mapper.createObjectNode().put("userId", username)
                    .put("projectId", "project-" + username).put("domainId", "default"));
            return null;
        }).when(api).register(any());
        when(api.session(any())).thenAnswer(call -> {
            String username = ((JsonNode) call.getArgument(0)).path("username").asText();
            sessions.put(username, username);
            return username;
        });
        when(accounts.state(anyString(), any())).thenAnswer(call -> {
            boolean absent = !identities.containsKey(call.getArgument(0));
            return Map.of("keystoneUserAbsent", absent, "keystoneProjectAbsent", absent,
                    "racm", Map.of("state", absent ? "absent" : "deletable"));
        });
        doAnswer(call -> {
            identities.remove(call.getArgument(0));
            return null;
        })
                .when(accounts).delete(anyString(), any());
        when(profiles.toyGroup(anyString(), anyLong())).thenAnswer(call -> group == null ? Map.of("state", "absent")
                : Map.of("state", "present", "id", 42L, "ownerId", group.path("owner").path("id").asLong(),
                        "description", group.path("description").asText()));
        when(api.racm(anyString(), anyString(), anyString(), any())).thenAnswer(call -> {
            String session = call.getArgument(0);
            String method = call.getArgument(1);
            String path = call.getArgument(2);
            if ("/user".equals(path)) {
                return mapper.createObjectNode().put("id", session.hashCode() & 0x7fffffff).put("username", session);
            }
            if ("/mygroups".equals(path)) {
                return group == null ? mapper.createArrayNode() : mapper.createArrayNode().add(group.deepCopy());
            }
            if ("POST".equals(method) && "/groups".equals(path)) {
                group = ((ObjectNode) call.getArgument(3)).deepCopy();
                group.put("id", 42).put("accessibility", "PRIVATE");
                group.set("owner", mapper.createObjectNode().put("id", session.hashCode() & 0x7fffffff));
                group.putNull("owningResource");
                group.putArray("memberGroups");
                if (group.path("memberUsers").size() == 1) {
                    ((com.fasterxml.jackson.databind.node.ArrayNode) group.path("memberUsers")).addObject()
                            .put("role", "OWNER").put("status", "OWNER")
                            .set("user", mapper.createObjectNode().put("username", session));
                }
                return group.deepCopy();
            }
            if (path.startsWith("/groups/accept")) {
                group.path("memberUsers").forEach(member -> {
                    if (session.equals(member.path("user").path("username").asText())) {
                        ((ObjectNode) member).put("status", "ACCEPTED");
                    }
                });
                return mapper.getNodeFactory().booleanNode(true);
            }
            if ("DELETE".equals(method)) {
                group = null;
                return mapper.nullNode();
            }
            throw new AssertionError(path);
        });
    }

    @Test
    void runnerFixtureIsGenerationBoundAndContainsOnlyOrdinaryCredentials() throws Exception {
        assertThrows(ResponseStatusException.class, () -> data.runnerFixture(null));
        data.populate("admin", spec);
        ObjectNode state = (ObjectNode) mapper.readTree(java.util.Base64.getDecoder()
                .decode(secret.at("/data/state.json").asText()));
        state.putObject("storage").put("state", "active").put("generation", "generation")
                .put("identifier", "identifier").put("endpoint", "http://example.test/toy-fileservice/")
                .put("serviceToken", "must-not-leak");
        ((ObjectNode) secret.path("data")).put("state.json", java.util.Base64.getEncoder()
                .encodeToString(state.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        when(fileservice.inspect(any(), any())).thenReturn(mapper.createObjectNode().put("state", "ready"));
        JsonNode fixture = data.runnerFixture("generation");
        assertEquals("identifier", fixture.path("identifier").asText());
        assertEquals(2, fixture.path("users").size());
        assertEquals(2, fixture.at("/users/alice").size());
        assertFalse(fixture.toString().contains("must-not-leak"));
        assertFalse(fixture.has("operations"));
        assertThrows(ResponseStatusException.class, () -> data.runnerFixture("different-generation"));
        when(fileservice.inspect(any(), any())).thenReturn(mapper.createObjectNode().put("state", "reset-required"));
        assertThrows(ResponseStatusException.class, () -> data.runnerFixture("generation"));
    }

    @Test
    void populationIsRepeatableAndRestartRetainsCredentialsThenTeardownRemovesEverything() {
        assertEquals("ready", data.populate("admin", spec).getBody().path("state").asText());
        final JsonNode credentials = data.credentials("admin").getBody();
        assertEquals(2, credentials.size());
        credentials.forEach(user -> assertTrue(user.path("username").asText().length() <= 32));
        assertNotEquals(credentials.get(0).path("password"), credentials.get(1).path("password"));
        data = new ToyData(settings, kube, access, accounts, api, profiles, mapper, fileservice);
        data.populate("admin", spec);
        assertEquals(credentials, data.credentials("admin").getBody());
        verify(api, times(2)).register(any());
        verify(api, times(1)).racm(anyString(), eq("POST"), eq("/groups"), any());
        JsonNode inspection = data.inspect("admin").getBody();
        assertFalse(inspection.toString().contains("password"));
        assertEquals("no-store", data.credentials("admin").getHeaders().getFirst("Cache-Control"));
        data.depopulate("admin");
        assertNull(secret);
        assertNull(group);
        assertTrue(identities.isEmpty());
        assertEquals("absent", data.depopulate("admin").getBody().path("state").asText());
    }

    @Test
    void dependencyBlockerKeepsCredentialsAndOwnershipForRetry() {
        data.populate("admin", spec);
        final JsonNode credentials = data.credentials("admin").getBody();
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT)).when(accounts).delete(anyString(), any());
        assertThrows(ResponseStatusException.class, () -> data.depopulate("admin"));
        assertNotNull(secret);
        assertEquals(credentials, data.credentials("admin").getBody());
        assertNull(group, "Groups must unwind before accounts");
        assertThrows(ResponseStatusException.class, () -> data.populate("admin", spec));
    }

    @Test
    void lostGroupResponseRecoversUsingDurableIntentAndOwnershipMarker() {
        doAnswer(call -> {
            group = ((ObjectNode) call.getArgument(3)).deepCopy();
            group.put("id", 42).put("accessibility", "PRIVATE").putNull("owningResource");
            String session = call.getArgument(0);
            group.set("owner", mapper.createObjectNode().put("id", session.hashCode() & 0x7fffffff));
            group.putArray("memberGroups");
            ((com.fasterxml.jackson.databind.node.ArrayNode) group.path("memberUsers")).addObject()
                    .put("role", "OWNER").put("status", "OWNER")
                    .set("user", mapper.createObjectNode().put("username", session));
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        }).when(api).racm(anyString(), eq("POST"), eq("/groups"), any());
        assertThrows(ResponseStatusException.class, () -> data.populate("admin", spec));
        data.populate("admin", spec);
        verify(api, times(1)).racm(anyString(), eq("POST"), eq("/groups"), any());
        data.depopulate("admin");
        assertNull(secret);
    }

    @Test
    void changedOwnershipPreventsDeletionAndSpecChangesAreRejected() {
        data.populate("admin", spec);
        ObjectNode different = spec.deepCopy();
        different.put("name", "other");
        assertThrows(ResponseStatusException.class, () -> data.populate("admin", different));
        group.put("description", "changed externally");
        assertThrows(ResponseStatusException.class, () -> data.depopulate("admin"));
        verify(api, never()).racm(anyString(), eq("DELETE"), anyString(), any());
        verify(accounts, never()).delete(anyString(), any());
        assertNotNull(secret);
    }

    @Test
    void missingMembershipIsInvitedAndAcceptedWithoutRecreatingTheGroup() {
        data.populate("admin", spec);
        com.fasterxml.jackson.databind.node.ArrayNode members =
                (com.fasterxml.jackson.databind.node.ArrayNode) group.path("memberUsers");
        members.remove(0);
        data.populate("admin", spec);
        assertEquals(2, group.path("memberUsers").size());
        verify(api, times(2)).racm(anyString(), eq("POST"), eq("/groups"), any());
        data.depopulate("admin");
        assertNull(secret);
    }

    @Test
    void unownedSecretIsNeverAdoptedOrRevealed() {
        data.populate("admin", spec);
        ((ObjectNode) secret.at("/metadata/labels")).put("sciserver-toy-data", "somebody-else");
        assertThrows(ResponseStatusException.class, () -> data.credentials("admin"));
        assertThrows(ResponseStatusException.class, () -> data.depopulate("admin"));
        verify(accounts, never()).delete(anyString(), any());
    }

    @Test
    void existingNameConflictNeverAdoptsOrDeletesAnUnattemptedAccount() {
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT)).when(accounts).assertAbsent(anyString());
        assertThrows(ResponseStatusException.class, () -> data.populate("admin", spec));
        verify(api, never()).register(any());
        assertThrows(ResponseStatusException.class, () -> data.depopulate("admin"));
        verify(accounts, never()).delete(anyString(), any());
        assertNotNull(secret);
    }

    @Test
    void passwordsSatisfyLoginPortalCharacterLengthAndSequenceRules() {
        org.passay.PasswordValidator validator = new org.passay.PasswordValidator(List.of(
                new org.passay.LengthRule(8, 128),
                new org.passay.CharacterRule(org.passay.EnglishCharacterData.UpperCase, 1),
                new org.passay.CharacterRule(org.passay.EnglishCharacterData.LowerCase, 1),
                new org.passay.CharacterRule(org.passay.EnglishCharacterData.Digit, 1),
                new org.passay.CharacterRule(org.passay.EnglishCharacterData.Special, 1),
                new org.passay.IllegalSequenceRule(org.passay.EnglishSequenceData.Alphabetical, 4, false),
                new org.passay.IllegalSequenceRule(org.passay.EnglishSequenceData.Numerical, 4, false),
                new org.passay.IllegalSequenceRule(org.passay.EnglishSequenceData.USQwerty, 4, false),
                new org.passay.WhitespaceRule()));
        assertFalse(validator.validate(new org.passay.PasswordData(java.util.UUID.randomUUID().toString())).isValid());
        for (int index = 0; index < 256; index++) {
            assertTrue(validator.validate(new org.passay.PasswordData(ToyData.newPassword())).isValid());
        }
    }

    @Test
    void failedLegacyRegistrationUpgradesOnlyUnusedCredentialsOnRetry() throws Exception {
        doThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY)).when(api).register(any());
        assertThrows(ResponseStatusException.class, () -> data.populate("admin", spec));
        ObjectNode state = (ObjectNode) mapper.readTree(java.util.Base64.getDecoder()
                .decode(secret.at("/data/state.json").asText()));
        ((ObjectNode) state.at("/users/alice")).put("password", "old-lowercase-uuid");
        ((ObjectNode) secret.path("data")).put("state.json", java.util.Base64.getEncoder()
                .encodeToString(state.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        doAnswer(call -> {
            JsonNode user = call.getArgument(0);
            String username = user.path("username").asText();
            assertTrue(user.path("password").asText().startsWith("_#Aa1."));
            identities.put(username, mapper.createObjectNode().put("userId", username)
                    .put("projectId", "project-" + username).put("domainId", "default"));
            return null;
        }).when(api).register(any());
        data.populate("admin", spec);
        assertTrue(data.credentials("admin").getBody().get(0).path("password").asText().startsWith("_#Aa1."));
        JsonNode credentials = data.credentials("admin").getBody();
        data.populate("admin", spec);
        assertEquals(credentials, data.credentials("admin").getBody());
    }

    @Test
    void identitiesCannotBeDepopulatedBeforeStorageIsRemoved() throws Exception {
        data.populate("admin", spec);
        ObjectNode recorded = (ObjectNode) mapper.readTree(java.util.Base64.getDecoder()
                .decode(secret.at("/data/state.json").asText()));
        recorded.putObject("storage").put("state", "active");
        ((ObjectNode) secret.path("data")).put("state.json", java.util.Base64.getEncoder()
                .encodeToString(recorded.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThrows(ResponseStatusException.class, () -> data.depopulate("admin"));
        verify(accounts, never()).delete(anyString(), any());
        verify(api, never()).racm(anyString(), eq("DELETE"), anyString(), any());
    }

    @Test
    void validationRejectsDuplicateUsersUnknownMembersAndExtraFields() throws Exception {
        for (String invalid : List.of(
                "{\"name\":\"test\",\"users\":[\"a\",\"a\"],\"groups\":[]}",
                "{\"name\":\"test\",\"users\":[\"a\"],\"groups\":["
                        + "{\"name\":\"g\",\"owner\":\"a\",\"members\":[\"b\"]}]}",
                "{\"name\":\"test\",\"users\":[\"a\"],\"groups\":[],\"password\":\"bad\"}")) {
            JsonNode value = mapper.readTree(invalid);
            assertThrows(ResponseStatusException.class, () -> ToyData.validate(value));
        }
    }
}
