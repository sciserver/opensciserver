package org.sciserver.testservice;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** Bounded HTTP transport. Redirects never forward authentication to another host. */
public class RemoteHttp {
    static final int MAX_BYTES = 10 * 1024 * 1024;
    private final HttpClient client;

    public RemoteHttp(HttpClient client) {
        this.client = client;
    }

    /** Perform a bounded request without following redirects. */
    public Reply call(URI uri, String method, String authHeader, String token, String body)
            throws IOException, InterruptedException {
        return call(uri, method, authHeader, token, body, null);
    }

    Reply call(URI uri, String method, String authHeader, String token, String body, String contentType)
            throws IOException, InterruptedException {
        return call(uri, method, authHeader, token, body, contentType, null);
    }

    Reply call(URI uri, String method, String authHeader, String token, String body, String contentType,
            String serviceToken) throws IOException, InterruptedException {
        return call(uri, method, authHeader, token, body, contentType, serviceToken, null);
    }

    Reply call(URI uri, String method, String authHeader, String token, String body, String contentType,
            String serviceToken, String description) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
                .header("Accept", "application/json");
        if (token != null) {
            request.header(authHeader, token);
        }
        if (description != null) {
            request.header("X-Description", description);
        }
        if (serviceToken != null) {
            request.header("X-Service-Auth-ID", serviceToken);
        }
        if (body != null) {
            request.header("Content-Type", contentType != null ? contentType : "PATCH".equals(method)
                    ? "application/merge-patch+json" : "application/json");
        }
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<InputStream> response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream stream = response.body()) {
            byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) {
                throw new IOException("Upstream response exceeds size limit");
            }
            return new Reply(response.statusCode(), new String(bytes, StandardCharsets.UTF_8));
        }
    }

    static class Reply {
        final int status;
        final String body;

        Reply(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }
}
