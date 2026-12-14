package org.sciserver.testservice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;

/** Discovery cannot mutate compute, leak cluster credentials or bypass administrator authorization. */
class ToyComputeTest {
    private final AdminAccess access = mock(AdminAccess.class);
    private final RemoteHttp http = mock(RemoteHttp.class);
    private ToyCompute compute;

    @BeforeEach
    void prepare() throws Exception {
        Settings settings = new Settings(new MockEnvironment().withProperty("test.namespace", "test")
                .withProperty("test.ledger-image", "image").withProperty("test.base-url", "http://example.test")
                .withProperty("test.racm-url", "http://racm")
                .withProperty("test.broker-signing-key", "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE="));
        compute = new ToyCompute(settings, access, new ObjectMapper(), http);
        when(access.require("admin-session")).thenReturn("admin");
        when(http.call(any(), eq("GET"), eq("X-Auth-Token"), eq("admin-session"), eq(null)))
                .thenReturn(new RemoteHttp.Reply(200,
                        "[{\"id\":1,\"apiToken\":\"must-not-leak\",\"certificate\":\"must-not-leak\"}]"));
    }

    @Test
    void countsOnlyAndNoFalseReadinessOrCredentialDisclosure() {
        var response = compute.preflight("admin-session");
        assertEquals("no-store", response.getHeaders().getFirst("Cache-Control"));
        JsonNode result = response.getBody();
        assertEquals("preflight", result.path("state").asText());
        assertEquals(1, result.path("checks").get(0).path("records").asInt());
        assertEquals("blocked", result.path("checks").get(3).path("status").asText());
        assertFalse(result.toString().contains("must-not-leak"));
        assertFalse(result.toString().contains("admin-session"));
    }

    @Test
    void upstreamFailuresAreSpecificWithoutReturningTheirBodies() throws Exception {
        when(http.call(eq(URI.create("http://example.test/compute/admin/image")), eq("GET"), any(), any(), any()))
                .thenReturn(new RemoteHttp.Reply(403, "private upstream diagnostic"));
        JsonNode result = compute.preflight("admin-session").getBody();
        assertEquals("passed", result.path("checks").get(0).path("status").asText());
        assertEquals("blocked", result.path("checks").get(1).path("status").asText());
        assertFalse(result.toString().contains("private upstream"));
    }

    @Test
    void rejectsNonAdminsBeforeContactingCompute() {
        when(access.require("ordinary-session")).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN));
        assertThrows(ResponseStatusException.class, () -> compute.preflight("ordinary-session"));
        verifyNoInteractions(http);
    }
}
