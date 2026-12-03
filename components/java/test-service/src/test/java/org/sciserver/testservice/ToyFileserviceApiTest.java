package org.sciserver.testservice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.sciserver.racm.client.RACMClient;
import org.sciserver.racm.utils.model.NativeQueryResult;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;

/** Protect the grant target and URL prefix when working around the shared client's absolute POST path. */
class ToyFileserviceApiTest {
    @Test
    void permissionsUseContextPreservingUrlOnlyOwnedResourcesAndNeverPublicGrants() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Settings settings = new Settings(new MockEnvironment().withProperty("test.namespace", "test")
                .withProperty("test.ledger-image", "image").withProperty("test.base-url", "http://example.test/test")
                .withProperty("test.racm-url", "http://racm/test/racm")
                .withProperty("test.broker-signing-key", "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE="));
        RACMClient client = mock(RACMClient.class);
        RemoteHttp http = mock(RemoteHttp.class);
        when(http.call(any(), eq("POST"), eq("X-Auth-Token"), eq("admin"), anyString()))
                .thenReturn(new RemoteHttp.Reply(200, "{}"));
        when(client.queryUserResources("admin")).thenReturn(new NativeQueryResult(
                "resourceContextUUID,resourceuuid,resourceType", List.of(
                        new Object[] {"owned", "context", "__rootcontext__"},
                        new Object[] {"owned", "storage", "FileService.RootVolume"},
                        new Object[] {"owned", "storage", "FileService.RootVolume"},
                        new Object[] {"owned", "temporary", "FileService.RootVolume"},
                        new Object[] {"other", "foreign", "FileService.RootVolume"})));
        when(client.getPrivileges(anyString(), eq("admin"))).thenAnswer(call -> mapper.readTree(
                "{\"resourceUUID\":\"" + call.getArgument(0) + "\",\"roles\":[],\"privileges\":[]}"));
        ToyFileserviceApi api = new ToyFileserviceApi(settings, mapper, client, http);
        ObjectNode state = mapper.createObjectNode();
        state.putObject("storage").put("identifier", "owned");
        state.putObject("users").putObject("alice").put("username", "test_user_generated");
        api.permissions(state, "admin");
        ArgumentCaptor<String> bodies = ArgumentCaptor.forClass(String.class);
        verify(http, times(3)).call(eq(URI.create("http://racm/test/racm/rest/resources")),
                eq("POST"), eq("X-Auth-Token"), eq("admin"), bodies.capture());
        for (String body : bodies.getAllValues()) {
            JsonNode resource = mapper.readTree(body);
            assertFalse(body.contains("foreign"));
            assertFalse(body.contains("public"));
            if ("context".equals(resource.path("resourceUUID").asText())) {
                assertEquals("fs_admin", resource.at("/roles/0/roleName").asText());
                assertEquals("admin", resource.at("/roles/0/scisName").asText());
            } else {
                assertEquals("grant", resource.at("/privileges/0/actionName").asText());
                assertEquals("admin", resource.at("/privileges/0/scisName").asText());
                assertEquals("create", resource.at("/privileges/1/actionName").asText());
                assertEquals("test_user_generated", resource.at("/privileges/1/scisName").asText());
            }
        }
        when(http.call(any(), eq("DELETE"), anyString(), anyString(), any()))
                .thenReturn(new RemoteHttp.Reply(403, "sensitive upstream content"));
        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
                () -> api.registration("DELETE", "fileservice/owned", "admin", null));
        assertFalse(failure.getReason().contains("sensitive upstream content"));
    }
}
