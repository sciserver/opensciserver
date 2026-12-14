package org.sciserver.testservice;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Excerpts are bounded, time-filtered, redacted and independent of unavailable sources. */
class RunLogsTest {
    @Test
    void filtersWindowRedactsCredentialsAndRetainsPartialResults() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Settings settings = new Settings(new MockEnvironment().withProperty("test.namespace", "test")
                .withProperty("test.ledger-image", "image").withProperty("test.base-url", "http://example.test")
                .withProperty("test.racm-url", "http://racm")
                .withProperty("test.broker-signing-key", "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE="));
        Kubernetes kube = mock(Kubernetes.class);
        when(kube.json(eq("GET"), anyString(), any())).thenReturn(mapper.readTree("{\"items\":[]}"));
        when(kube.text(eq("GET"), anyString(), any())).thenAnswer(call -> {
            String path = call.getArgument(1);
            assertTrue(path.contains("limitBytes=65536"));
            assertTrue(path.contains("tailLines=300"));
            assertTrue(path.contains("sinceTime="));
            return "2026-12-09T12:00:00Z password=secretvalue useful stack trace\n"
                    + "2026-12-09T12:00:01Z Bearer hidden-token\n"
                    + "2026-12-09T12:00:02Z standalone-known-password\n"
                    + "2026-12-09T12:05:00Z later unrelated request";
        });
        JsonNode job = mapper.readTree("{\"metadata\":{\"creationTimestamp\":\"2026-12-09T12:00:00Z\"},"
                + "\"status\":{\"completionTime\":\"2026-12-09T12:01:00Z\"}}");
        JsonNode pod = mapper.readTree("{\"metadata\":{\"name\":\"runner\"},"
                + "\"spec\":{\"containers\":[{\"name\":\"tests\"}]}}");
        JsonNode secrets = mapper.readTree("{\"users\":{\"alice\":{\"password\":\"standalone-known-password\"}}}");
        JsonNode result = new RunLogs(settings, kube, mapper).collect(job, List.of(pod),
                text -> RunLogs.redactValues(text, secrets));
        String logs = result.path("sources").get(0).path("logs").asText();
        assertTrue(logs.contains("useful stack trace"));
        assertFalse(logs.contains("secretvalue"));
        assertFalse(logs.contains("hidden-token"));
        assertFalse(logs.contains("standalone-known-password"));
        assertFalse(logs.contains("unrelated"));
        assertTrue(result.path("sources").get(1).has("error"));
        assertTrue(result.path("sources").get(0).path("command").asText().contains("kubectl -n test logs runner"));
    }
}
